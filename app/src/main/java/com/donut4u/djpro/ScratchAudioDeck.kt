package com.donut4u.djpro

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.Equalizer
import android.media.audiofx.BassBoost
import android.media.audiofx.PresetReverb
import android.media.audiofx.Virtualizer
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.max

internal data class ScratchAudioData(
    val pcm: ShortArray,
    val sampleRate: Int,
    val waveform: FloatArray
)

/**
 * Low-latency, bidirectional PCM platter audio used only while the jog wheel is touched.
 * Normal deck playback remains on Media3; the playhead is handed back to Media3 on release.
 */
internal class ScratchAudioDeck {
    @Volatile private var audio: ScratchAudioData? = null
    @Volatile private var cursorFrames = 0.0
    @Volatile private var rate = 0f
    @Volatile private var volume = 1f
    @Volatile private var echoEnabled = false
    @Volatile private var flangerEnabled = false
    fun setEchoEnabled(enabled: Boolean) { echoEnabled = enabled }
    fun setFlangerEnabled(enabled: Boolean) { flangerEnabled = enabled }
    @Volatile private var lastRateUpdate = 0L
    @Volatile private var running = false
    @Volatile private var outputTrack: AudioTrack? = null
    private var renderThread: Thread? = null
    private var scratchEqualizer: Equalizer? = null
    private var scratchBass: BassBoost? = null
    private var scratchReverb: PresetReverb? = null
    private var scratchVirtualizer: Virtualizer? = null
    private val eqLevels = IntArray(3)
    private val eqKilled = BooleanArray(3)
    private var bassEnabled = false
    private var reverbPreset: Short = PresetReverb.PRESET_SMALLROOM
    private var reverbEnabled = false
    private var virtualizerEnabled = false

    fun setEqBand(index: Int, level: Int, killed: Boolean) {
        if (index !in 0..2) return
        eqLevels[index] = level.coerceIn(-100, 100)
        eqKilled[index] = killed
        applyScratchEqualizer()
    }

    fun setBassEnabled(enabled: Boolean) {
        bassEnabled = enabled
        try {
            scratchBass?.let {
                it.setStrength(if (enabled) 850 else 0)
                it.enabled = enabled
            }
        } catch (_: Exception) {}
    }

    fun setReverb(preset: Short, enabled: Boolean) {
        reverbPreset = preset
        reverbEnabled = enabled
        try {
            scratchReverb?.let {
                it.preset = preset
                it.enabled = enabled
            }
        } catch (_: Exception) {}
    }

    fun setVirtualizerEnabled(enabled: Boolean) {
        virtualizerEnabled = enabled
        try {
            scratchVirtualizer?.let {
                if (it.strengthSupported) it.setStrength(if (enabled) 650 else 0)
                it.enabled = enabled && it.strengthSupported
            }
        } catch (_: Exception) {}
    }

    private fun attachScratchEffects(sessionId: Int) {
        releaseScratchEffects()
        try {
            scratchEqualizer = Equalizer(0, sessionId).apply { enabled = true }
            applyScratchEqualizer()
        } catch (_: Exception) {}
        try {
            scratchBass = BassBoost(0, sessionId).apply {
                setStrength(if (bassEnabled) 850 else 0)
                enabled = bassEnabled
            }
        } catch (_: Exception) {}
        try {
            scratchReverb = PresetReverb(0, sessionId).apply {
                preset = reverbPreset
                enabled = reverbEnabled
            }
        } catch (_: Exception) {}
        try {
            scratchVirtualizer = Virtualizer(0, sessionId).apply {
                if (strengthSupported) setStrength(if (virtualizerEnabled) 650 else 0)
                enabled = virtualizerEnabled && strengthSupported
            }
        } catch (_: Exception) {}
    }

    private fun applyScratchEqualizer() {
        val effect = scratchEqualizer ?: return
        try {
            if (effect.numberOfBands < 1) return
            for (i in 0..2) {
                val targetHz = when (i) { 0 -> 120; 1 -> 1000; else -> 8000 }
                var chosen: Short = 0
                var best = Int.MAX_VALUE
                for (band in 0 until effect.numberOfBands) {
                    val distance = kotlin.math.abs(effect.getCenterFreq(band.toShort()) / 1000 - targetHz)
                    if (distance < best) { best = distance; chosen = band.toShort() }
                }
                val effective = if (eqKilled[i]) -100 else eqLevels[i]
                val range = effect.bandLevelRange
                effect.setBandLevel(chosen, (effective * 12).coerceIn(range[0].toInt(), range[1].toInt()).toShort())
            }
        } catch (_: Exception) {}
    }

    private fun releaseScratchEffects() {
        try { scratchEqualizer?.release() } catch (_: Exception) {}
        try { scratchBass?.release() } catch (_: Exception) {}
        try { scratchReverb?.release() } catch (_: Exception) {}
        try { scratchVirtualizer?.release() } catch (_: Exception) {}
        scratchEqualizer = null
        scratchBass = null
        scratchReverb = null
        scratchVirtualizer = null
    }

    fun setAudio(data: ScratchAudioData?) {
        stopScratch()
        audio = data
    }

    fun isReady(): Boolean = audio != null

    @Volatile var cueOn = false

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
    }

    fun startScratch(positionMs: Long): Boolean {
        val data = audio ?: return false
        stopScratch()
        val minBuffer = AudioTrack.getMinBufferSize(
            data.sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false
        val track = try {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(data.sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(max(minBuffer * 2, data.sampleRate / 5 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= 26) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            builder.build()
        } catch (_: Exception) {
            return false
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return false
        }
        cursorFrames = (positionMs.coerceAtLeast(0L) * data.sampleRate / 1000.0)
            .coerceIn(0.0, (data.pcm.size / 2 - 1).coerceAtLeast(0).toDouble())
        rate = 0f
        lastRateUpdate = SystemClock.elapsedRealtime()
        outputTrack = track
        attachScratchEffects(track.audioSessionId)
        running = true
        try {
            track.play()
        } catch (_: Exception) {
            running = false
            outputTrack = null
            releaseScratchEffects()
            track.release()
            return false
        }
        renderThread = Thread({
            val buffer = ShortArray(256 * 2)
            val frames = data.pcm.size / 2
            val echoFrames = (data.sampleRate * 0.28f).toInt().coerceAtLeast(1)
            val echoL = FloatArray(echoFrames)
            val echoR = FloatArray(echoFrames)
            val flangeFrames = (data.sampleRate * 0.012f).toInt().coerceAtLeast(8)
            val flangeL = FloatArray(flangeFrames)
            val flangeR = FloatArray(flangeFrames)
            var echoCursor = 0
            var flangeCursor = 0
            var lfoPhase = 0.0
            while (running) {
                val currentTrack = outputTrack ?: break
                val currentRate = if (SystemClock.elapsedRealtime() - lastRateUpdate > 90L) 0f else rate
                val currentVolume = volume
                for (frame in 0 until 256) {
                    val position = cursorFrames
                    val lastFrame = (frames - 1).coerceAtLeast(0)
                    val movingPastEnd = currentRate > 0f && position >= lastFrame.toDouble()
                    val movingBeforeStart = currentRate < 0f && position <= 0.0
                    if (currentRate == 0f || movingPastEnd || movingBeforeStart) {
                        buffer[frame * 2] = 0
                        buffer[frame * 2 + 1] = 0
                        cursorFrames = position.coerceIn(0.0, lastFrame.toDouble())
                    } else {
                        // Allow reverse scratch from the final sample. Clamp the
                        // interpolation cursor, not the playback direction.
                        val safePosition = position.coerceIn(0.0, lastFrame.toDouble())
                        val index = safePosition.toInt().coerceAtMost((frames - 2).coerceAtLeast(0))
                        val fraction = (safePosition - index).toFloat()
                        val left0 = data.pcm[index * 2].toFloat()
                        val right0 = data.pcm[index * 2 + 1].toFloat()
                        val left1 = data.pcm[(index + 1) * 2].toFloat()
                        val right1 = data.pcm[(index + 1) * 2 + 1].toFloat()
                        var left = left0 + (left1 - left0) * fraction
                        var right = right0 + (right1 - right0) * fraction
                        if (echoEnabled) {
                            val delayedL = echoL[echoCursor]
                            val delayedR = echoR[echoCursor]
                            echoL[echoCursor] = (left + delayedL * 0.38f).coerceIn(-32768f, 32767f)
                            echoR[echoCursor] = (right + delayedR * 0.38f).coerceIn(-32768f, 32767f)
                            left += delayedL * 0.32f
                            right += delayedR * 0.32f
                            echoCursor = (echoCursor + 1) % echoFrames
                        }
                        if (flangerEnabled) {
                            val sweep = (0.5 + 0.5 * kotlin.math.sin(lfoPhase)).toFloat()
                            val delay = (2f + sweep * (flangeFrames - 3)).toInt().coerceIn(1, flangeFrames - 1)
                            val read = (flangeCursor - delay + flangeFrames) % flangeFrames
                            left += flangeL[read] * 0.55f
                            right += flangeR[read] * 0.55f
                            flangeL[flangeCursor] = left
                            flangeR[flangeCursor] = right
                            flangeCursor = (flangeCursor + 1) % flangeFrames
                            lfoPhase += 2.0 * Math.PI * 0.22 / data.sampleRate
                            if (lfoPhase > Math.PI * 2.0) lfoPhase -= Math.PI * 2.0
                        }
                        var outLeft = left * currentVolume
                        var outRight = right * currentVolume
                        if (CueRouting.split) {
                            val mono = (left + right) * 0.5f
                            outLeft = mono * currentVolume
                            outRight = if (cueOn) mono else 0f
                        }
                        buffer[frame * 2] = outLeft.toInt().coerceIn(-32768, 32767).toShort()
                        buffer[frame * 2 + 1] = outRight.toInt().coerceIn(-32768, 32767).toShort()
                        cursorFrames = (safePosition + currentRate).coerceIn(0.0, lastFrame.toDouble())
                    }
                }
                val written = try {
                    currentTrack.write(buffer, 0, buffer.size, AudioTrack.WRITE_BLOCKING)
                } catch (_: Exception) {
                    -1
                }
                if (written < 0) {
                    running = false
                    break
                }
            }
        }, "DonutScratchAudio").apply { priority = Thread.MAX_PRIORITY }
        renderThread?.start()
        return true
    }

    fun setScratchRate(value: Float) {
        rate = value.coerceIn(-4f, 4f)
        lastRateUpdate = SystemClock.elapsedRealtime()
    }

    fun stopScratch(): Long {
        val data = audio
        val position = if (data != null && data.sampleRate > 0)
            (cursorFrames * 1000.0 / data.sampleRate).toLong().coerceAtLeast(0L) else 0L
        running = false
        rate = 0f
        val track = outputTrack
        outputTrack = null
        // Let the short blocking AudioTrack write finish before releasing its session/effects.
        // Releasing the track first can race the render thread during rapid platter touches.
        try { renderThread?.join(250L) } catch (_: Exception) {}
        renderThread = null
        releaseScratchEffects()
        try { track?.pause() } catch (_: Exception) {}
        try { track?.flush() } catch (_: Exception) {}
        try { track?.stop() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        return position
    }

    fun release() {
        stopScratch()
        audio = null
    }

    companion object {
        // One song is unpacked at a time, and running out of memory only turns
        // scratching off for that song instead of closing the app.
        fun decode(context: Context, uri: Uri): ScratchAudioData? = synchronized(this) {
            try {
                decodeSong(context, uri)
            } catch (_: OutOfMemoryError) {
                null
            }
        }

        private fun decodeSong(context: Context, uri: Uri): ScratchAudioData? {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            val pcm = ShortArrayBuilder()
            var sampleRate = 44100
            var channels = 2
            try {
                extractor.setDataSource(context, uri, null)
                var selectedTrack = -1
                var inputFormat: MediaFormat? = null
                for (index in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        selectedTrack = index
                        inputFormat = format
                        break
                    }
                }
                if (selectedTrack < 0) return null
                val format = inputFormat ?: return null
                extractor.selectTrack(selectedTrack)
                sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var outputFormat = format
                var trackDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                    format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L) else 0L
                // Each deck may use about a fifth of the app's memory (2 bytes a sample).
                val memoryLimit = (Runtime.getRuntime().maxMemory() / 10L).toInt()
                var maxPcmSamples = minOf(sampleRate * 2 * 60 * 12, memoryLimit)
                // Too long to hold: play normally, without scratching.
                if (trackDurationUs / 1_000_000L * sampleRate * 2 > memoryLimit) return null
                val waveformPeaks = FloatArray(4800)
                var idleLoops = 0

                fun appendFrame(left: Short, right: Short, frameOffset: Int, presentationTimeUs: Long) {
                    if (pcm.size + 2 <= maxPcmSamples) {
                        pcm.add(left)
                        pcm.add(right)
                    }
                    if (trackDurationUs > 0L) {
                        val frameTimeUs = presentationTimeUs.coerceAtLeast(0L) +
                            frameOffset.toLong() * 1_000_000L / sampleRate.coerceAtLeast(1)
                        val bucket = ((frameTimeUs.toDouble() / trackDurationUs.toDouble()) *
                            waveformPeaks.size).toInt().coerceIn(0, waveformPeaks.lastIndex)
                        val peak = max(abs(left.toInt() / 32768f), abs(right.toInt() / 32768f))
                        waveformPeaks[bucket] = max(waveformPeaks[bucket], peak)
                    }
                }

                while (!outputDone && idleLoops < 2500) {
                    var progress = false
                    if (!inputDone) {
                        val inputIndex = codec.dequeueInputBuffer(10000)
                        if (inputIndex >= 0) {
                            val input = codec.getInputBuffer(inputIndex) ?: continue
                            input.clear()
                            val size = extractor.readSampleData(input, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                            progress = true
                        }
                    }
                    when (val outputIndex = codec.dequeueOutputBuffer(info, 10000)) {
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            outputFormat = codec.outputFormat
                            sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            maxPcmSamples = minOf(sampleRate * 2 * 60 * 12, memoryLimit)
                            if (outputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                                trackDurationUs = outputFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(trackDurationUs)
                            }
                            progress = true
                        }
                        else -> if (outputIndex >= 0) {
                            val buffer = codec.getOutputBuffer(outputIndex)
                            if (buffer != null && info.size > 0 &&
                                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val encoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                    outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                                val pcmBuffer = buffer.slice().order(java.nio.ByteOrder.nativeOrder())
                                var frameOffset = 0
                                if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                    val floats = pcmBuffer.asFloatBuffer()
                                    while (floats.remaining() >= channels) {
                                        val left = toShort(floats.get())
                                        val right = if (channels > 1) toShort(floats.get()) else left
                                        for (channel in 2 until channels) floats.get()
                                        appendFrame(left, right, frameOffset++, info.presentationTimeUs)
                                    }
                                } else {
                                    val shorts = pcmBuffer.asShortBuffer()
                                    while (shorts.remaining() >= channels) {
                                        val left = shorts.get()
                                        val right = if (channels > 1) shorts.get() else left
                                        for (channel in 2 until channels) shorts.get()
                                        appendFrame(left, right, frameOffset++, info.presentationTimeUs)
                                    }
                                }
                            }
                            outputDone = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            codec.releaseOutputBuffer(outputIndex, false)
                            progress = true
                        }
                    }
                    idleLoops = if (progress) 0 else idleLoops + 1
                }
                val samples = pcm.toArray()
                if (samples.size < 2048) return null
                val waveform = FloatArray(4800)
                if (trackDurationUs > 0L && waveformPeaks.any { it > 0f }) {
                    for (i in waveform.indices) waveform[i] = waveformPeaks[i]
                } else {
                    val frames = samples.size / 2
                    for (bucket in waveform.indices) {
                        val start = bucket * frames / waveform.size
                        val end = max(start + 1, (bucket + 1) * frames / waveform.size).coerceAtMost(frames)
                        var peak = 0f
                        for (frame in start until end) {
                            peak = max(peak, abs(samples[frame * 2].toInt() / 32768f))
                            peak = max(peak, abs(samples[frame * 2 + 1].toInt() / 32768f))
                        }
                        waveform[bucket] = peak
                    }
                }
                return ScratchAudioData(samples, sampleRate, waveform)
            } catch (_: Exception) {
                return null
            } finally {
                try { codec?.stop() } catch (_: Exception) {}
                try { codec?.release() } catch (_: Exception) {}
                extractor.release()
            }
        }

        private fun toShort(value: Float): Short =
            (value.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
    }

    private class ShortArrayBuilder {
        private var data = ShortArray(32768)
        var size = 0
            private set
        fun add(value: Short) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }
        fun toArray(): ShortArray = data.copyOf(size)
    }
}
