package com.example

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Voice typing settings. */
object VoiceOptions {
    private const val PREFS = "voice_options"
    private const val KEY_AUTO_STOP = "auto_stop"

    private var loaded = false
    private var autoStopState by mutableStateOf(true)

    /** Offline voice typing ends by itself when the user stops talking. On unless turned off. */
    fun autoStop(context: Context): Boolean {
        if (!loaded) {
            autoStopState = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_STOP, true)
            loaded = true
        }
        return autoStopState
    }

    fun setAutoStop(context: Context, on: Boolean) {
        autoStopState = on
        loaded = true
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_STOP, on).apply()
    }
}

/**
 * Finds the end of what the user said in the audio from the watch.
 * - With an engine that recognizes while the audio comes (Vosk), it counts the time since the recognizer last got a new
 *   word: background noise does not make words, so it works in a noisy room. [endSilenceMs] after the last new word ends it;
 *   no word at all for [noSpeechMs] ends it too.
 * - Otherwise (Whisper) it listens to the loudness: a pause well below the speech level for [endSilenceMs].
 */
class SilenceDetector(private val endSilenceMs: Int = 1400, private val noSpeechMs: Int = 10_000, private val wordStallMs: Int = 1800) {
    private var noise = -1.0
    private var speechMs = 0
    private var quietMs = 0
    private var totalMs = 0
    private var speaking = false
    private var peak = 0.0
    private var lastTick = 0
    private var stalledMs = 0

    /** Feed the next audio (and the engine's word counter, -1 when it has none); true when the dictation should end now. */
    fun feed(pcm: ByteArray, wordTick: Int = -1): Boolean {
        val n = pcm.size / 2
        if (n == 0) return false
        if (wordTick >= 0) {
            totalMs += n / 16
            if (wordTick != lastTick) { lastTick = wordTick; stalledMs = 0 } else stalledMs += n / 16
            return if (lastTick > 0) stalledMs >= wordStallMs else totalMs >= noSpeechMs
        }
        var sum = 0.0
        for (i in 0 until n) {
            val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toShort().toDouble()
            sum += v * v
        }
        val rms = kotlin.math.sqrt(sum / n)
        val ms = n / 16
        totalMs += ms
        noise = if (noise < 0 || rms < noise) rms else noise + (rms - noise) * 0.002
        // loud enough to be speech: above the room noise and, once speech began, not far below the speech itself
        val floor = maxOf(350.0, noise * 3.5)
        if (rms > floor && speaking) peak = maxOf(rms, peak * 0.999) else if (rms > floor) peak = maxOf(peak, rms)
        if (rms > if (speaking) maxOf(floor, peak * 0.3) else floor) {
            speechMs += ms
            quietMs = 0
            if (speechMs >= 200) speaking = true
        } else {
            quietMs += ms
            if (!speaking) speechMs = 0
        }
        return if (speaking) quietMs >= endSilenceMs else totalMs >= noSpeechMs
    }
}
