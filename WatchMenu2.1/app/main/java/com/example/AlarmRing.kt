package com.example

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Vibrator
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Rings until Stop or Snooze. After 10 minutes with no answer it stops and leaves a "Missed alarm" notice. */
class AlarmRingService : Service() {
    companion object {
        const val EXTRA_TEXT = "text"
        const val ACTION_STOP = "com.example.alarm.STOP"
        const val ACTION_SNOOZE = "com.example.alarm.SNOOZE"
        private const val CHANNEL = "alarm_ringing"
        private const val NOTE = 6999
        private const val LIMIT = 10 * 60 * 1000L

        @Volatile var ringing = false
            private set
        var onStopped: (() -> Unit)? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private var wake: PowerManager.WakeLock? = null
    private var alarmId = -1
    private var text = ""

    private val giveUp = Runnable {
        Alarms.all(this).firstOrNull { it.id == alarmId }?.let { Alarms.missed(this, it) }
        stopSelf()
    }
    private val beep: Runnable = object : Runnable {
        override fun run() {
            tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 800)
            handler.postDelayed(this, 1500)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_SNOOZE -> {
                if (ringing) Alarms.snooze(this, alarmId)
                stopSelf()
            }
            else -> {
                alarmId = intent?.getIntExtra(Alarms.EXTRA_ID, -1) ?: -1
                text = intent?.getStringExtra(EXTRA_TEXT).orEmpty()
                show()
                silence()
                ring()
            }
        }
        return START_NOT_STICKY
    }

    private fun action(name: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, AlarmRingService::class.java).setAction(name),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun show() {
        val manager = getSystemService(NotificationManager::class.java)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Ringing alarm", NotificationManager.IMPORTANCE_HIGH)
            channel.setSound(null, null) // the service plays the sound itself
            manager.createNotificationChannel(channel)
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this).setPriority(Notification.PRIORITY_MAX)
        }
        val screen = PendingIntent.getActivity(
            this, 1, Intent(this, AlarmRingActivity::class.java).putExtra(EXTRA_TEXT, text)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val note = builder.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Alarm")
            .setContentText(text)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            .addAction(0, "Stop", action(ACTION_STOP, 2))
            .addAction(0, "Snooze 5 min", action(ACTION_SNOOZE, 3))
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTE, note)
    }

    private fun ring() {
        ringing = true
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "watchmenu:alarm").apply { acquire(LIMIT + 5_000L) }

        val audio = getSystemService(AudioManager::class.java)
        runCatching {
            if (audio.getStreamVolume(AudioManager.STREAM_ALARM) == 0) {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM) / 2, 0)
            }
        }
        val sounds = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE)
        player = sounds.firstNotNullOfOrNull { type ->
            val candidate = MediaPlayer()
            runCatching {
                candidate.setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                )
                candidate.setDataSource(this, RingtoneManager.getDefaultUri(type))
                candidate.isLooping = true
                candidate.prepare()
                candidate.start()
                candidate
            }.getOrElse { candidate.release(); null }
        }
        // No readable ringtone: beep instead of ringing silently.
        if (player == null) {
            tone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 100) }.getOrNull()
            beep.run()
        }
        @Suppress("DEPRECATION")
        runCatching {
            getSystemService(Vibrator::class.java).vibrate(
                longArrayOf(0, 700, 700), 0,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
            )
        }
        handler.postDelayed(giveUp, LIMIT)
    }

    private fun silence() {
        handler.removeCallbacks(giveUp)
        handler.removeCallbacks(beep)
        runCatching { player?.stop() }
        player?.release()
        player = null
        tone?.release()
        tone = null
        getSystemService(Vibrator::class.java).cancel()
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    override fun onDestroy() {
        silence()
        ringing = false
        onStopped?.invoke()
        super.onDestroy()
    }
}

/** Full-screen Stop / Snooze, shown over the lock screen. */
class AlarmRingActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            setBackgroundColor(0xFF000000.toInt())
        }
        layout.addView(TextView(this).apply {
            text = intent.getStringExtra(AlarmRingService.EXTRA_TEXT)
            textSize = 48f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
        })
        fun button(label: String, action: String) = layout.addView(Button(this).apply {
            text = label
            textSize = 24f
            minHeight = 220
            setOnClickListener {
                startService(Intent(context, AlarmRingService::class.java).setAction(action))
                finish()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 48 })
        button("Stop", AlarmRingService.ACTION_STOP)
        button("Snooze 5 min", AlarmRingService.ACTION_SNOOZE)
        setContentView(layout)
    }

    override fun onResume() {
        super.onResume()
        AlarmRingService.onStopped = { finish() }
        if (!AlarmRingService.ringing) finish()
    }

    override fun onDestroy() {
        AlarmRingService.onStopped = null
        super.onDestroy()
    }
}
