package com.example

import org.junit.Assert.assertEquals
import org.junit.Test

class MusicShareUrlTest {
    @Test fun youtubeExamplesResolveToNormalShareLinks() {
        assertEquals("https://music.youtube.com/watch?v=4uHBqtrp7Ns&drli=1", MusicShareUrl.resolve("app.revanced.android.apps.youtube.music", listOf("https://music.youtube.com/watch?v=4uHBqtrp7Ns&drli=1")))
        assertEquals("https://music.youtube.com/watch?v=E9pLQF6-ViM&drli=1", MusicShareUrl.resolve("com.google.android.apps.youtube.music", listOf("E9pLQF6-ViM")))
        assertEquals("https://music.youtube.com/watch?v=2PmGpD5fUYE&drli=1", MusicShareUrl.resolve("com.google.android.apps.youtube.music", listOf("https://www.youtube.com/watch?v=2PmGpD5fUYE")))
    }

    @Test fun spotifyExamplesResolveToNormalTrackLinks() {
        assertEquals("https://open.spotify.com/track/5XeFesFbtLpXzIVDNQP22n", MusicShareUrl.resolve("com.spotify.music", listOf("https://open.spotify.com/track/5XeFesFbtLpXzIVDNQP22n?si=example&utm_source=copy-link")))
        assertEquals("https://open.spotify.com/track/5FVd6KXrgO9B3JPmC8OPst", MusicShareUrl.resolve("com.spotify.music", listOf("spotify:track:5FVd6KXrgO9B3JPmC8OPst")))
    }

    @Test fun artistTextAloneNeverBecomesAFakeTrackUrl() {
        assertEquals("", MusicShareUrl.resolve("com.google.android.apps.youtube.music", listOf("Tyler, The Creator")))
        assertEquals("", MusicShareUrl.resolve("com.spotify.music", listOf("Tyler, The Creator")))
    }
}
