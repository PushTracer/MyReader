package com.myreader.feature.tablet

import android.content.Context
import android.util.Base64
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.myreader.core.storage.BookmarkDao
import com.myreader.core.storage.BookmarkEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val INK_PREFIX = "myreader:ink:1:"
private const val ENCRYPTED_MARKER = "gcm:"
internal const val MAX_INK_POINTS = 512
private const val MAX_ANCHOR_LENGTH = 64

internal data class TabletNoteAccess(
    val dao: BookmarkDao?,
    val storageId: String? = null,
    val privateKey: (() -> SecretKey)? = null,
    val sensitive: Boolean = false
)

internal val LocalTabletNoteAccess = staticCompositionLocalOf<TabletNoteAccess?> { null }

internal fun tabletNoteIdentity(vararg components: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (component in components) {
        val bytes = component.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return Base64.encodeToString(digest.digest(), Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)
}

internal val BookmarkEntity.isInkNote: Boolean get() = excerpt.startsWith(INK_PREFIX)
internal val BookmarkEntity.readerNoteLabel: String get() = if (isInkNote) "手写批注" else label
internal val BookmarkEntity.readerNoteDetail: String
    get() = if (isInkNote) note else note.ifBlank { excerpt }

@Composable
internal fun rememberTabletNotes(itemId: String, sessionOnly: Boolean = false): TabletNotes {
    val providedAccess = LocalTabletNoteAccess.current
    val access = if (sessionOnly) TabletNoteAccess(dao = null, sensitive = true) else providedAccess
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val notes = remember(access, itemId) { TabletNotes(access, itemId, scope, context) }
    LaunchedEffect(notes) { notes.observe() }
    return notes
}

internal class TabletNotes(
    private val access: TabletNoteAccess?,
    itemId: String,
    private val scope: CoroutineScope,
    private val context: Context
) {
    private val storageId = access?.storageId ?: itemId
    private val dao = access?.dao
    val isSessionOnly: Boolean get() = dao == null
    private val writeMutex = Mutex()
    private var nextSessionId = -1L
    var entries by mutableStateOf(emptyList<BookmarkEntity>())
        private set
    private var ink by mutableStateOf(emptyMap<Long, Map<String, List<List<Offset>>>>())
    private data class PendingStroke(val position: Long, val anchor: String, val points: List<Offset>)
    private data class SavedStroke(val position: Long, val anchor: String, val points: List<Offset>)
    private var pending by mutableStateOf(emptyMap<String, PendingStroke>())

    fun inkAt(position: Long): Map<String, List<List<Offset>>> {
        val saved = ink[position].orEmpty()
        val active = pending.values.filter { it.position == position }.groupBy({ it.anchor }, { it.points })
        return if (active.isEmpty()) saved else (saved.keys + active.keys).associateWith { anchor ->
            saved[anchor].orEmpty() + active[anchor].orEmpty()
        }
    }

    suspend fun observe() {
        dao?.observeForItem(storageId)?.catch { emit(emptyList()) }?.collect { update(it) }
    }

    fun addBookmark(position: Long, label: String, excerpt: String = "") {
        write {
            insert(BookmarkEntity(
                itemId = storageId, label = label, position = position,
                excerpt = if (access?.sensitive == true) "" else excerpt
            ))
            Toast.makeText(context, "已添加书签", Toast.LENGTH_SHORT).show()
        }
    }

    fun addInk(position: Long, anchor: String, points: List<Offset>) {
        if (points.isEmpty()) return
        val label = "手写批注 · ${UUID.randomUUID()}"
        val row = BookmarkEntity(
            itemId = storageId, position = if (access?.privateKey == null) position else 0L, label = label
        )
        pending = pending + (label to PendingStroke(position, anchor, points))
        write {
            try {
                val payload = withContext(Dispatchers.IO) { encode(row, position, anchor, points) }
                insert(row.copy(excerpt = payload))
            } catch (error: Exception) {
                pending = pending - label
                throw error
            }
        }
    }

    fun delete(entry: BookmarkEntity) = write {
        if (dao == null) update(entries.filter { it.id != entry.id }) else dao.delete(entry)
    }

    private suspend fun insert(row: BookmarkEntity) {
        if (dao == null) update(listOf(row.copy(id = nextSessionId--)) + entries) else dao.insert(row)
    }

    private fun write(action: suspend () -> Unit) {
        // A stroke completed before navigating away still needs its Room write.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (dao == null) {
                    writeMutex.withLock { action() }
                } else {
                    withContext(NonCancellable) { writeMutex.withLock { action() } }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "无法保存书签或手写批注", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun update(rows: List<BookmarkEntity>) {
        val decoded = withContext(Dispatchers.IO) {
            rows.asSequence().filter { it.isInkNote }.mapNotNull { row ->
                runCatching { decode(row)?.let { row.id to it } }.getOrNull()
            }.toMap()
        }
        entries = rows.map { row ->
            val stroke = decoded[row.id]
            if (stroke == null || row.position == stroke.position) row else row.copy(position = stroke.position)
        }
        ink = decoded.values.groupBy { it.position }.mapValues { (_, strokes) ->
            strokes.groupBy({ it.anchor }, { it.points })
        }
        if (pending.isNotEmpty()) pending = pending - rows.map { it.label }.toSet()
    }

    private fun encode(row: BookmarkEntity, position: Long, anchor: String, points: List<Offset>): String {
        val tag = anchor.toByteArray(Charsets.UTF_8)
        require(tag.size <= MAX_ANCHOR_LENGTH && points.size in 1..MAX_INK_POINTS)
        val key = access?.privateKey?.invoke()
        val bytes = ByteBuffer.allocate(1 + tag.size + points.size * 4 + if (key == null) 0 else Long.SIZE_BYTES)
        if (key != null) bytes.putLong(position)
        bytes.put(tag.size.toByte()).put(tag)
        for (point in points) {
            bytes.putShort((point.x * 65535).toInt().toShort())
            bytes.putShort((point.y * 65535).toInt().toShort())
        }
        val cipher = key?.let {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, it)
                updateAAD(aad(row))
            }
        }
        val raw = if (cipher == null) bytes.array() else cipher.iv + cipher.doFinal(bytes.array())
        return INK_PREFIX + (if (cipher == null) "" else ENCRYPTED_MARKER) +
            Base64.encodeToString(raw, Base64.NO_WRAP)
    }

    private fun decode(row: BookmarkEntity): SavedStroke? {
        val payload = row.excerpt.removePrefix(INK_PREFIX)
        if (payload.length > 3200) return null
        val encrypted = payload.startsWith(ENCRYPTED_MARKER)
        if (dao != null && access?.sensitive == true && !encrypted) return null
        val raw = Base64.decode(payload.removePrefix(ENCRYPTED_MARKER), Base64.NO_WRAP)
        val plain = if (encrypted) {
            val key = access?.privateKey?.invoke() ?: return null
            if (raw.size <= 12) return null
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
                updateAAD(aad(row))
                doFinal(raw, 12, raw.size - 12)
            }
        } else raw
        if (plain.size <= if (encrypted) Long.SIZE_BYTES else 0) return null
        val buffer = ByteBuffer.wrap(plain)
        val position = if (encrypted) buffer.long else row.position
        if (position < 0) return null
        val tagLength = buffer.get().toInt()
        val pointBytes = buffer.remaining() - tagLength
        if (tagLength !in 0..MAX_ANCHOR_LENGTH || pointBytes !in 4..(MAX_INK_POINTS * 4) || pointBytes % 4 != 0) return null
        val tag = ByteArray(tagLength)
        buffer.get(tag)
        val points = List(pointBytes / 4) {
            Offset((buffer.short.toInt() and 0xffff) / 65535f, (buffer.short.toInt() and 0xffff) / 65535f)
        }
        return SavedStroke(position, tag.toString(Charsets.UTF_8), points)
    }

    private fun aad(row: BookmarkEntity): ByteArray =
        tabletNoteIdentity(row.itemId, row.position.toString(), row.label).toByteArray(Charsets.UTF_8)
}

@Composable
internal fun ReaderNotesMenu(
    inkEnabled: Boolean,
    onToggleInk: () -> Unit,
    onAddBookmark: () -> Unit,
    onOpenNotes: () -> Unit,
    sessionOnly: Boolean,
    onOpenAssistant: (() -> Unit)? = null
) {
    var expanded by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                Icons.Rounded.EditNote, "书签与手写批注",
                tint = if (inkEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val inkLabel = when {
                inkEnabled -> "关闭手写模式"
                sessionOnly -> "开启触控笔手写（仅本次阅读）"
                else -> "开启触控笔手写"
            }
            DropdownMenuItem(text = { Text(inkLabel) }, onClick = {
                expanded = false
                onToggleInk()
            })
            DropdownMenuItem(text = { Text("添加书签") }, onClick = {
                expanded = false
                onAddBookmark()
            })
            DropdownMenuItem(text = { Text("查看书签与批注") }, onClick = {
                expanded = false
                onOpenNotes()
            })
            onOpenAssistant?.let {
                DropdownMenuItem(text = { Text("AI 伴读") }, onClick = {
                    expanded = false
                    it()
                })
            }
        }
    }
}

@Composable
internal fun ReaderNotesDialog(
    notes: TabletNotes,
    onDismiss: () -> Unit,
    location: (Long) -> String,
    onJump: (Long) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("书签与批注") },
        text = {
            if (notes.entries.isEmpty()) Text("暂无书签或手写批注")
            else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(notes.entries, key = { it.id }) { entry ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onJump(entry.position); onDismiss() },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(entry.readerNoteLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(location(entry.position), style = MaterialTheme.typography.labelSmall)
                        }
                        IconButton(onClick = { notes.delete(entry) }) {
                            Icon(Icons.Rounded.DeleteOutline, "删除书签或批注")
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
internal fun ReaderSearchDialog(
    entries: List<Pair<Int, String>>,
    onDismiss: () -> Unit,
    onJump: (Int) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val matches = remember(query, entries) {
        val needle = query.trim()
        if (needle.isEmpty()) emptyList() else entries.mapNotNull { (index, text) ->
            val matchAt = text.indexOf(needle, ignoreCase = true)
            if (matchAt < 0) null else {
                val start = (matchAt - 36).coerceAtLeast(0)
                val end = (matchAt + needle.length + 72).coerceAtMost(text.length)
                val match = text.substring(start, end).replace('\n', ' ')
                index to if (start > 0) "…$match" else match
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("搜索") },
        text = {
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true, label = { Text("关键词") },
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester)
                )
                if (query.isNotBlank() && matches.isEmpty()) Text("未找到匹配项")
                LazyColumn(Modifier.heightIn(max = 240.dp)) {
                    items(matches, key = { it.first }) { (index, match) ->
                        TextButton(onClick = { onJump(index); onDismiss() }) {
                            Text(match, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}
