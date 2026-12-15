package com.myreader.feature.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTapLayoutTest {
    @Test fun lowRamOrExplicitSelectionSuppressesOnlyLookAhead() {
        assertTrue(readerMayPrefetch(ReaderChromeOptions(), false))
        assertFalse(readerMayPrefetch(ReaderChromeOptions(), true))
        assertFalse(readerMayPrefetch(ReaderChromeOptions(lowMemory = true), false))
        assertEquals(ReaderTapAction.NEXT, readerTapAction(ReaderTapLayout.CLASSIC, 0.9f, 0.5f))
    }

    @Test fun classicKeepsMangaDirectionAndMiddleToolbar() {
        assertEquals(ReaderTapAction.NEXT, readerTapAction(ReaderTapLayout.CLASSIC, 0.15f, 0.5f, rtl = true))
        assertEquals(ReaderTapAction.PREVIOUS, readerTapAction(ReaderTapLayout.CLASSIC, 0.85f, 0.5f, rtl = true))
        assertEquals(ReaderTapAction.CONTROLS, readerTapAction(ReaderTapLayout.CLASSIC, 0.5f, 0.5f))
    }

    @Test fun oneHandKeepsBothActionsUnderTheChosenThumbAndControlOnlyNeverTurns() {
        assertEquals(ReaderTapAction.NEXT, readerTapAction(ReaderTapLayout.RIGHT_HAND, 0.82f, 0.85f))
        assertEquals(ReaderTapAction.PREVIOUS, readerTapAction(ReaderTapLayout.RIGHT_HAND, 0.82f, 0.16f))
        assertEquals(ReaderTapAction.CONTROLS, readerTapAction(ReaderTapLayout.RIGHT_HAND, 0.15f, 0.16f))
        assertEquals(ReaderTapAction.NEXT, readerTapAction(ReaderTapLayout.LEFT_HAND, 0.12f, 0.82f, rtl = true))
        assertEquals(ReaderTapAction.CONTROLS, readerTapAction(ReaderTapLayout.ONLY_CONTROLS, 0.92f, 0.92f))
    }
}
