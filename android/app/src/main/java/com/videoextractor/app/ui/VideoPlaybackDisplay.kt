package com.videoextractor.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.view.LayoutInflater
import android.widget.Button
import android.widget.ImageButton
import android.widget.PopupMenu
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.media3.ui.R as MediaR
import com.videoextractor.app.R
import kotlin.math.abs

private val playbackSpeeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

private fun speedLabel(speed: Float): String = "${speed.toString().removeSuffix(".0")}×"

@OptIn(UnstableApi::class)
@Suppress("DEPRECATION") // Older formats may provide rotation that the renderer has not applied.
internal fun fullscreenOrientation(size: VideoSize): Int? {
    if (size.width <= 0 || size.height <= 0) return null
    val pixelRatio = size.pixelWidthHeightRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
    val displayWidth = size.width.toDouble() * pixelRatio
    val quarterTurn = abs(size.unappliedRotationDegrees % 180) == 90
    val landscape = if (quarterTurn) size.height > displayWidth else displayWidth > size.height
    return if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
}

@Composable
internal fun VideoPlaybackDisplay(
    player: Player,
    videoSize: VideoSize,
    speed: Float,
    isFullscreen: Boolean,
    isTouchExplorationEnabled: Boolean,
    playbackError: String?,
    onSpeedChange: (Float) -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val target = remember(player) { PlaybackSurfaceTarget(player) }
    val surface: @Composable (Modifier) -> Unit = { surfaceModifier ->
        VideoPlayerSurface(
            target, isTouchExplorationEnabled, playbackError, speed, isFullscreen,
            onSpeedChange, onFullscreenChange, surfaceModifier,
        )
    }
    if (isFullscreen) {
        Dialog(
            onDismissRequest = { onFullscreenChange(false) },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            FullscreenWindow(fullscreenOrientation(videoSize))
            surface(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing))
        }
    } else {
        surface(modifier)
    }
}

@OptIn(UnstableApi::class)
private class PlaybackSurfaceTarget(private val player: Player) {
    private var current: PlayerView? = null

    fun attach(view: PlayerView) {
        if (current === view) return
        PlayerView.switchTargetView(player, current, view)
        current = view
        view.showController()
    }

    fun detach(view: PlayerView) {
        if (current !== view) return
        view.player = null
        current = null
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun VideoPlayerSurface(
    target: PlaybackSurfaceTarget,
    touchExploration: Boolean,
    playbackError: String?,
    speed: Float,
    isFullscreen: Boolean,
    onSpeedChange: (Float) -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    modifier: Modifier,
) {
    var speedMenu by remember(playbackError) { mutableStateOf<PopupMenu?>(null) }
    DisposableEffect(speedMenu) {
        val menu = speedMenu
        menu?.show()
        onDispose { menu?.dismiss() }
    }
    Box(modifier = modifier.background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                LayoutInflater.from(context).inflate(R.layout.video_player, null) as PlayerView
            },
            update = { view ->
                target.attach(view)
                view.findViewById<Button>(R.id.playback_speed).apply {
                    text = speedLabel(speed)
                    contentDescription = "播放速度 ${speedLabel(speed)}"
                    setOnClickListener { anchor ->
                        speedMenu = PopupMenu(anchor.context, anchor).apply {
                            playbackSpeeds.forEachIndexed { index, option ->
                                menu.add(0, index, index, speedLabel(option)).isChecked = option == speed
                            }
                            menu.setGroupCheckable(0, true, true)
                            setOnMenuItemClickListener { item ->
                                onSpeedChange(playbackSpeeds[item.itemId])
                                true
                            }
                            setOnDismissListener { speedMenu = null }
                        }
                    }
                }
                view.findViewById<ImageButton>(R.id.playback_fullscreen).apply {
                    setImageResource(
                        if (isFullscreen) MediaR.drawable.exo_styled_controls_fullscreen_exit
                        else MediaR.drawable.exo_styled_controls_fullscreen_enter,
                    )
                    contentDescription = if (isFullscreen) "退出全屏" else "全屏"
                    setOnClickListener { onFullscreenChange(!isFullscreen) }
                }
                view.controllerShowTimeoutMs = if (speedMenu != null) 0
                else PreviewAccessibilityPolicy.controllerShowTimeoutMs(touchExploration)
                view.controllerHideOnTouch = PreviewAccessibilityPolicy.controllerHideOnTouch(touchExploration)
                val hasError = playbackError != null
                view.importantForAccessibility = PreviewAccessibilityPolicy.playerImportantForAccessibility(hasError)
                if (hasError) view.hideController() else if (touchExploration) view.showController()
            },
            onRelease = target::detach,
        )
        playbackError?.let { message ->
            Box(
                modifier = Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(16.dp)
                    .semantics { liveRegion = LiveRegionMode.Assertive },
                contentAlignment = Alignment.Center,
            ) {
                Text(message, color = MaterialTheme.colorScheme.onErrorContainer)
                if (isFullscreen) {
                    TextButton(onClick = { onFullscreenChange(false) }, modifier = Modifier.align(Alignment.BottomEnd)) {
                        Text("退出全屏")
                    }
                }
            }
        }
    }
}

@Composable
internal fun FullscreenWindow(orientation: Int?) {
    val activity = LocalContext.current.findActivity()
    val view = LocalView.current
    DisposableEffect(activity) {
        val previous = activity?.requestedOrientation
        onDispose {
            if (activity != null && previous != null && activity.requestedOrientation != previous) {
                activity.requestedOrientation = previous
            }
        }
    }
    LaunchedEffect(activity, orientation) {
        if (activity != null && orientation != null && activity.requestedOrientation != orientation) {
            activity.requestedOrientation = orientation
        }
    }
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            WindowCompat.getInsetsController(window, view).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { /* The fullscreen dialog owns its system bars. */ }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
