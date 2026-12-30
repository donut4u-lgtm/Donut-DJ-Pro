package com.donut4u.djpro

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.content.Intent
import android.media.projection.MediaProjectionManager
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import android.os.Build
import android.media.audiofx.Equalizer
import android.media.audiofx.BassBoost
import android.media.audiofx.PresetReverb
import android.media.audiofx.Virtualizer
import java.util.concurrent.Executors
import androidx.media3.common.PlaybackParameters
import android.net.Uri
import android.provider.MediaStore
import android.content.ContentUris
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Base64
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {
    private var recording = false
    // True when the next screen-capture permission is for the radio, not for recording.
    private var radioRequested = false
    private var airButton: Button? = null
    private var talkButton: Button? = null
    // PA: plays the microphone through the phone or speaker while off air.
    @Volatile private var paRunning = false
    private val talkPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(this, "Microphone permission is needed", Toast.LENGTH_LONG).show()
        else Toast.makeText(this, "Now tap TALK again", Toast.LENGTH_SHORT).show()
    }
    // Auto DJ: fades to the other deck near the end of each song.
    private var autoDj = false
    private var autoDjButton: Button? = null
    private var fadeStartedAt = 0L
    private var fadeFrom = 0
    private var fadeTo = 0
    // The song being faded out, so it is replaced only once.
    private var fadeSong: String? = null
    // Music level while talking, in percent.
    private var talkMusicPercent = 25
    private var micFxButton: Button? = null
    private var airInfo: TextView? = null
    // Station ID: a jingle played after every few songs.
    private var stationPlayer: ExoPlayer? = null
    private var stationPlaying = false
    private var songsSinceId = 0
    private var lastCountedSong: String? = null
    private var stationButton: Button? = null
    // Jingle recorder, time announcer and backup.
    private var jingleRecorder: android.media.MediaRecorder? = null
    private var jingleFile: java.io.File? = null
    private var recordDialog: android.app.AlertDialog? = null
    private var stationUri: String? = null
    private var lastClockCheck = 0L
    private val jinglePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startJingleRecording()
        else Toast.makeText(this, "Microphone permission is needed to record", Toast.LENGTH_LONG).show()
    }
    private var announceTime = ""
    private val announcePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let { uri -> keepAccess(uri); addAnnouncement(announceTime, uri.toString()) }
    }
    private val backupWriter = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")) { it?.let { uri -> writeBackup(uri) } }
    private val backupReader = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let { uri -> readBackup(uri) }
    }
    private val stationPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let { uri ->
            keepAccess(uri)
            extraPrefs().edit().putString("station_uri", uri.toString()).apply()
            if (extraPrefs().getInt("station_every", 0) == 0) {
                extraPrefs().edit().putInt("station_every", 3).apply()
            }
            stationPlayer?.clearMediaItems()
            updateStationButton()
        }
    }
    private val recordAudioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestMixCaptureConsent()
        else Toast.makeText(this, "Audio recording permission is required to capture the live mix", Toast.LENGTH_LONG).show()
    }
    private val mixCaptureLauncher = registerForActivityResult(StartActivityForResult()) { result ->
        val forRadio = radioRequested
        radioRequested = false
        if (forRadio && result.resultCode == RESULT_OK && result.data != null) {
            val air = Intent(this, BroadcastService::class.java).apply {
                action = BroadcastService.ACTION_START
                putExtra(BroadcastService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(BroadcastService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(air) else startService(air)
        } else if (result.resultCode == RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, MixRecordingService::class.java).apply {
                action = MixRecordingService.ACTION_START
                putExtra(MixRecordingService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(MixRecordingService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            recording = true
            mixRecordButton?.text = "■  STOP & EXPORT WAV"
            Toast.makeText(this, "Mix recording started", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Recording permission was not granted", Toast.LENGTH_LONG).show()
        }
    }
    private var mixRecordButton: Button? = null
    private val deckVolume = FloatArray(2)

    // One screen with tabs: each deck keeps its extra controls in separate boxes.
    private val tabNames = listOf("DECKS", "CUES", "LOOP", "PITCH", "BPM", "EQ", "FX", "SAMPLER")
    private val deckBoxes = Array(2) { HashMap<String, LinearLayout>() }
    private fun box(index: Int, tab: String): LinearLayout =
        deckBoxes[index].getOrPut(tab) { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }

    private lateinit var deckA: ExoPlayer
    private lateinit var deckB: ExoPlayer
    private val scratchDecks = Array(2) { ScratchAudioDeck() }
    private val deckFxProcessors = Array(2) { DeckFxAudioProcessor() }
    private val deckEchoEnabled = BooleanArray(2)
    private val deckFlangerEnabled = BooleanArray(2)
    private val deckEchoDelayMs = IntArray(2) { 250 }
    private lateinit var root: LinearLayout
    private lateinit var crossfader: SeekBar
    private lateinit var master: SeekBar
    private var mixerMode = false
    private var gainA: SeekBar? = null
    private var gainB: SeekBar? = null
    private val cueA = LongArray(8)
    private val cueB = LongArray(8)
    private val cuePosition = LongArray(2)
    private val loadedTrackUris = arrayOfNulls<String>(2)
    private val scratchEcho = BooleanArray(2)
    private val scratchFlanger = BooleanArray(2)
    private var equalPowerCrossfade = true
    private val loopStart = longArrayOf(-1L, -1L)
    private val loopEnd = longArrayOf(-1L, -1L)
    private val loopActive = booleanArrayOf(false, false)
    private val loopRollActive = booleanArrayOf(false, false)
    private val loopRollStartedAt = LongArray(2)
    private val loopRollResumeAt = LongArray(2)
    private val loopRollWasPlaying = BooleanArray(2)
    private val bpm = floatArrayOf(120f, 120f)
    // User-entered/tapped BPM takes priority over asynchronous waveform analysis.
    private val bpmManuallySet = BooleanArray(2)
    // Positive offset moves the estimated beatgrid later in the track.
    private val beatgridOffsetMs = LongArray(2)
    private val beatgridManuallyCalibrated = BooleanArray(2)
    private var masterDeck = 0
    private val pitchRange = floatArrayOf(0.08f, 0.08f)
    private val keyLockEnabled = BooleanArray(2)
    private val lastTap = LongArray(2)
    private val tapIntervals = Array(2) { LongArray(4) }
    private val tapCounts = IntArray(2)
    private val eqKilled = Array(2) { BooleanArray(3) }
    private val eqGain = Array(2) { IntArray(3) }
    private val filterSweep = IntArray(2)
    private val eq = arrayOfNulls<Equalizer>(2)
    private val bass = arrayOfNulls<BassBoost>(2)
    private val reverb = arrayOfNulls<PresetReverb>(2)
    private val virtualizer = arrayOfNulls<Virtualizer>(2)
    private val audioEffectSessionIds = IntArray(2) { -1 }
    private val bassEnabled = BooleanArray(2)
    private val reverbEnabled = BooleanArray(2)
    private val virtualizerEnabled = BooleanArray(2)
    private val audioEffectListeners = arrayOfNulls<androidx.media3.common.Player.Listener>(2)
    private val reverbPresetIndex = IntArray(2) { -1 }
    private val samplePlayers = arrayOfNulls<ExoPlayer>(16)
    private var sampleTarget = 0
    private var pendingLibraryDeck = 0
    private data class LibraryTrack(val title: String, val artist: String, val uri: Uri,
                                    val fingerprint: String, val folder: String = "") {
        override fun toString(): String = title + "  —  " + artist
    }
    // Songs waiting to play on each deck (cleared when the app closes).
    private val trackQueue = Array(2) { ArrayDeque<LibraryTrack>() }
    private val samplePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            try { contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            getSharedPreferences("donut_dj_sampler_memory", MODE_PRIVATE)
                .edit().putString("pad_" + sampleTarget, it.toString()).apply()
            val sample = ensureSamplePlayer(sampleTarget)
            sample.setMediaItem(MediaItem.fromUri(it))
            sample.prepare()
            root.findViewWithTag<Button>("pad_play_" + sampleTarget)?.text = padLabel(sampleTarget)
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val loopMonitor = object : Runnable {
        override fun run() {
            var active = false
            for (i in 0..1) {
                if (loopActive[i] && loopEnd[i] > loopStart[i]) {
                    active = true
                    val p = player(i)
                    if (p.isPlaying && p.currentPosition >= loopEnd[i]) {
                        p.seekTo(loopStart[i])
                    }
                }
            }
            if (active && !isFinishing && !isDestroyed) handler.postDelayed(this, 12L)
        }
    }
    private fun startLoopMonitor() {
        handler.removeCallbacks(loopMonitor)
        handler.post(loopMonitor)
    }
    private val waveformExecutor = Executors.newFixedThreadPool(2)
    private val waveformGeneration = IntArray(2)
    private val waveformData = arrayOfNulls<FloatArray>(2)
    private val trackDurationMs = LongArray(2)
    private val pickA = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> keepAccess(uri); loadTrack(0, uri) } }
    private val pickB = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { uri -> keepAccess(uri); loadTrack(1, uri) } }
    private val audioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) showMusicLibrary(pendingLibraryDeck)
        else Toast.makeText(this, "Allow audio access to browse your music library", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        restoreDeckFxMemory()
        restoreMixerMemory()
        restorePerformanceMemory()
        deckA = createDeckPlayer(0)
        deckB = createDeckPlayer(1)
        attachDeckStatusListeners()
        // Sampler players are created only when a pad is first used. Creating and
        // preparing eight extra ExoPlayers during startup can exhaust decoder/audio
        // resources on mid-range phones before the DJ console is displayed.
        buildScreen()
        restoreSession()
        handler.post(progressTick)
    }

    private val progressTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            refreshTrackStatus()
            // Keep the waveform playhead visually locked to playback while
            // avoiding a constant high-frequency UI refresh when both decks pause.
            val playbackActive = (this@MainActivity::deckA.isInitialized && deckA.isPlaying) ||
                (this@MainActivity::deckB.isInitialized && deckB.isPlaying)
            handler.postDelayed(this, if (playbackActive) 50L else 250L)
        }
    }

    private fun buildScreen() {
        val screenWidthDp = resources.configuration.screenWidthDp.coerceAtLeast(320)
        val mixerWidthDp = (screenWidthDp * 0.34f).toInt().coerceIn(170, 340)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
            setBackgroundColor(Color.rgb(5, 7, 18))
            isFocusableInTouchMode = true
        }
        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val content = FrameLayout(this)

        val decksPage = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        decksPage.addView(deckPanel(0), LinearLayout.LayoutParams(0, -1, 1f).apply { rightMargin = dp(3) })
        // Middle column: the mixer, with the app name pinned at the bottom.
        val middle = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val mixerScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(buildCenterMixer())
        }
        // A wide top-to-bottom slider moves the mixer without swiping over its controls.
        val mixerArea = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        mixerArea.addView(mixerScroll, LinearLayout.LayoutParams(0, -1, 1f))
        mixerArea.addView(scrollSlider(mixerScroll),
            LinearLayout.LayoutParams(dp(30), -1).apply { leftMargin = dp(3) })
        middle.addView(mixerArea, LinearLayout.LayoutParams(-1, 0, 1f))
        middle.addView(TextView(this).apply {
            text = android.text.SpannableString("DONUT DJ PRO").apply {
                setSpan(android.text.style.ForegroundColorSpan(Color.rgb(0, 245, 210)), 6, length, 0)
            }
            textSize = 15f
            letterSpacing = 0.12f
            maxLines = 1
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(-1, -2))
        decksPage.addView(middle, LinearLayout.LayoutParams(dp(mixerWidthDp), -1))
        decksPage.addView(deckPanel(1), LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = dp(3) })

        val pages = LinkedHashMap<String, View>()
        pages["DECKS"] = decksPage
        for (name in tabNames.subList(1, tabNames.size - 1)) {
            val columns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (i in 0..1) {
                val column = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                    background = panelBackground(if (i == 0) Color.rgb(12, 42, 52) else Color.rgb(48, 18, 48), dp(10).toFloat())
                }
                column.addView(TextView(this).apply {
                    text = if (i == 0) "DECK A" else "DECK B"
                    textSize = 10f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(if (i == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132))
                })
                column.addView(box(i, name))
                columns.addView(column, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i == 0) rightMargin = dp(3) else leftMargin = dp(3)
                })
            }
            // Scrolls only on very small screens.
            pages[name] = ScrollView(this).apply { addView(columns) }
        }
        val sampler = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addSamplerSection(sampler)
        pages["SAMPLER"] = ScrollView(this).apply { addView(sampler) }

        val tabs = LinkedHashMap<String, Button>()
        fun showTab(selected: String) {
            currentFocus?.clearFocus()
            pages.forEach { (name, page) -> page.visibility = if (name == selected) View.VISIBLE else View.GONE }
            tabs.forEach { (name, button) -> button.alpha = if (name == selected) 1f else 0.5f }
        }
        for (name in tabNames) {
            val button = djButton(name, Color.rgb(0, 245, 210)) { showTab(name) }
            tabs[name] = button
            tabBar.addView(button, LinearLayout.LayoutParams(0, dp(34), 1f).apply { rightMargin = dp(2) })
            content.addView(pages.getValue(name), FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(tabBar)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(3) })
        showTab("DECKS")
        setContentView(root)
        // Keep clear of camera cutouts, and hide the system bars to gain space.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout() or
                    androidx.core.view.WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left + dp(4), safe.top + dp(2), safe.right + dp(4), safe.bottom + dp(2))
            insets
        }
        hideSystemBars()
        applyVolumes()
    }

    private fun hideSystemBars() {
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun requestMixCaptureConsent() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mixCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun buildCenterMixer(): LinearLayout {
        val mixer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(3), dp(4), dp(3))
            background = panelBackground(Color.rgb(20, 24, 48), dp(13).toFloat())
        }
        // Both waveforms sit together between the decks: A on top, B below.
        for (i in 0..1) {
            val accent = if (i == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132)
            mixer.addView(WaveformView(this, accent, player(i), { bpm[i] }, { beatgridOffsetMs[i] }).apply { tag = "waveform_" + i },
                LinearLayout.LayoutParams(-1, dp(46)))
            // Level meter under each waveform.
            mixer.addView(VuMeterView(this).apply { tag = "vu_" + i },
                LinearLayout.LayoutParams(-1, dp(11)).apply { topMargin = dp(2); bottomMargin = dp(3) })
        }
        val channels = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        channels.addView(channelStrip("A", 0), LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(2) })
        channels.addView(channelStrip("B", 1), LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(2) })
        mixer.addView(channels)
        fun sliderRow(label: String, bar: SeekBar) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 8f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(dp(62), -2))
            row.addView(bar, LinearLayout.LayoutParams(0, dp(27), 1f))
            mixer.addView(row)
        }
        master = SeekBar(this).apply {
            max = 100
            progress = getSharedPreferences("donut_dj_mixer_memory", MODE_PRIVATE).getInt("master", 85).coerceIn(0, 100)
            setOnSeekBarChangeListener(volumeListener)
        }
        sliderRow("MASTER", master)
        crossfader = SeekBar(this).apply {
            max = 100
            progress = getSharedPreferences("donut_dj_mixer_memory", MODE_PRIVATE).getInt("crossfader", 50).coerceIn(0, 100)
            setOnSeekBarChangeListener(volumeListener)
        }
        sliderRow("A ◀▶ B", crossfader)
        lateinit var curveButton: Button
        curveButton = djButton("CROSSFADER: " + if (equalPowerCrossfade) "EQUAL POWER" else "LINEAR", Color.rgb(190, 205, 225)) {
            equalPowerCrossfade = !equalPowerCrossfade
            getSharedPreferences("donut_dj_mixer_memory", MODE_PRIVATE).edit().putBoolean("equal_power", equalPowerCrossfade).apply()
            curveButton.text = "CROSSFADER: " + if (equalPowerCrossfade) "EQUAL POWER" else "LINEAR"
            applyVolumes()
        }
        box(0, "EQ").addView(curveButton)
        box(1, "EQ").addView(djButton("CENTER CROSSFADER", Color.WHITE) {
            crossfader.progress = 50
            applyVolumes()
        })
        lateinit var syncMasterButton: Button
        fun refreshSyncMasterButton() {
            syncMasterButton.text = "SYNC MASTER: DECK " + if (masterDeck == 0) "A" else "B"
            syncMasterButton.setTextColor(if (masterDeck == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132))
        }
        syncMasterButton = djButton("SYNC MASTER: DECK A", Color.rgb(0, 245, 210)) {
            masterDeck = 1 - masterDeck
            getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
                .putInt("sync_master_deck", masterDeck).apply()
            refreshSyncMasterButton()
            updateDeckStatus(0)
            updateDeckStatus(1)
            Toast.makeText(this, "Deck " + (if (masterDeck == 0) "A" else "B") + " is the sync master", Toast.LENGTH_SHORT).show()
        }
        refreshSyncMasterButton()
        box(0, "BPM").addView(syncMasterButton)
        mixRecordButton = djButton("●  RECORD MIX", Color.rgb(255, 48, 132)) {
            if (Build.VERSION.SDK_INT < 29) {
                Toast.makeText(this, "Mix recording requires Android 10 or newer", Toast.LENGTH_LONG).show()
            } else if (BroadcastService.active) {
                Toast.makeText(this, "Go off air before recording", Toast.LENGTH_SHORT).show()
            } else if (!recording) {
                radioRequested = false
                BroadcastService.micOn = false
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    recordAudioPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                } else {
                    requestMixCaptureConsent()
                }
            } else {
                startService(Intent(this, MixRecordingService::class.java).apply {
                    action = MixRecordingService.ACTION_STOP
                })
                recording = false
                mixRecordButton?.text = "●  RECORD MIX"
                Toast.makeText(this, "Saving WAV mix to Music/Donut DJ Pro…", Toast.LENGTH_LONG).show()
            }
        }
        mixer.addView(headphoneCueRow())
        mixer.addView(mixRecordButton)
        val radioRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        airButton = djButton("📡 GO ON AIR", Color.rgb(255, 190, 70)) { toggleOnAir() }
        radioRow.addView(airButton, LinearLayout.LayoutParams(0, dp(34), 2f))
        radioRow.addView(djButton("⚙ RADIO", Color.WHITE) { showRadioSettings() },
            LinearLayout.LayoutParams(0, dp(34), 1f).apply { leftMargin = dp(2) })
        mixer.addView(radioRow)
        talkButton = djButton("🎤 TALK", Color.rgb(0, 245, 210)) {
            toggleTalk()
        }
        mixer.addView(talkButton, LinearLayout.LayoutParams(-1, dp(36)))
        lateinit var talkModeButton: Button
        fun talkModeLabel() = if (extraPrefs().getInt("talk_mode", 0) == 1) "OFF-AIR TALK: SPEAKER"
            else "OFF-AIR TALK: FACEBOOK"
        talkModeButton = djButton(talkModeLabel(), Color.LTGRAY) {
            val mode = 1 - extraPrefs().getInt("talk_mode", 0)
            extraPrefs().edit().putInt("talk_mode", mode).apply()
            BroadcastService.micOn = false
            paRunning = false
            talkModeButton.text = talkModeLabel()
            if (mode == 1) Toast.makeText(this, "Keep the mic away from the speaker to avoid loud feedback",
                Toast.LENGTH_LONG).show()
        }
        mixer.addView(talkModeButton, LinearLayout.LayoutParams(-1, dp(36)))
        autoDjButton = djButton(if (autoDj) "AUTO DJ: ON" else "AUTO DJ: OFF", Color.rgb(151, 125, 255)) {
            setAutoDj(!autoDj)
        }
        mixer.addView(autoDjButton, LinearLayout.LayoutParams(-1, dp(36)))
        airInfo = TextView(this).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(255, 190, 70))
            text = "OFF AIR"
        }
        mixer.addView(airInfo, LinearLayout.LayoutParams(-1, -2))
        fun levelBar(limit: Int, key: String, start: Int, changed: (Int) -> Unit) = SeekBar(this).apply {
            max = limit
            progress = extraPrefs().getInt(key, start).coerceIn(0, limit)
            changed(progress)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    changed(value)
                    if (fromUser) extraPrefs().edit().putInt(key, value).apply()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        sliderRow("MIC VOL", levelBar(200, "mic_volume", 100) { BroadcastService.micGain = it * 0.015f })
        sliderRow("TALK MUSIC", levelBar(100, "talk_music", 25) {
            talkMusicPercent = it
            if (BroadcastService.micOn) applyVolumes()
        })
        BroadcastService.micEffect = extraPrefs().getInt("mic_effect", 0)
        micFxButton = djButton(micFxLabel(), Color.rgb(0, 245, 210)) {
            BroadcastService.micEffect = (BroadcastService.micEffect + 1) % 3
            extraPrefs().edit().putInt("mic_effect", BroadcastService.micEffect).apply()
            micFxButton?.text = micFxLabel()
        }
        mixer.addView(micFxButton, LinearLayout.LayoutParams(-1, dp(36)))
        stationButton = djButton("STATION ID", Color.rgb(255, 75, 180)) { showStationMenu() }
        mixer.addView(stationButton, LinearLayout.LayoutParams(-1, dp(36)))
        updateStationButton()
        mixer.addView(djButton("💾 PLAYLISTS", Color.WHITE) { showPlaylists() },
            LinearLayout.LayoutParams(-1, dp(36)))
        mixer.addView(djButton("🎙 JINGLE RECORDER", Color.rgb(255, 75, 180)) { showJingles() },
            LinearLayout.LayoutParams(-1, dp(36)))
        mixer.addView(djButton("⏰ TIME ANNOUNCER", Color.rgb(255, 190, 70)) { showAnnouncements() },
            LinearLayout.LayoutParams(-1, dp(36)))
        mixer.addView(djButton("🗂 BACKUP / RESTORE", Color.WHITE) { showBackupMenu() },
            LinearLayout.LayoutParams(-1, dp(36)))
        return mixer
    }

    private fun toggleTalk() {
        val speaker = extraPrefs().getInt("talk_mode", 0) == 1
        val sending = BroadcastService.connected || MixRecordingService.active
        // Facebook mode only lowers the music, so this app does not need the mic.
        if (!BroadcastService.micOn && (sending || speaker) &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            talkPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        BroadcastService.micOn = !BroadcastService.micOn
        if (BroadcastService.micOn && speaker && !sending && !BroadcastService.active) startPa()
        updateAirButton()
    }

    // Stops by itself when TALK ends, or when the radio or recording takes over.
    private fun startPa() {
        if (paRunning) return
        paRunning = true
        kotlin.concurrent.thread(name = "DonutPa") {
            var mic: android.media.AudioRecord? = null
            var out: android.media.AudioTrack? = null
            try {
                val rate = 44100
                val mono = android.media.AudioFormat.CHANNEL_IN_MONO
                val pcm = android.media.AudioFormat.ENCODING_PCM_16BIT
                val inputSize = maxOf(android.media.AudioRecord.getMinBufferSize(rate, mono, pcm), 2048)
                mic = android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC,
                    rate, mono, pcm, inputSize)
                val outputSize = maxOf(android.media.AudioTrack.getMinBufferSize(rate,
                    android.media.AudioFormat.CHANNEL_OUT_MONO, pcm), 2048)
                out = android.media.AudioTrack.Builder()
                    .setAudioAttributes(android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
                    .setAudioFormat(android.media.AudioFormat.Builder().setEncoding(pcm).setSampleRate(rate)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(outputSize)
                    .build()
                mic.startRecording()
                out.play()
                val voice = ShortArray(512)
                while (paRunning && BroadcastService.micOn && !BroadcastService.active &&
                    !MixRecordingService.active) {
                    val count = mic.read(voice, 0, voice.size)
                    if (count <= 0) break
                    for (i in 0 until count) {
                        voice[i] = (voice[i] * BroadcastService.micGain).toInt().coerceIn(-32768, 32767).toShort()
                    }
                    out.write(voice, 0, count)
                }
            } catch (_: Exception) {
                runOnUiThread { Toast.makeText(this, "Speaker mic could not start", Toast.LENGTH_SHORT).show() }
            } finally {
                try { mic?.release() } catch (_: Exception) {}
                try { out?.release() } catch (_: Exception) {}
                paRunning = false
            }
        }
    }

    private fun toggleOnAir() {
        val host = getSharedPreferences(BroadcastService.PREFS, MODE_PRIVATE).getString("host", "")
        when {
            BroadcastService.active -> startService(Intent(this, BroadcastService::class.java)
                .setAction(BroadcastService.ACTION_STOP))
            Build.VERSION.SDK_INT < 29 ->
                Toast.makeText(this, "Radio needs Android 10 or newer", Toast.LENGTH_LONG).show()
            recording -> Toast.makeText(this, "Stop recording before going on air", Toast.LENGTH_SHORT).show()
            host.isNullOrBlank() -> showRadioSettings()
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> {
                radioRequested = true
                recordAudioPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            }
            else -> {
                BroadcastService.micOn = false
                radioRequested = true
                requestMixCaptureConsent()
            }
        }
    }

    private var talkLowered = false

    private fun updateAirButton() {
        // Also restores the music if the broadcast ends while the mic is on.
        if (talkLowered != BroadcastService.micOn) {
            talkLowered = BroadcastService.micOn
            applyVolumes()
        }
        val label = when {
            BroadcastService.connected -> "🔴 ON AIR • STOP"
            BroadcastService.active -> "CONNECTING…"
            else -> "📡 GO ON AIR"
        }
        airButton?.let { if (it.text.toString() != label) it.text = label }
        val talk = if (BroadcastService.micOn) "🔴 TALKING • TAP TO END" else "🎤 TALK"
        talkButton?.let { if (it.text.toString() != talk) it.text = talk }
    }

    private fun setAutoDj(on: Boolean) {
        autoDj = on
        fadeStartedAt = 0L
        autoDjButton?.text = if (on) "AUTO DJ: ON" else "AUTO DJ: OFF"
        if (!on) return
        // With one deck playing, move the crossfader fully to it.
        if (deckA.isPlaying != deckB.isPlaying) {
            crossfader.progress = if (deckA.isPlaying) 0 else 100
            applyVolumes()
        }
        Toast.makeText(this, "Load songs on both decks and press play on one",
            Toast.LENGTH_LONG).show()
    }

    private fun updateAutoDj() {
        if (!autoDj) return
        val length = 8000L
        if (fadeStartedAt != 0L) {
            val part = ((android.os.SystemClock.elapsedRealtime() - fadeStartedAt).toFloat() / length)
                .coerceIn(0f, 1f)
            val position = (fadeFrom + (fadeTo - fadeFrom) * part).toInt()
            if (crossfader.progress != position) {
                crossfader.progress = position
                applyVolumes()
            }
            if (part >= 1f) {
                fadeStartedAt = 0L
                // The faded-out deck stops and gets its next song ready.
                val old = if (fadeTo == 100) 0 else 1
                player(old).pause()
                // It may already have ended and been replaced by the queue.
                if (loadedTrackUris[old] == fadeSong) prepareDeck(old)
            }
            return
        }
        for (i in 0..1) {
            val current = player(i)
            val next = player(1 - i)
            val total = current.duration
            if (!current.isPlaying || next.isPlaying || total < 20000L) continue
            val left = ((total - current.currentPosition) / current.playbackParameters.speed).toLong()
            if (left > length) continue
            // Make sure the other deck has a song that is ready to play.
            if (next.mediaItemCount == 0 || next.playerError != null ||
                next.playbackState == androidx.media3.common.Player.STATE_ENDED) prepareDeck(1 - i)
            if (next.mediaItemCount == 0) continue
            fadeSong = loadedTrackUris[i]
            fadeFrom = crossfader.progress
            fadeTo = if (i == 0) 100 else 0
            fadeStartedAt = android.os.SystemClock.elapsedRealtime()
            next.play()
            return
        }
    }

    // Puts the next waiting song on a stopped deck. With nothing waiting, the
    // same song is rewound, so the radio does not go silent.
    private fun prepareDeck(index: Int) {
        val p = player(index)
        p.pause()
        val next = trackQueue[index].removeFirstOrNull()
        if (next != null) {
            loadTrack(index, next.uri)
            p.pause()
        } else if (p.playerError == null) {
            p.seekTo(0)
        }
    }

    // Picks the playing deck that listeners hear loudest.
    private fun updateNowPlaying() {
        var deck = -1
        for (i in 0..1) {
            if (player(i).isPlaying && deckVolume[i] > 0f &&
                (deck < 0 || deckVolume[i] > deckVolume[deck])) deck = i
        }
        if (deck < 0) return
        val info = player(deck).currentMediaItem?.mediaMetadata ?: return
        val title = info.title?.toString() ?: return
        val singer = info.artist?.toString()
        countSong(loadedTrackUris[deck])
        BroadcastService.nowPlaying =
            if (singer.isNullOrBlank() || singer == "Unknown artist" || singer == "<unknown>") title
            else singer + " - " + title
    }

    /** Server details come from the radio website. */
    private fun showRadioSettings() {
        val prefs = getSharedPreferences(BroadcastService.PREFS, MODE_PRIVATE)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun label(value: String) = form.addView(TextView(this).apply { text = value; textSize = 12f })
        fun field(title: String, value: String, type: Int = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS): EditText {
            label(title)
            val box = EditText(this).apply {
                setSingleLine(true)
                inputType = type
                setText(value)
                imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            }
            form.addView(box)
            return box
        }
        label("Server type")
        val types = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val icecast = RadioButton(this).apply { text = "Icecast"; id = View.generateViewId() }
        val shoutcast = RadioButton(this).apply { text = "Shoutcast"; id = View.generateViewId() }
        types.addView(icecast)
        types.addView(shoutcast)
        types.check(if (prefs.getInt("type", 0) == 1) shoutcast.id else icecast.id)
        form.addView(types)
        val host = field("Server / Host (example: radio.mysite.com)", prefs.getString("host", "").orEmpty())
        val port = field("Port", prefs.getInt("port", 8000).toString(), android.text.InputType.TYPE_CLASS_NUMBER)
        val mount = field("Mount point (Icecast only, example: /live)", prefs.getString("mount", "").orEmpty())
        val user = field("Username (Icecast only, blank = source)", prefs.getString("user", "").orEmpty())
        val password = field("Password", prefs.getString("password", "").orEmpty(),
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val bitrate = field("Bitrate kbps (64 to 192)", prefs.getInt("bitrate", 128).toString(),
            android.text.InputType.TYPE_CLASS_NUMBER)
        android.app.AlertDialog.Builder(this)
            .setTitle("Online radio settings")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("SAVE") { _, _ ->
                var address = host.text.toString().trim().substringAfter("://").substringBefore('/')
                var number = port.text.toString().toIntOrNull()
                // Accept "host:port" typed in one box.
                if (address.contains(':')) {
                    number = address.substringAfter(':').toIntOrNull() ?: number
                    address = address.substringBefore(':')
                }
                prefs.edit()
                    .putInt("type", if (types.checkedRadioButtonId == shoutcast.id) 1 else 0)
                    .putString("host", address)
                    .putInt("port", (number ?: 8000).coerceIn(1, 65534))
                    .putString("mount", mount.text.toString().trim())
                    .putString("user", user.text.toString().trim())
                    .putString("password", password.text.toString())
                    .putInt("bitrate", (bitrate.text.toString().toIntOrNull() ?: 128).coerceIn(64, 192))
                    .apply()
                Toast.makeText(this, "Radio settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("CANCEL", null)
            // Stays open until SAVE or CANCEL, even if tapped outside.
            .setCancelable(false)
            .show()
    }

    private fun headphoneCueRow(): LinearLayout {
        CueRouting.split = false
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun cueDeckButton(index: Int): Button {
            val name = if (index == 0) "A" else "B"
            lateinit var button: Button
            button = djButton("🎧 " + name, if (index == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132)) {
                val on = !deckFxProcessors[index].cueOn
                deckFxProcessors[index].cueOn = on
                scratchDecks[index].cueOn = on
                button.text = "🎧 " + name + if (on) " ON" else ""
                if (on && !CueRouting.split) {
                    Toast.makeText(this, "Turn SPLIT on to hear cue in headphones", Toast.LENGTH_SHORT).show()
                }
            }
            return button
        }
        lateinit var splitButton: Button
        splitButton = djButton("SPLIT OFF", Color.rgb(255, 190, 70)) {
            CueRouting.split = !CueRouting.split
            splitButton.text = if (CueRouting.split) "SPLIT ON" else "SPLIT OFF"
            if (CueRouting.split) {
                // Reverb and widening would leak sound between left and right.
                for (i in 0..1) {
                    reverbEnabled[i] = false
                    virtualizerEnabled[i] = false
                    reverb[i]?.enabled = false
                    virtualizer[i]?.enabled = false
                    syncScratchEffectStates(i)
                    saveDeckFxMemory(i)
                }
                Toast.makeText(this, "LEFT = speakers, RIGHT = headphones. Keep reverb and widen off.", Toast.LENGTH_LONG).show()
            }
            applyVolumes()
        }
        row.addView(cueDeckButton(0), LinearLayout.LayoutParams(0, dp(34), 1f))
        row.addView(splitButton, LinearLayout.LayoutParams(0, dp(34), 1.3f).apply { leftMargin = dp(2); rightMargin = dp(2) })
        row.addView(cueDeckButton(1), LinearLayout.LayoutParams(0, dp(34), 1f))
        return row
    }

    private fun deckPanel(index: Int): LinearLayout {
        val player = player(index)
        val accent = if (index == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(5), dp(3), dp(5), dp(3))
            background = panelBackground(if (index == 0) Color.rgb(12, 42, 52) else Color.rgb(48, 18, 48), dp(15).toFloat())
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(this).apply {
            text = if (index == 0) "01  DECK A" else "02  DECK B"
            maxLines = 1
            textSize = 12f
            typeface = android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.BOLD)
            setTextColor(accent)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(TextView(this).apply {
            tag = "deck_status_" + index
            text = "●  EMPTY"
            maxLines = 1
            textSize = 8f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(163, 177, 193))
        })
        panel.addView(top)
        top.addView(TextView(this).apply {
            tag = "bpm_label_" + index
            text = bpm[index].toInt().toString() + " BPM"
            maxLines = 1
            textSize = 9f
            setTextColor(Color.rgb(154, 168, 187))
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, 0, 0)
        })
        box(index, "BPM").addView(TextView(this).apply {
            tag = "sync_phase_" + index
            text = if (index == masterDeck) "SYNC PHASE  •  MASTER" else "SYNC PHASE  •  WAITING"
            textSize = 8f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(154, 168, 187))
            setPadding(0, 0, 0, dp(4))
        })
        panel.addView(TextView(this).apply {
            tag = "track_" + index
            text = "LOAD A TRACK"
            textSize = 11f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
        })
        panel.addView(TextView(this).apply {
            tag = "time_" + index
            text = "00:00 / 00:00"
            textSize = 9f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(160, 173, 190))
        })
        panel.addView(SeekBar(this).apply {
            tag = "seek_" + index
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (fromUser && player.duration > 0) player.seekTo(player.duration * value / 1000)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        panel.addView(VinylView(this, accent, player, scratchDecks[index]).apply { tag = "vinyl_" + index }, LinearLayout.LayoutParams(-1, 0, 1f))
        val loadRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        loadRow.addView(djButton("＋ FILE", accent) {
            if (index == 0) pickA.launch(arrayOf("audio/*")) else pickB.launch(arrayOf("audio/*"))
        }, LinearLayout.LayoutParams(0, dp(34), 1f))
        loadRow.addView(djButton("♫ LIBRARY", accent) { browseMusic(index) },
            LinearLayout.LayoutParams(0, dp(34), 1f).apply { leftMargin = dp(3) })
        loadRow.addView(djButton("SET CUE", accent) {
            cuePosition[index] = player.currentPosition.coerceAtLeast(0L)
            saveCueMemory(index)
            Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") +
                " cue point saved at " + clock(cuePosition[index]), Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(0, dp(34), 1f).apply { leftMargin = dp(3) })
        panel.addView(loadRow)
        val transport = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val cuePreviewButton = djButton("CUE", accent) {}
        cuePreviewButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (player.mediaItemCount == 0) {
                        Toast.makeText(this@MainActivity, "Load a track before cue preview", Toast.LENGTH_SHORT).show()
                        return@setOnTouchListener true
                    }
                    player.pause()
                    val cue = cuePosition[index].coerceAtLeast(0L)
                    player.seekTo(if (player.duration > 0L && player.duration != androidx.media3.common.C.TIME_UNSET) cue.coerceAtMost(player.duration) else cue)
                    player.play()
                    view.isPressed = true
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    player.pause()
                    player.seekTo(cuePosition[index].coerceAtLeast(0L))
                    view.isPressed = false
                    view.performClick()
                    true
                }
                else -> true
            }
        }
        transport.addView(cuePreviewButton, LinearLayout.LayoutParams(0, dp(36), 1f))
        transport.addView(djButton("▶", Color.WHITE) {
            if (player.isPlaying) player.pause() else {
                if (player.playbackState == androidx.media3.common.Player.STATE_IDLE) player.prepare()
                if (player.playbackState == androidx.media3.common.Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }
        }.apply { tag = "deck_play_" + index }, LinearLayout.LayoutParams(0, dp(36), 1.25f))
        transport.addView(djButton("STOP", accent) { player.pause(); player.seekTo(0) }, LinearLayout.LayoutParams(0, dp(36), 1f))
        panel.addView(transport)
        lateinit var echoButton: Button
        echoButton = djButton("ECHO: " + if (deckEchoEnabled[index]) "ON" else "OFF", accent) {
            deckEchoEnabled[index] = !deckEchoEnabled[index]
            scratchEcho[index] = deckEchoEnabled[index]
            deckFxProcessors[index].setEchoEnabled(deckEchoEnabled[index])
            scratchDecks[index].setEchoEnabled(deckEchoEnabled[index])
            saveDeckFxMemory(index)
            echoButton.text = "ECHO: " + if (deckEchoEnabled[index]) "ON" else "OFF"
        }
        box(index, "FX").addView(echoButton)
        val echoTimes = intArrayOf(125, 250, 500, 1000)
        lateinit var echoTimeButton: Button
        fun echoTimeLabel(ms: Int): String = ms.toString() + " MS"
        echoTimeButton = djButton("ECHO TIME: " + echoTimeLabel(deckEchoDelayMs[index]), accent) {
            val current = echoTimes.indexOf(deckEchoDelayMs[index]).coerceAtLeast(0)
            deckEchoDelayMs[index] = echoTimes[(current + 1) % echoTimes.size]
            deckFxProcessors[index].setEchoDelayMs(deckEchoDelayMs[index])
            saveDeckFxMemory(index)
            echoTimeButton.text = "ECHO TIME: " + echoTimeLabel(deckEchoDelayMs[index])
        }
        box(index, "FX").addView(echoTimeButton)
        lateinit var flangerButton: Button
        flangerButton = djButton("FLANGER: " + if (deckFlangerEnabled[index]) "ON" else "OFF", accent) {
            deckFlangerEnabled[index] = !deckFlangerEnabled[index]
            scratchFlanger[index] = deckFlangerEnabled[index]
            deckFxProcessors[index].setFlangerEnabled(deckFlangerEnabled[index])
            scratchDecks[index].setFlangerEnabled(deckFlangerEnabled[index])
            saveDeckFxMemory(index)
            flangerButton.text = "FLANGER: " + if (deckFlangerEnabled[index]) "ON" else "OFF"
        }
        box(index, "FX").addView(flangerButton)
        val cuePoints = if (index == 0) cueA else cueB
        for (rowIndex in 0..1) {
            val cueRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (column in 0..3) {
                val cue = rowIndex * 4 + column
                lateinit var cueButton: Button
                cueButton = djButton(
                    if (cuePoints[cue] > 0L) "● CUE " + (cue + 1) else "HOT CUE " + (cue + 1),
                    if (cuePoints[cue] > 0L) Color.rgb(255, 190, 70) else accent
                ) {
                    if (player.mediaItemCount == 0) {
                        Toast.makeText(this@MainActivity, "Load a track before using hot cues", Toast.LENGTH_SHORT).show()
                        return@djButton
                    }
                    if (cuePoints[cue] == 0L) {
                        cuePoints[cue] = player.currentPosition.coerceAtLeast(1L)
                        saveCueMemory(index)
                        cueButton.text = "● CUE " + (cue + 1)
                        cueButton.setTextColor(Color.rgb(255, 190, 70))
                        Toast.makeText(this@MainActivity, "Hot cue " + (cue + 1) + " saved", Toast.LENGTH_SHORT).show()
                    } else {
                        player.seekTo(cuePoints[cue])
                        player.play()
                    }
                }
                cueButton.tag = "hot_cue_" + index + "_" + cue
                cueButton.setOnLongClickListener {
                    if (cuePoints[cue] > 0L) {
                        cuePoints[cue] = 0L
                        saveCueMemory(index)
                        refreshHotCueButtons(index)
                        Toast.makeText(this@MainActivity, "Hot cue " + (cue + 1) + " cleared", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                cueRow.addView(cueButton, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                    if (column > 0) leftMargin = dp(3)
                })
            }
            box(index, "CUES").addView(cueRow)
        }
        box(index, "CUES").addView(djButton("CLEAR HOT CUES", Color.rgb(190, 198, 210)) {
            cuePoints.fill(0L)
            saveCueMemory(index)
            refreshHotCueButtons(index)
            Toast.makeText(this@MainActivity, "Deck cues cleared", Toast.LENGTH_SHORT).show()
        })
        box(index, "CUES").addView(TextView(this).apply {
            text = "PITCH CONTROL"
            textSize = 8f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(156, 171, 190))
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        })
        val performancePrefs = getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE)
        box(index, "PITCH").addView(TextView(this).apply {
            tag = "pitch_readout_" + index
            text = String.format(Locale.US, "PITCH: %+.2f%%", ((performancePrefs.getInt("d" + index + "_pitch", 100).coerceIn(0, 200) - 100) / 100f) * pitchRange[index] * 100f)
            textSize = 9f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(accent)
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(2))
        })
        val pitchSeek = SeekBar(this).apply {
            tag = "pitch_seek_" + index
            max = 200
            progress = performancePrefs.getInt("d" + index + "_pitch", 100).coerceIn(0, 200)
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    applyPitch(index, value)
                    root.findViewWithTag<TextView>("pitch_readout_" + index)?.text =
                        String.format(Locale.US, "PITCH: %+.2f%%", ((value - 100) / 100f) * pitchRange[index] * 100f)
                    if (fromUser) performancePrefs.edit().putInt("d" + index + "_pitch", value).apply()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        box(index, "PITCH").addView(pitchSeek)
        val pitchRanges = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(8, 16, 50).forEach { range ->
            pitchRanges.addView(djButton("±" + range + "%", accent) {
                pitchRange[index] = range / 100f
                performancePrefs.edit().putInt("d" + index + "_pitch_range", range).apply()
                applyPitch(index, pitchSeek.progress)
            }, LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                if (range != 8) leftMargin = dp(3)
            })
        }
        pitchRanges.addView(djButton("RESET 0%", Color.WHITE) {
            pitchSeek.progress = 100
            pitchRange[index] = 0.08f
            performancePrefs.edit()
                .putInt("d" + index + "_pitch_range", 8)
                .putInt("d" + index + "_pitch", 100).apply()
            applyPitch(index, 100)
            root.findViewWithTag<TextView>("pitch_readout_" + index)?.text = "PITCH: +0.00%"
        }, LinearLayout.LayoutParams(0, dp(32), 1f).apply { leftMargin = dp(3) })
        box(index, "PITCH").addView(pitchRanges)
        lateinit var keyLockButton: Button
        keyLockButton = djButton("KEY LOCK: " + if (keyLockEnabled[index]) "ON" else "OFF", Color.rgb(255, 190, 70)) {
            keyLockEnabled[index] = !keyLockEnabled[index]
            performancePrefs.edit().putBoolean("d" + index + "_key_lock", keyLockEnabled[index]).apply()
            keyLockButton.text = "KEY LOCK: " + if (keyLockEnabled[index]) "ON" else "OFF"
            keyLockButton.setTextColor(if (keyLockEnabled[index]) Color.rgb(70, 255, 150) else Color.rgb(255, 190, 70))
            applyPitch(index, pitchSeek.progress)
            Toast.makeText(this, if (keyLockEnabled[index]) "Key lock on — pitch preserved" else "Key lock off — vinyl pitch", Toast.LENGTH_SHORT).show()
        }
        keyLockButton.setTextColor(if (keyLockEnabled[index]) Color.rgb(70, 255, 150) else Color.rgb(255, 190, 70))
        box(index, "PITCH").addView(keyLockButton, LinearLayout.LayoutParams(-1, dp(32)))
        val nudgeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("NUDGE −" to 0.96f, "NUDGE +" to 1.04f).forEach { (label, factor) ->
            val nudge = djButton(label, accent) {}
            nudge.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        val base = 1f + ((pitchSeek.progress - 100) / 100f) * pitchRange[index]
                        val speed = (base * factor).coerceIn(0.5f, 1.5f)
                        player.playbackParameters = PlaybackParameters(speed, if (keyLockEnabled[index]) 1f else speed)
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        applyPitch(index, pitchSeek.progress)
                    }
                }
                true
            }
            nudgeRow.addView(nudge, LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                if (label == "NUDGE +") leftMargin = dp(3)
            })
        }
        box(index, "PITCH").addView(nudgeRow)
        val loopRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        loopRow.addView(djButton("LOOP IN", accent) {
            if (player.mediaItemCount == 0 || player.duration <= 0L ||
                player.duration == androidx.media3.common.C.TIME_UNSET) {
                Toast.makeText(this, "Load a track before setting a loop", Toast.LENGTH_SHORT).show()
            } else {
                loopActive[index] = false
                loopStart[index] = player.currentPosition.coerceIn(0L, player.duration - 1L)
                loopEnd[index] = -1L
                saveLoopMemory(index)
                Toast.makeText(this, "Loop IN set", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, dp(34), 1f))
        loopRow.addView(djButton("LOOP OUT", accent) {
            if (player.mediaItemCount == 0 || player.duration <= 0L ||
                player.duration == androidx.media3.common.C.TIME_UNSET) {
                Toast.makeText(this, "Load a track before setting a loop", Toast.LENGTH_SHORT).show()
            } else if (loopStart[index] >= 0L && player.currentPosition > loopStart[index]) {
                loopEnd[index] = player.currentPosition.coerceAtMost(player.duration)
                loopActive[index] = true
                saveLoopMemory(index)
                startLoopMonitor()
                player.seekTo(loopStart[index])
                player.play()
                Toast.makeText(this, "Manual loop active", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Set LOOP IN first, then LOOP OUT", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, dp(34), 1f))
        box(index, "LOOP").addView(loopRow)
        val beatLoopRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(1, 2, 4, 8).forEach { beats ->
            beatLoopRow.addView(djButton(beats.toString() + " BEAT", accent) {
                setBeatLoop(index, beats)
            }, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (beats != 1) leftMargin = dp(3)
            })
        }
        box(index, "LOOP").addView(beatLoopRow)
        val loopAdjustRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        loopAdjustRow.addView(djButton("½  HALF LOOP", accent) {
            adjustLoopLength(index, 0.5f)
        }, LinearLayout.LayoutParams(0, dp(32), 1f))
        loopAdjustRow.addView(djButton("2×  DOUBLE LOOP", accent) {
            adjustLoopLength(index, 2f)
        }, LinearLayout.LayoutParams(0, dp(32), 1f).apply { leftMargin = dp(3) })
        box(index, "LOOP").addView(loopAdjustRow)
        val loopShiftRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        loopShiftRow.addView(djButton("◀ SHIFT 1 BEAT", accent) {
            shiftLoop(index, -1)
        }, LinearLayout.LayoutParams(0, dp(32), 1f))
        loopShiftRow.addView(djButton("SHIFT 1 BEAT ▶", accent) {
            shiftLoop(index, 1)
        }, LinearLayout.LayoutParams(0, dp(32), 1f).apply { leftMargin = dp(3) })
        box(index, "LOOP").addView(loopShiftRow)
        val loopRollRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (beats in intArrayOf(1, 2, 4)) {
            val rollButton = djButton("ROLL $beats", Color.rgb(190, 105, 255)) { }
            rollButton.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        startLoopRoll(index, beats)
                        view.isPressed = true
                        true
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        endLoopRoll(index)
                        view.isPressed = false
                        view.performClick()
                        true
                    }
                    else -> true
                }
            }
            loopRollRow.addView(rollButton, LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                if (beats != 1) leftMargin = dp(3)
            })
        }
        box(index, "LOOP").addView(loopRollRow)
        box(index, "LOOP").addView(djButton("EXIT LOOP", Color.rgb(225, 175, 80)) {
            val wasActive = loopActive[index]
            loopActive[index] = false
            loopStart[index] = -1L
            loopEnd[index] = -1L
            saveLoopMemory(index)
            if (wasActive) Toast.makeText(this, "Loop exited", Toast.LENGTH_SHORT).show()
        })
        lateinit var loopToggleButton: Button
        loopToggleButton = djButton(if (loopActive[index]) "Ⅱ  PAUSE LOOP" else "▶  RESUME LOOP", Color.rgb(70, 220, 160)) {
            toggleLoop(index)
            loopToggleButton.text = if (loopActive[index]) "Ⅱ  PAUSE LOOP" else "▶  RESUME LOOP"
            loopToggleButton.setTextColor(if (loopActive[index]) Color.rgb(255, 190, 70) else Color.rgb(70, 220, 160))
        }
        loopToggleButton.setTextColor(if (loopActive[index]) Color.rgb(255, 190, 70) else Color.rgb(70, 220, 160))
        box(index, "LOOP").addView(loopToggleButton)
        box(index, "LOOP").addView(djButton("RECALL SAVED LOOP", accent) {
            val savedStart = loopStart[index]
            val savedEnd = loopEnd[index]
            if (player.mediaItemCount == 0 || savedStart < 0L || savedEnd <= savedStart ||
                player.duration <= 0L || player.duration == androidx.media3.common.C.TIME_UNSET ||
                savedEnd > player.duration) {
                Toast.makeText(this, "No valid saved loop for this track", Toast.LENGTH_SHORT).show()
            } else {
                loopActive[index] = true
                player.seekTo(savedStart)
                player.play()
                startLoopMonitor()
                refreshTrackStatus()
                Toast.makeText(this, "Saved loop recalled", Toast.LENGTH_SHORT).show()
            }
        })
        box(index, "LOOP").addView(TextView(this).apply {
            tag = "loop_info_" + index
            text = "LOOP: OFF"
            textSize = 9f
            typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(150, 165, 185))
            setPadding(dp(5), dp(4), dp(5), dp(4))
        })
        val bpmRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bpmRow.addView(TextView(this).apply {
            text = "BPM"
            textSize = 9f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(accent)
        })
        bpmRow.addView(EditText(this).apply {
            tag = "bpm_edit_" + index
            setText(String.format(Locale.US, "%.1f", bpm[index]))
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 11f
            setTextColor(Color.WHITE)
            setSingleLine(true)
            setEms(3)
            setPadding(dp(4), 0, dp(4), 0)
            setOnFocusChangeListener { _, focused ->
                if (!focused) {
                    val enteredBpm = text.toString().toFloatOrNull()
                    if (enteredBpm != null) {
                        bpm[index] = enteredBpm.coerceIn(60f, 200f)
                        bpmManuallySet[index] = true
                        lastTap[index] = 0L
                        tapCounts[index] = 0
                        tapIntervals[index].fill(0L)
                        setText(String.format(Locale.US, "%.1f", bpm[index]))
                    } else {
                        setText(String.format(Locale.US, "%.1f", bpm[index]))
                    }
                    getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
                        .putFloat("d" + index + "_bpm", bpm[index])
                        .putBoolean("d" + index + "_bpm_manual", bpmManuallySet[index])
                        .apply()
                    root.findViewWithTag<TextView>("bpm_label_" + index)?.text =
                        bpm[index].toInt().toString() + " BPM"
                }
            }
        }, LinearLayout.LayoutParams(0, dp(38), 1f))
        bpmRow.addView(djButton("TAP BPM", accent) { tapTempo(index) })
        bpmRow.addView(djButton("BEAT SYNC", accent) { beatSync(index) })
        box(index, "BPM").addView(bpmRow)
        val bpmAdjustRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bpmAdjustRow.addView(djButton("½  HALF BPM", accent) { adjustBpm(index, 0.5f) },
            LinearLayout.LayoutParams(0, dp(30), 1f))
        bpmAdjustRow.addView(djButton("2×  DOUBLE BPM", accent) { adjustBpm(index, 2f) },
            LinearLayout.LayoutParams(0, dp(30), 1f).apply { leftMargin = dp(4) })
        box(index, "BPM").addView(bpmAdjustRow)
        val bpmFineRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bpmFineRow.addView(djButton("−1.0 BPM", accent) { adjustBpmFine(index, -1f) },
            LinearLayout.LayoutParams(0, dp(30), 1f))
        bpmFineRow.addView(djButton("−0.1", accent) { adjustBpmFine(index, -0.1f) },
            LinearLayout.LayoutParams(0, dp(30), 0.8f).apply { leftMargin = dp(3) })
        bpmFineRow.addView(djButton("+0.1", accent) { adjustBpmFine(index, 0.1f) },
            LinearLayout.LayoutParams(0, dp(30), 0.8f).apply { leftMargin = dp(3) })
        bpmFineRow.addView(djButton("+1.0 BPM", accent) { adjustBpmFine(index, 1f) },
            LinearLayout.LayoutParams(0, dp(30), 1f).apply { leftMargin = dp(3) })
        box(index, "BPM").addView(bpmFineRow)
        box(index, "BPM").addView(TextView(this).apply {
            tag = "beatgrid_offset_" + index
            text = beatgridOffsetLabel(index)
            textSize = 8f
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(accent)
            setPadding(0, dp(5), 0, dp(2))
        })
        val beatgridFineRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        beatgridFineRow.addView(djButton("−100 ms", accent) { adjustBeatgridOffset(index, -100L) },
            LinearLayout.LayoutParams(0, dp(30), 1f))
        beatgridFineRow.addView(djButton("−10 ms", accent) { adjustBeatgridOffset(index, -10L) },
            LinearLayout.LayoutParams(0, dp(30), 1f).apply { leftMargin = dp(3) })
        beatgridFineRow.addView(djButton("+10 ms", accent) { adjustBeatgridOffset(index, 10L) },
            LinearLayout.LayoutParams(0, dp(30), 1f).apply { leftMargin = dp(3) })
        beatgridFineRow.addView(djButton("+100 ms", accent) { adjustBeatgridOffset(index, 100L) },
            LinearLayout.LayoutParams(0, dp(30), 1f).apply { leftMargin = dp(3) })
        box(index, "BPM").addView(beatgridFineRow)
        box(index, "BPM").addView(djButton("SET BEAT AT PLAYHEAD", accent) { setBeatgridAtPlayhead(index) })
        box(index, "BPM").addView(djButton("RESET BEATGRID OFFSET", Color.WHITE) { resetBeatgridOffset(index) })
        val beatJumpRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        beatJumpRow.addView(djButton("◀ 4 BEATS", accent) { beatJump(index, -4) },
            LinearLayout.LayoutParams(0, dp(32), 1f))
        beatJumpRow.addView(djButton("◀ 1 BEAT", accent) { beatJump(index, -1) },
            LinearLayout.LayoutParams(0, dp(32), 1f).apply { leftMargin = dp(3) })
        beatJumpRow.addView(djButton("1 BEAT ▶", accent) { beatJump(index, 1) },
            LinearLayout.LayoutParams(0, dp(32), 1f).apply { leftMargin = dp(3) })
        beatJumpRow.addView(djButton("4 BEATS ▶", accent) { beatJump(index, 4) },
            LinearLayout.LayoutParams(0, dp(32), 1f).apply { leftMargin = dp(3) })
        box(index, "BPM").addView(beatJumpRow)
        return panel
    }

    private fun channelStrip(label: String, index: Int): LinearLayout {
        addEqControls(index)
        val accent = if (index == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            addView(TextView(this@MainActivity).apply {
                text = "$label GAIN"
                textSize = 9f
                typeface = android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.BOLD)
                setTextColor(accent)
                gravity = Gravity.CENTER
            })
            val savedGain = getSharedPreferences("donut_dj_mixer_memory", MODE_PRIVATE)
                .getInt("gain_" + index, 100).coerceIn(0, 100)
            val level = SeekBar(this@MainActivity).apply {
                max = 100
                progress = savedGain
                progressTintList = android.content.res.ColorStateList.valueOf(accent)
                thumbTintList = android.content.res.ColorStateList.valueOf(accent)
                setOnSeekBarChangeListener(volumeListener)
            }
            if (index == 0) gainA = level else gainB = level
            addView(level)
        }
    }

    private fun addEqControls(index: Int) {
        val accent = if (index == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132)
        listOf("LOW", "MID", "HIGH").forEachIndexed { bandIndex, name ->
            val bandRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            bandRow.addView(TextView(this@MainActivity).apply {
                text = name
                textSize = 9f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(Color.rgb(157, 171, 190))
            }, LinearLayout.LayoutParams(dp(34), -2))
            bandRow.addView(SeekBar(this@MainActivity).apply {
                max = 200
                progress = 100 + eqGain[index][bandIndex]
                progressTintList = android.content.res.ColorStateList.valueOf(accent)
                thumbTintList = android.content.res.ColorStateList.valueOf(accent)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                        if (fromUser) {
                            eqKilled[index][bandIndex] = false
                            setEqBand(index, bandIndex, value - 100)
                        }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            }, LinearLayout.LayoutParams(0, dp(34), 1f))
            bandRow.addView(djButton(name + " KILL", accent) {
                eqKilled[index][bandIndex] = !eqKilled[index][bandIndex]
                setEqBand(index, bandIndex, if (eqKilled[index][bandIndex]) -100 else 0)
            })
            box(index, "EQ").addView(bandRow)
        }
        box(index, "EQ").addView(djButton("RESET 3-BAND EQ", Color.WHITE) {
            for (band in 0..2) {
                eqKilled[index][band] = false
                setEqBand(index, band, 0)
            }
        })
        box(index, "EQ").addView(TextView(this@MainActivity).apply {
            text = "FILTER SWEEP • EQ"
            textSize = 8f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(157, 171, 190))
        })
        box(index, "EQ").addView(SeekBar(this@MainActivity).apply {
            max = 200
            progress = 100 + filterSweep[index]
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (fromUser) setFilterSweep(index, value - 100)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        box(index, "EQ").addView(djButton("RESET FILTER", Color.WHITE) { setFilterSweep(index, 0) })
        box(index, "FX").addView(djButton("BASS BOOST", accent) { toggleBass(index) })
        box(index, "FX").addView(djButton("REVERB PRESET", accent) { cycleReverb(index) })
        box(index, "FX").addView(djButton("STEREO WIDEN", accent) { toggleVirtualizer(index) })
    }

    private fun panelBackground(color: Int, radius: Float) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            setStroke(dp(1), Color.rgb(43, 53, 68))
        }

    private fun updateSyncPhaseDisplay(index: Int) {
        val label = root.findViewWithTag<TextView>("sync_phase_" + index) ?: return
        val reference = player(masterDeck)
        val target = player(index)
        if (index == masterDeck) {
            label.text = "SYNC PHASE  •  MASTER"
            label.setTextColor(Color.rgb(255, 205, 90))
            return
        }
        if (reference.mediaItemCount == 0 || target.mediaItemCount == 0 ||
            reference.duration <= 0L || target.duration <= 0L ||
            reference.duration == androidx.media3.common.C.TIME_UNSET ||
            target.duration == androidx.media3.common.C.TIME_UNSET) {
            label.text = "SYNC PHASE  •  LOAD BOTH DECKS"
            label.setTextColor(Color.rgb(154, 168, 187))
            return
        }
        val referenceBeatMs = 60000.0 /
            (bpm[masterDeck].coerceIn(60f, 200f).toDouble() * reference.playbackParameters.speed.coerceAtLeast(0.01f))
        val targetBeatMs = 60000.0 /
            (bpm[index].coerceIn(60f, 200f).toDouble() * target.playbackParameters.speed.coerceAtLeast(0.01f))
        fun phase(position: Long, offset: Long, beatMs: Double): Double {
            val value = (position.toDouble() - offset.toDouble()) % beatMs
            return ((value + beatMs) % beatMs) / beatMs
        }
        val masterPhase = phase(reference.currentPosition, beatgridOffsetMs[masterDeck], referenceBeatMs)
        val targetPhase = phase(target.currentPosition, beatgridOffsetMs[index], targetBeatMs)
        var difference = targetPhase - masterPhase
        if (difference > 0.5) difference -= 1.0
        if (difference < -0.5) difference += 1.0
        val degrees = (difference * 360.0).toInt()
        val milliseconds = (difference * referenceBeatMs).toInt()
        val magnitude = kotlin.math.abs(degrees)
        label.text = "SYNC PHASE  •  " + (if (degrees > 0) "+" else "") +
            degrees + "°  (" + (if (milliseconds > 0) "+" else "") + milliseconds + " ms)"
        label.setTextColor(when {
            magnitude <= 15 -> Color.rgb(65, 235, 150)
            magnitude <= 45 -> Color.rgb(255, 195, 75)
            else -> Color.rgb(255, 92, 112)
        })
    }

    private fun refreshTrackStatus() {
        updateAirButton()
        updateAirInfo()
        updateStationId()
        checkAnnouncements()
        updateAutoDj()
        updateNowPlaying()
        for (i in 0..1) {
            val p = player(i)
            playNextInQueue(i)
            val track = root.findViewWithTag<TextView>("track_" + i)
            val time = root.findViewWithTag<TextView>("time_" + i)
            val seek = root.findViewWithTag<SeekBar>("seek_" + i)
            val overviewTrack = root.findViewWithTag<TextView>("overview_track_" + i)
            val overviewSeek = root.findViewWithTag<SeekBar>("overview_seek_" + i)
            if (track != null && p.mediaItemCount > 0) {
                val title = p.currentMediaItem?.mediaMetadata?.title
                val waiting = if (trackQueue[i].isEmpty()) "" else "[+" + trackQueue[i].size + "] "
                if (title != null) track.text = waiting + title.toString()
                overviewTrack?.text = if (title != null) waiting + title.toString() else track.text
            }
            if (time != null) time.text = clock(p.currentPosition) + " / " + clock(p.duration)
            root.findViewWithTag<WaveformView>("waveform_" + i)?.setPlayhead(if (p.duration > 0 && p.duration != androidx.media3.common.C.TIME_UNSET) p.currentPosition.toFloat() / p.duration else 0f)
            updateSyncPhaseDisplay(i)
            updateLevel(i)
            if (p.duration > 0L && p.duration != androidx.media3.common.C.TIME_UNSET) {
                val position = (p.currentPosition * 1000L / p.duration).toInt().coerceIn(0, 1000)
                if (seek != null && !seek.isPressed) seek.progress = position
                if (overviewSeek != null && !overviewSeek.isPressed) overviewSeek.progress = position
            }
            root.findViewWithTag<TextView>("loop_info_" + i)?.apply {
                text = if (loopActive[i] && loopEnd[i] > loopStart[i]) {
                    "● LOOP ACTIVE   " + clock(loopStart[i]) + "  →  " + clock(loopEnd[i])
                } else if (loopStart[i] >= 0L && loopEnd[i] < 0L) {
                    "◉ LOOP IN SET   " + clock(loopStart[i]) + "   •   SET LOOP OUT"
                } else if (loopStart[i] >= 0L && loopEnd[i] > loopStart[i]) {
                    "◉ LOOP SAVED   " + clock(loopStart[i]) + "  →  " + clock(loopEnd[i]) + "   •   RECALL"
                } else {
                    "LOOP: OFF"
                }
                setTextColor(if (loopActive[i]) {
                    if (i == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132)
                } else Color.rgb(150, 165, 185))
            }
        }
    }

    private fun updateLevel(index: Int) {
        val p = player(index)
        val peaks = waveformData[index]
        var level = 0f
        if (p.isPlaying && deckVolume[index] > 0f && peaks != null && peaks.isNotEmpty() &&
            p.duration > 0L && p.duration != androidx.media3.common.C.TIME_UNSET) {
            val at = (p.currentPosition.toDouble() / p.duration * peaks.size).toInt().coerceIn(0, peaks.lastIndex)
            val peak = peaks[at].coerceIn(0f, 1f)
            // Squared so loud songs still visibly move; volume scales the result.
            level = peak * peak * (0.4f + 0.6f * deckVolume[index])
        }
        root.findViewWithTag<VuMeterView>("vu_" + index)?.push(level)
        root.findViewWithTag<VinylView>("vinyl_" + index)?.pulse(level)
    }

    private fun refreshHotCueButtons(index: Int) {
        val points = if (index == 0) cueA else cueB
        val accent = if (index == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132)
        for (cue in points.indices) {
            root.findViewWithTag<Button>("hot_cue_" + index + "_" + cue)?.apply {
                text = if (points[cue] > 0L) "● CUE " + (cue + 1) else "HOT CUE " + (cue + 1)
                setTextColor(if (points[cue] > 0L) Color.rgb(255, 190, 70) else accent)
            }
        }
    }

    private fun cueMemoryKey(uri: Uri): String {
        val encoded = Base64.encodeToString(
            uri.toString().toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        return "track_" + encoded
    }

    private fun saveCueMemory(index: Int) {
        val uriText = loadedTrackUris[index] ?: return
        val points = if (index == 0) cueA else cueB
        val values = (listOf(cuePosition[index]) + points.toList()).joinToString(",")
        getSharedPreferences("donut_dj_cue_memory", MODE_PRIVATE)
            .edit().putString(cueMemoryKey(Uri.parse(uriText)), values).apply()
    }

    private fun restoreCueMemory(index: Int, uri: Uri, durationMs: Long) {
        loadedTrackUris[index] = uri.toString()
        val values = getSharedPreferences("donut_dj_cue_memory", MODE_PRIVATE)
            .getString(cueMemoryKey(uri), null)?.split(",")
        val points = if (index == 0) cueA else cueB
        cuePosition[index] = 0L
        points.fill(0L)
        if (values == null || values.size != 9) return
        fun validPosition(raw: String): Long {
            val parsed = raw.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            return if (durationMs > 0L) parsed.coerceAtMost(durationMs) else parsed
        }
        cuePosition[index] = validPosition(values[0])
        for (i in points.indices) points[i] = validPosition(values[i + 1])
    }

    private fun saveLoopMemory(index: Int) {
        val uriText = loadedTrackUris[index] ?: return
        val prefs = getSharedPreferences("donut_dj_loop_memory", MODE_PRIVATE).edit()
        val key = cueMemoryKey(Uri.parse(uriText))
        if (loopStart[index] >= 0L && loopEnd[index] > loopStart[index]) {
            prefs.putString(key, loopStart[index].toString() + "," + loopEnd[index])
        } else {
            prefs.remove(key)
        }
        prefs.apply()
    }

    private fun restoreLoopMemory(index: Int, uri: Uri, durationMs: Long) {
        val value = getSharedPreferences("donut_dj_loop_memory", MODE_PRIVATE)
            .getString(cueMemoryKey(uri), null)?.split(",")
        if (value == null || value.size != 2) return
        val start = value[0].toLongOrNull() ?: return
        val end = value[1].toLongOrNull() ?: return
        val limit = durationMs.takeIf { it > 0L } ?: player(index).duration
        if (start >= 0L && end > start && limit > 0L &&
            limit != androidx.media3.common.C.TIME_UNSET && end <= limit) {
            loopStart[index] = start
            loopEnd[index] = end
            loopActive[index] = false
        }
    }

    // Lets a song chosen with "+ FILE" be opened again after the app restarts.
    private fun keepAccess(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
    }

    // Remembers the loaded song and the waiting songs of both decks.
    private fun saveSession() {
        val editor = getSharedPreferences("donut_dj_session", MODE_PRIVATE).edit()
        for (i in 0..1) {
            val queue = org.json.JSONArray()
            trackQueue[i].forEach {
                queue.put(org.json.JSONObject()
                    .put("title", it.title)
                    .put("artist", it.artist)
                    .put("uri", it.uri.toString())
                    .put("fingerprint", it.fingerprint))
            }
            editor.putString("queue_" + i, queue.toString())
            editor.putString("current_" + i, loadedTrackUris[i])
        }
        editor.apply()
    }

    private fun canOpen(uri: Uri): Boolean = try {
        contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
    } catch (_: Exception) {
        false
    }

    private fun restoreSession() {
        val prefs = getSharedPreferences("donut_dj_session", MODE_PRIVATE)
        // Read everything first: loading a song saves the session again.
        val current = Array(2) { prefs.getString("current_" + it, null) }
        for (i in 0..1) {
            try {
                val queue = org.json.JSONArray(prefs.getString("queue_" + i, "[]") ?: "[]")
                for (n in 0 until queue.length()) {
                    val song = queue.getJSONObject(n)
                    trackQueue[i].add(LibraryTrack(song.getString("title"), song.getString("artist"),
                        Uri.parse(song.getString("uri")), song.getString("fingerprint")))
                }
            } catch (_: Exception) {
                trackQueue[i].clear()
            }
        }
        for (i in 0..1) {
            var uri = current[i]?.let { Uri.parse(it) }?.takeIf { canOpen(it) }
            // The saved song was moved or deleted: use the next waiting one.
            while (uri == null) {
                val next = trackQueue[i].removeFirstOrNull() ?: break
                uri = next.uri.takeIf { canOpen(it) }
            }
            uri?.let { loadTrack(i, it) }
        }
    }

    // Moves on when a song finished while playing, or when its file cannot play.
    private fun playNextInQueue(index: Int) {
        val p = player(index)
        val finished = p.playbackState == androidx.media3.common.Player.STATE_ENDED && p.playWhenReady
        val failed = p.playerError != null
        if (!finished && !failed) return
        val next = trackQueue[index].removeFirstOrNull() ?: return
        loadTrack(index, next.uri)
        // A skipped file keeps the deck paused or playing, as it was.
        // With Auto DJ the next song waits its turn while the other deck plays.
        if (autoDj && player(1 - index).isPlaying) p.pause()
        else if (finished) p.play()
    }

    private fun addToQueue(index: Int, tracks: List<LibraryTrack>) {
        if (tracks.isEmpty()) return
        trackQueue[index].addAll(tracks)
        // An empty deck gets the first song right away, ready for PLAY.
        if (player(index).mediaItemCount == 0) loadTrack(index, trackQueue[index].removeFirst().uri)
        Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") + " queue: " +
            trackQueue[index].size + " waiting", Toast.LENGTH_SHORT).show()
        saveSession()
    }

    private fun fileName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0)?.let { name -> return name.substringBeforeLast('.') }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment ?: "Untitled track"
    }

    private fun loadTrack(index: Int, uri: Uri) {
        val p = player(index)
        cuePosition[index] = 0L
        (if (index == 0) cueA else cueB).fill(0L)
        loopStart[index] = -1L
        loopEnd[index] = -1L
        loopActive[index] = false
        p.playbackParameters = PlaybackParameters(1f)
        bpm[index] = 120f
        bpmManuallySet[index] = false
        // A new track must start a fresh tap-tempo sequence; never combine taps
        // made on the previous track with taps made on this one.
        lastTap[index] = 0L
        tapCounts[index] = 0
        tapIntervals[index].fill(0L)
        getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
            .putFloat("d" + index + "_bpm", 120f)
            .putBoolean("d" + index + "_bpm_manual", false)
            .apply()
        beatgridOffsetMs[index] = 0L
        root.findViewWithTag<SeekBar>("pitch_seek_" + index)?.progress = 100
        root.findViewWithTag<EditText>("bpm_edit_" + index)?.setText("120")
        root.findViewWithTag<TextView>("bpm_label_" + index)?.text = "120 BPM"
        val metadata = MediaMetadataRetriever()
        var title = "Untitled track"
        var artist = "Unknown artist"
        var durationMs = 0L
        try {
            metadata.setDataSource(this, uri)
            title = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?: fileName(uri)
            artist = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: "Unknown artist"
            durationMs = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            title = fileName(uri)
            artist = "Unknown artist"
        } finally {
            try { metadata.release() } catch (_: Exception) {}
        }
        trackDurationMs[index] = durationMs
        restoreBeatgridOffset(index, uri)
        root.findViewWithTag<TextView>("beatgrid_offset_" + index)?.text = beatgridOffsetLabel(index)
        restoreCueMemory(index, uri, durationMs)
        restoreLoopMemory(index, uri, durationMs)
        refreshHotCueButtons(index)
        val mediaMetadata = MediaMetadata.Builder().setTitle(title).setArtist(artist).build()
        p.setMediaItem(MediaItem.Builder().setUri(uri).setMediaMetadata(mediaMetadata).build())
        p.prepare()
        val generation = ++waveformGeneration[index]
        waveformData[index] = null
        scratchDecks[index].setAudio(null)
        root.findViewWithTag<WaveformView>("waveform_" + index)?.setWaveform(null, "ANALYZING AUDIO + BPM…")
        waveformExecutor.execute {
            // Do not spend time on a song that has already been replaced.
            if (waveformGeneration[index] != generation) return@execute
            val scratchAudio = try { ScratchAudioDeck.decode(this, uri) } catch (_: Exception) { null }
            val peaks = scratchAudio?.waveform ?: try { AudioWaveformDecoder.decode(this, uri) } catch (_: Exception) { null }
            handler.post {
                if (!isFinishing && !isDestroyed && waveformGeneration[index] == generation) {
                    waveformData[index] = peaks
                    scratchDecks[index].setAudio(scratchAudio)
                    root.findViewWithTag<WaveformView>("waveform_" + index)?.setWaveform(peaks, when {
                        scratchAudio != null -> "AUDIO WAVEFORM • SCRATCH READY"
                        peaks != null -> "WAVEFORM READY • SCRATCH ENGINE UNAVAILABLE"
                        else -> "AUDIO ANALYSIS UNAVAILABLE"
                    })
                    val durationForAnalysis = if (trackDurationMs[index] > 0L) trackDurationMs[index]
                        else player(index).duration.takeIf { it > 0L && it != androidx.media3.common.C.TIME_UNSET } ?: 0L
                    val detected = if (peaks != null && durationForAnalysis > 0L)
                        AudioWaveformDecoder.estimateBpm(peaks, durationForAnalysis) else null
                    if (detected != null) {
                        updateDetectedBpm(index, detected)
                        // Auto-align only tracks without a saved manual beatgrid correction.
                        if (!beatgridManuallyCalibrated[index] && peaks != null) {
                            val phaseOffset = AudioWaveformDecoder.estimateBeatOffsetMs(
                                peaks, durationForAnalysis, detected
                            )
                            if (phaseOffset != null) {
                                beatgridOffsetMs[index] = phaseOffset.coerceIn(-3000L, 3000L)
                                saveBeatgridOffset(index, false)
                                refreshBeatgridDisplay(index)
                                root.findViewWithTag<WaveformView>("waveform_" + index)?.invalidate()
                            }
                        }
                    } else {
                        Toast.makeText(this, "Waveform ready; BPM could not be estimated reliably", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        audioEffectListeners[index]?.let { p.removeListener(it) }
        val effectListener = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == androidx.media3.common.Player.STATE_READY) {
                    attachAudioEffects(index, p.audioSessionId)
                }
            }
        }
        audioEffectListeners[index] = effectListener
        p.addListener(effectListener)
        root.findViewWithTag<TextView>("track_" + index)?.text = title
        root.findViewWithTag<TextView>("overview_track_" + index)?.text = title + "  •  " + artist
        Toast.makeText(this, "Loaded " + title + " on Deck " + (if (index == 0) "A" else "B"), Toast.LENGTH_SHORT).show()
        saveSession()
    }

    private val volumeListener = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) { applyVolumes() }
        override fun onStartTrackingTouch(bar: SeekBar?) {}
        override fun onStopTrackingTouch(bar: SeekBar?) {}
    }

    private fun restoreMixerMemory() {
        val prefs = getSharedPreferences("donut_dj_mixer_memory", MODE_PRIVATE)
        equalPowerCrossfade = prefs.getBoolean("equal_power", true)
    }

    private fun restorePerformanceMemory() {
        val prefs = getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE)
        for (deck in 0..1) {
            bpm[deck] = prefs.getFloat("d" + deck + "_bpm", 120f).coerceIn(60f, 200f)
            bpmManuallySet[deck] = prefs.getBoolean("d" + deck + "_bpm_manual", false)
            pitchRange[deck] = prefs.getInt("d" + deck + "_pitch_range", 8)
                .coerceIn(8, 50).let { it / 100f }
            keyLockEnabled[deck] = prefs.getBoolean("d" + deck + "_key_lock", false)
        }
        masterDeck = prefs.getInt("sync_master_deck", 0).coerceIn(0, 1)
    }

    private fun applyVolumes() {
        if (!::crossfader.isInitialized || !::master.isInitialized) return
        getSharedPreferences("donut_dj_mixer_memory", MODE_PRIVATE).edit()
            .putInt("master", master.progress)
            .putInt("crossfader", crossfader.progress)
            .putInt("gain_0", gainA?.progress ?: 100)
            .putInt("gain_1", gainB?.progress ?: 100)
            .putBoolean("equal_power", equalPowerCrossfade)
            .apply()
        val x = crossfader.progress / 100.0
        // While the DJ talks, the music drops on the phone and on the radio.
        var m = master.progress / 100f
        if (BroadcastService.micOn) m *= talkMusicPercent / 100f
        else if (stationPlaying) m *= 0.3f
        val ga = (gainA?.progress ?: 100) / 100f
        val gb = (gainB?.progress ?: 100) / 100f
        val fadeA: Float
        val fadeB: Float
        if (equalPowerCrossfade) {
            fadeA = cos(x * Math.PI / 2.0).toFloat()
            fadeB = sin(x * Math.PI / 2.0).toFloat()
        } else {
            fadeA = (1.0 - x).toFloat()
            fadeB = x.toFloat()
        }
        val volumeA = (fadeA * m * ga).coerceIn(0f, 1f)
        val volumeB = (fadeB * m * gb).coerceIn(0f, 1f)
        deckVolume[0] = volumeA
        deckVolume[1] = volumeB
        deckFxProcessors[0].masterGain = volumeA
        deckFxProcessors[1].masterGain = volumeB
        // In split mode the processor applies the fader to the speaker side only.
        deckA.volume = if (CueRouting.split) 1f else volumeA
        deckB.volume = if (CueRouting.split) 1f else volumeB
        scratchDecks[0].setVolume(volumeA)
        scratchDecks[1].setVolume(volumeB)
    }

    private fun attachAudioEffects(index: Int, sessionId: Int) {
        if (sessionId <= 0 || audioEffectSessionIds[index] == sessionId) return
        try {
            eq[index]?.release()
            bass[index]?.release()
            reverb[index]?.release()
            virtualizer[index]?.release()
            audioEffectSessionIds[index] = sessionId

            eq[index] = try {
                Equalizer(0, sessionId).apply {
                    enabled = true
                    for (band in 0 until numberOfBands) {
                        val centerHz = getCenterFreq(band.toShort()) / 1000
                        val target = when {
                            centerHz < 350 -> eqGain[index][0]
                            centerHz < 3500 -> eqGain[index][1]
                            else -> eqGain[index][2]
                        }
                        val range = bandLevelRange
                        setBandLevel(band.toShort(),
                            (target * 12).coerceIn(range[0].toInt(), range[1].toInt()).toShort())
                    }
                }
            } catch (_: Exception) { null }

            bass[index] = try {
                BassBoost(0, sessionId).apply {
                    setStrength(if (bassEnabled[index]) 850 else 0)
                    enabled = bassEnabled[index]
                }
            } catch (_: Exception) { null }

            reverb[index] = try {
                PresetReverb(0, sessionId).apply {
                    val presets = shortArrayOf(
                        PresetReverb.PRESET_SMALLROOM, PresetReverb.PRESET_MEDIUMROOM,
                        PresetReverb.PRESET_LARGEROOM, PresetReverb.PRESET_MEDIUMHALL,
                        PresetReverb.PRESET_LARGEHALL, PresetReverb.PRESET_PLATE
                    )
                    val selected = reverbPresetIndex[index].coerceIn(0, presets.lastIndex)
                    preset = presets[selected]
                    enabled = reverbEnabled[index]
                }
            } catch (_: Exception) { null }

            virtualizer[index] = try {
                Virtualizer(0, sessionId).apply {
                    if (strengthSupported) setStrength(if (virtualizerEnabled[index]) 650 else 0)
                    enabled = virtualizerEnabled[index] && strengthSupported
                }
            } catch (_: Exception) { null }

            for (band in 0..2) applyEffectiveEqBand(index, band)
            syncScratchEffectStates(index)
        } catch (_: Exception) {
            audioEffectSessionIds[index] = -1
            Toast.makeText(this, "Some audio effects are unavailable on this device", Toast.LENGTH_SHORT).show()
        }
    }

    @OptIn(UnstableApi::class)
    private fun attachDeckStatusListeners() {
        for (index in 0..1) {
            player(index).addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    // With songs waiting, a bad file is skipped by playNextInQueue.
                    if (trackQueue[index].isEmpty()) showPlaybackError(index, error)
                    else Toast.makeText(this@MainActivity, "Skipped: " +
                        (player(index).currentMediaItem?.mediaMetadata?.title ?: "a file") +
                        " (" + error.errorCodeName + ")", Toast.LENGTH_SHORT).show()
                    updateDeckStatus(index)
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updateDeckStatus(index)
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    updateDeckStatus(index)
                }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    updateDeckStatus(index)
                }
            })
        }
    }

    /** Stays on screen so one screenshot shows why a file failed. */
    private fun showPlaybackError(index: Int, error: androidx.media3.common.PlaybackException) {
        if (isFinishing || isDestroyed) return
        val uri = player(index).currentMediaItem?.localConfiguration?.uri
        var name = "unknown"
        var size = -1L
        var start = "cannot read"
        if (uri != null) {
            try {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME,
                    android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst()) {
                        name = it.getString(0) ?: name
                        size = it.getLong(1)
                    }
                }
            } catch (_: Exception) {}
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    val head = ByteArray(16)
                    val count = input.read(head)
                    if (count > 0) start = head.take(count).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) } +
                        "  |  " + head.take(count).map { val c = it.toInt() and 0xFF; if (c in 32..126) c.toChar() else '.' }.joinToString("")
                }
            } catch (_: Exception) {}
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Deck " + (if (index == 0) "A" else "B") + " cannot play this file")
            .setMessage("Code: " + error.errorCodeName +
                "\nReason: " + (error.cause?.message ?: error.message ?: "unknown") +
                "\nFile: " + name +
                "\nSize: " + size + " bytes" +
                "\nStart: " + start)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun updateDeckStatus(index: Int) {
        if (!::root.isInitialized) return
        val deckPlayer = player(index)
        val status = when {
            deckPlayer.mediaItemCount == 0 -> "●  EMPTY"
            deckPlayer.playbackState == androidx.media3.common.Player.STATE_BUFFERING -> "●  LOADING"
            deckPlayer.isPlaying -> "●  PLAYING"
            deckPlayer.playbackState == androidx.media3.common.Player.STATE_ENDED -> "●  ENDED"
            else -> "●  PAUSED"
        }
        val masterLabel = if (index == masterDeck) "  ★" else ""
        root.findViewWithTag<TextView>("deck_status_" + index)?.apply {
            text = status + masterLabel
            setTextColor(when {
                status.contains("PLAYING") -> if (index == 0) Color.rgb(0, 245, 210) else Color.rgb(255, 48, 132)
                status.contains("LOADING") -> Color.rgb(255, 190, 70)
                index == masterDeck -> Color.rgb(255, 205, 90)
                else -> Color.rgb(163, 177, 193)
            })
        }
        root.findViewWithTag<Button>("deck_play_" + index)?.text =
            if (deckPlayer.isPlaying) "Ⅱ" else "▶"
    }

    private fun createDeckPlayer(index: Int): ExoPlayer = createRoutedPlayer(deckFxProcessors[index])

    private fun createRoutedPlayer(processor: DeckFxAudioProcessor): ExoPlayer {
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf<AudioProcessor>(processor))
                    .build()
            }
        }
        return ExoPlayer.Builder(this, renderersFactory).build()
    }

    private fun deckFxPreferences() =
        getSharedPreferences("donut_dj_deck_fx", MODE_PRIVATE)

    private fun restoreDeckFxMemory() {
        val prefs = deckFxPreferences()
        for (deck in 0..1) {
            for (band in 0..2) {
                eqGain[deck][band] = prefs.getInt("d" + deck + "_eq_" + band, 0).coerceIn(-100, 100)
                eqKilled[deck][band] = prefs.getBoolean("d" + deck + "_kill_" + band, false)
            }
            filterSweep[deck] = prefs.getInt("d" + deck + "_filter", 0).coerceIn(-100, 100)
            bassEnabled[deck] = prefs.getBoolean("d" + deck + "_bass", false)
            reverbEnabled[deck] = prefs.getBoolean("d" + deck + "_reverb", false)
            virtualizerEnabled[deck] = prefs.getBoolean("d" + deck + "_wide", false)
            reverbPresetIndex[deck] = prefs.getInt("d" + deck + "_reverb_preset", -1).coerceIn(-1, 5)
            deckEchoEnabled[deck] = prefs.getBoolean("d" + deck + "_echo", false)
            deckFlangerEnabled[deck] = prefs.getBoolean("d" + deck + "_flanger", false)
            deckEchoDelayMs[deck] = prefs.getInt("d" + deck + "_echo_ms", 250).coerceIn(50, 1800)
            deckFxProcessors[deck].setEchoEnabled(deckEchoEnabled[deck])
            deckFxProcessors[deck].setEchoDelayMs(deckEchoDelayMs[deck])
            deckFxProcessors[deck].setFlangerEnabled(deckFlangerEnabled[deck])
            scratchEcho[deck] = deckEchoEnabled[deck]
            scratchFlanger[deck] = deckFlangerEnabled[deck]
            scratchDecks[deck].setEchoEnabled(deckEchoEnabled[deck])
            scratchDecks[deck].setFlangerEnabled(deckFlangerEnabled[deck])
        }
    }

    private fun saveDeckFxMemory(deck: Int) {
        val editor = deckFxPreferences().edit()
        for (band in 0..2) {
            editor.putInt("d" + deck + "_eq_" + band, eqGain[deck][band])
            editor.putBoolean("d" + deck + "_kill_" + band, eqKilled[deck][band])
        }
        editor.putInt("d" + deck + "_filter", filterSweep[deck])
            .putBoolean("d" + deck + "_bass", bassEnabled[deck])
            .putBoolean("d" + deck + "_reverb", reverbEnabled[deck])
            .putBoolean("d" + deck + "_wide", virtualizerEnabled[deck])
            .putInt("d" + deck + "_reverb_preset", reverbPresetIndex[deck])
            .putBoolean("d" + deck + "_echo", deckEchoEnabled[deck])
            .putBoolean("d" + deck + "_flanger", deckFlangerEnabled[deck])
            .putInt("d" + deck + "_echo_ms", deckEchoDelayMs[deck])
            .apply()
    }

    private fun setEqBand(index: Int, bandIndex: Int, value: Int) {
        eqGain[index][bandIndex] = value.coerceIn(-100, 100)
        applyEffectiveEqBand(index, bandIndex)
        saveDeckFxMemory(index)
    }

    private fun setFilterSweep(index: Int, value: Int) {
        filterSweep[index] = value.coerceIn(-100, 100)
        for (band in 0..2) applyEffectiveEqBand(index, band)
        saveDeckFxMemory(index)
    }

    private fun applyEffectiveEqBand(index: Int, bandIndex: Int) {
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
            val sweep = filterSweep[index]
            val offset = when {
                sweep < 0 && bandIndex == 2 -> sweep
                sweep < 0 && bandIndex == 1 -> sweep / 2
                sweep > 0 && bandIndex == 0 -> -sweep
                sweep > 0 && bandIndex == 1 -> -sweep / 2
                else -> 0
            }
            val effective = if (eqKilled[index][bandIndex]) -100 else (eqGain[index][bandIndex] + offset).coerceIn(-100, 100)
            val range = effect.bandLevelRange
            effect.setBandLevel(chosen, (effective * 12).coerceIn(range[0].toInt(), range[1].toInt()).toShort())
        } catch (_: Exception) {}
        syncScratchEqBand(index, bandIndex)
    }

    private fun syncScratchEqBand(index: Int, bandIndex: Int) {
        val sweep = filterSweep[index]
        val offset = when {
            sweep < 0 && bandIndex == 2 -> sweep
            sweep < 0 && bandIndex == 1 -> sweep / 2
            sweep > 0 && bandIndex == 0 -> -sweep
            sweep > 0 && bandIndex == 1 -> -sweep / 2
            else -> 0
        }
        val effective = if (eqKilled[index][bandIndex]) -100 else
            (eqGain[index][bandIndex] + offset).coerceIn(-100, 100)
        scratchDecks[index].setEqBand(bandIndex, effective, eqKilled[index][bandIndex])
    }

    private fun syncScratchEffectStates(index: Int) {
        for (band in 0..2) syncScratchEqBand(index, band)
        scratchDecks[index].setBassEnabled(bassEnabled[index])
        val reverbFx = reverb[index]
        scratchDecks[index].setReverb(
            reverbFx?.preset ?: PresetReverb.PRESET_SMALLROOM,
            reverbEnabled[index]
        )
        scratchDecks[index].setVirtualizerEnabled(virtualizerEnabled[index])
    }

    private fun toggleBass(index: Int) {
        bassEnabled[index] = !bassEnabled[index]
        saveDeckFxMemory(index)
        scratchDecks[index].setBassEnabled(bassEnabled[index])
        try {
            bass[index]?.let { fx ->
                fx.setStrength(if (bassEnabled[index]) 850 else 0)
                fx.enabled = bassEnabled[index]
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Bass boost unavailable on this device", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleReverb(index: Int) {
        reverbEnabled[index] = !reverbEnabled[index]
        saveDeckFxMemory(index)
        val preset = reverb[index]?.preset ?: PresetReverb.PRESET_SMALLROOM
        scratchDecks[index].setReverb(preset, reverbEnabled[index])
        try { reverb[index]?.enabled = reverbEnabled[index] }
        catch (_: Exception) {
            Toast.makeText(this, "Reverb unavailable on this device", Toast.LENGTH_SHORT).show()
        }
    }

    private fun cycleReverb(index: Int) {
        try {
            val presets = shortArrayOf(
                PresetReverb.PRESET_SMALLROOM,
                PresetReverb.PRESET_MEDIUMROOM,
                PresetReverb.PRESET_LARGEROOM,
                PresetReverb.PRESET_MEDIUMHALL,
                PresetReverb.PRESET_LARGEHALL,
                PresetReverb.PRESET_PLATE
            )
            reverbPresetIndex[index] = (reverbPresetIndex[index] + 1) % presets.size
            val selectedPreset = presets[reverbPresetIndex[index]]
            reverbEnabled[index] = true
            reverb[index]?.let { fx ->
                fx.preset = selectedPreset
                fx.enabled = true
            }
            scratchDecks[index].setReverb(selectedPreset, true)
            saveDeckFxMemory(index)
            val names = arrayOf("SMALL ROOM", "MEDIUM ROOM", "LARGE ROOM", "MEDIUM HALL", "LARGE HALL", "PLATE")
            Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") +
                " reverb: " + names[reverbPresetIndex[index]], Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Reverb preset unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleVirtualizer(index: Int) {
        try {
            val fx = virtualizer[index] ?: return
            if (!fx.strengthSupported) {
                Toast.makeText(this, "Stereo widening unavailable on this device", Toast.LENGTH_SHORT).show()
                return
            }
            virtualizerEnabled[index] = !virtualizerEnabled[index]
            fx.setStrength(if (virtualizerEnabled[index]) 650 else 0)
            fx.enabled = virtualizerEnabled[index]
            scratchDecks[index].setVirtualizerEnabled(virtualizerEnabled[index])
            saveDeckFxMemory(index)
        } catch (_: Exception) {
            Toast.makeText(this, "Stereo widening unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun browseMusic(deck: Int) {
        val permission = if (android.os.Build.VERSION.SDK_INT >= 33)
            android.Manifest.permission.READ_MEDIA_AUDIO
        else android.Manifest.permission.READ_EXTERNAL_STORAGE
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            pendingLibraryDeck = deck
            audioPermission.launch(permission)
        } else {
            showMusicLibrary(deck)
        }
    }

    private fun showMusicLibrary(deck: Int) {
        val tracks = ArrayList<LibraryTrack>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DURATION,
            // Where the file is kept: a relative folder on new phones, a full path on old ones.
            if (Build.VERSION.SDK_INT >= 29) "relative_path" else "_data"
        )
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0",
                null,
                MediaStore.Audio.Media.TITLE + " ASC"
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val durationColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val folderColumn = cursor.getColumnIndexOrThrow(projection.last())
                while (cursor.moveToNext()) {
                    val where = cursor.getString(folderColumn).orEmpty()
                    val folder = if (Build.VERSION.SDK_INT >= 29) where.trimEnd('/')
                        else where.substringBeforeLast('/').removePrefix("/storage/emulated/0/")
                    val id = cursor.getLong(idColumn)
                    val title = cursor.getString(titleColumn) ?: "Unknown track"
                    val artist = cursor.getString(artistColumn) ?: "Unknown artist"
                    // Copies of one song share size and length, even if renamed.
                    val size = cursor.getLong(sizeColumn)
                    val fingerprint = if (size > 0L) "" + size + ":" + cursor.getLong(durationColumn)
                        else "id:" + id
                    tracks.add(LibraryTrack(title, artist,
                        ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id),
                        fingerprint, folder))
                }
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to read the device music library", Toast.LENGTH_LONG).show()
            return
        }
        if (tracks.isEmpty()) {
            Toast.makeText(this, "No music files found. Use LOAD TRACK to choose an audio file.", Toast.LENGTH_LONG).show()
            if (deck == 0) pickA.launch(arrayOf("audio/*")) else pickB.launch(arrayOf("audio/*"))
            return
        }
        // Songs already on a deck (loaded or waiting) cannot be picked again.
        fun songsOn(index: Int): Set<String> {
            val keys = HashSet<String>()
            trackQueue[index].forEach { keys.add(it.fingerprint) }
            if (player(index).mediaItemCount > 0) {
                tracks.firstOrNull { it.uri.toString() == loadedTrackUris[index] }
                    ?.let { keys.add(it.fingerprint) }
            }
            return keys
        }
        val onThisDeck = songsOn(deck)
        val onOtherDeck = songsOn(1 - deck)
        fun taken(track: LibraryTrack) =
            track.fingerprint in onThisDeck || track.fingerprint in onOtherDeck
        // Songs of the chosen folder (and its subfolders); "" means the whole phone.
        val libraryPrefs = getSharedPreferences("donut_dj_library", MODE_PRIVATE)
        var chosen = libraryPrefs.getString("folder", "").orEmpty()
        fun inFolder(track: LibraryTrack, folder: String) =
            folder.isEmpty() || track.folder == folder || track.folder.startsWith(folder + "/")
        if (tracks.none { inFolder(it, chosen) }) chosen = ""
        // Each song is listed once, even if the phone holds several copies.
        var unique = tracks.filter { inFolder(it, chosen) }.distinctBy { it.fingerprint }
        val shown = ArrayList(unique)
        val selected = LinkedHashMap<String, LibraryTrack>()
        val deckName = if (deck == 0) "A" else "B"
        val otherName = if (deck == 0) "B" else "A"

        val adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(position: Int) = shown[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val row = (convertView ?: layoutInflater.inflate(
                    android.R.layout.simple_list_item_multiple_choice, parent, false)) as CheckedTextView
                val track = shown[position]
                row.text = track.toString() + when (track.fingerprint) {
                    in onOtherDeck -> "   (on Deck " + otherName + ")"
                    in onThisDeck -> "   (already added)"
                    else -> ""
                }
                row.isChecked = track.fingerprint in selected
                row.alpha = if (taken(track)) 0.4f else 1f
                return row
            }
        }
        val count = TextView(this).apply { textSize = 13f }
        fun describe() = "" + selected.size + " selected  •  " + unique.size + " songs in " +
            (if (chosen.isEmpty()) "ALL PHONE" else chosen)
        count.text = describe()
        fun redraw() {
            count.text = describe()
            adapter.notifyDataSetChanged()
        }
        // Ticks the next free songs from the top of the list.
        fun pick(amount: Int) {
            shown.filter { !taken(it) && it.fingerprint !in selected }.take(amount)
                .forEach { selected[it.fingerprint] = it }
            redraw()
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun addButton(label: String, action: () -> Unit) {
            buttons.addView(Button(this).apply {
                text = label
                textSize = 11f
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        addButton("+10") { pick(10) }
        addButton("+20") { pick(20) }
        addButton("ALL") { pick(shown.size) }
        addButton("NONE") { selected.clear(); redraw() }
        val search = EditText(this).apply {
            hint = "Search (optional)…"
            setSingleLine(true)
            textSize = 15f
        }
        val list = ListView(this).apply { isFastScrollEnabled = true }
        list.adapter = adapter
        addButton("📁 FOLDER") {
            val folders = tracks.map { it.folder }.filter { it.isNotEmpty() }.distinct().sorted()
            val labels = ArrayList<String>()
            labels.add("ALL PHONE (every song)")
            folders.forEach { folder ->
                labels.add(folder + "  (" + tracks.count { inFolder(it, folder) } + ")")
            }
            android.app.AlertDialog.Builder(this)
                .setTitle("Choose a music folder")
                .setItems(labels.toTypedArray()) { _, which ->
                    chosen = if (which == 0) "" else folders[which - 1]
                    libraryPrefs.edit().putString("folder", chosen).apply()
                    unique = tracks.filter { inFolder(it, chosen) }.distinctBy { it.fingerprint }
                    selected.clear()
                    search.setText("")
                    shown.clear()
                    shown.addAll(unique)
                    redraw()
                }
                .show()
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(4))
            addView(buttons)
            addView(count)
            addView(search, LinearLayout.LayoutParams(-1, dp(44)))
            // Sized from the screen so it also fits in landscape.
            addView(list, LinearLayout.LayoutParams(-1,
                (resources.displayMetrics.heightPixels * 0.38f).toInt()))
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("DECK " + deckName + " MUSIC")
            .setView(content)
            .setPositiveButton("ADD") { _, _ -> addToQueue(deck, selected.values.toList()) }
            .setNeutralButton("CLEAR QUEUE") { _, _ ->
                trackQueue[deck].clear()
                saveSession()
                Toast.makeText(this, "Queue cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("CANCEL", null)
            .create()
        // Tap ticks or unticks a song.
        list.setOnItemClickListener { _, _, position, _ ->
            val track = shown[position]
            if (taken(track)) {
                Toast.makeText(this, "That song is already on a deck", Toast.LENGTH_SHORT).show()
            } else {
                if (selected.remove(track.fingerprint) == null) selected[track.fingerprint] = track
                redraw()
            }
        }
        // Long-press loads a song immediately.
        list.setOnItemLongClickListener { _, _, position, _ ->
            val track = shown[position]
            if (track.fingerprint !in onOtherDeck) {
                dialog.dismiss()
                loadTrack(deck, track.uri)
            }
            true
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                val query = text?.toString()?.trim().orEmpty()
                shown.clear()
                shown.addAll(unique.filter { it.toString().contains(query, ignoreCase = true) })
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(editable: android.text.Editable?) {}
        })
        dialog.show()
    }

    private fun addSamplerSection(target: LinearLayout) {
        target.addView(sectionTitle("16-PAD PERFORMANCE SAMPLER"))
        val samplerVolumeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = panelBackground(Color.rgb(15, 20, 38), dp(8).toFloat())
        }
        samplerVolumeRow.addView(TextView(this).apply {
            text = "SAMPLER LEVEL"
            textSize = 9f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        val samplerPrefs = getSharedPreferences("donut_dj_sampler_memory", MODE_PRIVATE)
        val savedSamplerVolume = samplerPrefs.getInt("master_volume", 85).coerceIn(0, 100)
        samplerVolumeRow.addView(SeekBar(this).apply {
            max = 100
            progress = savedSamplerVolume
            progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(0, 220, 255))
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.rgb(0, 220, 255))
            samplePlayers.forEach { it?.volume = savedSamplerVolume / 100f }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    samplePlayers.forEach { it?.volume = value / 100f }
                    if (fromUser) samplerPrefs.edit().putInt("master_volume", value).apply()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(0, dp(34), 1f))
        target.addView(samplerVolumeRow)
        for (rowIndex in 0..3) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (column in 0..3) {
                val padIndex = rowIndex * 4 + column
                val accent = when (padIndex % 4) {
                    0 -> Color.rgb(0, 220, 255)
                    1 -> Color.rgb(255, 75, 180)
                    2 -> Color.rgb(255, 185, 65)
                    else -> Color.rgb(151, 125, 255)
                }
                val pad = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                    background = panelBackground(Color.rgb(22, 30, 44), dp(8).toFloat())
                }
                pad.addView(djButton("LOAD " + (padIndex + 1), accent) {
                    sampleTarget = padIndex
                    samplePicker.launch(arrayOf("audio/*"))
                })
                pad.addView(djButton(padLabel(padIndex), accent) {
                    val sample = try { ensureSamplePlayer(padIndex) } catch (_: Exception) { null }
                    if (sample != null && sample.mediaItemCount > 0) {
                        sample.seekTo(0)
                        sample.play()
                    } else {
                        Toast.makeText(this, "Sound is not ready", Toast.LENGTH_SHORT).show()
                    }
                }.apply { tag = "pad_play_" + padIndex })
                pad.addView(djButton("STOP", Color.LTGRAY) {
                    samplePlayers[padIndex]?.pause()
                    samplePlayers[padIndex]?.seekTo(0)
                })
                // Removes your own file and brings back the built-in effect.
                pad.addView(djButton("RESET", Color.LTGRAY) {
                    samplePrefs().edit().remove("pad_" + padIndex).apply()
                    samplePlayers[padIndex]?.pause()
                    samplePlayers[padIndex]?.clearMediaItems()
                    root.findViewWithTag<Button>("pad_play_" + padIndex)?.text = padLabel(padIndex)
                })
                row.addView(pad, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (column > 0) leftMargin = dp(3)
                })
            }
            target.addView(row)
        }
    }

    private fun scrollSlider(target: ScrollView): View {
        val slider = object : View(this) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

            private fun maxScroll(): Int =
                ((target.getChildAt(0)?.height ?: 0) - target.height).coerceAtLeast(0)

            override fun onDraw(canvas: android.graphics.Canvas) {
                val round = width / 2f
                paint.color = Color.rgb(35, 42, 70)
                canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), round, round, paint)
                val thumb = dp(56).toFloat().coerceAtMost(height.toFloat())
                val max = maxScroll()
                val top = if (max == 0) 0f else (height - thumb) * target.scrollY / max
                paint.color = Color.rgb(0, 220, 255)
                canvas.drawRoundRect(0f, top, width.toFloat(), top + thumb, round, round, paint)
            }

            override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
                parent?.requestDisallowInterceptTouchEvent(true)
                val thumb = dp(56).toFloat()
                val range = (height - thumb).coerceAtLeast(1f)
                val part = ((event.y - thumb / 2f) / range).coerceIn(0f, 1f)
                target.scrollTo(0, (part * maxScroll()).toInt())
                invalidate()
                return true
            }
        }
        // Keeps the thumb in step when the mixer is swiped directly.
        target.viewTreeObserver.addOnScrollChangedListener { slider.invalidate() }
        return slider
    }

    private fun extraPrefs() = getSharedPreferences("donut_dj_extras", MODE_PRIVATE)

    private fun micFxLabel() = "MIC FX: " + arrayOf("OFF", "ECHO", "REVERB")[BroadcastService.micEffect.coerceIn(0, 2)]

    private fun updateAirInfo() {
        val label = if (!BroadcastService.connected) {
            if (BroadcastService.active) "NOT CONNECTED" else "OFF AIR"
        } else {
            val seconds = (android.os.SystemClock.elapsedRealtime() - BroadcastService.onAirSince) / 1000L
            val time = String.format(java.util.Locale.US, "%d:%02d:%02d",
                seconds / 3600L, seconds / 60L % 60L, seconds % 60L)
            "ON AIR " + time
        }
        airInfo?.let { if (it.text.toString() != label) it.text = label }
    }

    // Counts each new song that listeners hear.
    private fun countSong(song: String?) {
        if (song == null || song == lastCountedSong) return
        val first = lastCountedSong == null
        lastCountedSong = song
        val every = extraPrefs().getInt("station_every", 0)
        if (first || every == 0) return
        songsSinceId++
        if (songsSinceId >= every) playStationId()
    }

    private fun playStationId() {
        val saved = extraPrefs().getString("station_uri", null) ?: return
        songsSinceId = 0
        playJingle(saved)
    }

    // Plays one jingle over the music, on the phone and on the radio.
    private fun playJingle(saved: String) {
        try {
            val jingle = stationPlayer ?: createRoutedPlayer(DeckFxAudioProcessor()).also { stationPlayer = it }
            if (stationUri != saved || jingle.mediaItemCount == 0) {
                jingle.setMediaItem(MediaItem.fromUri(Uri.parse(saved)))
                stationUri = saved
            }
            jingle.prepare()
            jingle.seekTo(0)
            jingle.play()
            stationPlaying = true
            applyVolumes()
        } catch (_: Exception) {
            Toast.makeText(this, "Jingle file cannot play", Toast.LENGTH_SHORT).show()
        }
    }

    // Brings the music back up when the jingle is over.
    private fun updateStationId() {
        if (!stationPlaying) return
        val jingle = stationPlayer
        if (jingle == null || jingle.playerError != null || !jingle.playWhenReady ||
            jingle.playbackState == androidx.media3.common.Player.STATE_ENDED) {
            stationPlaying = false
            applyVolumes()
        }
    }

    private fun updateStationButton() {
        val every = extraPrefs().getInt("station_every", 0)
        stationButton?.text = if (every == 0) "STATION ID: OFF" else "STATION ID: EVERY " + every
    }

    private fun showStationMenu() {
        val choices = arrayOf("Choose jingle file", "Play now", "Off",
            "Every 2 songs", "Every 3 songs", "Every 5 songs", "Every 10 songs")
        android.app.AlertDialog.Builder(this)
            .setTitle("Station ID")
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> stationPicker.launch(arrayOf("audio/*"))
                    1 -> if (extraPrefs().contains("station_uri")) playStationId()
                        else stationPicker.launch(arrayOf("audio/*"))
                    else -> {
                        extraPrefs().edit().putInt("station_every", intArrayOf(0, 2, 3, 5, 10)[which - 2]).apply()
                        songsSinceId = 0
                        updateStationButton()
                        if (which > 2 && !extraPrefs().contains("station_uri")) {
                            stationPicker.launch(arrayOf("audio/*"))
                        }
                    }
                }
            }
            .show()
    }

    private fun playlistPrefs() = getSharedPreferences("donut_dj_playlists", MODE_PRIVATE)

    private fun showPlaylists() {
        val names = playlistPrefs().all.keys.sorted()
        val choices = arrayOf("＋ SAVE current songs as a playlist") + names.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Playlists")
            .setItems(choices) { _, which ->
                if (which == 0) savePlaylist() else openPlaylist(names[which - 1])
            }
            .show()
    }

    private fun savePlaylist() {
        val box = EditText(this).apply {
            hint = "Name, e.g. Love Songs"
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Save playlist")
            .setView(box)
            .setPositiveButton("SAVE") { _, _ ->
                val name = box.text.toString().trim()
                val decks = org.json.JSONArray()
                var total = 0
                for (i in 0..1) {
                    val songs = org.json.JSONArray()
                    fun add(title: String, artist: String, uri: String, fingerprint: String) {
                        songs.put(org.json.JSONObject().put("title", title).put("artist", artist)
                            .put("uri", uri).put("fingerprint", fingerprint))
                        total++
                    }
                    // The song on the deck comes first, then the waiting ones.
                    val current = loadedTrackUris[i]
                    if (current != null && player(i).mediaItemCount > 0) {
                        val info = player(i).currentMediaItem?.mediaMetadata
                        add(info?.title?.toString() ?: "Song", info?.artist?.toString() ?: "",
                            current, "uri:" + current)
                    }
                    trackQueue[i].forEach { add(it.title, it.artist, it.uri.toString(), it.fingerprint) }
                    decks.put(songs)
                }
                val message = if (name.isEmpty() || total == 0) "Type a name and load some songs first"
                    else {
                        playlistPrefs().edit().putString(name, decks.toString()).apply()
                        "Saved " + total + " songs"
                    }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun openPlaylist(name: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage("LOAD replaces the waiting songs on both decks. A deck that is playing is not interrupted.")
            .setPositiveButton("LOAD") { _, _ -> loadPlaylist(name) }
            .setNeutralButton("DELETE") { _, _ -> playlistPrefs().edit().remove(name).apply() }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun loadPlaylist(name: String) {
        try {
            val decks = org.json.JSONArray(playlistPrefs().getString(name, "[]") ?: "[]")
            for (i in 0..1) {
                val songs = decks.getJSONArray(i)
                trackQueue[i].clear()
                for (n in 0 until songs.length()) {
                    val song = songs.getJSONObject(n)
                    trackQueue[i].add(LibraryTrack(song.getString("title"), song.getString("artist"),
                        Uri.parse(song.getString("uri")), song.getString("fingerprint")))
                }
                if (player(i).isPlaying) continue
                while (trackQueue[i].isNotEmpty()) {
                    val next = trackQueue[i].removeFirst()
                    if (canOpen(next.uri)) {
                        player(i).pause()
                        loadTrack(i, next.uri)
                        break
                    }
                }
            }
            saveSession()
            Toast.makeText(this, "Playlist loaded", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Cannot open this playlist", Toast.LENGTH_SHORT).show()
        }
    }

    private fun jingleFolder() = java.io.File(filesDir, "jingles").apply { mkdirs() }

    private fun jingles(): List<java.io.File> =
        jingleFolder().listFiles()?.filter { it.length() > 0L }?.sortedBy { it.name }.orEmpty()

    private fun dialog() = android.app.AlertDialog.Builder(this)

    private fun showJingles() {
        val files = jingles()
        val choices = arrayOf("● RECORD a new jingle") + files.map { it.nameWithoutExtension }.toTypedArray()
        dialog().setTitle("Jingle recorder")
            .setItems(choices) { _, which ->
                if (which > 0) showJingle(files[which - 1])
                else if (BroadcastService.micOn) {
                    Toast.makeText(this, "Mute the on-air mic first", Toast.LENGTH_SHORT).show()
                } else if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED) startJingleRecording()
                else jinglePermission.launch(android.Manifest.permission.RECORD_AUDIO)
            }
            .show()
    }

    @Suppress("DEPRECATION")
    private fun startJingleRecording() {
        var number = 1
        while (java.io.File(jingleFolder(), "Jingle " + number + ".m4a").exists()) number++
        val file = java.io.File(jingleFolder(), "Jingle " + number + ".m4a")
        val recorder = if (Build.VERSION.SDK_INT >= 31) android.media.MediaRecorder(this)
            else android.media.MediaRecorder()
        try {
            recorder.setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioSamplingRate(44100)
            recorder.setAudioEncodingBitRate(128000)
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
            recorder.start()
        } catch (_: Exception) {
            recorder.release()
            file.delete()
            Toast.makeText(this, "Cannot start recording", Toast.LENGTH_LONG).show()
            return
        }
        jingleRecorder = recorder
        jingleFile = file
        recordDialog = dialog().setTitle("● Recording…")
            .setMessage("Speak now. Pause the music first, or it will be recorded too.")
            .setPositiveButton("STOP") { _, _ -> stopJingleRecording(true) }
            .setCancelable(false)
            .show()
    }

    private fun stopJingleRecording(showResult: Boolean) {
        val recorder = jingleRecorder ?: return
        jingleRecorder = null
        val file = jingleFile
        // Stopping too quickly throws and leaves an unusable file.
        val saved = try { recorder.stop(); true } catch (_: Exception) { false }
        recorder.release()
        recordDialog?.dismiss()
        recordDialog = null
        if (!saved) file?.delete()
        else if (showResult && file != null) showJingle(file)
    }

    private fun showJingle(file: java.io.File) {
        val uri = Uri.fromFile(file).toString()
        val choices = arrayOf("▶ Play (also heard on air)", "Use as Station ID",
            "Put on a sampler pad", "Delete")
        dialog().setTitle(file.nameWithoutExtension)
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> { stationUri = null; playJingle(uri) }
                    1 -> {
                        val every = extraPrefs().getInt("station_every", 0)
                        extraPrefs().edit().putString("station_uri", uri)
                            .putInt("station_every", if (every == 0) 3 else every).apply()
                        updateStationButton()
                        Toast.makeText(this, "Station ID set", Toast.LENGTH_SHORT).show()
                    }
                    2 -> jingleToPad(uri)
                    else -> {
                        file.delete()
                        stationUri = null
                        if (extraPrefs().getString("station_uri", null) == uri) {
                            extraPrefs().edit().remove("station_uri").apply()
                        }
                    }
                }
            }
            .show()
    }

    private fun jingleToPad(uri: String) {
        val pads = Array(16) { "Pad " + (it + 1) + "  " + padLabel(it) }
        dialog().setTitle("Choose a pad")
            .setItems(pads) { _, pad ->
                samplePrefs().edit().putString("pad_" + pad, uri).apply()
                samplePlayers[pad]?.clearMediaItems()
                root.findViewWithTag<Button>("pad_play_" + pad)?.text = padLabel(pad)
                Toast.makeText(this, "Added to pad " + (pad + 1), Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // Each entry is {"time": "HH:mm", "uri": …, "done": day of year it last played}.
    private fun announcements() = try {
        org.json.JSONArray(extraPrefs().getString("announcements", "[]") ?: "[]")
    } catch (_: Exception) {
        org.json.JSONArray()
    }

    private fun addAnnouncement(time: String, uri: String) {
        if (time.isEmpty()) return
        val list = announcements().put(org.json.JSONObject().put("time", time).put("uri", uri))
        extraPrefs().edit().putString("announcements", list.toString()).apply()
        Toast.makeText(this, "Will play at " + time + " while the app is open", Toast.LENGTH_LONG).show()
    }

    private fun showAnnouncements() {
        val list = announcements()
        val choices = Array(list.length() + 1) { n ->
            if (n == 0) "＋ ADD a time" else {
                val item = list.getJSONObject(n - 1)
                item.getString("time") + "  •  " +
                    (Uri.parse(item.getString("uri")).lastPathSegment ?: "audio").substringAfterLast('/')
            }
        }
        dialog().setTitle("Time announcer (tap a time to delete)")
            .setItems(choices) { _, which ->
                if (which == 0) pickAnnouncementTime()
                else {
                    list.remove(which - 1)
                    extraPrefs().edit().putString("announcements", list.toString()).apply()
                    Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun pickAnnouncementTime() {
        val now = java.util.Calendar.getInstance()
        android.app.TimePickerDialog(this, { _, hour, minute ->
            announceTime = String.format(Locale.US, "%02d:%02d", hour, minute)
            val files = jingles()
            val choices = arrayOf("Choose an audio file") + files.map { it.nameWithoutExtension }.toTypedArray()
            dialog().setTitle("What plays at " + announceTime + "?")
                .setItems(choices) { _, which ->
                    if (which == 0) announcePicker.launch(arrayOf("audio/*"))
                    else addAnnouncement(announceTime, Uri.fromFile(files[which - 1]).toString())
                }
                .show()
        }, now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), false).show()
    }

    private fun checkAnnouncements() {
        val elapsed = android.os.SystemClock.elapsedRealtime()
        if (elapsed - lastClockCheck < 1000L || stationPlaying) return
        lastClockCheck = elapsed
        val calendar = java.util.Calendar.getInstance()
        val time = String.format(Locale.US, "%02d:%02d",
            calendar.get(java.util.Calendar.HOUR_OF_DAY), calendar.get(java.util.Calendar.MINUTE))
        val day = calendar.get(java.util.Calendar.DAY_OF_YEAR)
        val list = announcements()
        for (n in 0 until list.length()) {
            val item = list.getJSONObject(n)
            // Once a day for each entry.
            if (item.optString("time") != time || item.optInt("done") == day) continue
            item.put("done", day)
            extraPrefs().edit().putString("announcements", list.toString()).apply()
            playJingle(item.getString("uri"))
            return
        }
    }

    private fun showBackupMenu() {
        dialog().setTitle("Backup / Restore")
            .setItems(arrayOf("Save a backup file", "Restore from a backup file")) { _, which ->
                if (which == 0) backupWriter.launch("DonutDJ-backup.json")
                else backupReader.launch(arrayOf("application/json", "application/octet-stream", "text/plain"))
            }
            .show()
    }

    private val backupNames = arrayOf("donut_dj_radio", "donut_dj_playlists", "donut_dj_extras",
        "donut_dj_sampler_memory")

    private fun writeBackup(target: Uri) {
        try {
            val backup = org.json.JSONObject().put("app", "donut-dj-pro")
            for (name in backupNames) {
                val values = org.json.JSONObject()
                getSharedPreferences(name, MODE_PRIVATE).all.forEach { (key, value) ->
                    // The radio password is never written to the file.
                    if (!(name == "donut_dj_radio" && key == "password")) values.put(key, value)
                }
                backup.put(name, values)
            }
            val audio = org.json.JSONObject()
            jingles().forEach { audio.put(it.name, Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)) }
            backup.put("jingles", audio)
            contentResolver.openOutputStream(target, "wt")?.use { it.write(backup.toString().toByteArray()) }
                ?: throw IllegalStateException("Cannot write")
            Toast.makeText(this, "Backup saved (without the radio password)", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Backup failed", Toast.LENGTH_LONG).show()
        }
    }

    private fun readBackup(source: Uri) {
        try {
            val text = contentResolver.openInputStream(source)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: throw IllegalStateException("Cannot read")
            val backup = org.json.JSONObject(text)
            require(backup.optString("app") == "donut-dj-pro")
            val audio = backup.optJSONObject("jingles") ?: org.json.JSONObject()
            audio.keys().forEach { name ->
                // Only the plain file name is used, so nothing is written elsewhere.
                java.io.File(jingleFolder(), java.io.File(name).name)
                    .writeBytes(Base64.decode(audio.getString(name), Base64.NO_WRAP))
            }
            for (name in backupNames) {
                val values = backup.optJSONObject(name) ?: continue
                val editor = getSharedPreferences(name, MODE_PRIVATE).edit()
                values.keys().forEach { key ->
                    when (val value = values.get(key)) {
                        is Int -> editor.putInt(key, value)
                        is Boolean -> editor.putBoolean(key, value)
                        is String -> editor.putString(key, value)
                    }
                }
                editor.apply()
            }
            stationUri = null
            Toast.makeText(this, "Restored. Close and reopen the app, then type your radio password.",
                Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "This is not a Donut DJ backup file", Toast.LENGTH_LONG).show()
        }
    }

    private fun samplePrefs() = getSharedPreferences("donut_dj_sampler_memory", MODE_PRIVATE)

    private fun padLabel(index: Int): String =
        if (samplePrefs().contains("pad_" + index)) "▶ PAD " + (index + 1) else "▶ " + DjSounds.names[index]

    private fun beatgridOffsetLabel(index: Int): String =
        "BEATGRID OFFSET: " + (if (beatgridOffsetMs[index] > 0L) "+" else "") + beatgridOffsetMs[index] + " ms"

    private fun restoreBeatgridOffset(index: Int, uri: Uri) {
        val prefs = getSharedPreferences("donut_dj_beatgrid_memory", MODE_PRIVATE)
        val key = cueMemoryKey(uri)
        beatgridOffsetMs[index] = prefs.getLong(key, 0L).coerceIn(-3000L, 3000L)
        beatgridManuallyCalibrated[index] = prefs.getBoolean(key + "_manual", false)
    }

    private fun saveBeatgridOffset(index: Int, manual: Boolean = true) {
        val uriText = loadedTrackUris[index] ?: return
        val key = cueMemoryKey(Uri.parse(uriText))
        getSharedPreferences("donut_dj_beatgrid_memory", MODE_PRIVATE).edit()
            .putLong(key, beatgridOffsetMs[index])
            .putBoolean(key + "_manual", if (manual) true else beatgridManuallyCalibrated[index])
            .apply()
    }

    private fun refreshBeatgridDisplay(index: Int) {
        root.findViewWithTag<TextView>("beatgrid_offset_" + index)?.text = beatgridOffsetLabel(index)
        root.findViewWithTag<WaveformView>("waveform_" + index)?.invalidate()
    }

    private fun adjustBeatgridOffset(index: Int, deltaMs: Long) {
        if (loadedTrackUris[index] == null) {
            Toast.makeText(this, "Load a track before adjusting its beatgrid", Toast.LENGTH_SHORT).show()
            return
        }
        beatgridOffsetMs[index] = (beatgridOffsetMs[index] + deltaMs).coerceIn(-3000L, 3000L)
        saveBeatgridOffset(index)
        refreshBeatgridDisplay(index)
        Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") + " beatgrid " + beatgridOffsetLabel(index), Toast.LENGTH_SHORT).show()
    }

    private fun setBeatgridAtPlayhead(index: Int) {
        val p = player(index)
        if (loadedTrackUris[index] == null || p.mediaItemCount == 0 || p.duration <= 0L ||
            p.duration == androidx.media3.common.C.TIME_UNSET) {
            Toast.makeText(this, "Load a track before calibrating its beatgrid", Toast.LENGTH_SHORT).show()
            return
        }
        val beatMs = 60000.0 / bpm[index].coerceIn(60f, 200f).toDouble()
        val position = p.currentPosition.coerceIn(0L, p.duration).toDouble()
        // The current playhead becomes a beat line; keep the stored phase within one beat.
        beatgridOffsetMs[index] = (((position % beatMs) + beatMs) % beatMs).toLong()
        beatgridManuallyCalibrated[index] = true
        saveBeatgridOffset(index)
        refreshBeatgridDisplay(index)
        Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") + " beat set at " + clock(p.currentPosition), Toast.LENGTH_SHORT).show()
    }

    private fun resetBeatgridOffset(index: Int) {
        beatgridOffsetMs[index] = 0L
        beatgridManuallyCalibrated[index] = false
        saveBeatgridOffset(index)
        refreshBeatgridDisplay(index)
        Toast.makeText(this, "Beatgrid reset; automatic phase alignment enabled", Toast.LENGTH_SHORT).show()
    }

    private fun beatSync(index: Int) {
        if (index == masterDeck) {
            Toast.makeText(this, "Deck " + (if (masterDeck == 0) "A" else "B") + " is the sync master — sync the other deck", Toast.LENGTH_SHORT).show()
            return
        }
        val target = player(index)
        val reference = player(masterDeck)
        if (target.mediaItemCount == 0 || reference.mediaItemCount == 0 ||
            target.duration <= 0L || reference.duration <= 0L ||
            target.duration == androidx.media3.common.C.TIME_UNSET ||
            reference.duration == androidx.media3.common.C.TIME_UNSET) {
            Toast.makeText(this, "Load playable tracks on both decks first", Toast.LENGTH_SHORT).show()
            return
        }
        val targetBpm = bpm[index].coerceIn(60f, 200f).toDouble()
        val referenceBpm = bpm[masterDeck].coerceIn(60f, 200f).toDouble()
        val targetBeatMs = 60000.0 / targetBpm
        val referenceBeatMs = 60000.0 / referenceBpm
        val speed = (referenceBpm / targetBpm).coerceIn(0.5, 2.0).toFloat()
        // Compare phase relative to each deck's manually corrected beatgrid origin.
        fun positiveModulo(value: Double, modulus: Double): Double =
            ((value % modulus) + modulus) % modulus
        val referenceOffset = beatgridOffsetMs[masterDeck].toDouble()
        val targetOffset = beatgridOffsetMs[index].toDouble()
        val referencePhase = positiveModulo(reference.currentPosition.toDouble() - referenceOffset, referenceBeatMs) / referenceBeatMs
        // Choose the target beat whose phase-adjusted point is closest to its current position.
        // Applying phase after rounding the raw beat can select the wrong neighboring beat.
        val targetBeatPosition = (target.currentPosition.toDouble() - targetOffset) / targetBeatMs
        val targetBeat = kotlin.math.round(targetBeatPosition - referencePhase)
        val alignedExact = targetOffset + (targetBeat + referencePhase) * targetBeatMs
        val aligned = alignedExact.toLong().coerceIn(0L, target.duration)
        target.playbackParameters = PlaybackParameters(speed, if (keyLockEnabled[index]) 1f else speed)
        target.seekTo(aligned)
        if (reference.isPlaying) target.play()
        refreshTrackStatus()
        Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") +
            " synced to master Deck " + (if (masterDeck == 0) "A" else "B") + " at " + referenceBpm.toInt() + " BPM", Toast.LENGTH_SHORT).show()
    }

    private fun updateDetectedBpm(index: Int, value: Float) {
        if (bpmManuallySet[index]) return
        bpm[index] = value.coerceIn(60f, 200f)
        getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
            .putFloat("d" + index + "_bpm", bpm[index])
            .putBoolean("d" + index + "_bpm_manual", false).apply()
        root.findViewWithTag<EditText>("bpm_edit_" + index)?.setText(bpm[index].toInt().toString())
        root.findViewWithTag<TextView>("bpm_label_" + index)?.text =
            value.toInt().toString() + " BPM  •  AUTO"
        Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") +
            " estimated at " + value.toInt() + " BPM", Toast.LENGTH_SHORT).show()
    }

    private fun applyPitch(index: Int, value: Int) {
        val normalized = (value - 100) / 100f
        val speed = (1f + normalized * pitchRange[index]).coerceIn(0.5f, 1.5f)
        player(index).playbackParameters = PlaybackParameters(speed, if (keyLockEnabled[index]) 1f else speed)
    }

    private fun adjustBpm(index: Int, factor: Float) {
        val adjusted = (bpm[index] * factor).coerceIn(60f, 200f)
        if (adjusted == bpm[index]) {
            Toast.makeText(this, "BPM limit reached (60–200)", Toast.LENGTH_SHORT).show()
            return
        }
        bpm[index] = adjusted
        bpmManuallySet[index] = true
        getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
            .putBoolean("d" + index + "_bpm_manual", true).apply()
        lastTap[index] = 0L
        tapCounts[index] = 0
        tapIntervals[index].fill(0L)
        getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
            .putFloat("d" + index + "_bpm", adjusted).apply()
        root.findViewWithTag<EditText>("bpm_edit_" + index)?.setText(String.format(Locale.US, "%.1f", adjusted))
        root.findViewWithTag<TextView>("bpm_label_" + index)?.text =
            String.format(Locale.US, "%.1f", adjusted) + " BPM  •  MANUAL"
        Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") +
            " BPM: " + adjusted.toInt(), Toast.LENGTH_SHORT).show()
    }

    private fun adjustBpmFine(index: Int, delta: Float) {
        val adjusted = (bpm[index] + delta).coerceIn(60f, 200f)
        if (adjusted == bpm[index]) {
            Toast.makeText(this, "BPM limit reached (60–200)", Toast.LENGTH_SHORT).show()
            return
        }
        bpm[index] = adjusted
        bpmManuallySet[index] = true
        lastTap[index] = 0L
        tapCounts[index] = 0
        tapIntervals[index].fill(0L)
        getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
            .putFloat("d" + index + "_bpm", adjusted)
            .putBoolean("d" + index + "_bpm_manual", true).apply()
        root.findViewWithTag<EditText>("bpm_edit_" + index)?.setText(String.format(Locale.US, "%.1f", adjusted))
        root.findViewWithTag<TextView>("bpm_label_" + index)?.text =
            String.format(Locale.US, "%.1f", adjusted) + " BPM  •  FINE"
        Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") +
            " BPM: " + String.format(Locale.US, "%.1f", adjusted), Toast.LENGTH_SHORT).show()
    }

    private fun tapTempo(index: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = lastTap[index]
        if (previous > 0L) {
            val interval = now - previous
            if (interval in 300L..1500L) {
                tapIntervals[index][tapCounts[index] % 4] = interval
                val valid = tapIntervals[index].filter { it > 0L }
                val average = valid.average()
                bpm[index] = (60000.0 / average).toFloat().coerceIn(60f, 200f)
                bpmManuallySet[index] = true
                getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
                    .putBoolean("d" + index + "_bpm_manual", true).apply()
                getSharedPreferences("donut_dj_performance_memory", MODE_PRIVATE).edit()
                    .putFloat("d" + index + "_bpm", bpm[index]).apply()
                root.findViewWithTag<EditText>("bpm_edit_" + index)?.setText(String.format(Locale.US, "%.1f", bpm[index]))
                root.findViewWithTag<TextView>("bpm_label_" + index)?.text =
                    String.format(Locale.US, "%.1f", bpm[index]) + " BPM"
                Toast.makeText(this, "Deck " + (if (index == 0) "A" else "B") +
                    " tempo: " + bpm[index].toInt() + " BPM", Toast.LENGTH_SHORT).show()
            } else {
                tapIntervals[index].fill(0L)
                tapCounts[index] = 0
            }
        }
        lastTap[index] = now
        tapCounts[index]++
    }

    private fun toggleLoop(index: Int) {
        val p = player(index)
        if (p.mediaItemCount == 0 || p.duration <= 0L ||
            p.duration == androidx.media3.common.C.TIME_UNSET) {
            Toast.makeText(this, "Load a track before toggling a loop", Toast.LENGTH_SHORT).show()
            return
        }
        val start = loopStart[index]
        val end = loopEnd[index]
        if (start < 0L || end <= start || end > p.duration) {
            Toast.makeText(this, "Set or recall a valid loop first", Toast.LENGTH_SHORT).show()
            return
        }
        if (loopActive[index]) {
            loopActive[index] = false
            saveLoopMemory(index)
            refreshTrackStatus()
            Toast.makeText(this, "Loop paused — points kept", Toast.LENGTH_SHORT).show()
        } else {
            loopActive[index] = true
            p.seekTo(start)
            p.play()
            startLoopMonitor()
            saveLoopMemory(index)
            refreshTrackStatus()
            Toast.makeText(this, "Loop resumed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun adjustLoopLength(index: Int, factor: Float) {
        val p = player(index)
        if (p.mediaItemCount == 0 || p.duration <= 0L ||
            p.duration == androidx.media3.common.C.TIME_UNSET) {
            Toast.makeText(this, "Load a track before adjusting a loop", Toast.LENGTH_SHORT).show()
            return
        }
        if (loopStart[index] < 0L || loopEnd[index] <= loopStart[index]) {
            Toast.makeText(this, "Set a loop first using LOOP IN and LOOP OUT or a beat loop", Toast.LENGTH_SHORT).show()
            return
        }
        val oldLength = loopEnd[index] - loopStart[index]
        val newLength = (oldLength * factor).toLong().coerceAtLeast(100L)
        val newEnd = (loopStart[index] + newLength).coerceAtMost(p.duration)
        if (newEnd - loopStart[index] < 100L) {
            Toast.makeText(this, "Loop cannot be shortened or extended further", Toast.LENGTH_SHORT).show()
            return
        }
        loopEnd[index] = newEnd
        saveLoopMemory(index)
        if (loopActive[index]) {
            p.seekTo(loopStart[index])
            p.play()
        }
        refreshTrackStatus()
        Toast.makeText(this, if (factor < 1f) "Loop length halved" else "Loop length doubled", Toast.LENGTH_SHORT).show()
    }

    private fun startLoopRoll(index: Int, beats: Int) {
        val p = player(index)
        if (p.mediaItemCount == 0 || !p.isPlaying || p.duration <= 0L ||
            p.duration == androidx.media3.common.C.TIME_UNSET || loopRollActive[index]) return
        val beatMs = (60000.0 / bpm[index].coerceIn(60f, 200f)).toLong().coerceAtLeast(1L)
        val start = p.currentPosition
        val end = (start + beatMs * beats).coerceAtMost(p.duration)
        if (end - start < 80L) return
        loopRollResumeAt[index] = start
        loopRollWasPlaying[index] = p.isPlaying
        loopRollStartedAt[index] = android.os.SystemClock.elapsedRealtime()
        loopStart[index] = start
        loopEnd[index] = end
        loopActive[index] = true
        loopRollActive[index] = true
        startLoopMonitor()
        refreshTrackStatus()
    }

    private fun endLoopRoll(index: Int) {
        if (!loopRollActive[index]) return
        val p = player(index)
        val elapsed = (android.os.SystemClock.elapsedRealtime() - loopRollStartedAt[index]).coerceAtLeast(0L)
        val duration = if (p.duration > 0L && p.duration != androidx.media3.common.C.TIME_UNSET) p.duration else Long.MAX_VALUE
        val resume = (loopRollResumeAt[index] + elapsed).coerceAtMost(duration)
        val shouldResume = loopRollWasPlaying[index]
        loopRollActive[index] = false
        loopActive[index] = false
        loopStart[index] = -1L
        loopEnd[index] = -1L
        if (p.mediaItemCount > 0) {
            p.seekTo(resume)
            if (shouldResume) p.play()
        }
        refreshTrackStatus()
    }

    private fun shiftLoop(index: Int, direction: Int) {
        val p = player(index)
        if (p.mediaItemCount == 0 || p.duration <= 0L ||
            p.duration == androidx.media3.common.C.TIME_UNSET) {
            Toast.makeText(this, "Load a track before shifting a loop", Toast.LENGTH_SHORT).show()
            return
        }
        val start = loopStart[index]
        val end = loopEnd[index]
        if (start < 0L || end <= start) {
            Toast.makeText(this, "Set a loop before shifting it", Toast.LENGTH_SHORT).show()
            return
        }
        val beatMs = (60000.0 / bpm[index].coerceIn(60f, 200f)).toLong().coerceAtLeast(1L)
        val length = end - start
        val maxStart = (p.duration - length).coerceAtLeast(0L)
        val newStart = (start + direction.toLong() * beatMs).coerceIn(0L, maxStart)
        if (newStart == start) {
            Toast.makeText(this, "Loop is at the track boundary", Toast.LENGTH_SHORT).show()
            return
        }
        loopStart[index] = newStart
        loopEnd[index] = newStart + length
        saveLoopMemory(index)
        if (loopActive[index]) {
            p.seekTo(newStart)
            p.play()
        }
        refreshTrackStatus()
    }

    private fun beatGridPosition(index: Int, positionMs: Long, durationMs: Long, nearest: Boolean): Long {
        val beatMs = 60000.0 / bpm[index].coerceIn(60f, 200f).toDouble()
        val offset = beatgridOffsetMs[index].toDouble()
        val beatNumber = (positionMs.toDouble() - offset) / beatMs
        val gridBeat = if (nearest) kotlin.math.round(beatNumber) else kotlin.math.floor(beatNumber)
        return (offset + gridBeat * beatMs).toLong().coerceIn(0L, durationMs)
    }

    private fun beatJump(index: Int, beats: Int) {
        val p = player(index)
        if (p.mediaItemCount == 0 || p.duration <= 0L ||
            p.duration == androidx.media3.common.C.TIME_UNSET) {
            Toast.makeText(this, "Load a track before beat jumping", Toast.LENGTH_SHORT).show()
            return
        }
        val beatMs = (60000.0 / bpm[index].coerceIn(60f, 200f)).toLong().coerceAtLeast(1L)
        val rawTarget = (p.currentPosition + beatMs * beats.toLong()).coerceIn(0L, p.duration)
        val target = beatGridPosition(index, rawTarget, p.duration, true)
        if (target == p.currentPosition) {
            Toast.makeText(this, "Track boundary reached", Toast.LENGTH_SHORT).show()
            return
        }
        if (loopActive[index]) {
            loopActive[index] = false
            saveLoopMemory(index)
        }
        p.seekTo(target)
        refreshTrackStatus()
    }

    private fun setBeatLoop(index: Int, beats: Int) {
        val p = player(index)
        if (p.mediaItemCount == 0 || p.duration <= 0L || p.duration == androidx.media3.common.C.TIME_UNSET) {
            Toast.makeText(this, "Load a track before setting a beat loop", Toast.LENGTH_SHORT).show()
            return
        }
        val beatMs = (60000.0 / bpm[index].coerceIn(60f, 200f)).toLong().coerceAtLeast(1L)
        val start = beatGridPosition(index, p.currentPosition, p.duration, false)
        val end = (start + beatMs * beats).coerceAtMost(p.duration)
        if (end <= start) return
        loopStart[index] = start
        loopEnd[index] = end
        loopActive[index] = true
        p.seekTo(start)
        if (p.playWhenReady || p.isPlaying) p.play()
        saveLoopMemory(index)
        startLoopMonitor()
        Toast.makeText(this, beats.toString() + "-beat grid-quantized loop active", Toast.LENGTH_SHORT).show()
    }

    private fun ensureSamplePlayer(index: Int): ExoPlayer {
        require(index in samplePlayers.indices) { "Invalid sampler pad" }
        val sample = samplePlayers[index] ?: createRoutedPlayer(DeckFxAudioProcessor()).apply {
            volume = 0.85f
        }.also { samplePlayers[index] = it }
        if (sample.mediaItemCount == 0) {
            val savedUri = getSharedPreferences("donut_dj_sampler_memory", MODE_PRIVATE)
                .getString("pad_" + index, null)
            if (savedUri != null) {
                try {
                    val uri = Uri.parse(savedUri)
                    contentResolver.openFileDescriptor(uri, "r")?.use { }
                        ?: throw IllegalStateException("Saved sampler file is unavailable")
                    sample.setMediaItem(MediaItem.fromUri(uri))
                    sample.prepare()
                } catch (_: Exception) {
                    getSharedPreferences("donut_dj_sampler_memory", MODE_PRIVATE)
                        .edit().remove("pad_" + index).apply()
                }
            }
        }
        // No file of your own on this pad: use the built-in DJ effect.
        if (sample.mediaItemCount == 0) {
            sample.setMediaItem(MediaItem.fromUri(Uri.fromFile(DjSounds.file(this, index))))
            sample.prepare()
        }
        return sample
    }

    private fun player(index: Int) = if (index == 0) deckA else deckB
    private fun sectionTitle(value: String) = TextView(this).apply {
        text = "✦  " + value
        textSize = 12f
        letterSpacing = 0.07f
        typeface = android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.BOLD)
        setTextColor(Color.rgb(95, 224, 255))
        setShadowLayer(dp(5).toFloat(), 0f, 0f, Color.rgb(0, 130, 210))
        setPadding(2, 13, 2, 4)
    }
    private fun djButton(value: String, accent: Int, action: () -> Unit) = Button(this).apply {
        text = value
        textSize = 9f
        letterSpacing = 0.055f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        maxLines = 1
        minHeight = dp(34)
        minimumHeight = dp(34)
        setPadding(dp(5), dp(3), dp(5), dp(3))
        typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)
        setTextColor(accent)
        val base = Color.rgb(18, 25, 45)
        val tint = if (accent == Color.WHITE) Color.rgb(83, 99, 119) else accent
        fun blend(channelBase: Int, channelAccent: Int) =
            (channelBase * 0.78f + channelAccent * 0.22f).toInt().coerceIn(0, 255)
        val glowSurface = Color.rgb(
            blend(Color.red(base), Color.red(tint)),
            blend(Color.green(base), Color.green(tint)),
            blend(Color.blue(base), Color.blue(tint))
        )
        background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(glowSurface, base, Color.rgb(10, 15, 30))
        ).apply {
            cornerRadius = dp(9).toFloat()
            setStroke(dp(1), tint)
        }
        elevation = dp(2).toFloat()
        stateListAnimator = null
        setOnClickListener { action() }
    }
    private fun clock(ms: Long): String {
        if (ms < 0) return "00:00"
        val seconds = ms / 1000
        return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()


    /** Radio-station style LED meter: green, yellow, then red, with a falling peak mark. */
    private class VuMeterView(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var level = 0f
        private var hold = 0f
        fun push(value: Float) {
            val next = maxOf(value.coerceIn(0f, 1f), level * 0.8f).let { if (it < 0.01f) 0f else it }
            val nextHold = maxOf(next, hold - 0.025f)
            if (next == level && nextHold == hold) return
            level = next
            hold = nextHold
            invalidate()
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val count = 24
            val cell = width.toFloat() / count
            val gap = cell * 0.18f
            val peakCell = (hold * count).toInt().coerceAtMost(count - 1)
            for (i in 0 until count) {
                val color = when {
                    i >= 20 -> Color.rgb(255, 60, 70)
                    i >= 15 -> Color.rgb(255, 200, 50)
                    else -> Color.rgb(40, 235, 120)
                }
                val lit = i < (level * count).toInt() || (hold > 0.01f && i == peakCell)
                paint.color = if (lit) color else Color.argb(45, Color.red(color), Color.green(color), Color.blue(color))
                canvas.drawRect(i * cell, 0f, (i + 1) * cell - gap, height.toFloat(), paint)
            }
        }
    }

    private class WaveformView(
        context: android.content.Context,
        private val accent: Int,
        private val player: ExoPlayer,
        private val bpmProvider: () -> Float,
        private val beatgridOffsetProvider: () -> Long
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var peaks: FloatArray? = null
        private var message = "LOAD A TRACK TO ANALYZE ITS WAVEFORM"
        private var playhead = 0f
        fun setWaveform(data: FloatArray?, label: String) {
            peaks = data
            message = label
            invalidate()
        }
        fun setPlayhead(value: Float) {
            playhead = value.coerceIn(0f, 1f)
            invalidate()
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.rgb(5, 10, 24))
            val data = peaks
            if (data == null || data.isEmpty()) {
                paint.color = Color.rgb(135, 151, 172)
                paint.textSize = dp(8f)
                paint.textAlign = Paint.Align.CENTER
                paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
                canvas.drawText(message, width / 2f, height / 2f + dp(3f), paint)
                return
            }
            val center = height / 2f
            val step = width.toFloat() / data.size
            val duration = player.duration
            val tempo = bpmProvider().coerceIn(60f, 200f)
            val gridOffsetMs = beatgridOffsetProvider()
            if (duration > 0L && duration != androidx.media3.common.C.TIME_UNSET) {
                val beatMs = 60000.0 / tempo.toDouble()
                val beatSpacing = width.toDouble() * beatMs / duration.toDouble()
                // Keep every beat when readable; otherwise thin to every 4th or 16th beat.
                val stride = when {
                    beatSpacing >= dp(3.2f) -> 1
                    beatSpacing * 4.0 >= dp(3.2f) -> 4
                    else -> 16
                }
                val firstBeat = kotlin.math.ceil(-gridOffsetMs.toDouble() / beatMs).toLong()
                val lastBeat = kotlin.math.floor((duration.toDouble() - gridOffsetMs) / beatMs).toLong()
                if (lastBeat >= firstBeat) {
                    val markerCount = ((lastBeat - firstBeat) / stride + 1L).coerceAtMost(1200L)
                    val actualStride = if (markerCount >= 1200L) stride * 2 else stride
                    var beat = firstBeat
                    var drawn = 0
                    while (beat <= lastBeat && drawn < 1200) {
                        val markerTime = gridOffsetMs + (beat * beatMs).toLong()
                        val x = (width.toDouble() * markerTime / duration.toDouble()).toFloat()
                        val isBar = beat % 4L == 0L
                        paint.color = if (isBar) Color.argb(155, 255, 255, 255)
                            else Color.argb(65, 105, 190, 255)
                        paint.strokeWidth = if (isBar) dp(1.35f) else dp(0.75f)
                        canvas.drawLine(x, dp(2f), x, height - dp(7f), paint)
                        beat += actualStride.toLong()
                        drawn++
                    }
                }
                // Live beat-position rail: shows progress through the current estimated beat.
                val position = player.currentPosition.coerceAtLeast(0L)
                val phaseMs = ((position.toDouble() - gridOffsetMs) % beatMs + beatMs) % beatMs
                val phase = (phaseMs / beatMs).toFloat().coerceIn(0f, 1f)
                val railLeft = dp(4f)
                val railRight = width.toFloat() - dp(4f)
                val railY = height.toFloat() - dp(3f)
                paint.color = Color.argb(85, 125, 145, 175)
                paint.strokeWidth = dp(2f)
                canvas.drawLine(railLeft, railY, railRight, railY, paint)
                paint.color = accent
                canvas.drawLine(railLeft, railY, railLeft + (railRight - railLeft) * phase, railY, paint)
            }
            paint.strokeWidth = maxOf(dp(1f), step * 0.66f)
            paint.strokeCap = Paint.Cap.ROUND
            for (i in data.indices) {
                val amp = (data[i].coerceIn(0.025f, 1f) * (height * 0.43f))
                val x = (i + 0.5f) * step
                val phase = i.toFloat() / data.size
                val spectrumAccent = if (phase < 0.5f) accent else Color.rgb(255, 190, 70)
                paint.color = if (phase <= playhead) spectrumAccent else Color.rgb(52, 68, 100)
                canvas.drawLine(x, center - amp, x, center + amp, paint)
            }
            paint.color = Color.WHITE
            paint.strokeWidth = dp(1f)
            val markerX = width * playhead
            canvas.drawLine(markerX, dp(2f), markerX, height - dp(2f), paint)
        }
        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE -> {
                    val duration = player.duration
                    if (duration > 0L && duration != androidx.media3.common.C.TIME_UNSET) {
                        val fraction = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        player.seekTo((duration * fraction).toLong())
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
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

    private class VinylView(
        context: android.content.Context,
        private val accent: Int,
        private val player: ExoPlayer,
        private val scratchDeck: ScratchAudioDeck
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var rotation = 0f
        private var glow = 0f
        fun pulse(value: Float) {
            val next = maxOf(value, glow * 0.75f).let { if (it < 0.01f) 0f else it }
            if (next == glow) return
            glow = next
            invalidate()
        }
        private var lastFrame = 0L
        private var lastAngle = 0f
        private var accumulatedAngle = 0f
        private var lastTouchMs = 0L
        private var scratchActive = false
        private var startPosition = 0L
        private var wasPlaying = false
        private var scratching = false
        private var activePointerId = android.view.MotionEvent.INVALID_POINTER_ID

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val size = minOf(width, height).toFloat()
            val cx = width / 2f
            val cy = height / 2f
            val radius = size * 0.43f
            val now = System.currentTimeMillis()
            if (lastFrame == 0L) lastFrame = now
            val elapsed = (now - lastFrame).coerceAtMost(50L)
            lastFrame = now
            if (player.isPlaying && !scratching) rotation = (rotation + elapsed * 0.24f) % 360f

            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(2, 4, 12)
            canvas.drawCircle(cx, cy, radius + dp(7f), paint)
            paint.style = Paint.Style.STROKE
            if (glow > 0f) {
                paint.strokeWidth = dp(3f) + dp(9f) * glow
                paint.color = Color.argb((40 + 150 * glow).toInt().coerceIn(0, 255),
                    Color.red(accent), Color.green(accent), Color.blue(accent))
                canvas.drawCircle(cx, cy, radius + dp(5f), paint)
            }
            paint.strokeWidth = dp(3f)
            paint.color = accent
            canvas.drawCircle(cx, cy, radius + dp(3f), paint)
            paint.style = Paint.Style.FILL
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
                paint.color = if (i % 3 == 0) Color.rgb(80, 92, 124) else Color.rgb(35, 45, 72)
                canvas.drawCircle(cx, cy, r, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(15, 20, 38)
            canvas.drawCircle(cx, cy, radius * 0.39f, paint)
            paint.color = accent
            canvas.drawCircle(cx, cy, radius * 0.30f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(2f)
            paint.color = Color.WHITE
            canvas.drawCircle(cx, cy, radius * 0.315f, paint)
            paint.style = Paint.Style.FILL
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
                    if (activePointerId != android.view.MotionEvent.INVALID_POINTER_ID) return true
                    activePointerId = event.getPointerId(0)
                    lastAngle = touchAngle(event.x, event.y)
                    accumulatedAngle = 0f
                    startPosition = player.currentPosition
                    wasPlaying = player.isPlaying
                    if (wasPlaying) player.pause()
                    scratchActive = scratchDeck.startScratch(startPosition)
                    lastTouchMs = android.os.SystemClock.elapsedRealtime()
                    scratching = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }
                android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                    // Keep the original platter finger as the sole scratch controller.
                    return true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (activePointerId == android.view.MotionEvent.INVALID_POINTER_ID) return true
                    val pointerIndex = event.findPointerIndex(activePointerId)
                    if (pointerIndex < 0) {
                        finishScratchGesture()
                        return true
                    }
                    val angle = touchAngle(event.getX(pointerIndex), event.getY(pointerIndex))
                    var delta = angle - lastAngle
                    if (delta > 180f) delta -= 360f
                    if (delta < -180f) delta += 360f
                    accumulatedAngle += delta
                    lastAngle = angle
                    rotation = (rotation + delta + 360f) % 360f
                    val now = android.os.SystemClock.elapsedRealtime()
                    val elapsed = (now - lastTouchMs).coerceAtLeast(1L)
                    val movementMs = delta / 360f * 1818f
                    if (scratchActive) {
                        scratchDeck.setScratchRate(movementMs / elapsed.toFloat())
                    } else {
                        val duration = player.duration
                        if (duration > 0 && duration != androidx.media3.common.C.TIME_UNSET) {
                            val movement = (accumulatedAngle / 360f * 1818f).toLong()
                            player.seekTo((startPosition + movement).coerceIn(0L, duration))
                        }
                    }
                    lastTouchMs = now
                    invalidate()
                    return true
                }
                android.view.MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == activePointerId) finishScratchGesture()
                    return true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    finishScratchGesture()
                    performClick()
                    return true
                }
            }
            return true
        }

        private fun finishScratchGesture() {
            if (activePointerId == android.view.MotionEvent.INVALID_POINTER_ID) return
            if (scratchActive) {
                val scratchPosition = scratchDeck.stopScratch()
                player.seekTo(scratchPosition)
                scratchActive = false
            }
            scratching = false
            if (wasPlaying && player.mediaItemCount > 0) player.play()
            activePointerId = android.view.MotionEvent.INVALID_POINTER_ID
            parent?.requestDisallowInterceptTouchEvent(false)
            invalidate()
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun touchAngle(x: Float, y: Float): Float {
            val dx = x - width / 2f
            val dy = y - height / 2f
            return Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
        }

        private fun dp(value: Float) = value * resources.displayMetrics.density
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressTick)
        handler.removeCallbacks(loopMonitor)
        waveformGeneration[0]++
        waveformGeneration[1]++
        waveformExecutor.shutdownNow()
        scratchDecks.forEach { it.release() }
        audioEffectListeners[0]?.let { deckA.removeListener(it) }
        audioEffectListeners[1]?.let { deckB.removeListener(it) }
        deckA.release()
        deckB.release()
        samplePlayers.forEach { it?.release() }
        stationPlayer?.release()
        stopJingleRecording(false)
        paRunning = false
        audioEffectSessionIds[0] = -1
        audioEffectSessionIds[1] = -1
        eq.forEach { try { it?.release() } catch (_: Exception) {} }
        bass.forEach { try { it?.release() } catch (_: Exception) {} }
        reverb.forEach { try { it?.release() } catch (_: Exception) {} }
        virtualizer.forEach { try { it?.release() } catch (_: Exception) {} }
        super.onDestroy()
    }
}
