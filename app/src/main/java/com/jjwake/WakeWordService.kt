package com.jjwake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WakeWordService : Service(), WakeWordDetector.Listener {

    companion object {
        private const val TAG = "WakeWordService"
        private const val CHANNEL_ID = "jjwake_channel"
        private const val NOTIFICATION_ID = 1
        private const val RECORDING_NOTIFICATION_ID = 2

        const val ACTION_START = "com.jjwake.START"
        const val ACTION_STOP = "com.jjwake.STOP"

        const val BROADCAST_STATE = "com.jjwake.STATE_CHANGED"
        const val EXTRA_STATE = "state"
        const val STATE_LISTENING = "listening"
        const val STATE_RECORDING = "recording"
        const val STATE_SENDING = "sending"
        const val STATE_STOPPED = "stopped"
        const val STATE_ERROR = "error"
        const val EXTRA_MESSAGE = "message"
    }

    private lateinit var settings: SettingsManager
    private lateinit var detector: WakeWordDetector
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var isRecordingMessage = false

    override fun onCreate() {
        super.onCreate()
        settings = SettingsManager(this)
        detector = WakeWordDetector(this)
        detector.listener = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForeground(NOTIFICATION_ID, buildListeningNotification())
                acquireWakeLock()
                detector.threshold = settings.detectionThreshold
                detector.loadTemplates()
                detector.startListening()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        detector.stopListening()
        releaseWakeLock()
        scope.cancel()
        broadcastState(STATE_STOPPED)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // --- WakeWordDetector.Listener ---

    override fun onWakeWordDetected() {
        if (isRecordingMessage) return
        Log.d(TAG, "Wake word detected! Starting message recording.")
        broadcastState(STATE_RECORDING)
        updateNotification("Recording message...")
        recordAndSendMessage()
    }

    override fun onListeningStarted() {
        broadcastState(STATE_LISTENING)
    }

    override fun onListeningStopped() {
        broadcastState(STATE_STOPPED)
    }

    // --- Message recording & sending ---

    private fun recordAndSendMessage() {
        isRecordingMessage = true

        scope.launch {
            try {
                // Temporarily stop wake word detection to free the mic
                detector.stopListening()

                val wavFile = recordWavMessage(settings.recordingDurationSec)

                broadcastState(STATE_SENDING)
                updateNotification("Sending message...")

                val sender = TelegramSender(settings.telegramBotToken, settings.telegramChatId)
                val success = sender.sendAudioDocument(wavFile)

                if (success) {
                    Log.d(TAG, "Message sent successfully")
                    broadcastState(STATE_LISTENING, "Message sent!")
                } else {
                    Log.e(TAG, "Failed to send message")
                    broadcastState(STATE_ERROR, "Failed to send message")
                }

                // Clean up temp file
                wavFile.delete()
            } catch (e: Exception) {
                Log.e(TAG, "Error in record/send flow", e)
                broadcastState(STATE_ERROR, e.message ?: "Unknown error")
            } finally {
                isRecordingMessage = false
                updateNotification("Listening for wake word...")
                // Restart wake word detection
                detector.loadTemplates()
                detector.startListening()
            }
        }
    }

    private fun recordWavMessage(durationSec: Int): File {
        val numSamples = WakeWordDetector.SAMPLE_RATE * durationSec
        val bufferSize = maxOf(
            AudioRecord.getMinBufferSize(
                WakeWordDetector.SAMPLE_RATE,
                WakeWordDetector.CHANNEL,
                WakeWordDetector.ENCODING
            ),
            8192
        )

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            WakeWordDetector.SAMPLE_RATE,
            WakeWordDetector.CHANNEL,
            WakeWordDetector.ENCODING,
            bufferSize
        )

        val wavFile = File(cacheDir, "message_${System.currentTimeMillis()}.wav")
        val fos = FileOutputStream(wavFile)

        // Write WAV header placeholder
        val header = ByteArray(44)
        fos.write(header)

        recorder.startRecording()

        val readBuf = ShortArray(1024)
        var totalSamples = 0
        val byteBuffer = ByteBuffer.allocate(readBuf.size * 2).order(ByteOrder.LITTLE_ENDIAN)

        while (totalSamples < numSamples) {
            val toRead = minOf(readBuf.size, numSamples - totalSamples)
            val read = recorder.read(readBuf, 0, toRead)
            if (read > 0) {
                byteBuffer.clear()
                for (i in 0 until read) byteBuffer.putShort(readBuf[i])
                fos.write(byteBuffer.array(), 0, read * 2)
                totalSamples += read
            }
        }

        recorder.stop()
        recorder.release()
        fos.close()

        // Write proper WAV header
        writeWavHeader(wavFile, totalSamples)

        return wavFile
    }

    private fun writeWavHeader(file: File, numSamples: Int) {
        val dataSize = numSamples * 2 // 16-bit mono
        val raf = RandomAccessFile(file, "rw")
        raf.seek(0)

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16) // subchunk size
        header.putShort(1) // PCM
        header.putShort(1) // mono
        header.putInt(WakeWordDetector.SAMPLE_RATE)
        header.putInt(WakeWordDetector.SAMPLE_RATE * 2) // byte rate
        header.putShort(2) // block align
        header.putShort(16) // bits per sample
        header.put("data".toByteArray())
        header.putInt(dataSize)

        raf.write(header.array())
        raf.close()
    }

    // --- Notifications ---

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "JJ Wake Listener",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Wake word detection service"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildListeningNotification(text: String = "Listening for wake word..."): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, WakeWordService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("JJ Wake")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null, "Stop", stopIntent
                ).build()
            )
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildListeningNotification(text))
    }

    // --- Broadcast ---

    private fun broadcastState(state: String, message: String? = null) {
        sendBroadcast(Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            message?.let { putExtra(EXTRA_MESSAGE, it) }
        })
    }

    // --- Wake lock ---

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jjwake:listener")
        wakeLock?.acquire(4 * 60 * 60 * 1000L) // 4 hours max
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }
}
