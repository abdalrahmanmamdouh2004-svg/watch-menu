package com.example

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.ceil
import kotlin.math.min

/** One dictation: audio goes in with [accept], the text comes out of [finish]. Always called from one background thread. */
interface OfflineSession {
    fun accept(pcm: ByteArray)
    /** For engines that recognize while the audio comes (Vosk): a number that goes up whenever the recognizer got a new word. -1: this engine cannot tell. */
    fun wordTick(): Int = -1
    /** The words recognized so far, while the person is still talking ("" when the engine cannot tell). */
    fun partialText(): String = ""
    /** Ends the session (frees what it holds) and returns the recognized text, "" when there is none. */
    fun finish(): String
}

/** Vosk streams while the audio arrives; the text is ready the moment the audio ends. */
class VoskSession(private val r: org.vosk.Recognizer) : OfflineSession {
    private var ticks = 0
    private var lastPartial = ""
    /** The stretches of speech that were already finished (a pause ends one), so no earlier words get lost. */
    private val done = StringBuilder()
    override fun wordTick() = ticks
    override fun partialText() = (done.toString() + " " + lastPartial).trim()
    override fun accept(pcm: ByteArray) {
        if (r.acceptWaveForm(pcm, pcm.size)) {
            ticks++ // a stretch of speech was finished and recognized
            val t = try { org.json.JSONObject(r.result).optString("text").trim() } catch (_: Exception) { "" }
            if (t.isNotEmpty()) { if (done.isNotEmpty()) done.append(' '); done.append(t) }
            lastPartial = ""
        } else {
            val partial = try { org.json.JSONObject(r.partialResult).optString("partial") } catch (_: Exception) { lastPartial }
            if (partial != lastPartial) {
                lastPartial = partial
                if (partial.isNotBlank()) ticks++ // the words so far changed: a new word
            }
        }
    }
    override fun finish(): String =
        try { (done.toString() + " " + org.json.JSONObject(r.finalResult).optString("text")).trim() }
        catch (_: Exception) { done.toString().trim() }
        finally { try { r.close() } catch (_: Exception) { } }
}

object OfflineSessions {
    /** The Whisper model of [tag] when one is imported, otherwise Vosk's. Null: no offline model (Google's recognizer is used). */
    fun open(context: Context, tag: String): OfflineSession? =
        WhisperEngine.session(context.applicationContext, tag) ?: VoskEngine.recognizer(tag)?.let { VoskSession(it) }

    fun ready(context: Context, tag: String) = WhisperEngine.ready(context.applicationContext, tag) || VoskEngine.ready(tag)
}

/** JNI bridge to whisper.cpp (app/src/main/cpp). */
object WhisperNative {
    @JvmStatic external fun init(path: String): Long
    @JvmStatic external fun release(handle: Long)
    @JvmStatic external fun transcribe(handle: Long, samples: FloatArray, lang: String, threads: Int, audioCtx: Int): ByteArray?
}

/**
 * Offline speech to text with Whisper models (ggml ".bin" files, via whisper.cpp). These are imported by the user in Watch
 * Replies settings and are never shipped. A language with a Whisper file uses it before Vosk.
 * - Whisper is not streaming: the audio is collected while the user talks (max 30 s) and transcribed when it ends.
 * - The model is loaded while the user talks and freed [IDLE_MS] after the last use, so it does not sit in memory.
 * - Models whose file name has "acft" (FUTO's short-clip models) run with a reduced audio window, as they were trained to.
 */
object WhisperEngine {
    private const val IDLE_MS = 90_000L
    private const val MAX_BYTES = 30 * 16000 * 2   // Whisper's window is 30 s of 16 kHz 16-bit audio
    private const val LIVE_STEP = 48_000          // a live pass for each 1.5 s of new audio
    private const val LIVE_LIMIT_MS = 5_000L
    private const val MIN_SAMPLES = 17600          // whisper.cpp refuses clips under 1 s: pad to 1.1 s

    /** False on phones the native library was not built for (it is built for 64-bit ARM only). */
    val supported: Boolean by lazy {
        try { System.loadLibrary("whispernative"); true } catch (_: Throwable) { false }
    }

    private val lock = Any()
    private var handle = 0L
    private var loadedTag: String? = null
    private val main = Handler(Looper.getMainLooper())
    private val idle = Runnable { synchronized(lock) { freeLocked() } }

    fun file(context: Context, tag: String) = File(context.filesDir, "whisper-${tag.substringBefore('-')}.bin")
    /** Marker next to the model file: it is an "acft" model. */
    fun acftMarker(context: Context, tag: String) = File(context.filesDir, "whisper-${tag.substringBefore('-')}.acft")

    fun installed(context: Context, tag: String) = file(context, tag).isFile
    fun ready(context: Context, tag: String) = installed(context, tag) && supported

    /** Frees the loaded model of [tag] (call before deleting its file). */
    fun unload(tag: String) = synchronized(lock) { if (loadedTag == tag) freeLocked() }

    fun remove(context: Context, tag: String) {
        unload(tag)
        file(context, tag).delete()
        acftMarker(context, tag).delete()
    }

    private fun freeLocked() {
        if (handle != 0L) WhisperNative.release(handle)
        handle = 0L
        loadedTag = null
    }

    private fun ensureLoaded(context: Context, tag: String): Long = synchronized(lock) {
        main.removeCallbacks(idle)
        if (loadedTag != tag) {
            freeLocked()
            handle = WhisperNative.init(file(context, tag).absolutePath)
            if (handle != 0L) loadedTag = tag else AppLogger.log("Whisper", "could not load ${file(context, tag).name}")
        }
        main.postDelayed(idle, IDLE_MS)
        handle
    }

    fun session(context: Context, tag: String): OfflineSession? {
        if (!ready(context, tag)) return null
        // load while the user is still talking, so the text comes soon after they stop
        Thread { try { ensureLoaded(context, tag) } catch (e: Throwable) { AppLogger.logError("Whisper", "preload", e) } }.start()
        return object : OfflineSession {
            private val audio = ByteArrayOutputStream()
            // Live words: Whisper does not stream, so the audio so far is transcribed again and again while the user talks.
            // Only the short-clip ("acft") models are quick enough; a pass that is slow ends the live words for this session.
            private var live = acftMarker(context, tag).exists()
            private var passedAt = 0
            @Volatile private var words = ""
            @Volatile private var slow = false
            private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

            override fun accept(pcm: ByteArray) {
                val room = MAX_BYTES - audio.size()
                if (room > 0) audio.write(pcm, 0, min(pcm.size, room))
                if (!live || slow || audio.size() - passedAt < LIVE_STEP || !busy.compareAndSet(false, true)) return
                passedAt = audio.size()
                val soFar = audio.toByteArray()
                Thread {
                    try {
                        val started = System.currentTimeMillis()
                        val text = transcribe(context, tag, soFar)
                        if (text.isNotEmpty()) words = text
                        if (System.currentTimeMillis() - started > LIVE_LIMIT_MS) slow = true
                    } catch (e: Throwable) { AppLogger.logError("Whisper", "live words", e) }
                    finally { busy.set(false) }
                }.start()
            }

            override fun partialText() = words

            override fun finish(): String =
                try { live = false; transcribe(context, tag, audio.toByteArray()) }
                catch (e: Throwable) { AppLogger.logError("Whisper", "transcribe", e); "" }
        }
    }

    private fun transcribe(context: Context, tag: String, pcm: ByteArray): String {
        val n = pcm.size / 2
        if (n < 4800) return ""   // under 0.3 s: nothing was said
        val samples = FloatArray(maxOf(n, MIN_SAMPLES))
        for (i in 0 until n) samples[i] = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toShort() / 32768f
        val acft = acftMarker(context, tag).exists()
        val audioCtx = if (acft) min(1500, ceil(samples.size / 320.0).toInt() + 128) else 0
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val started = System.currentTimeMillis()
        val bytes = synchronized(lock) {
            val h = ensureLoaded(context, tag)
            if (h == 0L) return ""
            WhisperNative.transcribe(h, samples, tag.substringBefore('-'), threads, audioCtx)
        } ?: return ""
        AppLogger.log("Whisper", "${n / 16000f} s of audio in ${System.currentTimeMillis() - started} ms, acft=$acft")
        return String(bytes, Charsets.UTF_8).trim()
    }
}
