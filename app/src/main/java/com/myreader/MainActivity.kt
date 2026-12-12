package com.myreader

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.Display
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.myreader.core.storage.LibraryItemEntity
import kotlinx.coroutines.launch

val LocalIsInPiPMode = staticCompositionLocalOf { false }

class MainActivity : FragmentActivity() {

    private val externalOpenedItem = mutableStateOf<LibraryItemEntity?>(null)
    private val inPiPModeState = mutableStateOf(false)
    var autoPipParamsProvider: (() -> PictureInPictureParams?)? = null

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestHighestRefreshRate()

        val container = (application as MyReaderApplication).container
        handleIncomingIntent(intent, container)

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            CompositionLocalProvider(LocalIsInPiPMode provides inPiPModeState.value) {
                MyReaderApp(
                    container = container,
                    widthSizeClass = windowSizeClass.widthSizeClass,
                    heightSizeClass = windowSizeClass.heightSizeClass,
                    initialExternalItem = externalOpenedItem.value
                )
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= 31) return
        val params = autoPipParamsProvider?.invoke() ?: return
        runCatching { enterPictureInPictureMode(params) }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPiPModeState.value = isInPictureInPictureMode
    }

    /**
     * Explicitly requests the highest native display refresh rate (90Hz / 120Hz / 144Hz)
     * at the current physical resolution so OEM ROMs do not throttle the app to 60Hz.
     */
    @Suppress("DEPRECATION")
    private fun requestHighestRefreshRate() {
        runCatching {
            val activeDisplay: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                windowManager.defaultDisplay
            }
            val currentMode = activeDisplay?.mode ?: return
            val bestMode = activeDisplay.supportedModes
                .filter { it.physicalWidth == currentMode.physicalWidth && it.physicalHeight == currentMode.physicalHeight }
                .maxByOrNull { it.refreshRate }
                ?: activeDisplay.supportedModes.maxByOrNull { it.refreshRate }
                ?: return

            val lp = window.attributes
            lp.preferredDisplayModeId = bestMode.modeId
            lp.preferredRefreshRate = bestMode.refreshRate
            window.attributes = lp
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val container = (application as MyReaderApplication).container
        handleIncomingIntent(intent, container)
    }

    private fun handleIncomingIntent(intent: Intent?, container: AppContainer) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val uri = intent.data ?: return
            lifecycleScope.launch {
                container.libraryManager.importUri(uri).onSuccess { item ->
                    externalOpenedItem.value = item
                }
            }
        }
    }
}
