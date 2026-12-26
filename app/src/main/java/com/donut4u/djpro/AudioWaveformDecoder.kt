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
            var bucketPeak = 0f
            var idleLoops = 0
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
                                    if (sampleCounter >= 1024) {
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
                                    if (sampleCounter >= 1024) {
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
            val output = FloatArray(1200)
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
