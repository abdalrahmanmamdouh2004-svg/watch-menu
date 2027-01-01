package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpotifyLinksTest {
    @Test
    fun resumeLinkDropsTrackingAndAddsSeconds() {
        val shared = "https://open.spotify.com/episode/3OPH8wpse2nJyoxliftROh?si=abc&t=5&utm_source=copy-link"
        assertEquals("https://open.spotify.com/episode/3OPH8wpse2nJyoxliftROh?t=1686", SpotifyLinks.playLink(shared, 1_686_400L))
    }

    @Test
    fun earlyPositionStartsAtTheBeginning() {
        val link = "https://open.spotify.com/episode/0jYT8wxXlf8FNTnAClQv6w"
        assertEquals(link, SpotifyLinks.playLink(link, 2_999L))
        assertEquals("$link?t=3", SpotifyLinks.playLink(link, 3_000L))
    }

    @Test
    fun playlistIdAndOrderMark() {
        val id = SpotifyLinks.playlistId("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=1")
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", id)
        assertEquals(true, SpotifyLinks.isNewestFirst(SpotifyLinks.playlistFeedUrl(id!!, true)))
        assertNull(SpotifyLinks.playlistId("https://open.spotify.com/show/abc"))
        assertNull(SpotifyLinks.playLink("https://music.youtube.com/watch?v=abc", 9_000L))
    }
}
