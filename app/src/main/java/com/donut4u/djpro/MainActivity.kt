package com.donut4u.djpro

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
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
    private val handler = Handler(Looper.getMainLooper())
    private val pickA = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> loadTrack(0, uri) } }
    private val pickB = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> loadTrack(1, uri) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deckA = ExoPlayer.Builder(this).build()
        deckB = ExoPlayer.Builder(this).build()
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
            text = "DONUT DJ PRO"
            textSize = 23f
            setTextColor(Color.rgb(0, 225, 255))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(Button(this).apply {
            text = if (mixerMode) "TURNTABLE MODE" else "MIXER MODE"
            isAllCaps = false
            setOnClickListener {
                mixerMode = !mixerMode
                buildScreen()
            }
        })
        root.addView(header)
        root.addView(TextView(this).apply {
            text = if (mixerMode) "2-CHANNEL DJ MIXER" else "DUAL TURNTABLES"
            textSize = 12f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 5, 0, 12)
        })
        if (mixerMode) buildMixerView() else buildTurntableView()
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
        root.addView(deckPanel(0, true))
        root.addView(deckPanel(1, true))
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
            panel.addView(VinylView(this, accent), LinearLayout.LayoutParams(-1, dp(172)))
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
        return panel
    }

    private fun channelStrip(label: String, index: Int): LinearLayout {
        val accent = if (index == 0) Color.rgb(0, 220, 255) else Color.rgb(255, 75, 180)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 8)
            addView(TextView(this@MainActivity).apply {
                text = "CHANNEL " + label
                setTextColor(accent)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = "CHANNEL LEVEL"
                textSize = 10f
                setTextColor(Color.LTGRAY)
            })
            val level = SeekBar(this@MainActivity).apply {
                max = 100
                progress = 100
                setOnSeekBarChangeListener(volumeListener)
            }
            if (index == 0) gainA = level else gainB = level
            addView(level)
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

    private class VinylView(context: android.content.Context, private val accent: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val size = minOf(width, height).toFloat()
            val cx = width / 2f
            val cy = height / 2f
            val radius = size * 0.46f
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(3, 5, 9)
            canvas.drawCircle(cx, cy, radius, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = resources.displayMetrics.density
            for (r in floatArrayOf(0.78f, 0.84f, 0.90f, 0.96f)) {
                paint.color = Color.rgb(48, 58, 72)
                canvas.drawCircle(cx, cy, radius * r, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = accent
            canvas.drawCircle(cx, cy, radius * 0.34f, paint)
            paint.color = Color.rgb(12, 16, 24)
            canvas.drawCircle(cx, cy, radius * 0.12f, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(cx, cy, radius * 0.035f, paint)
            paint.color = accent
            paint.strokeWidth = 3f * resources.displayMetrics.density
            paint.style = Paint.Style.STROKE
            val arm = RectF(cx + radius * 0.45f, cy - radius * 0.95f, cx + radius * 0.88f, cy - radius * 0.52f)
            canvas.drawArc(arm, 0f, 90f, false, paint)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressTick)
        deckA.release()
        deckB.release()
        super.onDestroy()
    }
}
