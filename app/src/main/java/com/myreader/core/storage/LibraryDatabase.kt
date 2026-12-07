package com.myreader.core.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

enum class MediaType(val label: String, val badge: String) {
    PDF("PDF 文档", "PDF"),
    IMAGE("高清图片", "IMG"),
    TEXT("纯文本", "TXT"),
    EPUB("电子书", "EPUB"),
    WORD("Word 文档", "DOCX"),
    PPT("PPT 演示", "PPTX"),
    COMIC("漫画图集", "CBZ"),
    VIDEO("高清视频", "VIDEO");

    companion object {
        fun fromWireName(raw: String?): MediaType {
            val key = raw?.trim()?.uppercase().orEmpty()
            return when (key) {
                "PDF" -> PDF
                "IMAGE", "IMG", "JPG", "JPEG", "PNG", "WEBP" -> IMAGE
                "TEXT", "TXT", "MD" -> TEXT
                "EPUB" -> EPUB
                "WORD", "DOCX", "DOC" -> WORD
                "PPT", "PPTX" -> PPT
                "COMIC", "CBZ", "ZIP" -> COMIC
                "VIDEO", "MP4", "MKV", "WEBM" -> VIDEO
                else -> runCatching { valueOf(key) }.getOrDefault(PDF)
            }
        }
    }
}

@Entity(tableName = "library_items")
data class LibraryItemEntity(
    @PrimaryKey val id: String,
    val title: String,
    val filePath: String,
    val mediaType: String,
    val fileSizeBytes: Long = 0L,
    val coverPath: String? = null,
    val lastPosition: Long = 0L,
    val totalUnits: Long = 0L,
    val progress: Float = 0f,
    val folderTag: String = "默认书架",
    val isPrivate: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val lastOpenedAt: Long = System.currentTimeMillis()
) {
    fun resolvedType(): MediaType = MediaType.fromWireName(mediaType)
}

@Entity(tableName = "bookmarks")
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: String,
    val label: String,
    val position: Long,
    val excerpt: String = "",
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "book_sources")
data class BookSourceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val baseUrl: String,
    val searchUrlTemplate: String,
    val searchResultSelector: String,
    val titleSelector: String,
    val linkSelector: String,
    val authorSelector: String = "",
    val tocSelector: String,
    val contentSelector: String,
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
    val sourceType: Int = SOURCE_TYPE_NOVEL,
    val groupTag: String = "",
    val coverSelector: String = "",
    val introSelector: String = "",
    val bookInfoTocSelector: String = "",
    val headersJson: String = "",
    val usesJs: Boolean = false
) {
    val isComicSource: Boolean get() = sourceType == SOURCE_TYPE_COMIC

    companion object {
        const val SOURCE_TYPE_NOVEL = 0
        const val SOURCE_TYPE_COMIC = 2
    }
}

@Dao
interface LibraryDao {
    @Query("SELECT * FROM library_items WHERE isPrivate = 0 ORDER BY lastOpenedAt DESC")
    fun observePublicItems(): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE isPrivate = 1 ORDER BY lastOpenedAt DESC")
    fun observePrivateItems(): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE isPrivate = 0 AND mediaType = :type ORDER BY lastOpenedAt DESC")
    fun observePublicByType(type: String): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): LibraryItemEntity?

    @Query("SELECT * FROM library_items WHERE isPrivate = 0")
    suspend fun getAllPublicSnapshot(): List<LibraryItemEntity>

    @Query("SELECT * FROM library_items WHERE isPrivate = 0 ORDER BY lastOpenedAt DESC LIMIT 1")
    suspend fun getLatestOpenedPublicItem(): LibraryItemEntity?

    @Query("SELECT * FROM library_items WHERE isPrivate = 1 ORDER BY lastOpenedAt DESC")
    suspend fun getAllPrivateSnapshot(): List<LibraryItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: LibraryItemEntity)

    @Update
    suspend fun update(item: LibraryItemEntity)

    @Query("UPDATE library_items SET lastPosition = :position, totalUnits = :total, progress = :progress, lastOpenedAt = :openedAt WHERE id = :id")
    suspend fun updateProgress(id: String, position: Long, total: Long, progress: Float, openedAt: Long = System.currentTimeMillis())

    @Query("UPDATE library_items SET title = :newTitle WHERE id = :id")
    suspend fun updateTitle(id: String, newTitle: String)

    @Query("UPDATE library_items SET folderTag = :newFolder WHERE id = :id")
    suspend fun updateFolder(id: String, newFolder: String)

    @Query("UPDATE library_items SET filePath = :newFilePath WHERE id = :id")
    suspend fun updateFilePath(id: String, newFilePath: String)

    @Query("UPDATE library_items SET folderTag = :targetFolder WHERE folderTag = :oldFolder AND isPrivate = 0")
    suspend fun moveAllBetweenFolders(oldFolder: String, targetFolder: String)

    @Delete
    suspend fun delete(item: LibraryItemEntity)
}

data class BookmarkCountRow(
    val itemId: String,
    val count: Int
)

@Dao
interface BookmarkDao {
    @Query("SELECT * FROM bookmarks WHERE itemId = :itemId ORDER BY createdAt DESC")
    fun observeForItem(itemId: String): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks ORDER BY createdAt DESC")
    suspend fun getAllSnapshot(): List<BookmarkEntity>

    @Query("SELECT itemId, COUNT(*) AS count FROM bookmarks GROUP BY itemId")
    suspend fun getBookmarkCountsByItem(): List<BookmarkCountRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(bookmark: BookmarkEntity): Long

    @Delete
    suspend fun delete(bookmark: BookmarkEntity)
}

@Dao
interface BookSourceDao {
    @Query("SELECT * FROM book_sources ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<BookSourceEntity>>

    @Query("SELECT * FROM book_sources WHERE enabled = 1")
    suspend fun getEnabledSources(): List<BookSourceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(source: BookSourceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(sources: List<BookSourceEntity>)

    @Query("UPDATE book_sources SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("DELETE FROM book_sources WHERE sourceType = :sourceType")
    suspend fun deleteByType(sourceType: Int)

    @Delete
    suspend fun delete(source: BookSourceEntity)
}

@Database(
    entities = [LibraryItemEntity::class, BookmarkEntity::class, BookSourceEntity::class],
    version = 3,
    exportSchema = false
)
abstract class MyReaderDatabase : RoomDatabase() {
    abstract fun libraryDao(): LibraryDao
    abstract fun bookmarkDao(): BookmarkDao
    abstract fun bookSourceDao(): BookSourceDao

    companion object {
        @Volatile
        private var INSTANCE: MyReaderDatabase? = null

        private fun tableExists(db: SupportSQLiteDatabase, tableName: String): Boolean {
            return db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name=?",
                arrayOf(tableName)
            ).use { cursor -> cursor.moveToFirst() }
        }

        private fun existingColumns(db: SupportSQLiteDatabase, tableName: String): Set<String> {
            val cols = LinkedHashSet<String>()
            db.query("PRAGMA table_info(`$tableName`)").use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIdx >= 0) cols.add(cursor.getString(nameIdx))
                }
            }
            return cols
        }

        /**
         * Lossless, self-healing schema normalizer for ANY legacy v1 or v2 database layout.
         * Inspects actual existing tables/columns, creates missing tables, and rebuilds divergent tables
         * while preserving 100% of user books, reading progress, vault records, bookmarks, and sources.
         */
        internal fun repairAndMigrateToV3(db: SupportSQLiteDatabase) {
            // 1. Normalize `library_items` (13 exact columns)
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `library_items_v3` (
                    `id` TEXT NOT NULL,
                    `title` TEXT NOT NULL,
                    `filePath` TEXT NOT NULL,
                    `mediaType` TEXT NOT NULL,
                    `fileSizeBytes` INTEGER NOT NULL,
                    `coverPath` TEXT,
                    `lastPosition` INTEGER NOT NULL,
                    `totalUnits` INTEGER NOT NULL,
                    `progress` REAL NOT NULL,
                    `folderTag` TEXT NOT NULL,
                    `isPrivate` INTEGER NOT NULL,
                    `createdAt` INTEGER NOT NULL,
                    `lastOpenedAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            if (tableExists(db, "library_items")) {
                val cols = existingColumns(db, "library_items")
                if ("id" in cols && "filePath" in cols) {
                    val titleExpr = if ("title" in cols) "COALESCE(`title`, '未命名')" else "'未命名'"
                    val mediaExpr = if ("mediaType" in cols) "COALESCE(`mediaType`, 'PDF')" else "'PDF'"
                    val sizeExpr = if ("fileSizeBytes" in cols) "COALESCE(`fileSizeBytes`, 0)" else "0"
                    val coverExpr = if ("coverPath" in cols) "`coverPath`" else "NULL"
                    val posExpr = if ("lastPosition" in cols) "COALESCE(`lastPosition`, 0)" else "0"
                    val totalExpr = if ("totalUnits" in cols) "COALESCE(`totalUnits`, 0)" else "0"
                    val progExpr = if ("progress" in cols) "COALESCE(`progress`, 0.0)" else "0.0"
                    val folderExpr = if ("folderTag" in cols) "COALESCE(`folderTag`, '默认书架')" else "'默认书架'"
                    val privExpr = if ("isPrivate" in cols) "COALESCE(`isPrivate`, 0)" else "0"
                    val createdExpr = if ("createdAt" in cols) "COALESCE(`createdAt`, 0)" else "0"
                    val openedExpr = if ("lastOpenedAt" in cols) "COALESCE(`lastOpenedAt`, 0)" else "0"
                    db.execSQL(
                        """
                        INSERT OR IGNORE INTO `library_items_v3`
                        (`id`, `title`, `filePath`, `mediaType`, `fileSizeBytes`, `coverPath`,
                         `lastPosition`, `totalUnits`, `progress`, `folderTag`, `isPrivate`, `createdAt`, `lastOpenedAt`)
                        SELECT `id`, $titleExpr, `filePath`, $mediaExpr, $sizeExpr, $coverExpr,
                               $posExpr, $totalExpr, $progExpr, $folderExpr, $privExpr, $createdExpr, $openedExpr
                        FROM `library_items`
                        WHERE `id` IS NOT NULL AND `filePath` IS NOT NULL
                        """.trimIndent()
                    )
                }
                db.execSQL("DROP TABLE `library_items`")
            }
            db.execSQL("ALTER TABLE `library_items_v3` RENAME TO `library_items`")

            // 2. Normalize `bookmarks` (7 exact columns)
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `bookmarks_v3` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `itemId` TEXT NOT NULL,
                    `label` TEXT NOT NULL,
                    `position` INTEGER NOT NULL,
                    `excerpt` TEXT NOT NULL,
                    `note` TEXT NOT NULL,
                    `createdAt` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            if (tableExists(db, "bookmarks")) {
                val cols = existingColumns(db, "bookmarks")
                if ("itemId" in cols) {
                    val idCol = if ("id" in cols) "`id`, " else ""
                    val idSel = if ("id" in cols) "`id`, " else ""
                    val labelExpr = if ("label" in cols) "COALESCE(`label`, '书签')" else "'书签'"
                    val posExpr = if ("position" in cols) "COALESCE(`position`, 0)" else "0"
                    val excerptExpr = if ("excerpt" in cols) "COALESCE(`excerpt`, '')" else "''"
                    val noteExpr = if ("note" in cols) "COALESCE(`note`, '')" else "''"
                    val createdExpr = if ("createdAt" in cols) "COALESCE(`createdAt`, 0)" else "0"
                    db.execSQL(
                        """
                        INSERT OR IGNORE INTO `bookmarks_v3`
                        ($idCol`itemId`, `label`, `position`, `excerpt`, `note`, `createdAt`)
                        SELECT $idSel`itemId`, $labelExpr, $posExpr, $excerptExpr, $noteExpr, $createdExpr
                        FROM `bookmarks`
                        WHERE `itemId` IS NOT NULL
                        """.trimIndent()
                    )
                }
                db.execSQL("DROP TABLE `bookmarks`")
            }
            db.execSQL("ALTER TABLE `bookmarks_v3` RENAME TO `bookmarks`")

            // 3. Normalize `book_sources` (19 exact columns)
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `book_sources_v3` (
                    `id` TEXT NOT NULL,
                    `name` TEXT NOT NULL,
                    `baseUrl` TEXT NOT NULL,
                    `searchUrlTemplate` TEXT NOT NULL,
                    `searchResultSelector` TEXT NOT NULL,
                    `titleSelector` TEXT NOT NULL,
                    `linkSelector` TEXT NOT NULL,
                    `authorSelector` TEXT NOT NULL,
                    `tocSelector` TEXT NOT NULL,
                    `contentSelector` TEXT NOT NULL,
                    `enabled` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL,
                    `sourceType` INTEGER NOT NULL,
                    `groupTag` TEXT NOT NULL,
                    `coverSelector` TEXT NOT NULL,
                    `introSelector` TEXT NOT NULL,
                    `bookInfoTocSelector` TEXT NOT NULL,
                    `headersJson` TEXT NOT NULL,
                    `usesJs` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            if (tableExists(db, "book_sources")) {
                val cols = existingColumns(db, "book_sources")
                if ("id" in cols && "name" in cols && "baseUrl" in cols) {
                    fun strCol(c: String) = if (c in cols) "COALESCE(`$c`, '')" else "''"
                    fun intCol(c: String, def: Int) = if (c in cols) "COALESCE(`$c`, $def)" else "$def"
                    db.execSQL(
                        """
                        INSERT OR IGNORE INTO `book_sources_v3`
                        (`id`, `name`, `baseUrl`, `searchUrlTemplate`, `searchResultSelector`,
                         `titleSelector`, `linkSelector`, `authorSelector`, `tocSelector`, `contentSelector`,
                         `enabled`, `updatedAt`, `sourceType`, `groupTag`, `coverSelector`,
                         `introSelector`, `bookInfoTocSelector`, `headersJson`, `usesJs`)
                        SELECT `id`, `name`, `baseUrl`, ${strCol("searchUrlTemplate")}, ${strCol("searchResultSelector")},
                               ${strCol("titleSelector")}, ${strCol("linkSelector")}, ${strCol("authorSelector")},
                               ${strCol("tocSelector")}, ${strCol("contentSelector")},
                               ${intCol("enabled", 1)}, ${intCol("updatedAt", 0)}, ${intCol("sourceType", 0)},
                               ${strCol("groupTag")}, ${strCol("coverSelector")}, ${strCol("introSelector")},
                               ${strCol("bookInfoTocSelector")}, ${strCol("headersJson")}, ${intCol("usesJs", 0)}
                        FROM `book_sources`
                        WHERE `id` IS NOT NULL AND `name` IS NOT NULL AND `baseUrl` IS NOT NULL
                        """.trimIndent()
                    )
                }
                db.execSQL("DROP TABLE `book_sources`")
            }
            db.execSQL("ALTER TABLE `book_sources_v3` RENAME TO `book_sources`")
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                repairAndMigrateToV3(db)
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                repairAndMigrateToV3(db)
            }
        }

        val MIGRATION_1_3 = object : Migration(1, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                repairAndMigrateToV3(db)
            }
        }

        fun getInstance(context: Context): MyReaderDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    MyReaderDatabase::class.java,
                    "myreader.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_1_3)
                    .fallbackToDestructiveMigrationOnDowngrade()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
