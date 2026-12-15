package com.myreader

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.ViewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.myreader.core.cloud.RemoteEncryptedStreamSpec
import com.myreader.core.storage.LibraryItemEntity
import com.myreader.core.storage.ReaderDocument
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class PrimaryTab(val label: String, val icon: ImageVector) {
    BOOKSHELF("书库", Icons.AutoMirrored.Rounded.MenuBook),
    NOVEL("发现", Icons.Rounded.Language),
    VAULT("私密", Icons.Rounded.Lock),
    TOOLS("工坊", Icons.Rounded.DashboardCustomize)
}

internal sealed class SubRoute {
    data object ImageToPdf : SubRoute()
    data class PdfCompressor(val preselectedItemId: String? = null) : SubRoute()
    data object StorageSense : SubRoute()
    data object ReadingInsights : SubRoute()
    data object Notebook : SubRoute()
    data object SkinStudio : SubRoute()
    data object PrivacyVault : SubRoute()
    data object LanSync : SubRoute()
    data object ExternalSources : SubRoute()
    data class GitHubSync(val startEncryptedTab: Boolean = false) : SubRoute()
    data class OpenItem(
        val item: LibraryItemEntity,
        val resolvedFile: File,
        val returnToVault: Boolean = false,
        val returnToLanSync: Boolean = false,
        val returnToCloudVault: Boolean = false,
        val isEphemeralLanPreview: Boolean = false,
        val remoteBaseUrl: String? = null,
        val remoteDeviceId: String = "",
        val remoteOriginalItemId: String? = null,
        val remoteStreamUrl: String? = null,
        val remoteStreamHeaders: Map<String, String> = emptyMap(),
        val remoteEncryptedStreamSpec: RemoteEncryptedStreamSpec? = null,
        val document: ReaderDocument? = null,
        val returnToExternalSources: Boolean = false,
        val noteReferenceOnly: Boolean = false,
        val openedAtMs: Long = System.currentTimeMillis()
    ) : SubRoute()
}

internal class MyReaderNavigation : ViewModel() {
    private val primary = MutableStateFlow(PrimaryTab.BOOKSHELF)
    val activeTab = primary.asStateFlow()
    private val subRoute = MutableStateFlow<SubRoute?>(null)
    val activeSubRoute = subRoute.asStateFlow()

    fun selectTab(tab: PrimaryTab) {
        primary.value = tab
    }

    // Keep the actual parent instead of inferring it from the destination.
    private val parents = ArrayDeque<SubRoute>()

    fun back() {
        subRoute.value = parents.removeLastOrNull()
    }

    fun open(route: SubRoute?) {
        val current = subRoute.value
        if (route == null) parents.clear()
        else if (current != null && current !is SubRoute.OpenItem && current != route) parents.addLast(current)
        subRoute.value = route
    }
}

@Composable
internal fun <T> bindState(
    flow: StateFlow<T>,
    onUpdate: (T) -> Unit
): MutableState<T> {
    val state = flow.collectAsState()
    return remember(flow, onUpdate) {
        object : MutableState<T> {
            override var value: T
                get() = state.value
                set(value) = onUpdate(value)

            override fun component1(): T = value
            override fun component2(): (T) -> Unit = onUpdate
        }
    }
}

@Composable
internal fun MyReaderTabHost(activeTab: PrimaryTab, screen: @Composable (PrimaryTab) -> Unit) {
    val controller = rememberNavController()
    val latestScreen by rememberUpdatedState<Pair<PrimaryTab, @Composable (PrimaryTab) -> Unit>>(activeTab to screen)
    NavHost(
        navController = controller,
        startDestination = PrimaryTab.BOOKSHELF.name,
        enterTransition = { androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(145)) },
        exitTransition = { ExitTransition.None }
    ) {
        PrimaryTab.entries.forEach { tab ->
            composable(tab.name) {
                if (tab == latestScreen.first) {
                    latestScreen.second(tab)
                }
            }
        }
    }
    LaunchedEffect(activeTab, controller) {
        if (controller.currentDestination?.route != activeTab.name) {
            controller.navigate(activeTab.name) {
                launchSingleTop = true
                popUpTo(controller.graph.id) { inclusive = true }
            }
        }
    }
}
