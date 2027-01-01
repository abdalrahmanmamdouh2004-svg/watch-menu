package com.example

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * What played on the phone, newest first, for the watch's History tab. Every media session counts (any app, songs and
 * videos alike). A row is a [MenuItem]: name = title, episode = artist, value = share link (may be empty) and
 * podcastPlayerHint = the app it played in.
 */
object History {
    private const val PREFS = "watch_history"
    private const val KEY = "items"
    private const val MAX = 50

    /** Plays started from the history list itself do not move the list while the watch is looking at it. */
    @Volatile
    private var mutedUntil = 0L

    fun mute() {
        mutedUntil = SystemClock.elapsedRealtime() + 30_000L
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    @Synchronized
    fun record(c: Context, title: String?, artist: String?, url: String, pkg: String) {
        val t = title?.trim().orEmpty()
        if (t.isEmpty() || t.equals("Nothing playing", true) || pkg == c.packageName) return
        if (SystemClock.elapsedRealtime() < mutedUntil) return
        val a = artist?.trim().orEmpty()
        val old = read(c)
        val list = ArrayList<JSONObject>(old.size + 1)
        // the same song again (also when an app first published only the title and the artist came a moment later)
        // moves to the top once, and keeps the artist and link whichever of the two knew them
        fun same(o: JSONObject): Boolean {
            if (norm(o.optString("t")) != norm(t)) return false
            val oa = norm(o.optString("a"))
            return oa == norm(a) || oa.isEmpty() || norm(a).isEmpty()
        }
        val before = old.firstOrNull { same(it) }
        val artistName = a.ifEmpty { before?.optString("a").orEmpty() }
        val link = url.ifEmpty { before?.optString("u").orEmpty() }
        list.add(JSONObject().put("t", t).put("a", artistName).put("u", link).put("p", pkg).put("w", System.currentTimeMillis()))
        for (o in old) if (!same(o)) list.add(o)
        val out = JSONArray()
        list.take(MAX).forEach { out.put(it) }
        prefs(c).edit().putString(KEY, out.toString()).apply()
    }

    private fun read(c: Context): List<JSONObject> = try {
        val arr = JSONArray(prefs(c).getString(KEY, "[]") ?: "[]")
        (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { System.currentTimeMillis() - it.optLong("w", System.currentTimeMillis()) < 86_400_000L }
    } catch (e: Exception) {
        emptyList()
    }

    fun count(c: Context): Int = read(c).size

    fun items(c: Context): List<MenuItem> = read(c).mapIndexed { i, o ->
        MenuItem(
            id = "history-$i", name = o.optString("t"), value = o.optString("u"),
            episode = o.optString("a"), podcastPlayerHint = o.optString("p")
        )
    }

    /** Plays a history row again: by its link when there is one, otherwise by searching for it in the app it came from. */
    suspend fun replay(c: Context, item: MenuItem): String {
        // always in the app it played in, whatever the preferred player is
        val pkg = item.podcastPlayerHint.ifBlank { MediaMenuConfig.targetPackage(c) }
        var link = item.value
        if (link.isBlank() && pkg.contains("youtube", ignoreCase = true)) {
            link = Playlists.resolveYouTubeMusicTrack(item.name, item.episode)?.url.orEmpty()
        }
        if (link.isNotBlank()) {
            val viaUri = TestEngine.playFromUri(c, pkg, link)
            if (viaUri.startsWith("SUCCESS")) return viaUri
            val viaLink = TestEngine.openLink(c, pkg, link, MediaMenuConfig.returnAfterLaunch(c))
            if (viaLink.startsWith("SUCCESS")) return viaLink
        }
        return TestEngine.playFromSearch(c, pkg, "${item.name} ${item.episode}".trim())
    }
}
