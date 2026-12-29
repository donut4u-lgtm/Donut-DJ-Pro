package com.donut4u.djpro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.widget.Toast
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/** Sends the live DJ mix as AAC audio to an Icecast or Shoutcast radio server. */
class BroadcastService : Service() {
    companion object {
        const val ACTION_START = "com.donut4u.djpro.AIR_START"
        const val ACTION_STOP = "com.donut4u.djpro.AIR_STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val PREFS = "donut_dj_radio"
        private const val CHANNEL_ID = "donut_dj_radio"
        private const val NOTIFICATION_ID = 7501
        private const val SAMPLE_RATE = 44100

        /** True from the moment GO ON AIR starts until the stream has ended. */
        @Volatile var active = false
            private set
        @Volatile var connected = false
            private set
        /** "Singer - Title" of the song listeners hear; set by the DJ screen. */
        @Volatile var nowPlaying = ""
        /** True while the DJ is talking; the DJ screen lowers the music. */
        @Volatile var micOn = false
        /** Mic volume (1.5 is normal) and voice effect: 0 none, 1 echo, 2 reverb. */
        @Volatile var micGain = 1.5f
        @Volatile var micEffect = 0
        /** When this broadcast first connected, and the listeners (-1 = unknown). */
        @Volatile var onAirSince = 0L
            private set
        @Volatile var listeners = -1
            private set
    }

    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    // When the current send began (0 = none), used to notice a frozen connection.
    @Volatile private var sendingSince = 0L
    @Volatile private var resendTitle = false
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> begin(intent)
            ACTION_STOP -> end()
        }
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        if (active || Build.VERSION.SDK_INT < 29) return
        active = true
        running = true
        createChannel()
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // Keeps the microphone working if the app is in the background.
        if (Build.VERSION.SDK_INT >= 30) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(NOTIFICATION_ID, notification("Connecting to your radio…"), types)
        try {
            val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val data = (if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
            }) ?: throw IllegalStateException("Permission data is missing")
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val granted = manager.getMediaProjection(code, data)
                ?: throw IllegalStateException("Permission was not accepted")
            projection = granted
            // Android 14 requires a callback before capturing.
            granted.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { end() }
            }, Handler(Looper.getMainLooper()))
            val capture = AudioPlaybackCaptureConfiguration.Builder(granted)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUid(android.os.Process.myUid())
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minimum * 2, SAMPLE_RATE * 4))
                .setAudioPlaybackCaptureConfig(capture)
                .build()
            recorder = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Audio capture could not start" }
            thread(name = "DonutRadio") { stream(record) }
        } catch (e: Exception) {
            finish("Cannot go on air: " + (e.message ?: "unknown error"))
        }
    }

    private fun stream(record: AudioRecord) {
        var encoder: MediaCodec? = null
        var message = "Off air"
        var mic: AudioRecord? = null
        val voice = ShortArray(1024)
        val effects = VoiceEffects()
        try {
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val bitrate = prefs.getInt("bitrate", 128)
            var output = connect(bitrate)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate * 1000)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = codec
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            record.startRecording()
            connected = true
            onAirSince = SystemClock.elapsedRealtime()
            listeners = -1
            thread(name = "DonutRadioTitle") { sendTitles() }
            thread(name = "DonutRadioListeners") { countListeners() }
            show("You are ON AIR")
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification("ON AIR"))
            val pcm = ByteArray(4096)
            val info = MediaCodec.BufferInfo()
            var frames = 0L
            // Sends encoded audio; a lost connection is opened again.
            fun send() {
                try {
                    sendingSince = SystemClock.elapsedRealtime()
                    drain(codec, info, output)
                    sendingSince = 0L
                } catch (_: IOException) {
                    sendingSince = 0L
                    if (running) output = reconnect(bitrate)
                }
            }
            while (running) {
                val count = record.read(pcm, 0, pcm.size)
                if (count < 0) throw IllegalStateException("Audio capture stopped")
                // Headphone split: broadcast only the speaker (left) side.
                if (CueRouting.split) {
                    var i = 0
                    while (i + 3 < count) {
                        pcm[i + 2] = pcm[i]
                        pcm[i + 3] = pcm[i + 1]
                        i += 4
                    }
                }
                // Voice over: the microphone is opened only while TALK is on.
                if (micOn && mic == null) {
                    mic = openMic()
                    if (mic == null) {
                        micOn = false
                        show("Microphone could not start")
                    }
                } else if (!micOn && mic != null) {
                    closeMic(mic)
                    mic = null
                }
                val spoken = mic?.read(voice, 0, count / 4, AudioRecord.READ_NON_BLOCKING) ?: 0
                if (mic != null) {
                    effects.apply(voice, spoken, micEffect)
                    var frame = 0
                    while (frame * 4 + 3 < count) {
                        val talk = if (frame < spoken) voice[frame] * micGain else 0f
                        for (side in 0..1) {
                            val at = frame * 4 + side * 2
                            val music = ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)).toShort()
                            val mixed = (music + talk).toInt().coerceIn(-32768, 32767)
                            pcm[at] = mixed.toByte()
                            pcm[at + 1] = (mixed shr 8).toByte()
                        }
                        frame++
                    }
                }
                var index = codec.dequeueInputBuffer(10000)
                while (index < 0 && running) {
                    send()
                    index = codec.dequeueInputBuffer(10000)
                }
                if (index >= 0) {
                    val input = codec.getInputBuffer(index) ?: continue
                    input.clear()
                    input.put(pcm, 0, count)
                    codec.queueInputBuffer(index, 0, count, frames * 1_000_000L / SAMPLE_RATE, 0)
                    frames += count / 4
                }
                send()
            }
        } catch (e: Exception) {
            if (running) message = "Radio stopped: " + (e.message ?: e.javaClass.simpleName)
        } finally {
            mic?.let { closeMic(it) }
            micOn = false
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            Handler(Looper.getMainLooper()).post { finish(message) }
        }
    }

    /** Echo and room reverb for the voice, made from short delay lines. */
    private class VoiceEffects {
        private val echo = FloatArray(SAMPLE_RATE * 28 / 100)
        private val rooms = arrayOf(FloatArray(1557), FloatArray(2111), FloatArray(2693), FloatArray(3307))
        private var echoAt = 0
        private val roomAt = IntArray(4)

        fun apply(voice: ShortArray, count: Int, effect: Int) {
            if (effect == 0) return
            for (i in 0 until count) {
                val dry = voice[i].toFloat()
                var out = dry
                if (effect == 1) {
                    val late = echo[echoAt]
                    echo[echoAt] = dry + late * 0.4f
                    echoAt = (echoAt + 1) % echo.size
                    out = dry + late * 0.6f
                } else {
                    var tail = 0f
                    for (r in 0..3) {
                        val late = rooms[r][roomAt[r]]
                        rooms[r][roomAt[r]] = dry + late * 0.7f
                        roomAt[r] = (roomAt[r] + 1) % rooms[r].size
                        tail += late
                    }
                    out = dry * 0.85f + tail * 0.12f
                }
                voice[i] = out.coerceIn(-32768f, 32767f).toInt().toShort()
            }
        }
    }

    // Asks the server how many people are listening, every 15 seconds.
    private fun countListeners() {
        while (running) {
            if (connected) listeners = try { readListeners() } catch (_: Exception) { -1 }
            var waited = 0
            while (running && waited < 150) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { return }
                waited++
            }
        }
    }

    private fun readListeners(): Int {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getInt("type", 0) == 1) {
            val password = prefs.getString("password", "").orEmpty()
            val sid = password.substringAfterLast(":#", "1").toIntOrNull() ?: 1
            val modern = fetch("/stats?sid=" + sid + "&json=1")
            Regex("\"currentlisteners\"\\s*:\\s*(\\d+)").find(modern)
                ?.let { return it.groupValues[1].toInt() }
            // Older Shoutcast: "listeners,status,peak,…" inside the page body.
            return Regex("<body>(\\d+),", RegexOption.IGNORE_CASE).find(fetch("/7.html"))
                ?.groupValues?.get(1)?.toInt() ?: -1
        }
        val reply = fetch("/status-json.xsl")
        val stats = org.json.JSONObject(reply.substring(reply.indexOf('{'))).getJSONObject("icestats")
        val sources = stats.optJSONArray("source")
            ?: org.json.JSONArray().apply { stats.optJSONObject("source")?.let { put(it) } }
        val mount = "/" + prefs.getString("mount", "").orEmpty().trim().trimStart('/')
        for (i in 0 until sources.length()) {
            val source = sources.getJSONObject(i)
            if (source.optString("listenurl").endsWith(mount)) return source.optInt("listeners", -1)
        }
        return -1
    }

    private fun fetch(path: String): String {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val host = prefs.getString("host", "").orEmpty()
        return Socket().use { connection ->
            connection.connect(InetSocketAddress(host, prefs.getInt("port", 8000)), 6000)
            connection.soTimeout = 6000
            connection.getOutputStream().write(("GET " + path + " HTTP/1.0\r\nHost: " + host +
                "\r\nUser-Agent: Mozilla/5.0 DonutDJPro\r\n\r\n").toByteArray())
            val input = connection.getInputStream()
            val bytes = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (bytes.size() < 200000) {
                val count = input.read(chunk)
                if (count < 0) break
                bytes.write(chunk, 0, count)
            }
            bytes.toString("UTF-8")
        }
    }

    private fun openMic(): AudioRecord? = try {
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 8192))
        if (record.state == AudioRecord.STATE_INITIALIZED) {
            record.startRecording()
            record
        } else {
            record.release()
            null
        }
    } catch (_: Exception) {
        null
    }

    private fun closeMic(record: AudioRecord) {
        try { record.stop() } catch (_: Exception) {}
        try { record.release() } catch (_: Exception) {}
    }

    // Keeps trying until the server answers or the DJ taps STOP.
    private fun reconnect(bitrate: Int): OutputStream {
        connected = false
        show("Connection lost. Reconnecting…")
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification("Reconnecting…"))
        while (running) {
            try { socket?.close() } catch (_: Exception) {}
            var waited = 0
            while (running && waited < 30) {
                Thread.sleep(100)
                waited++
            }
            if (!running) break
            try {
                val output = connect(bitrate)
                if (!running) break
                connected = true
                resendTitle = true
                show("Back on air")
                manager.notify(NOTIFICATION_ID, notification("ON AIR"))
                return output
            } catch (_: Exception) {
                // Server or internet still unavailable: try again.
            }
        }
        throw IOException("Stopped")
    }

    private fun connect(bitrate: Int): OutputStream {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val shoutcast = prefs.getInt("type", 0) == 1
        val host = prefs.getString("host", "").orEmpty()
        val port = prefs.getInt("port", 8000)
        val mount = "/" + prefs.getString("mount", "").orEmpty().trim().trimStart('/')
        val user = prefs.getString("user", "").orEmpty().ifBlank { "source" }
        val password = prefs.getString("password", "").orEmpty()
        val connection = Socket()
        socket = connection
        // Shoutcast takes the source on the port after the listener port.
        connection.connect(InetSocketAddress(host, if (shoutcast) port + 1 else port), 10000)
        connection.soTimeout = 10000
        val output = connection.getOutputStream()
        val input = connection.getInputStream()
        if (shoutcast) {
            output.write((password + "\r\n").toByteArray())
            output.flush()
            val reply = readLine(input)
            check(reply.startsWith("OK")) { "Server refused the password (" + reply + ")" }
            output.write(("content-type:audio/aacp\r\nicy-name:Donut DJ Pro\r\n" +
                "icy-br:" + bitrate + "\r\nicy-pub:0\r\n\r\n").toByteArray())
        } else {
            val login = Base64.encodeToString((user + ":" + password).toByteArray(), Base64.NO_WRAP)
            output.write(("SOURCE " + mount + " HTTP/1.0\r\n" +
                "Authorization: Basic " + login + "\r\n" +
                "User-Agent: DonutDJPro\r\nContent-Type: audio/aac\r\n" +
                "ice-name: Donut DJ Pro\r\nice-bitrate: " + bitrate + "\r\nice-public: 0\r\n\r\n").toByteArray())
            output.flush()
            val reply = readLine(input)
            check(reply.contains("200")) { "Server said: " + reply }
        }
        output.flush()
        return output
    }

    // Tells the radio server the song title whenever it changes.
    private fun sendTitles() {
        var sent = ""
        var warned = false
        while (running) {
            val started = sendingSince
            if (started != 0L && SystemClock.elapsedRealtime() - started > 15000L) {
                // Frozen connection: closing it makes the app reconnect.
                try { socket?.close() } catch (_: Exception) {}
            }
            if (resendTitle) {
                resendTitle = false
                sent = ""
            }
            val song = nowPlaying
            if (connected && song.isNotEmpty() && song != sent) {
                if (sendTitle(song)) {
                    sent = song
                } else if (!warned) {
                    warned = true
                    show("Music is on air, but the server did not accept the song title")
                }
            }
            try { Thread.sleep(3000) } catch (_: InterruptedException) { return }
        }
    }

    private fun sendTitle(song: String): Boolean = try {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val shoutcast = prefs.getInt("type", 0) == 1
        val host = prefs.getString("host", "").orEmpty()
        val port = prefs.getInt("port", 8000)
        var password = prefs.getString("password", "").orEmpty()
        val path: String
        var login = ""
        if (shoutcast) {
            // A stream ID typed as "password:#2" is sent separately.
            var sid = ""
            val mark = password.lastIndexOf(":#")
            if (mark >= 0) {
                sid = "&sid=" + Uri.encode(password.substring(mark + 2))
                password = password.substring(0, mark)
            }
            path = "/admin.cgi?mode=updinfo&pass=" + Uri.encode(password) + sid +
                "&song=" + Uri.encode(song)
        } else {
            val user = prefs.getString("user", "").orEmpty().ifBlank { "source" }
            val mount = "/" + prefs.getString("mount", "").orEmpty().trim().trimStart('/')
            login = "Authorization: Basic " +
                Base64.encodeToString((user + ":" + password).toByteArray(), Base64.NO_WRAP) + "\r\n"
            path = "/admin/metadata?mode=updinfo&charset=UTF-8&mount=" + Uri.encode(mount) +
                "&song=" + Uri.encode(song)
        }
        Socket().use { connection ->
            connection.connect(InetSocketAddress(host, port), 8000)
            connection.soTimeout = 8000
            connection.getOutputStream().write(("GET " + path + " HTTP/1.0\r\nHost: " + host +
                "\r\nUser-Agent: Mozilla/5.0 DonutDJPro\r\n" + login + "\r\n").toByteArray())
            readLine(connection.getInputStream()).contains("200")
        }
    } catch (_: Exception) {
        false
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length < 300) {
            val value = input.read()
            if (value < 0 || value == '\n'.code) break
            if (value != '\r'.code) line.append(value.toChar())
        }
        return line.toString()
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, output: OutputStream) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) return
            val buffer = codec.getOutputBuffer(index)
            if (buffer != null && info.size > 0 &&
                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                val packet = ByteArray(info.size + 7)
                addAdtsHeader(packet)
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                buffer.get(packet, 7, info.size)
                try {
                    output.write(packet)
                } catch (e: IOException) {
                    codec.releaseOutputBuffer(index, false)
                    throw e
                }
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    // AAC-LC, 44.1 kHz, stereo.
    private fun addAdtsHeader(packet: ByteArray) {
        val length = packet.size
        packet[0] = 0xFF.toByte()
        packet[1] = 0xF1.toByte()
        packet[2] = 0x50.toByte()
        packet[3] = (0x80 or (length shr 11)).toByte()
        packet[4] = ((length shr 3) and 0xFF).toByte()
        packet[5] = (((length and 7) shl 5) or 0x1F).toByte()
        packet[6] = 0xFC.toByte()
    }

    private fun end() {
        if (!running) {
            if (!active) stopSelf()
            return
        }
        running = false
        // Closing the socket also ends a connection that is still waiting.
        try { socket?.close() } catch (_: Exception) {}
    }

    private fun finish(message: String) {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        val old = projection
        projection = null
        try { old?.stop() } catch (_: Exception) {}
        connected = false
        active = false
        show(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun show(message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Radio broadcast", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(message: String): Notification {
        val stop = PendingIntent.getService(this, 7502,
            Intent(this, BroadcastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
            else Notification.Builder(this)
        return builder.setContentTitle("Donut DJ Pro radio")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(Notification.Action.Builder(null, "Go off air", stop).build())
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
