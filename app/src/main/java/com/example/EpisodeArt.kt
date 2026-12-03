package com.example

private val youtubeVideo = Regex("""(?:[?&]v=|youtu\.be/)([\w-]{11})""")

/** The link of the episode a podcast is on: the same one its Play button opens. Blank for anything else. */
fun MenuItem.episodeLink(): String = podcastCurrentUrl.ifBlank {
    PodcastFeed.decodeEpisodes(podcastEpisodes).getOrNull(podcastIndex)?.let { it.link.ifBlank { it.audioUrl } }.orEmpty()
}

fun youtubeVideoId(link: String): String? = youtubeVideo.find(link)?.groupValues?.get(1)

/**
 * The name a cover is saved under. A song, or a podcast whose episodes have no picture of their own, uses its link.
 * A YouTube or Spotify episode adds the episode's link, so every episode gets its own picture.
 */
fun MenuItem.artKey(): String {
    val episode = episodeLink()
    val ownPicture = youtubeVideoId(episode) != null || episode.contains("open.spotify.com/episode")
    return if (ownPicture) "$value|$episode" else value
}
