package com.myreader

import org.junit.Assert.assertEquals
import org.junit.Test

class PreferredModeTest {
    private val available = listOf(
        ScreenMode(1, 1600, 2560, 59.94f), ScreenMode(2, 1600, 2560, 120f),
        ScreenMode(3, 1080, 1920, 144f), ScreenMode(4, 1600, 2560, Float.NaN)
    )

    @Test fun highKeepsResolution() {
        assertEquals(2 to 120f, preferredMode(RefreshPreference.AUTO_HIGH, false, 1600, 2560, available))
    }

    @Test fun sixtyToleratesFractionalRates() {
        assertEquals(1 to 59.94f, preferredMode(RefreshPreference.HZ_60, false, 1600, 2560, available))
        assertEquals(0 to 60f, preferredMode(RefreshPreference.HZ_60, false, 1080, 1920, available))
    }

    @Test fun systemOverrideResetsBothHints() {
        for (pref in RefreshPreference.entries) {
            assertEquals(0 to 0f, preferredMode(pref, true, 1600, 2560, available))
        }
        assertEquals(0 to 0f, preferredMode(RefreshPreference.SYSTEM, false, 1600, 2560, available))
        assertEquals(0 to 0f, preferredMode(RefreshPreference.AUTO_HIGH, false, 0, 0, available))
    }
}
