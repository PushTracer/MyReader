package com.myreader

import com.myreader.core.ui.adjacentPages
import com.myreader.core.ui.pageForMatch
import com.myreader.feature.reader.PurificationRule
import com.myreader.feature.reader.TextBookEngine
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReadingTargetsTest {
    @Test fun neighboursSkipAlreadyVisibleSpread() {
        assertEquals(listOf(1), adjacentPages(0, false, 4))
        assertEquals(listOf(3, 0), adjacentPages(1, true, 4))
        assertEquals(listOf(1), adjacentPages(2, true, 4))
        assertTrue(adjacentPages(0, false, 1).isEmpty())
    }

    @Test fun repeatedTextAndTrimmedPageBoundaries() {
        val body = "  同一段\r\n\r\n同一段\n结尾"
        val pages = listOf("标题\n\n同一段", "同一段", "结尾")
        assertEquals(0, pageForMatch(pages, "标题", body, body.indexOf("同一段")))
        assertEquals(1, pageForMatch(pages, "标题", body, body.lastIndexOf("同一段")))
        assertEquals(2, pageForMatch(pages, "标题", body, body.indexOf("结尾")))
    }

    @Test fun multipleMatchesRespectPurificationAndLimits() = runBlocking {
        val file = File.createTempFile("reader", ".txt")
        try {
            file.writeText("第一章 开始\n广告甲乙甲乙\n第二章 后续\n甲乙")
            val engine = TextBookEngine(file, false)
            engine.openAndIndex(Charsets.UTF_8)
            val rules = listOf(PurificationRule("广告"))
            val hits = engine.searchText("甲乙", purifyRules = rules)
            assertEquals(3, hits.size)
            assertEquals(hits[0].chapterIndex, hits[1].chapterIndex)
            assertEquals(hits[0].charOffset + 2, hits[1].charOffset)
            assertTrue(engine.searchText("广告", purifyRules = rules).isEmpty())
            assertEquals(1, engine.searchText("甲乙", maxHits = 1).size)
        } finally {
            file.delete()
        }
    }
}
