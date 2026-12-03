package com.example

import android.media.MediaMetadata
import android.os.Bundle

/** Resolve metadata IDs and URIs to the same share URL format used by the app's Music URL importer. */
object MusicShareUrl {
    private val youtubeId = Regex("(?:[?&]v=|youtu\\.be/|youtube\\.com/(?:shorts|embed)/|(?:youtube:)?video:)([A-Za-z0-9_-]{11})", RegexOption.IGNORE_CASE)
    private val spotifyId = Regex("(?:open\\.spotify\\.com/track/|spotify:track:)([A-Za-z0-9]{22})", RegexOption.IGNORE_CASE)
    private val rawYoutubeId = Regex("^(?:youtube:)?(?:video:)?([A-Za-z0-9_-]{11})$", RegexOption.IGNORE_CASE)
    private val rawSpotifyId = Regex("^([A-Za-z0-9]{22})$")

    fun resolve(packageName: String, candidates: List<String>): String {
        val pkg = packageName.lowercase()
        for (raw in candidates) {
            val value = raw.trim().trim('"', '\'')
            if (value.isBlank()) continue
            if (pkg.contains("youtube")) {
                val id = youtubeId.find(value)?.groupValues?.getOrNull(1)
                    ?: rawYoutubeId.matchEntire(value)?.groupValues?.getOrNull(1)
                if (id != null) return "https://music.youtube.com/watch?v=$id&drli=1"
            } else if (pkg.contains("spotify")) {
                val id = spotifyId.find(value)?.groupValues?.getOrNull(1)
                    ?: rawSpotifyId.matchEntire(value)?.groupValues?.getOrNull(1)
                if (id != null) return "https://open.spotify.com/track/$id"
            } else if (value.startsWith("https://") || value.startsWith("http://")) return value
        }
        return ""
    }

    fun fromSession(packageName: String, metadata: MediaMetadata?): String {
        if (metadata == null) return ""
        val candidates = mutableListOf<String>()
        fun add(value: String?) { if (!value.isNullOrBlank()) candidates += value }
        add(metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_URI))
        add(metadata.description?.mediaUri?.toString())
        add(metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
        add(metadata.description?.mediaId)
        // Only inspect extras whose key explicitly identifies a media URL/ID. Never mistake
        // an artist, album, artwork token, or arbitrary 11-character value for a video ID.
        val extras: Bundle? = metadata.description?.extras
        if (extras != null) for (key in extras.keySet()) {
            val k = key.lowercase()
            if (listOf("uri", "url", "media_id", "video_id", "track_id").none { k.contains(it) }) continue
            val value = runCatching { extras.get(key) }.getOrNull()
            if (value is String || value is CharSequence || value is android.net.Uri) add(value.toString())
        }
        return resolve(packageName, candidates)
    }
}
