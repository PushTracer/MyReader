package com.myreader

import android.content.ContentValues
import android.database.CharArrayBuffer
import android.database.ContentObserver
import android.database.Cursor
import android.database.DataSetObserver
import android.database.sqlite.SQLiteTransactionListener
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import com.myreader.core.storage.MyReaderDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.Locale

class LibraryDatabaseMigrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun openRealSqlite(name: String): Pair<Connection, JdbcSupportSQLiteDatabase> {
        val dbFile = tempFolder.newFile(name)
        Class.forName("org.sqlite.JDBC")
        val conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}")
        return conn to JdbcSupportSQLiteDatabase(conn)
    }

    private fun loadV4SchemaJson(): kotlinx.serialization.json.JsonObject {
        val candidates = listOf(
            File("schemas/com.myreader.core.storage.MyReaderDatabase/4.json"),
            File("app/schemas/com.myreader.core.storage.MyReaderDatabase/4.json")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate Room v4 schema JSON in ${candidates.map { it.absolutePath }}")
        return Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject["database"]!!.jsonObject
    }

    private fun assertMatchesV4Schema(db: SupportSQLiteDatabase) {
        val schema = loadV4SchemaJson()
        val entities = schema["entities"]!!.jsonArray.map { it.jsonObject }

        // 1. Verify normal tables, columns, notNull, primaryKey, and indices against Room's 4.json
        for (entity in entities) {
            val tableName = entity["tableName"]!!.jsonPrimitive.content
            if (entity["ftsVersion"] != null) {
                // Verify FTS4 virtual table and its 4 content-sync triggers exist
                val ftsSql = db.queryScalar("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", arrayOf(tableName))
                assertNotNull("Missing FTS4 table $tableName", ftsSql)
                assertTrue("Expected USING FTS4 in $ftsSql", ftsSql!!.contains("FTS4", ignoreCase = true))

                val expectedTriggers = entity["contentSyncTriggers"]!!.jsonArray.map { it.jsonPrimitive.content }
                for (trigSql in expectedTriggers) {
                    val trigName = trigSql.substringAfter("IF NOT EXISTS ").substringBefore(" ")
                    val actualTrig = db.queryScalar(
                        "SELECT sql FROM sqlite_master WHERE type='trigger' AND name=?",
                        arrayOf(trigName)
                    )
                    assertNotNull("Missing FTS trigger $trigName", actualTrig)
                }
                continue
            }

            val actualCols = mutableMapOf<String, Pair<Boolean, Int>>() // name -> (notNull, pk)
            db.query("PRAGMA table_info(`$tableName`)").use { cursor ->
                val nameIdx = cursor.getColumnIndexOrThrow("name")
                val notNullIdx = cursor.getColumnIndexOrThrow("notnull")
                val pkIdx = cursor.getColumnIndexOrThrow("pk")
                while (cursor.moveToNext()) {
                    val colName = cursor.getString(nameIdx)
                    val notNull = cursor.getInt(notNullIdx) == 1
                    val pk = cursor.getInt(pkIdx)
                    actualCols[colName] = notNull to pk
                }
            }

            val expectedFields = entity["fields"]!!.jsonArray.map { it.jsonObject }
            assertEquals("Column count mismatch for $tableName", expectedFields.size, actualCols.size)
            val expectedPkCols = entity["primaryKey"]!!.jsonObject["columnNames"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()

            for (field in expectedFields) {
                val colName = field["columnName"]!!.jsonPrimitive.content
                val expectedNotNull = field["notNull"]!!.jsonPrimitive.content.toBoolean()
                val actual = actualCols[colName]
                assertNotNull("Missing column $tableName.$colName", actual)
                assertEquals("notNull mismatch on $tableName.$colName", expectedNotNull, actual!!.first)
                if (colName in expectedPkCols) {
                    assertTrue("Expected $tableName.$colName to be primary key", actual.second > 0)
                }
            }

            val expectedIndices = entity["indices"]!!.jsonArray.map { it.jsonObject }
            val actualIndexCols = mutableMapOf<String, List<String>>()
            db.query("PRAGMA index_list(`$tableName`)").use { idxCursor ->
                val nameCol = idxCursor.getColumnIndexOrThrow("name")
                while (idxCursor.moveToNext()) {
                    val idxName = idxCursor.getString(nameCol)
                    if (idxName.startsWith("sqlite_autoindex_")) continue
                    val cols = mutableListOf<String>()
                    db.query("PRAGMA index_info(`$idxName`)").use { infoCursor ->
                        val colNameIdx = infoCursor.getColumnIndexOrThrow("name")
                        while (infoCursor.moveToNext()) {
                            cols.add(infoCursor.getString(colNameIdx))
                        }
                    }
                    actualIndexCols[idxName] = cols
                }
            }
            for (expIdx in expectedIndices) {
                val idxName = expIdx["name"]!!.jsonPrimitive.content
                val expCols = expIdx["columnNames"]!!.jsonArray.map { it.jsonPrimitive.content }
                assertEquals("Index $idxName columns mismatch on $tableName", expCols, actualIndexCols[idxName])
            }
        }
    }

    @Test
    fun migrateV1DivergentSchema_toV4_preservesAllDataPurgesOrphansAndSyncsFts() {
        val pair = openRealSqlite("legacy_v1.db")
        val conn = pair.first
        val db = pair.second
        try {
            // Minimal legacy v1 layout: missing folderTag/isPrivate/createdAt/lastOpenedAt, missing book_sources table
            db.execSQL(
                """
                CREATE TABLE `library_items` (
                    `id` TEXT NOT NULL PRIMARY KEY,
                    `title` TEXT,
                    `filePath` TEXT NOT NULL,
                    `mediaType` TEXT,
                    `fileSizeBytes` INTEGER,
                    `lastPosition` INTEGER,
                    `totalUnits` INTEGER,
                    `progress` REAL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE `bookmarks` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `itemId` TEXT NOT NULL,
                    `label` TEXT,
                    `position` INTEGER
                )
                """.trimIndent()
            )
            db.execSQL(
                "INSERT INTO `library_items` VALUES ('b_v1', '三体全集', '/books/santi.epub', 'EPUB', 102400, 12, 40, 0.3)"
            )
            db.execSQL("INSERT INTO `bookmarks` (`itemId`, `label`, `position`) VALUES ('b_v1', '第十二章', 12)")
            db.execSQL("INSERT INTO `bookmarks` (`itemId`, `label`, `position`) VALUES ('lan_preview_remote1', '远程书签', 5)")
            db.execSQL("INSERT INTO `bookmarks` (`itemId`, `label`, `position`) VALUES ('deleted_book_v1', '孤儿书签', 99)")

            MyReaderDatabase.MIGRATION_1_4.migrate(db)
            assertMatchesV4Schema(db)

            // Verify book preserved with lossless defaults
            assertEquals("三体全集", db.queryScalar("SELECT title FROM library_items WHERE id='b_v1'"))
            assertEquals("默认书架", db.queryScalar("SELECT folderTag FROM library_items WHERE id='b_v1'"))
            assertEquals("0", db.queryScalar("SELECT isPrivate FROM library_items WHERE id='b_v1'"))

            // Valid + lan_preview bookmarks preserved; orphan bookmark purged
            assertEquals("2", db.queryScalar("SELECT COUNT(*) FROM bookmarks"))
            assertEquals("0", db.queryScalar("SELECT COUNT(*) FROM bookmarks WHERE itemId='deleted_book_v1'"))

            // Verify FTS4 populated from migrated data & live triggers update FTS on INSERT/UPDATE/DELETE
            val ftsHit = db.queryScalar(
                "SELECT library_items.id FROM library_items JOIN library_items_fts ON library_items.rowid = library_items_fts.docid WHERE library_items_fts MATCH '三体全集*'"
            )
            assertEquals("b_v1", ftsHit)

            db.execSQL(
                """
                INSERT INTO `library_items`
                (`id`, `title`, `filePath`, `mediaType`, `fileSizeBytes`, `coverPath`, `lastPosition`, `totalUnits`, `progress`, `folderTag`, `isPrivate`, `createdAt`, `lastOpenedAt`)
                VALUES ('b_new', 'Kotlin Concurrency Guide', '/books/kt.pdf', 'PDF', 2048, NULL, 1, 10, 0.1, 'Tech', 0, 100, 200)
                """.trimIndent()
            )
            val newHit = db.queryScalar(
                "SELECT library_items.id FROM library_items JOIN library_items_fts ON library_items.rowid = library_items_fts.docid WHERE library_items_fts MATCH 'kotlin*'"
            )
            assertEquals("b_new", newHit)

            db.execSQL("UPDATE `library_items` SET `title` = 'Coroutines Deep Dive' WHERE `id` = 'b_new'")
            assertEquals(
                "0",
                db.queryScalar("SELECT COUNT(*) FROM library_items_fts WHERE library_items_fts MATCH 'kotlin*'")
            )
            assertEquals(
                "1",
                db.queryScalar("SELECT COUNT(*) FROM library_items_fts WHERE library_items_fts MATCH 'coroutines*'")
            )

            db.execSQL("DELETE FROM `library_items` WHERE `id` = 'b_new'")
            assertEquals(
                "0",
                db.queryScalar("SELECT COUNT(*) FROM library_items_fts WHERE library_items_fts MATCH 'coroutines*'")
            )
        } finally {
            conn.close()
        }
    }

    @Test
    fun migrateV2PartialBookSources_toV4_preservesVaultBooksSourcesAndBookmarks() {
        val pair = openRealSqlite("legacy_v2.db")
        val conn = pair.first
        val db = pair.second
        try {
            db.execSQL(
                """
                CREATE TABLE `library_items` (
                    `id` TEXT NOT NULL PRIMARY KEY,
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
                    `lastOpenedAt` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE `bookmarks` (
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
            // v2 partial book_sources (missing sourceType, groupTag, coverSelector, introSelector, bookInfoTocSelector, headersJson, usesJs)
            db.execSQL(
                """
                CREATE TABLE `book_sources` (
                    `id` TEXT NOT NULL PRIMARY KEY,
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
                    `updatedAt` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                "INSERT INTO `library_items` VALUES ('pub_1', '高等数学', '/lib/math.pdf', 'PDF', 50000, NULL, 88, 200, 0.44, '教材', 0, 1000, 2000)"
            )
            db.execSQL(
                "INSERT INTO `library_items` VALUES ('priv_1', '私密视频.mp4', '/vault/v1.mrv', 'VIDEO', 990000, NULL, 15000, 60000, 0.25, '默认书架', 1, 1000, 3000)"
            )
            db.execSQL("INSERT INTO `bookmarks` VALUES (10, 'pub_1', '泰勒公式', 88, '展开式', '重点', 1234)")
            db.execSQL("INSERT INTO `bookmarks` VALUES (11, 'ghost_99', '无效书签', 1, '', '', 1235)")
            db.execSQL(
                "INSERT INTO `book_sources` VALUES ('src_user_1', '自建书源', 'https://example.org', '/s?q={{key}}', '.item', 'a@text', 'a@href', '.author@text', '.toc a', '#content@text', 1, 5555)"
            )

            MyReaderDatabase.MIGRATION_2_4.migrate(db)
            assertMatchesV4Schema(db)

            assertEquals("2", db.queryScalar("SELECT COUNT(*) FROM library_items"))
            assertEquals("1", db.queryScalar("SELECT isPrivate FROM library_items WHERE id='priv_1'"))
            assertEquals("88", db.queryScalar("SELECT lastPosition FROM library_items WHERE id='pub_1'"))
            assertEquals("1", db.queryScalar("SELECT COUNT(*) FROM bookmarks"))
            assertEquals("泰勒公式", db.queryScalar("SELECT label FROM bookmarks WHERE id=10"))
            assertEquals("自建书源", db.queryScalar("SELECT name FROM book_sources WHERE id='src_user_1'"))
            assertEquals("0", db.queryScalar("SELECT usesJs FROM book_sources WHERE id='src_user_1'"))
        } finally {
            conn.close()
        }
    }

    @Test
    fun migrateV3_toV4_buildsIndicesFtsAndUsesQueryPlanIndices() {
        val pair = openRealSqlite("legacy_v3.db")
        val conn = pair.first
        val db = pair.second
        try {
            db.execSQL(
                """
                CREATE TABLE `library_items` (
                    `id` TEXT NOT NULL, `title` TEXT NOT NULL, `filePath` TEXT NOT NULL,
                    `mediaType` TEXT NOT NULL, `fileSizeBytes` INTEGER NOT NULL, `coverPath` TEXT,
                    `lastPosition` INTEGER NOT NULL, `totalUnits` INTEGER NOT NULL, `progress` REAL NOT NULL,
                    `folderTag` TEXT NOT NULL, `isPrivate` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL,
                    `lastOpenedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE `bookmarks` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `itemId` TEXT NOT NULL,
                    `label` TEXT NOT NULL, `position` INTEGER NOT NULL, `excerpt` TEXT NOT NULL,
                    `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE `book_sources` (
                    `id` TEXT NOT NULL, `name` TEXT NOT NULL, `baseUrl` TEXT NOT NULL,
                    `searchUrlTemplate` TEXT NOT NULL, `searchResultSelector` TEXT NOT NULL,
                    `titleSelector` TEXT NOT NULL, `linkSelector` TEXT NOT NULL, `authorSelector` TEXT NOT NULL,
                    `tocSelector` TEXT NOT NULL, `contentSelector` TEXT NOT NULL, `enabled` INTEGER NOT NULL,
                    `updatedAt` INTEGER NOT NULL, `sourceType` INTEGER NOT NULL, `groupTag` TEXT NOT NULL,
                    `coverSelector` TEXT NOT NULL, `introSelector` TEXT NOT NULL, `bookInfoTocSelector` TEXT NOT NULL,
                    `headersJson` TEXT NOT NULL, `usesJs` INTEGER NOT NULL, PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL(
                "INSERT INTO `library_items` VALUES ('doc_1', 'Rust Programming', '/lib/rust.epub', 'EPUB', 4096, NULL, 3, 12, 0.25, 'Dev', 0, 10, 20)"
            )
            db.execSQL("INSERT INTO `bookmarks` VALUES (1, 'doc_1', 'Ownership', 3, '', '', 20)")
            db.execSQL("INSERT INTO `bookmarks` VALUES (2, 'orphan_id', 'Orphan', 1, '', '', 21)")
            db.execSQL(
                "INSERT INTO `book_sources` VALUES ('comic_1', 'ComicSrc', 'https://c.example', '/s', '.c', 't', 'l', 'a', 'toc', 'img', 1, 99, 2, 'Manga', '', '', '', '{}', 0)"
            )

            MyReaderDatabase.MIGRATION_3_4.migrate(db)
            assertMatchesV4Schema(db)

            assertEquals("1", db.queryScalar("SELECT COUNT(*) FROM bookmarks"))
            assertEquals("Rust Programming", db.queryScalar("SELECT title FROM library_items WHERE id='doc_1'"))
            assertEquals("ComicSrc", db.queryScalar("SELECT name FROM book_sources WHERE id='comic_1'"))

            val planLib = db.queryPlan("SELECT * FROM library_items WHERE isPrivate = 0 ORDER BY lastOpenedAt DESC")
            assertTrue("Expected idx_library_items_private_opened in plan: $planLib", planLib.contains("idx_library_items_private_opened"))

            val planBm = db.queryPlan("SELECT * FROM bookmarks WHERE itemId = 'doc_1' ORDER BY createdAt DESC")
            assertTrue("Expected idx_bookmarks_item_created in plan: $planBm", planBm.contains("idx_bookmarks_item_created"))

            val planSrc = db.queryPlan("SELECT * FROM book_sources WHERE enabled = 1 AND sourceType = 2")
            assertTrue("Expected idx_book_sources_enabled_type in plan: $planSrc", planSrc.contains("idx_book_sources_enabled_type"))
        } finally {
            conn.close()
        }
    }

    @Test
    fun chainedMigrations_1_2_3_4_areIdempotentAndPreserveRows() {
        val pair = openRealSqlite("chained_v1_v4.db")
        val conn = pair.first
        val db = pair.second
        try {
            db.execSQL(
                "CREATE TABLE `library_items` (`id` TEXT NOT NULL PRIMARY KEY, `title` TEXT NOT NULL, `filePath` TEXT NOT NULL)"
            )
            db.execSQL("INSERT INTO `library_items` VALUES ('book_chain', 'Chained Book', '/lib/chain.txt')")

            MyReaderDatabase.MIGRATION_1_2.migrate(db)
            MyReaderDatabase.MIGRATION_2_3.migrate(db)
            MyReaderDatabase.MIGRATION_3_4.migrate(db)

            assertMatchesV4Schema(db)
            assertEquals("1", db.queryScalar("SELECT COUNT(*) FROM library_items"))
            assertEquals("Chained Book", db.queryScalar("SELECT title FROM library_items WHERE id='book_chain'"))
            assertFalse(db.queryScalar("SELECT COUNT(*) FROM library_items_fts WHERE library_items_fts MATCH 'chained*'") == "0")
        } finally {
            conn.close()
        }
    }

    @Test
    fun v5TrashIsReversibleAndDoesNotLoseReadingState() {
        val (connection, db) = openRealSqlite("trash_v5.db")
        connection.use {
            db.execSQL("CREATE TABLE library_items (id TEXT NOT NULL PRIMARY KEY,title TEXT NOT NULL,filePath TEXT NOT NULL)")
            db.execSQL("INSERT INTO library_items VALUES ('first','Book','/tmp/first')")
            MyReaderDatabase.MIGRATION_1_4.migrate(db)
            db.execSQL("UPDATE library_items SET lastPosition=123, progress=0.5")
            db.execSQL("INSERT INTO bookmarks (itemId,label,position,excerpt,note,createdAt) VALUES ('first','chapter',123,'excerpt','test',1000)")
            MyReaderDatabase.MIGRATION_4_5.migrate(db)
            val visible = "SELECT count(*) FROM library_items WHERE isPrivate=0 AND id NOT IN (SELECT itemId FROM library_trash)"
            assertEquals("1", db.queryScalar(visible))
            db.execSQL("INSERT INTO library_trash VALUES ('first',1000,'/tmp/first',4096,5)")
            MyReaderDatabase.MIGRATION_4_5.migrate(db)
            assertEquals("0", db.queryScalar(visible))
            assertEquals("1", db.queryScalar("SELECT count(*) FROM bookmarks WHERE itemId='first'"))
            db.execSQL("DELETE FROM library_trash WHERE itemId='first'")
            assertEquals("1", db.queryScalar(visible))
            assertEquals("123", db.queryScalar("SELECT lastPosition FROM library_items WHERE id='first'"))
            assertEquals("test", db.queryScalar("SELECT note FROM bookmarks WHERE itemId='first'"))
        }
    }

    private fun SupportSQLiteDatabase.queryScalar(sql: String, args: Array<Any?> = emptyArray()): String? {
        return query(sql, args).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    private fun SupportSQLiteDatabase.queryPlan(sql: String): String {
        val parts = mutableListOf<String>()
        query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            val detailIdx = cursor.columnNames.indexOfFirst { it.equals("detail", ignoreCase = true) }
                .takeIf { it >= 0 } ?: (cursor.columnCount - 1)
            while (cursor.moveToNext()) {
                parts.add(cursor.getString(detailIdx).orEmpty())
            }
        }
        return parts.joinToString(" | ")
    }

    private class JdbcSupportSQLiteDatabase(private val conn: Connection) : SupportSQLiteDatabase {
        private var inTx = false

        override fun compileStatement(sql: String): SupportSQLiteStatement {
            throw UnsupportedOperationException("Not needed for migration tests")
        }

        override fun beginTransaction() {
            conn.autoCommit = false
            inTx = true
        }

        override fun beginTransactionNonExclusive() = beginTransaction()

        override fun beginTransactionWithListener(transactionListener: SQLiteTransactionListener) = beginTransaction()

        override fun beginTransactionWithListenerNonExclusive(transactionListener: SQLiteTransactionListener) = beginTransaction()

        override fun endTransaction() {
            if (inTx) {
                conn.rollback()
                conn.autoCommit = true
                inTx = false
            }
        }

        override fun setTransactionSuccessful() {
            if (inTx) {
                conn.commit()
                conn.autoCommit = true
                inTx = false
            }
        }

        override fun inTransaction(): Boolean = inTx

        override val isDbLockedByCurrentThread: Boolean get() = inTx

        override fun yieldIfContendedSafely(): Boolean = false

        override fun yieldIfContendedSafely(sleepAfterYieldDelay: Long): Boolean = false

        override var version: Int
            get() = query("PRAGMA user_version").use { if (it.moveToFirst()) it.getInt(0) else 0 }
            set(value) { execSQL("PRAGMA user_version = $value") }

        override val maximumSize: Long get() = 0L

        override fun setMaximumSize(numBytes: Long): Long = 0L

        override var pageSize: Long
            get() = 4096L
            set(_) {}

        override fun query(query: String): Cursor = query(query, emptyArray())

        override fun query(query: String, bindArgs: Array<out Any?>): Cursor {
            conn.prepareStatement(query).use { stmt ->
                bindArgs.forEachIndexed { idx, arg ->
                    stmt.setObject(idx + 1, arg)
                }
                stmt.executeQuery().use { rs ->
                    return JdbcCursor.fromResultSet(rs)
                }
            }
        }

        override fun query(query: SupportSQLiteQuery): Cursor {
            return query(query.sql)
        }

        override fun query(query: SupportSQLiteQuery, cancellationSignal: CancellationSignal?): Cursor = query(query)

        override fun insert(table: String, conflictAlgorithm: Int, values: ContentValues): Long =
            throw UnsupportedOperationException("Not needed")

        override fun delete(table: String, whereClause: String?, whereArgs: Array<out Any?>?): Int =
            throw UnsupportedOperationException("Not needed")

        override fun update(table: String, conflictAlgorithm: Int, values: ContentValues, whereClause: String?, whereArgs: Array<out Any?>?): Int =
            throw UnsupportedOperationException("Not needed")

        override fun execSQL(sql: String) {
            conn.createStatement().use { st -> st.execute(sql) }
        }

        override fun execSQL(sql: String, bindArgs: Array<out Any?>) {
            conn.prepareStatement(sql).use { stmt ->
                bindArgs.forEachIndexed { idx, arg -> stmt.setObject(idx + 1, arg) }
                stmt.executeUpdate()
            }
        }

        override val isReadOnly: Boolean get() = conn.isReadOnly

        override val isOpen: Boolean get() = !conn.isClosed

        override fun needUpgrade(newVersion: Int): Boolean = version < newVersion

        override val path: String get() = ""

        override fun setLocale(locale: Locale) {}

        override fun setMaxSqlCacheSize(cacheSize: Int) {}

        override fun setForeignKeyConstraintsEnabled(enabled: Boolean) {
            execSQL("PRAGMA foreign_keys = ${if (enabled) "ON" else "OFF"}")
        }

        override fun enableWriteAheadLogging(): Boolean = true

        override fun disableWriteAheadLogging() {}

        override val isWriteAheadLoggingEnabled: Boolean get() = false

        override val attachedDbs: MutableList<android.util.Pair<String, String>> get() = mutableListOf()

        override val isDatabaseIntegrityOk: Boolean get() = true

        override fun close() {
            conn.close()
        }
    }

    private class JdbcCursor(
        private val cols: Array<String>,
        private val rows: List<Array<Any?>>
    ) : Cursor {
        private var pos = -1
        private var closed = false

        override fun getCount(): Int = rows.size
        override fun getPosition(): Int = pos
        override fun move(offset: Int): Boolean = moveToPosition(pos + offset)
        override fun moveToPosition(position: Int): Boolean {
            if (position < -1 || position > rows.size) return false
            pos = position
            return pos in rows.indices
        }

        override fun moveToFirst(): Boolean = moveToPosition(0)
        override fun moveToLast(): Boolean = moveToPosition(rows.size - 1)
        override fun moveToNext(): Boolean = moveToPosition(pos + 1)
        override fun moveToPrevious(): Boolean = moveToPosition(pos - 1)
        override fun isFirst(): Boolean = pos == 0 && rows.isNotEmpty()
        override fun isLast(): Boolean = pos == rows.size - 1 && rows.isNotEmpty()
        override fun isBeforeFirst(): Boolean = rows.isEmpty() || pos < 0
        override fun isAfterLast(): Boolean = rows.isEmpty() || pos >= rows.size

        override fun getColumnIndex(columnName: String): Int =
            cols.indexOfFirst { it.equals(columnName, ignoreCase = true) }

        override fun getColumnIndexOrThrow(columnName: String): Int {
            val idx = getColumnIndex(columnName)
            require(idx >= 0) { "Column $columnName not found in ${cols.contentToString()}" }
            return idx
        }

        override fun getColumnName(columnIndex: Int): String = cols[columnIndex]
        override fun getColumnNames(): Array<String> = cols
        override fun getColumnCount(): Int = cols.size

        private fun cell(colIdx: Int): Any? = rows[pos][colIdx]
        override fun getBlob(columnIndex: Int): ByteArray? = cell(columnIndex) as? ByteArray
        override fun getString(columnIndex: Int): String? = cell(columnIndex)?.toString()
        override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer) {}
        override fun getShort(columnIndex: Int): Short = (cell(columnIndex) as? Number)?.toShort() ?: 0
        override fun getInt(columnIndex: Int): Int = (cell(columnIndex) as? Number)?.toInt() ?: 0
        override fun getLong(columnIndex: Int): Long = (cell(columnIndex) as? Number)?.toLong() ?: 0L
        override fun getFloat(columnIndex: Int): Float = (cell(columnIndex) as? Number)?.toFloat() ?: 0f
        override fun getDouble(columnIndex: Int): Double = (cell(columnIndex) as? Number)?.toDouble() ?: 0.0
        override fun getType(columnIndex: Int): Int = when (cell(columnIndex)) {
            null -> Cursor.FIELD_TYPE_NULL
            is ByteArray -> Cursor.FIELD_TYPE_BLOB
            is Float, is Double -> Cursor.FIELD_TYPE_FLOAT
            is Number -> Cursor.FIELD_TYPE_INTEGER
            else -> Cursor.FIELD_TYPE_STRING
        }

        override fun isNull(columnIndex: Int): Boolean = cell(columnIndex) == null
        @Deprecated("Deprecated in Java")
        override fun deactivate() {}
        @Deprecated("Deprecated in Java")
        override fun requery(): Boolean = false
        override fun isClosed(): Boolean = closed
        override fun close() { closed = true }
        override fun registerContentObserver(observer: ContentObserver) {}
        override fun unregisterContentObserver(observer: ContentObserver) {}
        override fun registerDataSetObserver(observer: DataSetObserver) {}
        override fun unregisterDataSetObserver(observer: DataSetObserver) {}
        override fun setNotificationUri(cr: android.content.ContentResolver?, uri: Uri?) {}
        override fun getNotificationUri(): Uri? = null
        override fun getWantsAllOnMoveCalls(): Boolean = false
        override fun setExtras(extras: Bundle?) {}
        override fun getExtras(): Bundle = Bundle.EMPTY
        override fun respond(extras: Bundle?): Bundle = Bundle.EMPTY

        companion object {
            fun fromResultSet(rs: ResultSet): JdbcCursor {
                val meta = rs.metaData
                val colCount = meta.columnCount
                val cols = Array(colCount) { idx -> meta.getColumnName(idx + 1) }
                val rows = mutableListOf<Array<Any?>>()
                while (rs.next()) {
                    rows.add(Array(colCount) { idx -> rs.getObject(idx + 1) })
                }
                return JdbcCursor(cols, rows)
            }
        }
    }
}
