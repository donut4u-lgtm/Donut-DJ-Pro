package com.donut4u.djpro

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.sin

/**
 * Real-time PCM echo and flanger for one deck's normal ExoPlayer output.
 * The processor preserves frame count and format; effects are mixed into the
 * original signal so transport timing and pitch processing remain unchanged.
 */
class DeckFxAudioProcessor : BaseAudioProcessor() {
    @Volatile private var echoEnabled = false
    @Volatile private var flangerEnabled = false
    @Volatile private var echoDelayMs = 250
    private var sampleRate = 0
    private var channels = 0
    private var encoding = C.ENCODING_INVALID
    private var bytesPerSample = 2
    private var delayFrames = 1
    private var echoLine = FloatArray(0)
    private var flangeLine = FloatArray(0)
    private var writeFrame = 0
    private var flangeWriteFrame = 0
    private var lfoPhase = 0.0

    fun setEchoEnabled(enabled: Boolean) { echoEnabled = enabled }
    fun setFlangerEnabled(enabled: Boolean) { flangerEnabled = enabled }
    fun setEchoDelayMs(milliseconds: Int) { echoDelayMs = milliseconds.coerceIn(50, 1800) }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if ((inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
                inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) ||
            inputAudioFormat.channelCount !in 1..2 ||
            inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        delayFrames = (sampleRate * 2.0f).toInt().coerceAtLeast(2)
        echoLine = FloatArray(delayFrames * channels)
        flangeLine = FloatArray((sampleRate * 0.025f).toInt().coerceAtLeast(2) * channels)
        writeFrame = 0
        flangeWriteFrame = 0
        lfoPhase = 0.0
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes <= 0) return
        val output = replaceOutputBuffer(bytes)
        val frames = bytes / (bytesPerSample * channels)
        val flangeFrames = (flangeLine.size / channels).coerceAtLeast(2)
        val echoDelay = (sampleRate * echoDelayMs / 1000f).toInt().coerceIn(1, delayFrames - 1)
        val lfoStep = 2.0 * PI * 0.22 / sampleRate.toDouble()

        repeat(frames) {
            val echoReadFrame = (writeFrame - echoDelay + delayFrames) % delayFrames
            val modulation = (sin(lfoPhase) + 1.0) * 0.5
            val flangeDelay = (sampleRate * (0.004 + modulation * 0.006)).coerceIn(1.0, (flangeFrames - 2).toDouble())
            val flangeWhole = flangeDelay.toInt()
            val flangeFraction = (flangeDelay - flangeWhole).toFloat()
            val flangeReadFrame = (flangeWriteFrame - flangeWhole + flangeFrames) % flangeFrames
            val flangeNextFrame = (flangeReadFrame - 1 + flangeFrames) % flangeFrames

            repeat(channels) { channel ->
                val dry = if (encoding == C.ENCODING_PCM_FLOAT) inputBuffer.float.coerceIn(-1f, 1f) else inputBuffer.short.toFloat() / 32768f
                val echoIndex = echoReadFrame * channels + channel
                val flangeIndex = flangeReadFrame * channels + channel
                val flangeNextIndex = flangeNextFrame * channels + channel
                val delayedEcho = echoLine[echoIndex]
                val delayedFlange = flangeLine[flangeIndex] * (1f - flangeFraction) +
                    flangeLine[flangeNextIndex] * flangeFraction

                var wet = dry
                if (echoEnabled) wet += delayedEcho * 0.32f
                if (flangerEnabled) wet += (delayedFlange - dry) * 0.55f

                val echoInput = dry + if (echoEnabled) delayedEcho * 0.28f else 0f
                val flangeInput = dry + if (flangerEnabled) delayedFlange * 0.18f else 0f
                echoLine[echoIndex] = echoInput.coerceIn(-1.5f, 1.5f)
                flangeLine[flangeWriteFrame * channels + channel] = flangeInput.coerceIn(-1.5f, 1.5f)
                if (encoding == C.ENCODING_PCM_FLOAT) {
                    output.putFloat(wet.coerceIn(-1f, 1f))
                } else {
                    output.putShort((wet.coerceIn(-1f, 0.99997f) * 32767f).toInt().toShort())
                }
            }
            writeFrame = (writeFrame + 1) % delayFrames
            flangeWriteFrame = (flangeWriteFrame + 1) % flangeFrames
            lfoPhase += lfoStep
            if (lfoPhase >= 2.0 * PI) lfoPhase -= 2.0 * PI
        }
        output.flip()
    }

    override fun onFlush() {
        echoLine.fill(0f)
        flangeLine.fill(0f)
        writeFrame = 0
        flangeWriteFrame = 0
        lfoPhase = 0.0
    }

    override fun onReset() {
        echoLine = FloatArray(0)
        flangeLine = FloatArray(0)
        sampleRate = 0
        channels = 0
        encoding = C.ENCODING_INVALID
        bytesPerSample = 2
        delayFrames = 1
    }
}
