package com.myreader.feature.bookshelf

import com.myreader.core.lan.LanCatalogItem
import com.myreader.core.storage.LibraryItemEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class BookshelfFolderSummaryTest {

    private fun localItem(id: String, folderTag: String): LibraryItemEntity = LibraryItemEntity(
        id = id,
        title = "Item $id",
        filePath = "/tmp/$id.txt",
        mediaType = "TEXT",
        folderTag = folderTag
    )

    private fun remoteItem(id: String, folderTag: String): LanCatalogItem = LanCatalogItem(
        id = id,
        title = "Remote $id",
        mediaType = "PDF",
        fileSizeBytes = 1024L,
        hasCover = false,
        lastPosition = 0L,
        totalUnits = 10L,
        progress = 0f,
        folderTag = folderTag,
        createdAt = 1L,
        lastOpenedAt = 1L
    )

    @Test
    fun buildLocalFolderCategories_preservesOrderDeduplicatesAndComputesExactCounts() {
        val savedFolders = buildList {
            add("默认书架")
            add("  科幻小说  ")
            for (i in 1..60) {
                add("分类-%02d".format(i))
            }
            add("空文件夹")
            add("")
            add("   ")
        }
        val items = buildList {
            add(localItem("l0", "默认书架"))
            add(localItem("l1", "科幻小说"))
            add(localItem("l2", " 科幻小说 "))
            for (i in 1..60) {
                add(localItem("cat-$i-a", "分类-%02d".format(i)))
                if (i % 2 == 0) {
                    add(localItem("cat-$i-b", "分类-%02d".format(i)))
                }
            }
            add(localItem("extra-1", "未保存分类"))
            add(localItem("extra-2", "   "))
        }

        val result = buildLocalFolderCategories(savedFolders, items)

        assertEquals(64, result.size)
        assertEquals(FolderCategoryEntry("默认书架", 1), result[0])
        assertEquals(FolderCategoryEntry("科幻小说", 2), result[1])
        assertEquals(FolderCategoryEntry("分类-01", 1), result[2])
        assertEquals(FolderCategoryEntry("分类-02", 2), result[3])
        assertEquals(FolderCategoryEntry("空文件夹", 0), result[62])
        assertEquals(FolderCategoryEntry("未保存分类", 1), result[63])
    }

    @Test
    fun buildRemoteFolderCategories_sortsAlphabeticallyWithBlankFallbackAndExactCounts() {
        val remoteItems = buildList {
            add(remoteItem("r-blank-1", ""))
            add(remoteItem("r-blank-2", "   "))
            for (i in 60 downTo 1) {
                val folder = "Remote-%02d".format(i)
                add(remoteItem("r-$i-a", folder))
                if (i % 3 == 0) {
                    add(remoteItem("r-$i-b", folder))
                }
            }
        }

        val result = buildRemoteFolderCategories(remoteItems)

        assertEquals(61, result.size)
        assertEquals(FolderCategoryEntry("Remote-01", 1), result.first())
        assertEquals(FolderCategoryEntry("Remote-03", 2), result[2])
        assertEquals(FolderCategoryEntry("Remote-60", 2), result[59])
        assertEquals(FolderCategoryEntry("默认书架", 2), result.last())
    }
}
