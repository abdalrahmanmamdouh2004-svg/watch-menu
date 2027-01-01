package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Dictation for Watch Replies, with the WATCH's microphone.
 * The watch records, compresses (IMA ADPCM, 8 kHz) and sends `r1a` messages; this service decodes them (Adpcm.kt) into
 * a pipe that Android's SpeechRecognizer reads as its audio source (Android 13+), so the phone's own microphone is not
 * used. The first `r1m` from the watch starts a session, the second (sent after its last audio) ends it.
 * The service is promoted while HomeActivity is visible, then stays ready in the background.
 */
class PhoneDictationService : Service() {
    companion object {
        // Shared with MediaMenuService: same channel and id, so the phone shows ONE quiet "Watch Menu" notice.
        private const val CHANNEL_ID = "watch_menu_quiet"
        private const val NOTIFICATION_ID = 2001
        private const val ACTION_READY = "com.example.watchreplies.voice.READY"
            @Volatile private var active: PhoneDictationService? = null

        fun ensureReady(context: Context) {
            val intent = Intent(context, PhoneDictationService::class.java).setAction(ACTION_READY)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                AppLogger.logError("VoiceDictation", "start foreground microphone service", e)
            }
        }

        /** One `r1a` message from the watch: its number and one ADPCM block. */
        fun audio(seq: Int, block: ByteArray) {
            val service = active ?: return
            // same looper as toggle(): the start message always comes before its audio
            Handler(Looper.getMainLooper()).post { service.onAudio(seq, block) }
        }

        /** The service is pre-started from HomeActivity; no background service launch is attempted here. */
        fun toggle(languageTag: String, context: Context? = null) {
            val service = active
            if (service == null && context != null &&
                ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                // first use of the watch microphone: ask for the permission now, not at the first start of the app
                try {
                    context.startActivity(
                        Intent(context, HomeActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            .putExtra(HomeActivity.EXTRA_ASK_MIC, true)
                    )
                } catch (e: Exception) {
                    AppLogger.logError("VoiceDictation", "ask for the microphone", e)
                }
                Replies.voiceStatus(2)
            } else if (service == null) {
                AppLogger.log("VoiceDictation", "Service is not ready; reopen Watch Menu once on the phone")
                Replies.voiceStatus(2)
            } else {
                android.os.Handler(service.mainLooper).post { service.toggleFromWatch(languageTag) }
            }
        }
    }

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var stopRequested = false

    // ---- the audio from the watch ----
    private val main = Handler(Looper.getMainLooper())
    private var pipeOut: OutputStream? = null
    private var pipeIn: ParcelFileDescriptor? = null
    private var writer: ExecutorService? = null
    private var decoder = Adpcm()
    private var lastSeq = -1
    private var lastAudioAt = 0L
    private var finishing = false
    private var endedAt = 0L
    private var rmsMax = -100f
    private var blocksIn = 0
    private var bytesOut = 0L
    /** Audio test: what the watch sent is kept (not recognized), saved as watch_test.wav and played on the phone. */
    private var test: ByteArrayOutputStream? = null
    /** Offline English recognizer (VoskEngine) for this session, null when Google's is used. */
    private var vosk: OfflineSession? = null
    /** Ends an offline dictation when the user stops talking (Google's recognizer does that by itself). Null: off. */
    private var silence: SilenceDetector? = null
    /** The last live words sent to the watch (so the same words are not sent twice). */
    private var lastLive = ""

    /** Google's segmented session: the phrases it has already finished. */
    private val segments = StringBuilder()

    private fun joined(next: String) = "$segments $next".trim()

    private fun deliver(spoken: String) {
        endSession()
        stopRequested = false
        AppLogger.log("VoiceDictation", "recognizer result: ${spoken.length} chars")
        updateNotification("Ready — tap the microphone on Watch Replies")
        Replies.voiceStatus(0)
        if (spoken.isNotBlank()) Replies.voiceText(spoken) // nothing recognized: no note in the text box
    }

    /** Live words while the person still talks: they appear in the watch's text box and are replaced by the final text. */
    private fun liveWords(text: String) {
        val t = text.trim()
        if (!listening || finishing || t.isEmpty() || t == lastLive) return
        lastLive = t
        Replies.voiceText(t, partial = true)
    }

    /** No audio for this long while the watch should be sending: it is gone (out of range, app closed). */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!listening) return
            if (!finishing && SystemClock.elapsedRealtime() - lastAudioAt > 4000L) finishAudio()
            main.postDelayed(this, 1000L)
        }
    }
    /** After the audio ended the recognizer should answer soon; if not, ask it to, then give up. */
    private val resultTimeout = Runnable {
        if (!listening) return@Runnable
        try { recognizer?.stopListening() } catch (_: Exception) { }
        main.postDelayed(giveUp, 4000L)
    }
    private val giveUp = Runnable {
        if (!listening) return@Runnable
        try { recognizer?.cancel() } catch (_: Exception) { }
        deliver(segments.toString()) // what was finished, if anything
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            updateNotification("Listening to the watch microphone…")
        }
        override fun onBeginningOfSpeech() { AppLogger.log("VoiceDictation", "recognizer heard speech begin") }
        override fun onRmsChanged(rmsdB: Float) {
            if (rmsdB > rmsMax) rmsMax = rmsdB
        }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() { AppLogger.log("VoiceDictation", "recognizer: end of speech (loudest ${"%.1f".format(rmsMax)} dB)") }
        override fun onPartialResults(partialResults: Bundle?) {
            val words = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (words.isNotBlank()) liveWords(joined(words))
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        // a recognizer that takes the segmented request hands over each phrase at a pause, then ends the session
        override fun onSegmentResults(segmentResults: Bundle) {
            if (!listening) return
            val phrase = segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (phrase.isEmpty()) return
            if (segments.isNotEmpty()) segments.append(' ')
            segments.append(phrase)
            liveWords(segments.toString())
        }

        override fun onEndOfSegmentedSession() {
            if (listening) deliver(segments.toString())
        }

        // a recognizer that ignores the request answers once, here
        override fun onResults(results: Bundle?) {
            val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            deliver(joined(spoken))
        }

        override fun onError(error: Int) {
            AppLogger.log("VoiceDictation", "recognizer error $error")
            if (segments.isNotEmpty()) { deliver(segments.toString()); return } // keep the phrases already heard
            val note = "[err $error, watch blocks $blocksIn, loud ${rmsMax.toInt()}dB]"
            endSession()
            stopRequested = false
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                Replies.voiceStatus(0) // nothing was said: the watch just stops listening
                return
            }
            Replies.voiceText(note) // shown in the watch's text box: tells what happened, delete it
            updateNotification("Voice input unavailable — check speech services or try again")
            Replies.voiceStatus(2)
            android.os.Handler(mainLooper).postDelayed({
                if (!listening) updateNotification("Ready — tap the microphone on Watch Replies")
            }, 3500L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        active = this
        createNotificationChannel()
        RepliesIgnoreConfig.loadKeyboards(this)
        listOf(RepliesIgnoreConfig.kb1, RepliesIgnoreConfig.kb2).forEach {
            VoskEngine.load(this, when (it) { 0 -> "en-US"; 1 -> "ar-EG"; 2 -> "hi-IN"; 4 -> "it-IT"; 5 -> "de-DE"; 6 -> "ru-RU"; else -> return@forEach })
        }
        promoteToForeground("Ready — tap the microphone on Watch Replies")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Toggle requests are delivered directly to the live service instance by Replies.
        return START_NOT_STICKY
    }

    private fun toggleFromWatch(languageTag: String) {
        if (listening) {
            finishAudio()
        } else if (SystemClock.elapsedRealtime() - endedAt < 1500L) {
            // the recognizer already answered (it ends on silence by itself) as the watch sent its stop: not a new start
            AppLogger.log("VoiceDictation", "stop after the end of the session ignored")
        } else {
            startDictation(languageTag)
        }
    }

    private fun startDictation(languageTag: String) {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            updateNotification("Open Watch Menu and allow microphone permission")
            Replies.voiceStatus(2)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateNotification("No speech recognition service is available")
            Replies.voiceStatus(2)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            // an audio source for the recognizer exists from Android 13
            AppLogger.log("VoiceDictation", "Watch microphone dictation needs Android 13 or newer")
            Replies.voiceStatus(2)
            return
        }
        if (languageTag == "test") { startTest(); return }
        if (OfflineSessions.ready(this, languageTag)) { startVosk(languageTag); return }
        VoskEngine.load(this, languageTag) // this time Google; the next one can be offline
        var read: ParcelFileDescriptor? = null
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            val readFd = pipe[0]
            read = readFd
            pipeIn = readFd
            pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            writer = Executors.newSingleThreadExecutor()
            decoder = Adpcm()
            lastSeq = -1
            lastAudioAt = SystemClock.elapsedRealtime()
            finishing = false
            lastLive = ""
            // Google's recognizer cannot tell the end of the talk when the audio comes through a pipe: the phone listens
            // to the loudness itself (the same detector the offline engines use) and ends the dictation after a pause
            silence = if (VoiceOptions.autoStop(this)) SilenceDetector() else null
            rmsMax = -100f
            blocksIn = 0
            bytesOut = 0L
            AppLogger.log("VoiceDictation", "start $languageTag, Android ${Build.VERSION.SDK_INT}, recognizer ${SpeechRecognizer.isOnDeviceRecognitionAvailable(this)} on-device")
            val engine = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(recognitionListener)
                recognizer = it
            }
            stopRequested = false
            listening = true
            updateNotification("Listening to the watch microphone…")
            Replies.voiceStatus(1)
            WatchLink.setFastLink(true) // a short BLE interval: the audio is about 4 KB/s
            main.postDelayed(watchdog, 1000L)
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                // The watch keyboard selects English or Egyptian Arabic; do not use the phone's global locale.
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                putAudioSource(this, readFd)
            }
            engine.startListening(request)
            // NOT closed here: startListening hands the request to the recognizer a moment later, and a closed
            // descriptor then throws on the main thread. It is closed when the session ends (endSession).
        } catch (e: Exception) {
            endSession()
            stopRequested = false
            AppLogger.logError("VoiceDictation", "start speech recognition", e)
            updateNotification("Could not start speech recognition")
            Replies.voiceStatus(2)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun putAudioSource(intent: Intent, read: ParcelFileDescriptor) {
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
        intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
    }

    /** One block from the watch (main thread). Audio that arrives outside a session is dropped. */
    private fun onAudio(seq: Int, block: ByteArray) {
        if (!listening || finishing) return
        lastAudioAt = SystemClock.elapsedRealtime()
        blocksIn++
        if (blocksIn == 1 || blocksIn % 100 == 0) AppLogger.log("VoiceDictation", "watch audio: $blocksIn blocks, $bytesOut bytes to the recognizer")
        if (lastSeq >= 0) {
            // a lost message is silence of its own length, so the words keep their timing
            val missing = (seq - lastSeq - 1) and 0xFF
            if (missing in 1..8) repeat(missing) { write(ByteArray(Adpcm.SILENT_BLOCK_BYTES)) }
        }
        lastSeq = seq
        val pcm = decoder.decode(block, 0, block.size)
        if (pcm.isNotEmpty()) {
            write(pcm)
            if (silence?.feed(pcm, vosk?.wordTick() ?: -1) == true) {
                AppLogger.log("VoiceDictation", "stopped talking: ending the dictation")
                finishAudio()
            }
        }
    }

    private fun write(pcm: ByteArray) {
        test?.let { it.write(pcm); return }
        vosk?.let { r ->
            writer?.execute {
                r.accept(pcm)
                val words = r.partialText()
                if (words.isNotEmpty()) main.post { liveWords(words) }
            }
            return
        }
        val out = pipeOut ?: return
        bytesOut += pcm.size
        // never on the Bluetooth or main thread: a pipe write waits while the recognizer is not reading
        writer?.execute {
            try { out.write(pcm) } catch (_: IOException) { /* the recognizer has finished */ }
        }
    }

    /** The watch's second tap (or silence from the watch): the end of the audio. The recognizer then returns the text. */
    private fun finishAudio() {
        if (!listening || finishing) return
        finishing = true
        AppLogger.log("VoiceDictation", "watch ended the audio: $blocksIn blocks")
        if (test != null) { finishTest(); return }
        if (vosk != null) { finishVosk(); return }
        stopRequested = true
        updateNotification("Finishing dictation…")
        val out = pipeOut
        // queued after the last write: closing the pipe is the end of the stream
        writer?.execute { try { out?.close() } catch (_: IOException) { } }
        writer?.shutdown()
        main.postDelayed(resultTimeout, 6000L)
    }

    private fun startVosk(tag: String) {
        vosk = OfflineSessions.open(this, tag) ?: return
        silence = if (VoiceOptions.autoStop(this)) SilenceDetector() else null
        lastLive = ""
        writer = Executors.newSingleThreadExecutor()
        decoder = Adpcm()
        lastSeq = -1
        lastAudioAt = SystemClock.elapsedRealtime()
        finishing = false
        blocksIn = 0
        stopRequested = false
        listening = true
        Replies.voiceStatus(1)
        WatchLink.setFastLink(true)
        main.postDelayed(watchdog, 1000L)
    }

    /** The audio is all in: the offline recognizer's text goes to the watch. */
    private fun finishVosk() {
        val r = vosk ?: return
        vosk = null
        val w = writer
        w?.execute {
            val text = try { r.finish() } catch (_: Throwable) { "" }
            main.post {
                endSession()
                stopRequested = false
                AppLogger.log("VoiceDictation", "offline result: ${text.length} chars, $blocksIn blocks")
                Replies.voiceStatus(0)
                if (text.isNotBlank()) Replies.voiceText(text.replaceFirstChar { it.uppercase() }) // nothing recognized: no note
            }
        }
        w?.shutdown()
    }

    private fun startTest() {
        decoder = Adpcm()
        lastSeq = -1
        lastAudioAt = SystemClock.elapsedRealtime()
        finishing = false
        blocksIn = 0
        test = ByteArrayOutputStream()
        listening = true
        Replies.voiceStatus(1)
        main.postDelayed(watchdog, 1000L)
    }

    /** Keeps the audio as a WAV file (Android/data/<this app>/files/watch_test.wav) and plays it, so it can be listened to. */
    private fun finishTest() {
        val pcm = test?.toByteArray() ?: ByteArray(0)
        test = null
        var peak = 0
        for (i in 0 until pcm.size - 1 step 2) peak = maxOf(peak, kotlin.math.abs(((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()))
        AppLogger.log("VoiceDictation", "audio test: $blocksIn blocks, ${pcm.size / 32} ms, loudest sample $peak")
        endSession()
        Replies.voiceStatus(0)
        if (pcm.isEmpty()) return
        try {
            val head = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(pcm.size)
            java.io.File(getExternalFilesDir(null) ?: filesDir, "watch_test.wav").writeBytes(head.array() + pcm)
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(pcm.size).setTransferMode(android.media.AudioTrack.MODE_STATIC).build()
            track.write(pcm, 0, pcm.size)
            track.play()
            main.postDelayed({ try { track.release() } catch (_: Exception) { } }, pcm.size / 32L + 1000L)
        } catch (e: Exception) {
            AppLogger.logError("VoiceDictation", "audio test playback", e)
        }
    }

    /** Back to ready: nothing running, no pipe, no timers. */
    private fun endSession() {
        if (listening) endedAt = SystemClock.elapsedRealtime()
        listening = false
        finishing = false
        silence = null
        lastLive = ""
        segments.setLength(0)
        main.removeCallbacks(watchdog)
        main.removeCallbacks(resultTimeout)
        main.removeCallbacks(giveUp)
        try { pipeOut?.close() } catch (_: IOException) { }
        pipeOut = null
        try { pipeIn?.close() } catch (_: IOException) { }
        pipeIn = null
        writer?.shutdownNow()
        writer = null
        if (!Remote.watchOpen.value) WatchLink.setFastLink(false)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Watch Menu", NotificationManager.IMPORTANCE_MIN))
        }
    }

    /** The same plain notice the app already shows; it never says anything about the microphone. */
    private fun notification(@Suppress("UNUSED_PARAMETER") message: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Watch Menu")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }

    private fun promoteToForeground(message: String) {
        val n = notification(message)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun updateNotification(@Suppress("UNUSED_PARAMETER") message: String) {
        // the notice is the same in every state, so there is nothing to update
    }

    override fun onDestroy() {
        endSession()
        if (active === this) active = null
        try { recognizer?.cancel() } catch (_: Exception) { }
        recognizer?.destroy()
        recognizer = null
        stopForeground(STOP_FOREGROUND_DETACH) // leave the shared notice to MediaMenuService
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
