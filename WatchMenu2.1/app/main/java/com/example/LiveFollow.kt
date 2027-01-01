package com.example

/**
 * Notices that the phone's player moved to another track by itself, so the watch can be told.
 * Right after the watch asked for something, the old track is still reported for a while: that is waited out.
 */
internal class LiveFollow(
    private val settleMs: Long = 8_000L,
    private val launchMaxMs: Long = 20_000L,
    private val stableMs: Long = 700L
) {
    private var locked: String? = null
    private var candidate: String? = null
    private var candidateSince = 0L
    private var launchedAt: Long? = null

    fun reset() {
        locked = null
        candidate = null
        launchedAt = null
    }

    /** The watch asked the phone to start something. */
    fun launched(nowMs: Long) {
        reset()
        launchedAt = nowMs
    }

    /** The watch already shows what the player has. */
    fun lock(title: String) {
        reset()
        locked = key(title).ifEmpty { null }
    }

    /**
     * Feed the title of the playing track. [matchesShown] says it is the one on the watch's screen.
     * True once, when the player has settled on a different track.
     */
    fun moved(title: String, matchesShown: Boolean, nowMs: Long): Boolean {
        val now = key(title)
        if (now.isEmpty()) return false
        launchedAt?.let { started ->
            if (matchesShown) {
                lock(title)
                return false
            }
            val age = nowMs - started
            if (age < settleMs) return false
            launchedAt = null
            // the player's name for what was asked for differs from the saved one: take it as that
            if (age <= launchMaxMs) {
                lock(title)
                return false
            }
        }
        if (now == locked) {
            candidate = null
            return false
        }
        if (locked == null && matchesShown) {
            lock(title)
            return false
        }
        if (candidate != now) {
            candidate = now
            candidateSince = nowMs
            return false
        }
        if (nowMs - candidateSince < stableMs) return false
        lock(title)
        return true
    }

    private fun key(title: String) = title.lowercase().filter { it.isLetterOrDigit() }
}

/** On the watch's start screen: says when something starts to play, so the watch can open Control media. */
internal class PlaybackStart(private val quietMs: Long = 3_000L) {
    private var quietSince: Long? = null

    /** [playing] is the state when the start screen appeared: music that already played does not count as a start. */
    fun seed(playing: Boolean, nowMs: Long) {
        quietSince = if (playing) null else nowMs - quietMs
    }

    fun started(playing: Boolean, nowMs: Long): Boolean {
        if (!playing) {
            if (quietSince == null) quietSince = nowMs
            return false
        }
        val since = quietSince ?: return false
        quietSince = null
        // a gap between two songs is not a new start
        return nowMs - since >= quietMs
    }
}

/** Is the player's title the same song as a saved name? Players add things like "(Official Video)". */
internal object TrackMatch {
    private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    fun exact(live: String, saved: String): Boolean = key(live).let { it.isNotEmpty() && it == key(saved) }

    fun close(live: String, saved: String): Boolean {
        val a = key(live)
        val b = key(saved)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val (short, long) = if (a.length < b.length) a to b else b to a
        // "Episode 4" must not pass for "Episode 42"
        return short.length >= 4 && long.startsWith(short) && !(short.last().isDigit() && long[short.length].isDigit())
    }
}
