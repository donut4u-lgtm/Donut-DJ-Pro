package com.donut4u.djpro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.AudioPlaybackCaptureConfiguration
import android.os.Build
import android.os.IBinder
import android.provider.MediaStore
import android.content.pm.ServiceInfo
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MixRecordingService : Service() {
    companion object {
        const val ACTION_START = "com.donut4u.djpro.RECORD_START"
        const val ACTION_STOP = "com.donut4u.djpro.RECORD_STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val CHANNEL_ID = "donut_dj_mix_recording"
        private const val NOTIFICATION_ID = 7401
        private const val SAMPLE_RATE = 48000
        private const val CHANNELS = 2
        private const val BITS = 16
        /** True while a mix is being recorded. */
        @Volatile var active = false
            private set
    }

    @Volatile private var running = false
    private var recorder: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var worker: Thread? = null
    private var outputFile: File? = null
    @Volatile private var failure: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> beginCapture(intent)
            ACTION_STOP -> finishCapture()
        }
        return START_NOT_STICKY
    }

    private fun beginCapture(intent: Intent) {
        if (running) return
        createNotificationChannel()
        val notification = buildNotification("Recording the live DJ mix")
        if (Build.VERSION.SDK_INT >= 29) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            // Lets the mic keep working if the app is in the background.
            if (Build.VERSION.SDK_INT >= 30) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIFICATION_ID, notification, types)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        try {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val resultData = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            } ?: throw IllegalStateException("Missing screen-capture permission data")
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            val config = AudioPlaybackCaptureConfiguration.Builder(projection!!)
                .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .addMatchingUid(android.os.Process.myUid())
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) throw IllegalStateException("This device does not support stereo audio capture")
            recorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer * 2, SAMPLE_RATE / 2))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (recorder?.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("Audio capture could not initialize")
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            outputFile = File(cacheDir, "DonutDJPro_$stamp.wav")
            val file = outputFile!!
            FileOutputStream(file).use { it.write(ByteArray(44)) }
            running = true
            active = true
            recorder!!.startRecording()
            worker = thread(name = "DonutMixWavWriter") {
                val buffer = ByteArray(8192)
                var mic: AudioRecord? = null
                val voice = ShortArray(2048)
                try {
                    FileOutputStream(file, true).use { stream ->
                        while (running) {
                            val count = recorder?.read(buffer, 0, buffer.size) ?: 0
                            // Headphone split: record only the speaker (left) side.
                            if (CueRouting.split) {
                                var i = 0
                                while (i + 3 < count) {
                                    buffer[i + 2] = buffer[i]
                                    buffer[i + 3] = buffer[i + 1]
                                    i += 4
                                }
                            }
                            // Voice over: record the microphone while TALK is on.
                            if (BroadcastService.micOn && mic == null) {
                                mic = openMic()
                            } else if (!BroadcastService.micOn && mic != null) {
                                closeMic(mic)
                                mic = null
                            }
                            val input = mic
                            if (input != null && count > 0) {
                                val spoken = input.read(voice, 0, count / 4, AudioRecord.READ_NON_BLOCKING)
                                var frame = 0
                                while (frame < spoken && frame * 4 + 3 < count) {
                                    val talk = voice[frame] * BroadcastService.micGain
                                    for (side in 0..1) {
                                        val at = frame * 4 + side * 2
                                        val music = ((buffer[at].toInt() and 0xFF) or (buffer[at + 1].toInt() shl 8)).toShort()
                                        val mixed = (music + talk).toInt().coerceIn(-32768, 32767)
                                        buffer[at] = mixed.toByte()
                                        buffer[at + 1] = (mixed shr 8).toByte()
                                    }
                                    frame++
                                }
                            }
                            if (count > 0) stream.write(buffer, 0, count)
                            else if (count < 0 && running) throw IllegalStateException("Audio capture read failed: $count")
                        }
                    }
                    writeWavHeader(file)
                    exportToMusic(file)
                } catch (e: Exception) {
                    failure = e.message ?: "Recording failed"
                } finally {
                    mic?.let { closeMic(it) }
                    BroadcastService.micOn = false
                    stopCaptureResources()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    val resultMessage = failure?.let { "WAV export failed: $it" }
                        ?: "Mix saved to Music/Donut DJ Pro"
                    showResultNotification(resultMessage)
                    stopSelf()
                }
            }
        } catch (e: Exception) {
            failure = e.message ?: "Could not start recording"
            stopCaptureResources()
            stopForeground(STOP_FOREGROUND_REMOVE)
            showResultNotification("Recording could not start: ${failure}")
            stopSelf()
        }
    }

    private fun openMic(): AudioRecord? = try {
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(android.media.MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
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

    private fun finishCapture() {
        if (!running) {
            stopSelf()
            return
        }
        running = false
        try { recorder?.stop() } catch (_: Exception) {}
    }

    private fun writeWavHeader(file: File) {
        val dataSize = (file.length() - 44).coerceAtLeast(0L)
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.writeBytes("RIFF")
            writeIntLE(raf, (36L + dataSize).coerceAtMost(0xffffffffL).toInt())
            raf.writeBytes("WAVE")
            raf.writeBytes("fmt ")
            writeIntLE(raf, 16)
            writeShortLE(raf, 1)
            writeShortLE(raf, CHANNELS)
            writeIntLE(raf, SAMPLE_RATE)
            writeIntLE(raf, SAMPLE_RATE * CHANNELS * BITS / 8)
            writeShortLE(raf, CHANNELS * BITS / 8)
            writeShortLE(raf, BITS)
            raf.writeBytes("data")
            writeIntLE(raf, dataSize.coerceAtMost(0xffffffffL).toInt())
        }
    }

    private fun writeIntLE(raf: RandomAccessFile, value: Int) {
        raf.write(value and 0xff); raf.write((value ushr 8) and 0xff)
        raf.write((value ushr 16) and 0xff); raf.write((value ushr 24) and 0xff)
    }

    private fun writeShortLE(raf: RandomAccessFile, value: Int) {
        raf.write(value and 0xff); raf.write((value ushr 8) and 0xff)
    }

    private fun exportToMusic(file: File) {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/Donut DJ Pro")
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
        }
        val uri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create WAV in Music/Donut DJ Pro")
        var exported = false
        try {
            contentResolver.openOutputStream(uri, "w")?.use { output ->
                FileInputStream(file).use { input -> input.copyTo(output) }
            } ?: throw IllegalStateException("Could not write exported WAV")
            exported = true
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        } finally {
            if (exported) file.delete()
        }
    }

    private fun stopCaptureResources() {
        running = false
        active = false
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
    }

    private fun showResultNotification(message: String) {
        val notification = buildResultNotification(message)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    private fun buildResultNotification(message: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setContentTitle("Donut DJ Pro • Recording")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "DJ mix recording", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val stopIntent = Intent(this, MixRecordingService::class.java).setAction(ACTION_STOP)
        val pending = PendingIntent.getService(this, 7402, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setContentTitle("Donut DJ Pro")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(Notification.Action.Builder(null, "Stop recording", pending).build())
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        // The capture worker owns finalization and resource release. Releasing the
        // recorder here can race its last read and interrupt WAV export.
        finishCapture()
        super.onDestroy()
    }
}
