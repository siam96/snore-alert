package com.siam.snorealert

import android.annotation.SuppressLint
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
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import com.google.mediapipe.tasks.audio.audioclassifier.AudioClassifier
import com.google.mediapipe.tasks.audio.core.RunningMode
import com.google.mediapipe.tasks.components.containers.AudioData
import com.google.mediapipe.tasks.core.BaseOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

class SnoreService : Service() {

    companion object {
        const val ACTION_STOP = "stop"
        const val PREFS = "snore"

        @Volatile var running = false
        @Volatile var level = 0      // loudness right now, 0-90
        @Volatile var peak = 0       // loudest in the last 8 seconds
        @Volatile var status = "বন্ধ আছে"

        private const val RATE = 16000
        private const val WINDOW = 15600   // YAMNet input: 0.975 s
        private const val HOP = 8000       // 0.5 s
        private const val COUNT_WINDOW_MS = 15_000L
        private const val MIN_GAP_MS = 2_000L
        private const val ESCALATE_MS = 10_000L

        /** Full-strength vibration for about [seconds] seconds. */
        fun vibrate(context: Context, seconds: Int) {
            val timings = LongArray(seconds * 2) { if (it % 2 == 0) 850L else 150L }
            val strengths = IntArray(seconds * 2) { if (it % 2 == 0) 255 else 0 }
            val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
                .vibrate(VibrationEffect.createWaveform(timings, strengths, -1), attributes)
        }
    }

    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var player: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var active = false
    @Volatile private var muteUntil = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY

        startInForeground()
        active = true
        running = true
        status = "শুনছি..."

        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "snorealert:listen")
            .apply { acquire(12 * 60 * 60 * 1000L) }

        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("log", "").apply()
        worker = thread { listen() }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("listen", "Listening", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, "listen")
            .setContentTitle("Snore Alert")
            .setContentText("নাক ডাকার শব্দ শোনা হচ্ছে")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, notification)
        }
    }

    @SuppressLint("MissingPermission")
    private fun listen() {
        var classifier: AudioClassifier? = null
        var record: AudioRecord? = null
        try {
            classifier = AudioClassifier.createFromOptions(
                this,
                AudioClassifier.AudioClassifierOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetPath("yamnet.tflite").build())
                    .setRunningMode(RunningMode.AUDIO_CLIPS)
                    .setCategoryAllowlist(listOf("Snoring"))
                    .build()
            )
            val format = AudioData.AudioDataFormat.builder()
                .setNumOfChannels(1)
                .setSampleRate(RATE.toFloat())
                .build()
            val audio = AudioData.create(format, WINDOW)

            val minBuffer = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            record = AudioRecord(
                MediaRecorder.AudioSource.MIC, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, WINDOW * 2)
            )
            check(record.state == AudioRecord.STATE_INITIALIZED) { "mic not available" }
            record.startRecording()

            val window = ShortArray(WINDOW)
            val chunk = ShortArray(HOP)
            val events = ArrayDeque<Long>()
            var wasSnoring = false
            val recent = ArrayDeque<Int>()
            var lastEvent = 0L
            var alertAt = 0L

            while (active) {
                var read = 0
                while (read < HOP && active) {
                    val n = record.read(chunk, read, HOP - read)
                    check(n >= 0) { "mic read error $n" }
                    read += n
                }
                System.arraycopy(window, HOP, window, 0, WINDOW - HOP)
                System.arraycopy(chunk, 0, window, WINDOW - HOP, HOP)

                val now = SystemClock.elapsedRealtime()
                // Ignore our own vibration and ringtone
                if (now < muteUntil) {
                    wasSnoring = false
                    continue
                }

                // Loudness: the strongest 0.1 s part of the newest sound
                var loudest = 0.0
                for (start in 0..HOP - 1600 step 1600) {
                    var sum = 0.0
                    for (i in start until start + 1600) sum += chunk[i].toDouble() * chunk[i]
                    loudest = maxOf(loudest, sqrt(sum / 1600))
                }
                level = (20 * log10(maxOf(loudest, 1.0) / 32768) + 90).toInt().coerceIn(0, 90)
                recent.addLast(level)
                if (recent.size > 16) recent.removeFirst()
                peak = recent.max()

                audio.load(FloatArray(WINDOW) { window[it] / 32768f })
                val score = classifier.classify(audio)
                    .classificationResults().firstOrNull()
                    ?.classifications()?.firstOrNull()
                    ?.categories()?.firstOrNull()
                    ?.score() ?: 0f

                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val threshold = when (prefs.getInt("sensitivity", 1)) {
                    0 -> 0.5f
                    2 -> 0.15f
                    else -> 0.3f
                }
                // Quiet breathing is ignored: the sound must also be loud enough.
                // The model looks at about 1 s, so check the last two loudness values.
                val loud = recent.takeLast(2).max() >= prefs.getInt("loudness", 50)
                val snoring = score >= threshold && loud

                if (snoring && !wasSnoring && now - lastEvent >= MIN_GAP_MS) {
                    lastEvent = now
                    events.addLast(now)
                    logSnore()
                    val needed = prefs.getInt("count", 2)
                    // A larger count needs a longer time span (about 6 s per snore)
                    val countWindow = maxOf(COUNT_WINDOW_MS, needed * 6000L)
                    while (events.isNotEmpty() && now - events.first() > countWindow) {
                        events.removeFirst()
                    }
                    if (events.size >= needed) {
                        // Still snoring soon after the last alert: make it stronger
                        val strong = alertAt != 0L && now - alertAt < ESCALATE_MS + countWindow
                        alert(strong, prefs.getBoolean("ringtone", false))
                        alertAt = now
                        events.clear()
                    }
                }
                wasSnoring = snoring
            }
        } catch (e: Exception) {
            status = "সমস্যা: ${e.message}"
            handler.post { stopSelf() }
        } finally {
            record?.release()
            classifier?.close()
        }
    }

    private fun logSnore() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val time = SimpleDateFormat("hh:mm:ss a", Locale.US).format(Date())
        val old = prefs.getString("log", "") ?: ""
        prefs.edit().putString("log", old + time + "\n").apply()
    }

    private fun alert(strong: Boolean, useRingtone: Boolean) {
        val chosen = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("seconds", 5)
        val seconds = if (strong) chosen * 2 else chosen
        val duration = seconds * 1000L
        muteUntil = SystemClock.elapsedRealtime() + duration + 1500L

        vibrate(this, seconds)
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()

        if (strong && useRingtone) handler.post { playRingtone(attributes, duration) }
    }

    private fun playRingtone(attributes: AudioAttributes, duration: Long) {
        stopRingtone()
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val p = MediaPlayer()
            player = p
            p.setAudioAttributes(attributes)
            p.setDataSource(this, uri)
            p.isLooping = true
            p.prepare()
            p.setVolume(0.1f, 0.1f)
            p.start()
            // Ramp the volume up gently
            for (step in 1..6) {
                val volume = 0.1f + step * 0.15f
                handler.postDelayed({ player?.setVolume(volume, volume) }, step * duration / 7)
            }
            handler.postDelayed({ stopRingtone() }, duration)
        } catch (e: Exception) {
            stopRingtone()
        }
    }

    private fun stopRingtone() {
        player?.release()
        player = null
    }

    override fun onDestroy() {
        active = false
        running = false
        level = 0
        peak = 0
        if (!status.startsWith("সমস্যা")) status = "বন্ধ আছে"
        worker?.join(1500)
        handler.removeCallbacksAndMessages(null)
        stopRingtone()
        getSystemService(Vibrator::class.java).cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
