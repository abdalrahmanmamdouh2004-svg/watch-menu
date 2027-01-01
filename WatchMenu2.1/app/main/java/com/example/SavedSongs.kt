package com.example

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** One song the person saved with the heart on the watch. */
data class SavedSong(
    val title: String, val artist: String, val savedAt: Long, val source: String,
    val playUrl: String = ""
)

/** Which songs count as the same: case, spaces and edge whitespace do not matter. */
object SavedSongKey {
    private val spaces = Regex("\\s+")

    fun norm(s: String): String = s.trim().replace(spaces, " ").lowercase()

    fun of(title: String, artist: String): String = norm(title) + "\u0000" + norm(artist)
}

/** The list rules with no Android in them (so they run in plain unit tests). */
object SavedSongLogic {
    fun contains(list: List<SavedSong>, title: String, artist: String): Boolean {
        val k = SavedSongKey.of(title, artist)
        return list.any { SavedSongKey.of(it.title, it.artist) == k }
    }

    /** Saves the song if it is not in [list], removes it if it is. A song with no title is never saved. */
    fun toggle(list: List<SavedSong>, title: String, artist: String, source: String, now: Long, playUrl: String = ""): Pair<List<SavedSong>, Boolean> {
        if (title.isBlank()) return list to false
        val k = SavedSongKey.of(title, artist)
        val old = list.firstOrNull { SavedSongKey.of(it.title, it.artist) == k }
        return when {
            old == null -> (listOf(SavedSong(title.trim(), artist.trim(), now, source, playUrl.trim())) + list) to true
            old.playUrl.isBlank() && playUrl.isNotBlank() ->
                list.map { if (SavedSongKey.of(it.title, it.artist) == k) it.copy(playUrl = playUrl.trim()) else it } to true
            else -> list.filterNot { SavedSongKey.of(it.title, it.artist) == k } to false
        }
    }

    /** Menu row name. Every other Music row in the app is "Title - Artist", so saved rows must match. */
    fun menuName(title: String, artist: String): String =
        if (artist.isBlank()) title else "$title - $artist"

    /** The whole list as plain text, one "Title - Artist" per line, newest first. */
    fun asText(list: List<SavedSong>): String =
        list.joinToString("\n") { if (it.artist.isBlank()) it.title else "${it.title} - ${it.artist}" }

    /** Match both name orders used by ordinary Music group rows. */
    fun matchesMenuName(title: String, artist: String, menuName: String): Boolean {
        val at = menuName.indexOf(" - ")
        if (at <= 0) return SavedSongKey.norm(menuName) == SavedSongKey.norm(title)
        val left = menuName.substring(0, at).trim()
        val right = menuName.substring(at + 3).trim()
        val wanted = SavedSongKey.of(title, artist)
        return SavedSongKey.of(left, right) == wanted || SavedSongKey.of(right, left) == wanted ||
            (artist.isBlank() && (SavedSongKey.norm(left) == SavedSongKey.norm(title) || SavedSongKey.norm(right) == SavedSongKey.norm(title)))
    }
}

/**
 * The songs saved with the heart on the Watch Music player, from any app. The phone keeps them (this list is what
 * "saved" means); the watch only shows whether the song on its player is in it.
 */
object SavedSongs {
    private const val PREFS = "saved_songs"
    private const val KEY = "list"

    val songs = MutableStateFlow<List<SavedSong>>(emptyList())
    private var loaded = false

    private const val SAVED_MUSIC_GROUP_ID = "watch_music_saved_favorites"

    @Synchronized
    fun init(c: Context) {
        if (loaded) return
        MenuStore.init(c)
        songs.value = read(c)
        loaded = true
        syncMusicGroup(c, songs.value)
    }

    /** Create a normal Music MenuItem. Its value is the same URL accepted by the app's Add URL flow. */
    private fun musicItem(song: SavedSong): MenuItem {
        val key = SavedSongKey.of(song.title, song.artist)
        val name = SavedSongLogic.menuName(song.title, song.artist)
        return MenuItem(id = "saved-song:${key.hashCode().toUInt().toString(16)}", name = name, value = song.playUrl.trim())
    }

    /** Favorites become ordinary Music items, so WatchApp routes them through ActionRunner.runMusic(). */
    @Synchronized
    private fun syncMusicGroup(c: Context, list: List<SavedSong>) {
        MenuStore.init(c)
        val otherMusic = MenuStore.groups.value
            .filter { it.type == GroupType.MUSIC && it.id != SAVED_MUSIC_GROUP_ID }
            .flatMap { it.items }
        val items = list.asSequence()
            .filter { !it.source.equals("Podcasts", ignoreCase = true) && it.playUrl.isNotBlank() }
            .filterNot { song -> otherMusic.any { SavedSongLogic.matchesMenuName(song.title, song.artist, it.name) } }
            .distinctBy { SavedSongKey.of(it.title, it.artist) }
            .take(50)
            .map(::musicItem)
            .toList()
        MenuStore.update(c) { groups ->
            val index = groups.indexOfFirst { it.id == SAVED_MUSIC_GROUP_ID }
            when {
                items.isEmpty() -> groups.filterNot { it.id == SAVED_MUSIC_GROUP_ID }
                index >= 0 -> groups.mapIndexed { i, group ->
                    if (i == index) group.copy(type = GroupType.MUSIC, name = "Saved songs", items = items) else group
                }
                else -> listOf(MenuGroup(id = SAVED_MUSIC_GROUP_ID, type = GroupType.MUSIC, name = "Saved songs", items = items)) + groups
            }
        }
    }

    fun isSaved(c: Context, title: String, artist: String): Boolean {
        init(c)
        if (SavedSongLogic.contains(songs.value, title, artist)) return true
        return MenuStore.groups.value.asSequence()
            .filter { it.type == GroupType.MUSIC }
            .flatMap { it.items.asSequence() }
            .any { SavedSongLogic.matchesMenuName(title, artist, it.name) }
    }

    /** Saves or unsaves. Returns true if the song is saved now. */
    @Synchronized
    fun toggle(c: Context, title: String, artist: String, source: String, playUrl: String): Boolean {
        init(c)
        val explicit = SavedSongLogic.contains(songs.value, title, artist)
        if (!explicit && playUrl.isBlank() && !source.equals("Podcasts", ignoreCase = true)) {
            val alreadyInMusic = MenuStore.groups.value.asSequence()
                .filter { it.type == GroupType.MUSIC }
                .flatMap { it.items.asSequence() }
                .any { SavedSongLogic.matchesMenuName(title, artist, it.name) }
            if (alreadyInMusic) return true
            AppLogger.log("SavedSongs", "Not saving $title: no playable provider URL was resolved")
            return false
        }
        val (next, saved) = SavedSongLogic.toggle(
            songs.value, title, artist, source, System.currentTimeMillis(), playUrl
        )
        if (next != songs.value) {
            songs.value = next
            write(c, next)
            syncMusicGroup(c, next)
        }
        return saved
    }

    @Synchronized
    fun remove(c: Context, song: SavedSong) {
        init(c)
        val k = SavedSongKey.of(song.title, song.artist)
        val next = songs.value.filterNot { SavedSongKey.of(it.title, it.artist) == k }
        songs.value = next
        write(c, next)
        syncMusicGroup(c, next)
    }

    @Synchronized
    fun clear(c: Context) {
        init(c)
        songs.value = emptyList()
        write(c, emptyList())
        syncMusicGroup(c, emptyList())
    }

    private fun read(c: Context): List<SavedSong> = try {
        val raw = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        if (raw.isNullOrBlank()) emptyList() else {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val title = o.optString("t")
                if (title.isBlank()) null else SavedSong(title, o.optString("a"), o.optLong("at"), o.optString("s"), o.optString("u"))
            }
        }
    } catch (e: Exception) {
        AppLogger.logError("SavedSongs", "read", e)
        emptyList()
    }

    private fun write(c: Context, list: List<SavedSong>) {
        try {
            val a = JSONArray()
            for (s in list) a.put(JSONObject().put("t", s.title).put("a", s.artist).put("at", s.savedAt).put("s", s.source).put("u", s.playUrl))
            c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, a.toString()).apply()
        } catch (e: Exception) {
            AppLogger.logError("SavedSongs", "write", e)
        }
    }
}
