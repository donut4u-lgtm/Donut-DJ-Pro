package com.donut4u.djpro

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.audiofx.Equalizer
import android.media.audiofx.BassBoost
import android.media.audiofx.PresetReverb
import androidx.media3.common.PlaybackParameters
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity() {
    private lateinit var deckA: ExoPlayer
    private lateinit var deckB: ExoPlayer
    private lateinit var root: LinearLayout
    private lateinit var crossfader: SeekBar
    private lateinit var master: SeekBar
    private var mixerMode = false
    private var gainA: SeekBar? = null
    private var gainB: SeekBar? = null
    private val cueA = LongArray(3)
    private val cueB = LongArray(3)
    private val loopStart = longArrayOf(-1L, -1L)
    private val loopEnd = longArrayOf(-1L, -1L)
    private val loopActive = booleanArrayOf(false, false)
    private val bpm = floatArrayOf(120f, 120f)
    private val eq = arrayOfNulls<Equalizer>(2)
    private val bass = arrayOfNulls<BassBoost>(2)
    private val reverb = arrayOfNulls<PresetReverb>(2)
    private val samplePlayers = arrayOfNulls<ExoPlayer>(4)
    private var sampleTarget = 0
    private val samplePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            try { contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            samplePlayers[sampleTarget]?.setMediaItem(MediaItem.fromUri(it))
            samplePlayers[sampleTarget]?.prepare()
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val pickA = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> loadTrack(0, uri) } }
    private val pickB = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> loadTrack(1, uri) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deckA = ExoPlayer.Builder(this).build()
        deckB = ExoPlayer.Builder(this).build()
        for (i in samplePlayers.indices) samplePlayers[i] = ExoPlayer.Builder(this).build()
        buildScreen()
        handler.post(progressTick)
    }

    private val progressTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            refreshTrackStatus()
            handler.postDelayed(this, 500)
        }
    }

    private fun buildScreen() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 12, 16, 18)
            setBackgroundColor(Color.rgb(7, 10, 17))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "DONUT  DJ PRO"
            textSize = 23f
            setTextColor(Color.rgb(0, 225, 255))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(Button(this).apply {
            text = if (mixerMode) "DECKS" else "MIXER"
            isAllCaps = false
            setOnClickListener {
                mixerMode = !mixerMode
                buildScreen()
            }
        })
        root.addView(header)
        root.addView(TextView(this).apply {
            text = if (mixerMode) "PERFORMANCE MIXER  •  2 CHANNEL" else "DUAL DECK PERFORMANCE  •  33⅓ RPM"
            textSize = 12f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 5, 0, 12)
        })
        if (mixerMode) buildMixerView() else buildTurntableView()
        addSamplerSection()
        root.addView(sectionTitle("MASTER OUTPUT"))
        master = SeekBar(this).apply {
            max = 100
            progress = 85
            setOnSeekBarChangeListener(volumeListener)
        }
        root.addView(master)
        root.addView(sectionTitle("CROSSFADER     DECK A  ◀ ━━━━━ ▶  DECK B"))
        crossfader = SeekBar(this).apply {
            max = 100
            progress = 50
            setOnSeekBarChangeListener(volumeListener)
        }
        root.addView(crossfader)
        root.addView(TextView(this).apply {
            text = "Load tracks from your device. Format support depends on Android codecs."
            textSize = 11f
            setTextColor(Color.rgb(145, 158, 178))
            gravity = Gravity.CENTER
            setPadding(4, 12, 4, 2)
        })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        })
        applyVolumes()
    }

    private fun buildTurntableView() {
        val decks = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        decks.addView(deckPanel(0, true), LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(5) })
        decks.addView(deckPanel(1, true), LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(5) })
        root.addView(decks)
        root.addView(sectionTitle("CHANNEL LEVELS"))
        val channels = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        channels.addView(channelStrip("A", 0), LinearLayout.LayoutParams(0, -2, 1f))
        channels.addView(channelStrip("B", 1), LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(channels)
    }

    private fun buildMixerView() {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(deckPanel(0, false), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(deckPanel(1, false), LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row)
        root.addView(sectionTitle("CHANNEL EQ"))
        val channels = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        channels.addView(channelStrip("A", 0), LinearLayout.LayoutParams(0, -2, 1f))
        channels.addView(channelStrip("B", 1), LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(channels)
    }

    private fun deckPanel(index: Int, showPlatter: Boolean): LinearLayout {
        val player = player(index)
        val accent = if (index == 0) Color.rgb(0, 220, 255) else Color.rgb(255, 75, 180)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
            setBackgroundColor(if (index == 0) Color.rgb(19, 31, 46) else Color.rgb(36, 22, 39))
        }
        panel.addView(TextView(this).apply {
            text = if (index == 0) "DECK A" else "DECK B"
            textSize = 17f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(accent)
        })
        if (showPlatter) {
            panel.addView(VinylView(this, accent, player), LinearLayout.LayoutParams(-1, dp(172)))
        } else {
            panel.addView(TextView(this).apply {
                text = if (index == 0) "A" else "B"
                textSize = 54f
                gravity = Gravity.CENTER
                setTextColor(accent)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(-1, dp(82)))
        }
        panel.addView(TextView(this).apply {
            tag = "track_" + index
            text = "No track loaded"
            textSize = 12f
            setTextColor(Color.WHITE)
            maxLines = 2
            gravity = Gravity.CENTER
            setPadding(0, 5, 0, 4)
        })
        panel.addView(TextView(this).apply {
            tag = "time_" + index
            text = "00:00 / 00:00"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
        })
        panel.addView(SeekBar(this).apply {
            tag = "seek_" + index
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (fromUser && player.duration > 0) player.seekTo(player.duration * value / 1000)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        panel.addView(djButton("LOAD TRACK", accent) {
            if (index == 0) pickA.launch(arrayOf("audio/*")) else pickB.launch(arrayOf("audio/*"))
        })
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(djButton("CUE", accent) { player.pause(); player.seekTo(0) }, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(djButton("PLAY / PAUSE", accent) {
            if (player.isPlaying) player.pause() else player.play()
        }, LinearLayout.LayoutParams(0, -2, 1.3f))
        controls.addView(djButton("STOP", accent) { player.pause(); player.seekTo(0) }, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(controls)
        val cuePoints = if (index == 0) cueA else cueB
        val cueRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (cue in 0..2) {
            cueRow.addView(djButton("HOT CUE " + (cue + 1), accent) {
                if (cuePoints[cue] == 0L) {
                    cuePoints[cue] = player.currentPosition.coerceAtLeast(1L)
                    Toast.makeText(this@MainActivity, "Hot cue saved", Toast.LENGTH_SHORT).show()
                } else {
                    player.seekTo(cuePoints[cue])
                    player.play()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        panel.addView(cueRow)
        val loopRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        loopRow.addView(djButton("LOOP IN", accent) {
            loopStart[index] = player.currentPosition
            loopEnd[index] = -1L
            loopActive[index] = false
        }, LinearLayout.LayoutParams(0, -2, 1f))
        loopRow.addView(djButton("LOOP OUT / EXIT", accent) {
            if (!loopActive[index] && loopStart[index] >= 0L && player.currentPosition > loopStart[index]) {
                loopEnd[index] = player.currentPosition
                loopActive[index] = true
                player.seekTo(loopStart[index])
                player.play()
            } else {
                loopActive[index] = false
                loopStart[index] = -1L
                loopEnd[index] = -1L
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(loopRow)
        val tempoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        tempoRow.addView(TextView(this@MainActivity).apply { text = "BPM"; textSize = 10f; setTextColor(accent) })
        tempoRow.addView(EditText(this@MainActivity).apply {
            setText(bpm[index].toInt().toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 11f
            setTextColor(Color.WHITE)
            setSingleLine(true)
            setEms(3)
            setOnFocusChangeListener { _, focused ->
                if (!focused) bpm[index] = text.toString().toFloatOrNull()?.coerceIn(60f, 200f) ?: 120f
            }
        })
        tempoRow.addView(djButton("SYNC", accent) {
            val ratio = (bpm[1 - index] / bpm[index]).coerceIn(0.5f, 2f)
            player.playbackParameters = PlaybackParameters(ratio)
        })
        tempoRow.addView(djButton("−4 BEAT", accent) {
            player.seekTo((player.currentPosition - (240000f / bpm[index]).toLong()).coerceAtLeast(0L))
        })
        tempoRow.addView(djButton("+4 BEAT", accent) {
            player.seekTo(player.currentPosition + (240000f / bpm[index]).toLong())
        })
        panel.addView(tempoRow)
        panel.addView(TextView(this).apply { text = "PITCH / TEMPO"; textSize = 9f; setTextColor(accent); gravity = Gravity.CENTER })
        panel.addView(SeekBar(this).apply {
            max = 200
            progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    player.playbackParameters = PlaybackParameters(0.8f + value / 250f)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        return panel
    }

    private fun channelStrip(label: String, index: Int): LinearLayout {
        val accent = if (index == 0) Color.rgb(0, 220, 255) else Color.rgb(255, 75, 180)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(8), dp(7), dp(8))
            setBackgroundColor(Color.rgb(20, 27, 39))
            addView(TextView(this@MainActivity).apply { text = "CHANNEL " + label; setTextColor(accent); typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER })
            addView(TextView(this@MainActivity).apply { text = "CHANNEL GAIN"; textSize = 9f; setTextColor(Color.LTGRAY) })
            val level = SeekBar(this@MainActivity).apply { max = 100; progress = 100; setOnSeekBarChangeListener(volumeListener) }
            if (index == 0) gainA = level else gainB = level
            addView(level)
            addView(TextView(this@MainActivity).apply { text = "3-BAND EQUALIZER"; textSize = 10f; typeface = android.graphics.Typeface.DEFAULT_BOLD; setTextColor(accent) })
            listOf("LOW", "MID", "HIGH").forEachIndexed { bandIndex, name ->
                addView(TextView(this@MainActivity).apply { text = name; textSize = 9f; setTextColor(Color.LTGRAY) })
                addView(SeekBar(this@MainActivity).apply {
                    max = 200; progress = 100
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) { setEqBand(index, bandIndex, value - 100) }
                        override fun onStartTrackingTouch(bar: SeekBar?) {}
                        override fun onStopTrackingTouch(bar: SeekBar?) {}
                    })
                })
            }
            addView(djButton("BASS BOOST", accent) { toggleBass(index) })
            addView(djButton("REVERB", accent) { toggleReverb(index) })
        }
    }

    private fun refreshTrackStatus() {
        for (i in 0..1) {
            val p = player(i)
            val track = root.findViewWithTag<TextView>("track_" + i)
            val time = root.findViewWithTag<TextView>("time_" + i)
            val seek = root.findViewWithTag<SeekBar>("seek_" + i)
            if (track != null && p.mediaItemCount > 0) {
                val title = p.currentMediaItem?.mediaMetadata?.title
                if (title != null) track.text = title.toString()
            }
            if (loopActive[i] && loopEnd[i] > loopStart[i] && p.currentPosition >= loopEnd[i]) p.seekTo(loopStart[i])
            if (time != null) time.text = clock(p.currentPosition) + " / " + clock(p.duration)
            if (seek != null && p.duration > 0 && !seek.isPressed) {
                seek.progress = (p.currentPosition * 1000 / p.duration).toInt().coerceIn(0, 1000)
            }
        }
    }

    private fun loadTrack(index: Int, uri: Uri) {
        val p = player(index)
        p.setMediaItem(MediaItem.fromUri(uri))
        p.prepare()
        p.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == androidx.media3.common.Player.STATE_READY) attachAudioEffects(index, p.audioSessionId)
            }
        })
        root.findViewWithTag<TextView>("track_" + index)?.text = uri.lastPathSegment ?: "Track loaded"
        Toast.makeText(this, "Track loaded on Deck " + if (index == 0) "A" else "B", Toast.LENGTH_SHORT).show()
    }

    private val volumeListener = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) { applyVolumes() }
        override fun onStartTrackingTouch(bar: SeekBar?) {}
        override fun onStopTrackingTouch(bar: SeekBar?) {}
    }

    private fun applyVolumes() {
        if (!::crossfader.isInitialized || !::master.isInitialized) return
        val x = crossfader.progress / 100.0
        val m = master.progress / 100f
        val ga = (gainA?.progress ?: 100) / 100f
        val gb = (gainB?.progress ?: 100) / 100f
        deckA.volume = (cos(x * Math.PI / 2.0).toFloat() * m * ga).coerceIn(0f, 1f)
        deckB.volume = (sin(x * Math.PI / 2.0).toFloat() * m * gb).coerceIn(0f, 1f)
    }

    private fun attachAudioEffects(index: Int, sessionId: Int) {
        try {
            eq[index]?.release()
            bass[index]?.release()
            reverb[index]?.release()
            eq[index] = Equalizer(0, sessionId).apply { enabled = true }
            bass[index] = BassBoost(0, sessionId).apply { enabled = false }
            reverb[index] = PresetReverb(0, sessionId).apply { preset = PresetReverb.PRESET_SMALLROOM; enabled = false }
        } catch (_: Exception) {
            Toast.makeText(this, "Audio effects unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setEqBand(index: Int, bandIndex: Int, value: Int) {
        val effect = eq[index] ?: return
        try {
            if (effect.numberOfBands < 1) return
            val targetHz = when (bandIndex) { 0 -> 120; 1 -> 1000; else -> 8000 }
            var chosen: Short = 0
            var best = Int.MAX_VALUE
            for (band in 0 until effect.numberOfBands) {
                val centerHz = effect.getCenterFreq(band.toShort()) / 1000
                val distance = kotlin.math.abs(centerHz - targetHz)
                if (distance < best) { best = distance; chosen = band.toShort() }
            }
            val range = effect.bandLevelRange
            effect.setBandLevel(chosen, (value * 12).coerceIn(range[0].toInt(), range[1].toInt()).toShort())
        } catch (_: Exception) {}
    }

    private fun toggleBass(index: Int) {
        try {
            val fx = bass[index] ?: return
            fx.setStrength(if (fx.enabled) 0 else 850)
            fx.enabled = !fx.enabled
        } catch (_: Exception) {
            Toast.makeText(this, "Bass boost unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleReverb(index: Int) {
        try {
            val fx = reverb[index] ?: return
            fx.enabled = !fx.enabled
        } catch (_: Exception) {
            Toast.makeText(this, "Reverb unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun addSamplerSection() {
        root.addView(sectionTitle("4-PAD SAMPLER"))
        for (rowIndex in 0..1) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (column in 0..1) {
                val padIndex = rowIndex * 2 + column
                val accent = if (padIndex % 2 == 0) Color.rgb(0, 220, 255) else Color.rgb(255, 75, 180)
                val pad = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    setBackgroundColor(Color.rgb(22, 30, 44))
                }
                pad.addView(djButton("LOAD PAD " + (padIndex + 1), accent) {
                    sampleTarget = padIndex
                    samplePicker.launch(arrayOf("audio/*"))
                })
                pad.addView(djButton("PLAY PAD " + (padIndex + 1), accent) {
                    val sample = samplePlayers[padIndex]
                    if (sample != null && sample.mediaItemCount > 0) {
                        sample.seekTo(0)
                        sample.play()
                    } else {
                        Toast.makeText(this, "Load a sample first", Toast.LENGTH_SHORT).show()
                    }
                })
                row.addView(pad, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (column == 0) rightMargin = dp(4) else leftMargin = dp(4)
                })
            }
            root.addView(row)
        }
    }

    private fun player(index: Int) = if (index == 0) deckA else deckB
    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 12f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(Color.rgb(205, 215, 230))
        setPadding(2, 13, 2, 3)
    }
    private fun djButton(value: String, accent: Int, action: () -> Unit) = Button(this).apply {
        text = value
        textSize = 10f
        isAllCaps = false
        setTextColor(accent)
        setOnClickListener { action() }
    }
    private fun clock(ms: Long): String {
        if (ms < 0) return "00:00"
        val seconds = ms / 1000
        return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private class VinylView(
        context: android.content.Context,
        private val accent: Int,
        private val player: ExoPlayer
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var rotation = 0f
        private var lastFrame = 0L
        private var downX = 0f
        private var startPosition = 0L
        private var wasPlaying = false
        private var scratching = false

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val size = minOf(width, height).toFloat()
            val cx = width / 2f
            val cy = height / 2f
            val radius = size * 0.455f
            val now = System.currentTimeMillis()
            if (lastFrame == 0L) lastFrame = now
            val elapsed = (now - lastFrame).coerceAtMost(50L)
            lastFrame = now
            if (player.isPlaying && !scratching) rotation = (rotation + elapsed * 0.24f) % 360f

            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(2, 4, 8)
            canvas.drawCircle(cx, cy, radius + dp(5f), paint)
            paint.color = Color.rgb(26, 33, 44)
            canvas.drawCircle(cx, cy, radius, paint)
            paint.color = Color.rgb(5, 7, 11)
            canvas.drawCircle(cx, cy, radius * 0.96f, paint)

            canvas.save()
            canvas.rotate(rotation, cx, cy)
            paint.style = Paint.Style.STROKE
            for (i in 0..23) {
                val r = radius * (0.43f + i * 0.022f)
                paint.strokeWidth = if (i % 4 == 0) dp(1.3f) else dp(0.55f)
                paint.color = if (i % 3 == 0) Color.rgb(76, 85, 99) else Color.rgb(35, 43, 55)
                canvas.drawCircle(cx, cy, r, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(17, 22, 31)
            canvas.drawCircle(cx, cy, radius * 0.39f, paint)
            paint.color = accent
            canvas.drawCircle(cx, cy, radius * 0.30f, paint)
            paint.color = Color.rgb(12, 16, 24)
            canvas.drawCircle(cx, cy, radius * 0.235f, paint)
            paint.color = Color.WHITE
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = radius * 0.075f
            paint.typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)
            canvas.drawText("DONUT", cx, cy - radius * 0.045f, paint)
            paint.textSize = radius * 0.045f
            canvas.drawText("DJ PRO • 33 RPM", cx, cy + radius * 0.075f, paint)
            paint.color = Color.LTGRAY
            canvas.drawCircle(cx, cy, radius * 0.045f, paint)
            canvas.restore()

            // Tonearm, pivot and illuminated platter position marker.
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeWidth = dp(5f)
            paint.color = Color.rgb(155, 166, 181)
            val arm = android.graphics.Path().apply {
                moveTo(cx + radius * 0.83f, cy - radius * 0.83f)
                lineTo(cx + radius * 0.69f, cy - radius * 0.48f)
                lineTo(cx + radius * 0.52f, cy - radius * 0.20f)
            }
            canvas.drawPath(arm, paint)
            paint.style = Paint.Style.FILL
            paint.color = accent
            canvas.drawCircle(cx + radius * 0.83f, cy - radius * 0.83f, dp(7f), paint)
            paint.color = Color.WHITE
            canvas.drawCircle(cx + radius * 0.52f, cy - radius * 0.20f, dp(3f), paint)

            if (player.isPlaying && !scratching) postInvalidateDelayed(33)
        }

        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    startPosition = player.currentPosition
                    wasPlaying = player.isPlaying
                    scratching = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val duration = player.duration
                    if (duration > 0 && duration != androidx.media3.common.C.TIME_UNSET) {
                        val delta = event.x - downX
                        val movement = (delta / width.coerceAtLeast(1)) * duration * 1.8
                        player.seekTo((startPosition + movement.toLong()).coerceIn(0L, duration))
                    }
                    return true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    scratching = false
                    if (wasPlaying) player.play()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    performClick()
                    return true
                }
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun dp(value: Float) = value * resources.displayMetrics.density
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressTick)
        deckA.release()
        deckB.release()
        samplePlayers.forEach { it?.release() }
        eq.forEach { try { it?.release() } catch (_: Exception) {} }
        bass.forEach { try { it?.release() } catch (_: Exception) {} }
        reverb.forEach { try { it?.release() } catch (_: Exception) {} }
        super.onDestroy()
    }
}
