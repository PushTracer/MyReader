package com.myreader.core.lan

import com.myreader.core.storage.LibraryItemEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanPositionRecoveryTest {
    @Test fun newerReadInvalidatesReceiptEvenWithSamePercentage() {
        val item = LibraryItemEntity("fixture", "book", "/fixture/book.txt", "TEXT", lastPosition = 30, totalUnits = 100,
            progress = 0.3f, lastOpenedAt = 40L)
        val recorded = LanReadingAnchor(item)
        assertTrue(recorded.matches(item))
        assertFalse(recorded.matches(item.copy(lastOpenedAt = 41L)))
        assertFalse(recorded.matches(item.copy(lastPosition = 31L)))
    }
}
