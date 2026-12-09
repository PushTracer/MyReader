package com.myreader.feature.bookshelf

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.myreader.core.cloud.GitHubSyncManager
import com.myreader.core.lan.LanCatalogItem
import com.myreader.core.lan.LanDiscoveredPeer
import com.myreader.core.lan.LanHandoffItem
import com.myreader.core.lan.LanSyncClient
import com.myreader.core.lan.LanSyncServer
import com.myreader.core.lan.SavedLanRepository
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.LocalLibraryManager
import com.myreader.core.storage.MediaType
import com.myreader.core.storage.MyReaderDatabase
import com.myreader.core.tasks.BackgroundTaskManager
import com.myreader.core.tasks.TaskKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun HeaderIconPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
        modifier = Modifier.size(40.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = contentDescription,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

@Composable
internal fun MinimalFilterPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        border = BorderStroke(0.7.dp, if (selected) Color.Transparent else MaterialTheme.colorScheme.outline)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
        )
    }
}

@Composable
internal fun RepoSheetRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    selected: Boolean,
    trailingAction: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        border = BorderStroke(0.8.dp, if (selected) MaterialTheme.colorScheme.primary else Color.Transparent),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                icon,
                null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (selected) {
                Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
            trailingAction?.invoke()
        }
    }
}

@Composable
internal fun CurrentLocationBreadcrumbBar(
    activeRepoName: String?,
    isRemoteRepo: Boolean,
    folderName: String?,
    filterBadge: String?,
    hideCovers: Boolean,
    onJumpToLocalRoot: () -> Unit,
    onClearFolder: () -> Unit,
    onClearFilter: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
        border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (isRemoteRepo) Color(0xFF28A765) else MaterialTheme.colorScheme.primary)
            )
            Text(
                text = "当前位置：",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = activeRepoName ?: "本机书库",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (isRemoteRepo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(enabled = folderName != null || filterBadge != null) {
                    onClearFolder()
                    onClearFilter()
                }
            )
            if (!folderName.isNullOrBlank()) {
                Text("›", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = folderName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { onClearFilter() }
                )
            }
            if (!filterBadge.isNullOrBlank()) {
                Text("›", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(
                    onClick = onClearFilter,
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = "$filterBadge ×",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            if (hideCovers) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = "无图防窥",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (isRemoteRepo) {
                Text(
                    text = "返回本机",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable(onClick = onJumpToLocalRoot)
                )
            }
        }
    }
}

@Composable
internal fun CompactContinueStrip(
    item: LibraryItemEntity,
    hideCovers: Boolean = false,
    onClick: () -> Unit
) {
    val type = item.resolvedType()
    val coverFile = remember(item.coverPath) { item.coverPath?.takeIf { it.isNotBlank() }?.let { File(it) } }
    val pct = (item.progress.coerceIn(0f, 1f) * 100).toInt()

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BookSpineCoverBox(
                type = type,
                imageModel = coverFile,
                hideCover = hideCovers,
                modifier = Modifier.size(width = 46.dp, height = 62.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = "继续上次 · ${type.badge}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(99.dp))
                )
            }
            Spacer(Modifier.width(12.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primary
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(2.dp))
                    Text("${pct}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun BookSpineCoverBox(
    type: MediaType,
    imageModel: Any?,
    hideCover: Boolean = false,
    modifier: Modifier = Modifier
) {
    val gradient = coverGradientFor(type)
    var imageLoadFailed by remember(imageModel) { mutableStateOf(false) }
    val showImage = !hideCover && imageModel != null && !imageLoadFailed

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Brush.linearGradient(gradient))
    ) {
        // Always show clean centered format icon underneath / when hidden or 404!
        Icon(
            imageVector = typeIconFor(type),
            contentDescription = null,
            tint = Color.White.copy(alpha = if (hideCover) 0.42f else 0.30f),
            modifier = Modifier.size(36.dp).align(Alignment.Center)
        )
        if (showImage) {
            AsyncImage(
                model = imageModel,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { imageLoadFailed = true },
                onSuccess = { imageLoadFailed = false },
                modifier = Modifier.fillMaxSize()
            )
        }
        // Subtle editorial book-spine sheen on left edge
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(8.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(Color.White.copy(alpha = 0.22f), Color.Transparent)
                    )
                )
        )
    }
}

@Composable
internal fun EditorialLocalPosterCard(
    item: LibraryItemEntity,
    hideCovers: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
    onTransferToPc: () -> Unit,
    onRename: () -> Unit,
    onMoveFolder: () -> Unit,
    onCompressPdf: (() -> Unit)?,
    onShowDetails: () -> Unit,
    onUploadGitHub: () -> Unit,
    onDelete: () -> Unit
) {
    val type = item.resolvedType()
    val coverFile = remember(item.coverPath) { item.coverPath?.takeIf { it.isNotBlank() }?.let { File(it) } }
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        // Full-bleed 2:3 Editorial Cover Poster
        Surface(
            shape = RoundedCornerShape(14.dp),
            shadowElevation = 4.dp,
            border = BorderStroke(
                if (selected) 2.2.dp else 0.5.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
            ),
            modifier = Modifier.fillMaxWidth().aspectRatio(0.70f)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                BookSpineCoverBox(type = type, imageModel = coverFile, hideCover = hideCovers, modifier = Modifier.fillMaxSize())

                // Floating Frosted Format Badge
                Surface(
                    color = Color.Black.copy(alpha = 0.56f),
                    shape = RoundedCornerShape(7.dp),
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                ) {
                    Text(
                        text = type.badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }

                // Tucked Top-Right Overflow Pill OR Selection Checkmark
                if (selectionMode) {
                    Surface(
                        shape = CircleShape,
                        color = if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.45f),
                        border = BorderStroke(1.2.dp, Color.White),
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(26.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (selected) {
                                Icon(Icons.Rounded.Check, "已选中", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                        Surface(
                            onClick = { menuOpen = true },
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.44f),
                            modifier = Modifier.size(28.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.MoreVert, "更多", tint = Color.White, modifier = Modifier.size(16.dp))
                            }
                        }
                        LocalItemMenu(
                            expanded = menuOpen,
                            onDismiss = { menuOpen = false },
                            onTransferToPc = onTransferToPc,
                            onRename = onRename,
                            onMoveFolder = onMoveFolder,
                            onCompressPdf = onCompressPdf,
                            onShowDetails = onShowDetails,
                            onUploadGitHub = onUploadGitHub,
                            onDelete = onDelete
                        )
                    }
                }

                if (item.progress > 0.01f) {
                    LinearProgressIndicator(
                        progress = { item.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter)
                    )
                }
            }
        }

        // Clean Editorial Metadata Underneath (Zero button clutter)
        Column(modifier = Modifier.padding(horizontal = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${LocalLibraryManager.formatBytes(item.fileSizeBytes)} · ${(item.progress * 100).toInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun EditorialLocalListRow(
    item: LibraryItemEntity,
    hideCovers: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
    onTransferToPc: () -> Unit,
    onRename: () -> Unit,
    onMoveFolder: () -> Unit,
    onCompressPdf: (() -> Unit)?,
    onShowDetails: () -> Unit,
    onUploadGitHub: () -> Unit,
    onDelete: () -> Unit
) {
    val type = item.resolvedType()
    val coverFile = remember(item.coverPath) { item.coverPath?.takeIf { it.isNotBlank() }?.let { File(it) } }
    var menuOpen by remember { mutableStateOf(false) }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            if (selected) 1.5.dp else 0.7.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BookSpineCoverBox(type = type, imageModel = coverFile, hideCover = hideCovers, modifier = Modifier.size(width = 48.dp, height = 66.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = "${type.badge} · ${item.folderTag} · ${LocalLibraryManager.formatBytes(item.fileSizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(0.75f).height(3.dp).clip(RoundedCornerShape(99.dp))
                )
            }
            if (selectionMode) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = if (selected) "已选中" else "未选中",
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 8.dp).size(22.dp)
                )
            } else {
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, "更多", modifier = Modifier.size(19.dp))
                    }
                    LocalItemMenu(
                        expanded = menuOpen,
                        onDismiss = { menuOpen = false },
                        onTransferToPc = onTransferToPc,
                        onRename = onRename,
                        onMoveFolder = onMoveFolder,
                        onCompressPdf = onCompressPdf,
                        onShowDetails = onShowDetails,
                        onUploadGitHub = onUploadGitHub,
                        onDelete = onDelete
                    )
                }
            }
        }
    }
}

@Composable
private fun LocalItemMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onTransferToPc: () -> Unit,
    onRename: () -> Unit,
    onMoveFolder: () -> Unit,
    onCompressPdf: (() -> Unit)?,
    onShowDetails: () -> Unit,
    onUploadGitHub: () -> Unit,
    onDelete: () -> Unit
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("转存到电脑 / 设备", fontWeight = FontWeight.SemiBold) },
            leadingIcon = { Icon(Icons.Rounded.Computer, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp)) },
            onClick = { onDismiss(); onTransferToPc() }
        )
        DropdownMenuItem(
            text = { Text("重命名") },
            leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onRename() }
        )
        DropdownMenuItem(
            text = { Text("移动到文件夹") },
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onMoveFolder() }
        )
        if (onCompressPdf != null) {
            DropdownMenuItem(
                text = { Text("高画质压缩瘦身") },
                leadingIcon = { Icon(Icons.Rounded.Compress, null, Modifier.size(18.dp)) },
                onClick = { onDismiss(); onCompressPdf() }
            )
        }
        DropdownMenuItem(
            text = { Text("文件位置与详情") },
            leadingIcon = { Icon(Icons.Rounded.Info, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onShowDetails() }
        )
        DropdownMenuItem(
            text = { Text("上传到 GitHub 云端") },
            leadingIcon = { Icon(Icons.Rounded.Upload, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onUploadGitHub() }
        )
        DropdownMenuItem(
            text = { Text("移出书库并删除") },
            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp)) },
            onClick = { onDismiss(); onDelete() }
        )
    }
}

@Composable
internal fun EditorialRemotePosterCard(
    remote: LanCatalogItem,
    thumbModel: Any?,
    hideCovers: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLivePreview: () -> Unit,
    onSaveLocal: () -> Unit
) {
    val type = MediaType.fromWireName(remote.mediaType)
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onLivePreview),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            shadowElevation = 4.dp,
            border = BorderStroke(
                if (selected) 2.2.dp else 0.5.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
            ),
            modifier = Modifier.fillMaxWidth().aspectRatio(0.70f)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                BookSpineCoverBox(type = type, imageModel = thumbModel, hideCover = hideCovers, modifier = Modifier.fillMaxSize())
                Surface(
                    color = Color.Black.copy(alpha = 0.58f),
                    shape = RoundedCornerShape(7.dp),
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                ) {
                    Text(
                        text = "${type.badge} · 实时",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (selectionMode) {
                    Surface(
                        shape = CircleShape,
                        color = if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.45f),
                        border = BorderStroke(1.2.dp, Color.White),
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(26.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (selected) {
                                Icon(Icons.Rounded.Check, "已选中", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                        Surface(
                            onClick = { menuOpen = true },
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.44f),
                            modifier = Modifier.size(28.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.MoreVert, "更多", tint = Color.White, modifier = Modifier.size(16.dp))
                            }
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("实时流式预览") },
                                leadingIcon = { Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp)) },
                                onClick = { menuOpen = false; onLivePreview() }
                            )
                            DropdownMenuItem(
                                text = { Text("下载保存到本机") },
                                leadingIcon = { Icon(Icons.Rounded.CloudDownload, null, Modifier.size(18.dp)) },
                                onClick = { menuOpen = false; onSaveLocal() }
                            )
                        }
                    }
                }
                if (remote.progress > 0.01f) {
                    LinearProgressIndicator(
                        progress = { remote.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter)
                    )
                }
            }
        }
        Column(modifier = Modifier.padding(horizontal = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(remote.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = "${LocalLibraryManager.formatBytes(remote.fileSizeBytes)} · ${remote.folderTag}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun EditorialRemoteListRow(
    remote: LanCatalogItem,
    thumbModel: Any?,
    hideCovers: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLivePreview: () -> Unit,
    onSaveLocal: () -> Unit
) {
    val type = MediaType.fromWireName(remote.mediaType)
    Surface(
        onClick = onLivePreview,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            if (selected) 1.5.dp else 0.7.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            BookSpineCoverBox(type = type, imageModel = thumbModel, hideCover = hideCovers, modifier = Modifier.size(width = 48.dp, height = 66.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(remote.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = "${type.badge} 实时 · ${remote.folderTag.ifBlank { "默认书架" }} · ${LocalLibraryManager.formatBytes(remote.fileSizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LinearProgressIndicator(
                    progress = { remote.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(0.75f).height(3.dp).clip(RoundedCornerShape(99.dp))
                )
            }
            if (selectionMode) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = if (selected) "已选中" else "未选中",
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 8.dp).size(22.dp)
                )
            } else {
                IconButton(onClick = onSaveLocal) {
                    Icon(Icons.Rounded.CloudDownload, "保存到本机", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
internal fun EmptyShelfCard(
    title: String,
    subtitle: String,
    actionLabel: String?,
    onAction: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp)
    ) {
        Column(
            modifier = Modifier.padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.MenuBook,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                modifier = Modifier.size(44.dp)
            )
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (actionLabel != null) {
                Spacer(Modifier.height(4.dp))
                Button(onClick = onAction, shape = RoundedCornerShape(14.dp)) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
fun FileLocationDetailsDialog(
    item: LibraryItemEntity,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("文件位置与详情") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DetailRow("名称", item.title)
                DetailRow("类型", "${item.resolvedType().label} (${item.resolvedType().badge})")
                DetailRow("所属分类", item.folderTag)
                DetailRow("文件大小", LocalLibraryManager.formatBytes(item.fileSizeBytes))
                DetailRow("导入时间", dateFmt.format(Date(item.createdAt)))
                if (item.isPrivate) {
                    DetailRow("安全状态", "AES-256-GCM 64KB 分块加密（应用私有目录）")
                }
                Spacer(Modifier.height(4.dp))
                Text("本地存储路径：", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = item.filePath,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("file_path", item.filePath))
                Toast.makeText(context, "已复制文件完整路径", Toast.LENGTH_SHORT).show()
            }) {
                Icon(Icons.Rounded.ContentCopy, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("复制路径")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

fun coverGradientFor(type: MediaType): List<Color> = when (type) {
    MediaType.PDF -> listOf(Color(0xFF8C3B2B), Color(0xFF471C15))
    MediaType.IMAGE -> listOf(Color(0xFF2E6B6B), Color(0xFF15363B))
    MediaType.TEXT -> listOf(Color(0xFF2D5E4C), Color(0xFF173329))
    MediaType.EPUB -> listOf(Color(0xFF3E4B7A), Color(0xFF1E2540))
    MediaType.WORD -> listOf(Color(0xFF2A5B8C), Color(0xFF163252))
    MediaType.PPT -> listOf(Color(0xFFA84A24), Color(0xFF59220F))
    MediaType.COMIC -> listOf(Color(0xFF8E3B6E), Color(0xFF3E1630))
    MediaType.VIDEO -> listOf(Color(0xFF4B2D66), Color(0xFF1F132E))
    MediaType.AUDIO -> listOf(Color(0xFF285C54), Color(0xFF122C28))
}

fun typeIconFor(type: MediaType) = when (type) {
    MediaType.PDF -> Icons.Rounded.PictureAsPdf
    MediaType.IMAGE -> Icons.Rounded.Image
    MediaType.TEXT, MediaType.EPUB -> Icons.AutoMirrored.Rounded.MenuBook
    MediaType.WORD -> Icons.Rounded.Description
    MediaType.PPT -> Icons.Rounded.Slideshow
    MediaType.COMIC -> Icons.AutoMirrored.Rounded.MenuBook
    MediaType.VIDEO -> Icons.Rounded.Movie
    MediaType.AUDIO -> Icons.Rounded.Headphones
}
