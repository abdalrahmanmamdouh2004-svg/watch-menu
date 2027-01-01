package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingTest {
    @Test fun episodeNumbersShowWhichWayAPlaylistRuns() {
        assertEquals(false, PodcastOrder.byNumbers(listOf("Episode 1", "Episode 2", "Episode 3")))
        assertEquals(true, PodcastOrder.byNumbers(listOf("Show #30 - c", "Show #29 - b", "Show #28 - a")))
        assertEquals(false, PodcastOrder.byNumbers(listOf("الحلقة ١", "الحلقة ٢", "الحلقة ٣")))
        assertNull(PodcastOrder.byNumbers(listOf("Intro", "A talk", "Another talk")))
        assertNull(PodcastOrder.episodeNumber("2024: a review"))
        assertEquals(12, PodcastOrder.episodeNumber("12. A talk"))
    }

    @Test fun aNewTrackIsReportedOnceAfterItSettles() {
        val f = LiveFollow()
        assertFalse(f.moved("First", true, 0))
        assertFalse(f.moved("Second", false, 1000))
        assertTrue(f.moved("Second", false, 3000))
        assertFalse(f.moved("Second", false, 4000))
    }

    @Test fun theOldTrackIsIgnoredWhileANewOneLoads() {
        val f = LiveFollow()
        f.launched(0)
        assertFalse(f.moved("Old", false, 1000))
        assertFalse(f.moved("Old", false, 5000))
        assertFalse(f.moved("Wanted", true, 6000))
        assertFalse(f.moved("Wanted", true, 9000))
        assertFalse(f.moved("Next", false, 10000))
        assertTrue(f.moved("Next", false, 12000))
    }

    @Test fun aPlayersOwnNameForTheChosenSongIsAccepted() {
        val f = LiveFollow()
        f.launched(0)
        assertFalse(f.moved("Another spelling", false, 9000))
        assertFalse(f.moved("Another spelling", false, 15000))
    }

    @Test fun onlyAStartAfterSilenceOpensTheControls() {
        val p = PlaybackStart()
        p.seed(true, 0)
        assertFalse(p.started(true, 1000))
        assertFalse(p.started(false, 2000))
        assertFalse(p.started(true, 3000))
        assertFalse(p.started(false, 4000))
        assertTrue(p.started(true, 8000))
        p.seed(false, 9000)
        assertTrue(p.started(true, 9100))
    }

    @Test fun titlesMatchWithExtrasButNotOtherNumbers() {
        assertTrue(TrackMatch.close("Golden Hour (Official Video)", "Golden Hour"))
        assertFalse(TrackMatch.close("Episode 42", "Episode 4"))
        assertFalse(TrackMatch.close("Neon Tide", "Golden Hour"))
    }
}
