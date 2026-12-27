package com.donut4u.djpro

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * Decodes the selected audio stream to PCM and derives real amplitude peaks.
 * This is an analysis pass only; playback remains owned by Media3.
 */
internal object AudioWaveformDecoder {
    /**
     * Estimates the strongest repeating transient phase for a known BPM.
     * This finds a beat-grid phase, not a musical downbeat/bar-one label.
     */
    fun estimateBeatOffsetMs(peaks: FloatArray, durationMs: Long, bpm: Float): Long? {
        if (peaks.size < 128 || durationMs <= 0L || bpm !in 60f..200f) return null
        val stepMs = durationMs.toDouble() / peaks.size
        val beatMs = 60000.0 / bpm.toDouble()
        val beatBins = beatMs / stepMs
        if (beatBins < 2.0 || beatBins >= peaks.size.toDouble()) return null

        val onset = FloatArray(peaks.size)
        for (i in 2 until peaks.size) {
            val current = (peaks[i] + peaks[i - 1]) * 0.5f
            val previous = (peaks[i - 1] + peaks[i - 2]) * 0.5f
            onset[i] = (current - previous).coerceAtLeast(0f)
        }
        val mean = onset.average().toFloat()
        if (mean < 0.0001f) return null
        for (i in onset.indices) onset[i] = (onset[i] - mean).coerceAtLeast(0f)

        val candidates = beatBins.toInt().coerceAtLeast(2)
        var bestPhase = -1
        var bestScore = 0.0
        var secondScore = 0.0
        for (phase in 0 until candidates) {
            var score = 0.0
            var count = 0
            var beatPosition = phase.toDouble()
            while (beatPosition < peaks.size) {
                val center = beatPosition.toInt()
                var local = 0f
                for (near in (center - 1).coerceAtLeast(0)..(center + 1).coerceAtMost(onset.lastIndex)) {
                    if (onset[near] > local) local = onset[near]
                }
                score += local
                count++
                beatPosition += beatBins
            }
            val normalized = if (count > 0) score / count else 0.0
            if (normalized > bestScore) {
                secondScore = bestScore
                bestScore = normalized
                bestPhase = phase
            } else if (normalized > secondScore) {
                secondScore = normalized
            }
        }
        if (bestPhase < 0 || bestScore < 0.0005 || bestScore < secondScore * 1.015) return null
        return (bestPhase * stepMs).toLong().coerceIn(0L, beatMs.toLong())
    }

    fun estimateBpm(peaks: FloatArray, durationMs: Long): Float? {
        if (peaks.size < 128 || durationMs <= 0L) return null

        // Build a smoothed positive-onset envelope. Smoothing suppresses tiny
        // codec/waveform fluctuations while retaining rhythmic transients.
        val onset = FloatArray(peaks.size)
        var mean = 0.0
        for (i in 2 until peaks.size) {
            val local = (peaks[i] + peaks[i - 1]) * 0.5f
            val previous = (peaks[i - 1] + peaks[i - 2]) * 0.5f
            val rise = (local - previous).coerceAtLeast(0f)
            onset[i] = rise
            mean += rise
        }
        mean /= peaks.size
        if (mean < 0.0001) return null
        for (i in onset.indices) onset[i] = (onset[i] - mean.toFloat()).coerceAtLeast(0f)

        val stepMs = durationMs.toDouble() / peaks.size
        val minLag = kotlin.math.ceil(60000.0 / 180.0 / stepMs).toInt().coerceAtLeast(1)
        val maxLag = (60000.0 / 60.0 / stepMs).toInt().coerceAtMost(peaks.size / 2)
        if (maxLag <= minLag) return null

        var bestLag = 0
        var bestScore = 0.0
        for (lag in minLag..maxLag) {
            var correlation = 0.0
            var leftEnergy = 0.0
            var rightEnergy = 0.0
            var i = lag
            while (i < onset.size) {
                val a = onset[i].toDouble()
                val b = onset[i - lag].toDouble()
                correlation += a * b
                leftEnergy += a * a
                rightEnergy += b * b
                i++
            }
            val denominator = kotlin.math.sqrt(leftEnergy * rightEnergy)
            val score = if (denominator > 1e-12) correlation / denominator else 0.0
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        if (bestLag == 0 || bestScore < 0.08) return null

        // Check half/double-tempo alternatives. Prefer the slower candidate
        // only when its correlation is nearly as strong, reducing octave errors.
        val candidates = listOf(bestLag * 2, bestLag / 2)
            .filter { it in minLag..maxLag && it != bestLag }
        var chosenLag = bestLag
        for (candidate in candidates) {
            var correlation = 0.0
            var leftEnergy = 0.0
            var rightEnergy = 0.0
            for (i in candidate until onset.size) {
                val a = onset[i].toDouble()
                val b = onset[i - candidate].toDouble()
                correlation += a * b
                leftEnergy += a * a
                rightEnergy += b * b
            }
            val denominator = kotlin.math.sqrt(leftEnergy * rightEnergy)
            val score = if (denominator > 1e-12) correlation / denominator else 0.0
            if (candidate > chosenLag && score >= bestScore * 0.92) chosenLag = candidate
        }
        return (60000.0 / (chosenLag * stepMs)).toFloat().coerceIn(60f, 180f)
    }

    fun decode(context: Context, uri: Uri): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val sampledPeaks = ArrayList<Float>(12000)
        try {
            extractor.setDataSource(context, uri, null)
            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    format = candidate
                    break
                }
            }
            require(audioTrack >= 0) { "No decodable audio track" }
            val selectedFormat = format ?: throw IllegalStateException("Audio format unavailable")
            extractor.selectTrack(audioTrack)
            val mime = selectedFormat.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(selectedFormat, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var outputFormat = selectedFormat
            var sampleCounter = 0
            var samplesPerBucket = 1024
            var bucketPeak = 0f
            var idleLoops = 0

            fun updateBucketSize(format: MediaFormat) {
                val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                    format.getLong(MediaFormat.KEY_DURATION) else 0L
                val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else 2
                if (durationUs > 0L && sampleRate > 0) {
                    val totalValues = durationUs.toDouble() * sampleRate * channels / 1_000_000.0
                    samplesPerBucket = kotlin.math.ceil(totalValues / 12000.0)
                        .toInt().coerceAtLeast(1024)
                }
            }
            updateBucketSize(selectedFormat)
            while (!outputDone && idleLoops < 2000) {
                var madeProgress = false
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(10000)
                    if (inputIndex >= 0) {
                        val input = codec.getInputBuffer(inputIndex)!!
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        madeProgress = true
                    }
                }
                when (val outputIndex = codec.dequeueOutputBuffer(info, 10000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outputFormat = codec.outputFormat
                        updateBucketSize(outputFormat)
                        madeProgress = true
                    }
                    else -> if (outputIndex >= 0) {
                        val buffer = codec.getOutputBuffer(outputIndex)
                        if (buffer != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val pcmEncoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else 2
                            val pcm = buffer.slice().order(ByteOrder.nativeOrder())
                            if (pcmEncoding == 4) {
                                val floats = pcm.asFloatBuffer()
                                while (floats.hasRemaining()) {
                                    bucketPeak = max(bucketPeak, abs(floats.get()).coerceAtMost(1f))
                                    sampleCounter++
                                    if (sampleCounter >= samplesPerBucket) {
                                        sampledPeaks.add(bucketPeak)
                                        bucketPeak = 0f
                                        sampleCounter = 0
                                    }
                                }
                            } else {
                                val shorts = pcm.asShortBuffer()
                                while (shorts.hasRemaining()) {
                                    bucketPeak = max(bucketPeak, abs(shorts.get().toInt() / 32768f))
                                    sampleCounter++
                                    if (sampleCounter >= samplesPerBucket) {
                                        sampledPeaks.add(bucketPeak)
                                        bucketPeak = 0f
                                        sampleCounter = 0
                                    }
                                }
                            }
                        }
                        outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                        madeProgress = true
                    }
                }
                idleLoops = if (madeProgress) 0 else idleLoops + 1
                if (sampledPeaks.size >= 12000) break
            }
            if (sampleCounter > 0) sampledPeaks.add(bucketPeak)
            if (sampledPeaks.isEmpty()) throw IllegalStateException("Decoder returned no PCM samples")
            val output = FloatArray(4800)
            for (i in output.indices) {
                val start = i * sampledPeaks.size / output.size
                val end = max(start + 1, (i + 1) * sampledPeaks.size / output.size).coerceAtMost(sampledPeaks.size)
                var peak = 0f
                for (j in start until end) peak = max(peak, sampledPeaks[j])
                output[i] = peak
            }
            return output
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }
}
