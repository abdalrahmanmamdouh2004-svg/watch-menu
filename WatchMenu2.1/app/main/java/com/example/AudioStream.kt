package com.example

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Music on the watch's speaker. Three quick presses of the speaker button on the watch send `e 1` (see WatchApp);
 * this asks Android for permission to capture what the phone plays, then streams it to the watch as 8 kHz mono
 * IMA ADPCM (`o` open, `d` blocks, `c` stop; the format is at the top of the watch app's model.rs).
 *
 * Some music apps do not allow their sound to be captured (Android gives silence for them).
 */
/**
 * Link measurements for the watch speaker (step 4). Every 5 s while streaming, one line goes to AppLogger:
 * how many sound blocks were made, sent (acknowledged by the watch) and dropped, the speed reached against the speed
 * the sound needs (about 4.1 KB/s), the round trip of one block, and how much is waiting on the phone.
 * Read it in the app's log after a test: "sent" below "made" means the link is the limit.
 */
object AudioStreamStats {
    private var startMs = 0L
    private var lastReportMs = 0L
    private var made = 0
    private var dropped = 0
    private var sent = 0
    private var bytes = 0L
    private var rttSum = 0L
    private var rttMax = 0L
    private var totalMade = 0
    private var totalSent = 0
    private var totalDropped = 0
    private var totalBytes = 0L
    private var peakBacklog = 0

    @Synchronized fun reset() {
        startMs = System.currentTimeMillis(); lastReportMs = startMs
        made = 0; dropped = 0; sent = 0; bytes = 0; rttSum = 0; rttMax = 0
        totalMade = 0; totalSent = 0; totalDropped = 0; totalBytes = 0; peakBacklog = 0
    }

    @Synchronized fun onMade(backlog: Int) {
        made++; totalMade++
        if (backlog > peakBacklog) peakBacklog = backlog
        maybeReport(backlog)
    }

    @Synchronized fun onDropped() { dropped++; totalDropped++ }

    /** One block was acknowledged; [rttMs] is how long the watch took to answer it. */
    @Synchronized fun onSent(rttMs: Long, size: Int) {
        sent++; totalSent++; bytes += size; totalBytes += size
        rttSum += rttMs
        if (rttMs > rttMax) rttMax = rttMs
    }

    private fun maybeReport(backlog: Int) {
        val now = System.currentTimeMillis()
        val span = now - lastReportMs
        if (span < 5_000L) return
        val kbs = bytes * 1000.0 / span / 1024.0
        val avg = if (sent > 0) rttSum / sent else 0
        AppLogger.log(
            "AudioLink",
            "5 s: made $made, sent $sent, dropped $dropped | %.2f KB/s (needs ~4.1) | rtt avg $avg ms, max $rttMax ms | waiting $backlog (peak $peakBacklog)".format(kbs)
        )
        lastReportMs = now
        made = 0; dropped = 0; sent = 0; bytes = 0; rttSum = 0; rttMax = 0
    }

    @Synchronized fun finish() {
        val secs = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(1.0)
        if (totalMade == 0) return
        AppLogger.log(
            "AudioLink",
            "total %.0f s: made $totalMade, sent $totalSent, dropped $totalDropped (%d%%) | average %.2f KB/s".format(
                secs, totalDropped * 100 / totalMade, totalBytes / secs / 1024.0
            )
        )
    }
}

object AudioStream {
    private val main = Handler(Looper.getMainLooper())

    /** The watch's volume, 0..100, while the sound streams (the phone itself is silent then). */
    @Volatile var level = 50

    val streaming: Boolean get() = AudioStreamService.instance != null

    private var savedVolume = -1

    /** The phone goes silent for the stream (what it captures is not changed by its volume); its volume comes back after. */
    fun silencePhone(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val now = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (now > 0 || savedVolume < 0) savedVolume = now
            level = (savedVolume * 100 / max).coerceIn(5, 100)
            ctx.getSharedPreferences("watch_app", Context.MODE_PRIVATE).edit().putInt("speaker_saved_volume", savedVolume).apply()
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        } catch (e: Exception) {
            AppLogger.logError("AudioStream", "silence the phone", e)
        }
    }

    fun restorePhone(ctx: Context) {
        try {
            val sp = ctx.getSharedPreferences("watch_app", Context.MODE_PRIVATE)
            val v = if (savedVolume >= 0) savedVolume else sp.getInt("speaker_saved_volume", -1)
            if (v >= 0) {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
            }
            savedVolume = -1
            sp.edit().remove("speaker_saved_volume").apply()
        } catch (e: Exception) {
            AppLogger.logError("AudioStream", "restore the phone's volume", e)
        }
    }

    /** The watch pressed the speaker button three times. */
    fun onWatch(ctx: Context, on: Boolean) {
        if (on) request(ctx.applicationContext) else stop()
    }

    private fun request(ctx: Context) {
        if (AudioStreamService.instance != null) return // already streaming
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return fail("Android 10 or newer is needed")
        if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return fail("microphone permission is not granted (the Permissions screen)")
        }
        try {
            ctx.startActivity(Intent(ctx, AudioCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            AppLogger.logError("AudioStream", "start the permission screen", e)
            fail("could not open the permission screen (turn on Display over other apps)")
        }
    }

    /** The watch asked to stop, or the watch app closed. */
    fun stop() {
        AudioStreamService.instance?.shutdown()
    }

    /** It could not start: the watch stops waiting. */
    fun fail(why: String) {
        AppLogger.log("AudioStream", "not started: $why")
        main.post { WatchApp.audioClose() }
    }
}

/** A see-through screen that asks for the permission to capture the phone's sound, then starts the service. */
class AudioCaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val intent = if (Build.VERSION.SDK_INT >= 34) {
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                mpm.createScreenCaptureIntent()
            }
            startActivityForResult(intent, 1)
        } catch (e: Exception) {
            AppLogger.logError("AudioStream", "permission screen", e)
            AudioStream.fail("the capture permission screen would not open")
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && data != null) {
            val i = Intent(this, AudioStreamService::class.java).putExtra("code", resultCode).putExtra("data", data)
            try {
                ContextCompat.startForegroundService(this, i)
            } catch (e: Exception) {
                AppLogger.logError("AudioStream", "start the service", e)
                AudioStream.fail("the service would not start")
            }
        } else {
            AudioStream.fail("permission refused")
        }
        finish()
    }
}

/** Captures what the phone plays and sends it to the watch while it runs (a foreground service, as Android requires). */
class AudioStreamService : Service() {
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            AudioStream.fail("no permission result")
            stopSelf()
            return START_NOT_STICKY
        }
        // Android 14 wants the foreground service up before the projection is made
        startAsForeground()
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(code, data) ?: throw IllegalStateException("no projection")
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { shutdown() }
            }, Handler(Looper.getMainLooper()))
            projection = p
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(IN_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val min = AudioRecord.getMinBufferSize(IN_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setAudioPlaybackCaptureConfig(cfg)
                .setBufferSizeInBytes(maxOf(min * 2, IN_RATE * 4 / 5))
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("capture did not start")
            record = rec
            AudioStream.silencePhone(this)
        } catch (e: Exception) {
            AppLogger.logError("AudioStream", "capture", e)
            AudioStream.fail("capture did not start")
            shutdown()
            return START_NOT_STICKY
        }
        instance = this
        running = true
        worker = Thread({ capture() }, "AudioStream").also { it.start() }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Watch speaker", NotificationManager.IMPORTANCE_LOW))
        }
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        builder.setSmallIcon(android.R.drawable.ic_media_play)
        builder.setContentTitle("Music on the watch's speaker")
        builder.setContentText("Press the speaker button three times on the watch to stop")
        builder.setOngoing(true)
        val n = builder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTE_ID, n)
        }
    }

    private fun capture() {
        val rec = record ?: return
        val feed = SpeakerFeed()
        val buf = ShortArray(FRAMES * 2)
        try {
            rec.startRecording()
            WatchApp.audioOpen()
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                // the watch's volume (its crown), squared so the steps sound even
                val f = AudioStream.level / 100f
                feed.gain = (f * f * GAIN_AT_FULL).coerceAtMost(GAIN_MAX)
                feed.process(buf, n / 2)
            }
        } catch (e: Exception) {
            AppLogger.logError("AudioStream", "capture loop", e)
        } finally {
            shutdown()
        }
    }

    /** Ends the stream (also from the watch's request); the watch is told. */
    fun shutdown() {
        val wasRunning = running
        running = false
        if (instance === this) instance = null
        try { record?.stop() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        record = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        if (wasRunning) {
            AudioStream.restorePhone(this)
            WatchApp.audioClose()
        }
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        if (instance === this) shutdown()
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: AudioStreamService? = null
        private const val CHANNEL = "watch_speaker"
        private const val NOTE_ID = 7421
        private const val IN_RATE = 48_000
        private const val FRAMES = 1920 // 40 ms of stereo
        /** how loud the watch plays at the phone's full volume (the speaker is small and clips above half scale) */
        private const val GAIN_AT_FULL = 3f
        private const val GAIN_MAX = 3f
    }
}

/**
 * 48 kHz stereo from the capture to 8 kHz mono ADPCM blocks for the watch: low-pass and take every 6th sample, cut what
 * is too low for the watch's speaker (it only shakes), limit the level (above half scale its amplifier cuts the sound),
 * encode.
 */
private class SpeakerFeed {
    @Volatile var gain = 1f

    private val taps = 48
    private val h = FloatArray(taps)
    private var carry = FloatArray(0)
    private var hpX = 0f
    private var hpY = 0f
    private var staged = ShortArray(SAMPLES)
    private var staging = 0
    private var seq = 0
    private val enc = ImaEncoder()

    init {
        val wc = 2.0 * PI * CUTOFF / IN
        var sum = 0.0
        for (n in 0 until taps) {
            val m = n - (taps - 1) / 2.0
            val sinc = if (m == 0.0) wc / PI else sin(wc * m) / (PI * m)
            val win = 0.54 - 0.46 * kotlin.math.cos(2.0 * PI * n / (taps - 1))
            h[n] = (sinc * win).toFloat()
            sum += h[n]
        }
        for (n in 0 until taps) h[n] = (h[n] / sum).toFloat()
    }

    /** [frames] stereo frames in [pcm]. */
    fun process(pcm: ShortArray, frames: Int) {
        val all = FloatArray(carry.size + frames)
        System.arraycopy(carry, 0, all, 0, carry.size)
        for (i in 0 until frames) all[carry.size + i] = (pcm[2 * i] + pcm[2 * i + 1]) * 0.5f
        var pos = 0
        while (pos + taps <= all.size) {
            var acc = 0f
            for (k in 0 until taps) acc += all[pos + k] * h[k]
            pos += DECIMATE
            push(acc)
        }
        carry = all.copyOfRange(pos, all.size)
    }

    private fun push(x: Float) {
        // one-pole high-pass at about 220 Hz
        hpY = HP * (hpY + x - hpX)
        hpX = x
        val y = CEIL * tanh(hpY * gain / CEIL)
        staged[staging++] = y.toInt().coerceIn(-32768, 32767).toShort()
        if (staging == SAMPLES) {
            val msg = ByteArray(3 + 3 + SAMPLES / 2)
            msg[0] = 'd'.code.toByte()
            msg[1] = seq.toByte()
            msg[2] = (seq shr 8).toByte()
            seq = (seq + 1) and 0xFFFF
            enc.encodeBlock(staged, SAMPLES, msg, 3)
            staging = 0
            WatchApp.audioBlock(msg)
        }
    }

    companion object {
        private const val IN = 48_000.0
        private const val DECIMATE = 6 // 48 kHz -> 8 kHz
        private const val CUTOFF = 3_600.0
        /** 244 samples (30.5 ms): 3 + 122 code bytes, with the 3-byte message header the watch's 128 */
        private const val SAMPLES = 244
        private const val CEIL = 16_000f
        private val HP = (1.0 / (1.0 + 2.0 * PI * 220.0 / 8_000.0)).toFloat()
    }
}

/** IMA ADPCM encoder, the same as the watch app's adpcm.rs (a block = the state before it, then the codes). */
private class ImaEncoder {
    private var predictor = 0
    private var index = 0

    private fun encode(sample: Int): Int {
        val step = STEPS[index]
        var diff = sample - predictor
        var code = 0
        if (diff < 0) { code = 8; diff = -diff }
        var s = step
        for (bit in intArrayOf(4, 2, 1)) {
            if (diff >= s) { code = code or bit; diff -= s }
            s = s shr 1
        }
        var d = step shr 3
        if (code and 4 != 0) d += step
        if (code and 2 != 0) d += step shr 1
        if (code and 1 != 0) d += step shr 2
        predictor = (predictor + if (code and 8 != 0) -d else d).coerceIn(-32768, 32767)
        index = (index + INDEX[code and 7]).coerceIn(0, 88)
        return code
    }

    /** [count] samples (even) as one block at [out] + [at]: predictor i16 LE, index, then two codes a byte. */
    fun encodeBlock(samples: ShortArray, count: Int, out: ByteArray, at: Int) {
        out[at] = predictor.toByte()
        out[at + 1] = (predictor shr 8).toByte()
        out[at + 2] = index.toByte()
        var o = at + 3
        var i = 0
        while (i + 1 < count) {
            out[o++] = (encode(samples[i].toInt()) or (encode(samples[i + 1].toInt()) shl 4)).toByte()
            i += 2
        }
    }

    companion object {
        private val STEPS = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97,
            107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
            5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
            27086, 29794, 32767,
        )
        private val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
    }
}
