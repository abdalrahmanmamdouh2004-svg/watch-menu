package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchMenuVersionTest {
    @Test
    fun newerVersionNameIsDetectedEvenWhenBuildCodeWasReused() {
        val result = evaluateWatchMenuUpdate("1.2.7", 126, "1.2.6", 126)
        assertTrue(result.updateAvailable)
        assertTrue(result.canDownload)
    }

    @Test
    fun versionNameComparisonUsesNumericComponents() {
        assertTrue((compareWatchMenuVersionNames("1.10.0", "1.9.9") ?: 0) > 0)
        assertTrue((compareWatchMenuVersionNames("v1.2.7", "1.2.6") ?: 0) > 0)
        assertEquals(0, compareWatchMenuVersionNames("1.2", "1.2.0"))
    }

    @Test
    fun lowerAndroidBuildCodeIsReportedButNeverOfferedForInstall() {
        val result = evaluateWatchMenuUpdate("1.2.7", 125, "1.2.6", 126)
        assertTrue(result.updateAvailable)
        assertFalse(result.canDownload)
        val message = watchMenuUpdateMessage("1.2.7", 125, "1.2.6", 126, result)
        assertTrue(message.contains("higher versionCode"))
    }

    @Test
    fun aReleaseWithNoVersionNameOrBuildIncreaseIsNotAnUpdate() {
        val result = evaluateWatchMenuUpdate("1.2.6", 126, "1.2.6", 126)
        assertFalse(result.updateAvailable)
        assertFalse(result.canDownload)
    }

    @Test
    fun aHigherAndroidBuildCodeStillCountsAsAnUpdate() {
        val result = evaluateWatchMenuUpdate("1.2.5", 127, "1.2.6", 126)
        assertTrue(result.updateAvailable)
        assertTrue(result.canDownload)
    }
}
