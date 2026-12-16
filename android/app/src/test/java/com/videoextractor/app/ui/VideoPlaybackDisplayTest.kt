package com.videoextractor.app.ui

import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.R as MediaR
import com.videoextractor.app.R
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowPopupMenu

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoPlaybackDisplayTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun hasNoLiveRegionInHierarchy(node: SemanticsNode): Boolean {
        var current: SemanticsNode? = node
        while (current != null) {
            if (current.config.getOrNull(SemanticsProperties.LiveRegion) != null) {
                return false
            }
            current = current.parent
        }
        return true
    }

    @Test
    @OptIn(UnstableApi::class)
    fun compactControllerKeepsSpeedAndFullscreenWithTheSamePlayer() {
        val player = composeRule.runOnIdle { ExoPlayer.Builder(composeRule.activity).build() }
        val speed = mutableStateOf(1f)
        val fullscreen = mutableStateOf(false)
        composeRule.setContent {
            DisposableEffect(player) { onDispose { player.release() } }
            VideoPlaybackDisplay(
                player = player,
                videoSize = VideoSize.UNKNOWN,
                speed = speed.value,
                isFullscreen = fullscreen.value,
                isTouchExplorationEnabled = false,
                playbackError = null,
                onSpeedChange = {
                    player.setPlaybackSpeed(it)
                    speed.value = it
                },
                onFullscreenChange = { fullscreen.value = it },
                modifier = Modifier.size(288.dp, 162.dp),
            )
        }

        fun inline() = checkNotNull(composeRule.activity.findViewById<PlayerView>(R.id.video_player))
        composeRule.runOnIdle {
            val view = inline()
            val controller = view.findViewById<View>(MediaR.id.exo_controller)
            val speedButton = controller.findViewById<Button>(R.id.playback_speed)
            val fullscreenButton = controller.findViewById<View>(R.id.playback_fullscreen)
            assertTrue(controller.findViewById<View>(MediaR.id.exo_progress).isShown)
            assertNull(controller.findViewById<View>(MediaR.id.exo_settings))
            assertTrue(speedButton.isShown && fullscreenButton.isShown)
            assertTrue(speedButton.right <= fullscreenButton.left)
            assertTrue(fullscreenButton.right <= view.width)
            view.hideController()
            assertFalse(speedButton.isShown || fullscreenButton.isShown)
            view.showController()
            speedButton.performClick()
        }
        composeRule.runOnIdle {
            val popup = ShadowPopupMenu.getLatestPopupMenu()
            val menu = popup.menu
            assertEquals(
                listOf("0.5×", "0.75×", "1×", "1.25×", "1.5×", "1.75×", "2×"),
                (0 until menu.size()).map { menu.getItem(it).title.toString() },
            )
            assertTrue(menu.getItem(2).isChecked)
            assertEquals(0, inline().controllerShowTimeoutMs)
            menu.performIdentifierAction(menu.getItem(5).itemId, 0)
            popup.dismiss()
        }
        composeRule.runOnIdle {
            assertEquals("1.75×", inline().findViewById<Button>(R.id.playback_speed).text.toString())
            inline().findViewById<View>(R.id.playback_fullscreen).performClick()
        }
        composeRule.runOnIdle {
            val view = ShadowDialog.getLatestDialog().findViewById<PlayerView>(R.id.video_player)
            assertSame(player, view.player)
            assertEquals(1.75f, player.playbackParameters.speed)
            assertEquals("1.75×", view.findViewById<Button>(R.id.playback_speed).text.toString())
            val exit = view.findViewById<View>(R.id.playback_fullscreen)
            assertEquals("退出全屏", exit.contentDescription)
            exit.performClick()
        }
        composeRule.runOnIdle {
            assertSame(player, inline().player)
            assertEquals("全屏", inline().findViewById<View>(R.id.playback_fullscreen).contentDescription)
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun scrubberMeets48dpTargetAndGroupsTimeViewsForTalkBack() {
        val player = composeRule.runOnIdle { ExoPlayer.Builder(composeRule.activity).build() }
        composeRule.setContent {
            DisposableEffect(player) { onDispose { player.release() } }
            VideoPlaybackDisplay(
                player = player,
                videoSize = VideoSize.UNKNOWN,
                speed = 1f,
                isFullscreen = false,
                isTouchExplorationEnabled = false,
                playbackError = null,
                onSpeedChange = {},
                onFullscreenChange = {},
                modifier = Modifier.size(288.dp, 162.dp),
            )
        }

        composeRule.runOnIdle {
            val view = checkNotNull(composeRule.activity.findViewById<PlayerView>(R.id.video_player))
            val controller = view.findViewById<View>(MediaR.id.exo_controller)
            val density = view.resources.displayMetrics.density
            val minTargetPx = (48f * density).roundToInt()

            val scrubber = controller.findViewById<DefaultTimeBar>(MediaR.id.exo_progress)
            assertNotNull(scrubber)
            assertTrue(scrubber.isShown)
            assertTrue("Expected scrubber height >= ${minTargetPx}px, got ${scrubber.height}px", scrubber.height >= minTargetPx)
            assertEquals(minTargetPx, scrubber.layoutParams.height)

            val playPause = controller.findViewById<View>(MediaR.id.exo_play_pause)
            assertTrue(playPause.isShown)
            assertTrue(playPause.bottom <= scrubber.top)

            val timeGroup = controller.findViewById<LinearLayout>(R.id.playback_time_group)
            assertNotNull(timeGroup)
            assertTrue(timeGroup.isFocusable)
            assertTrue(timeGroup.isScreenReaderFocusable)

            val separator = (0 until timeGroup.childCount)
                .map { timeGroup.getChildAt(it) }
                .firstOrNull { it is TextView && it.id == View.NO_ID }
            assertNotNull("Expected slash separator TextView in playback_time_group", separator)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, separator!!.importantForAccessibility)
            assertTrue(timeGroup.findViewById<View>(MediaR.id.exo_position) is TextView)
            assertTrue(timeGroup.findViewById<View>(MediaR.id.exo_duration) is TextView)
            assertEquals(3, (timeGroup as ViewGroup).childCount)
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun playbackErrorOverlayIsScrollableAt200PercentFontScaleWithIsolatedAssertiveLiveRegion() {
        val player = composeRule.runOnIdle { ExoPlayer.Builder(composeRule.activity).build() }
        val fullscreen = mutableStateOf(true)
        val longError = "预览加载失败 (ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)。" +
            "当前网络环境受限或直链已过期，请检查网络连接后重试，也可以尝试重新解析或直接下载到本地保存，结果以实际下载为准。"

        composeRule.setContent {
            DisposableEffect(player) { onDispose { player.release() } }
            val currentDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = currentDensity.density, fontScale = 2f),
            ) {
                VideoPlaybackDisplay(
                    player = player,
                    videoSize = VideoSize(1920, 1080),
                    speed = 1f,
                    isFullscreen = fullscreen.value,
                    isTouchExplorationEnabled = false,
                    playbackError = longError,
                    onSpeedChange = {},
                    onFullscreenChange = { fullscreen.value = it },
                    modifier = Modifier.size(288.dp, 162.dp),
                )
            }
        }

        composeRule.onNode(hasScrollAction())
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))

        composeRule.onNodeWithText(longError)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive))

        val exitButtonNode = composeRule.onNodeWithText("退出全屏")
        exitButtonNode.performScrollTo().assertIsDisplayed()
        assertTrue(
            "Exit fullscreen button must not be inside a live region",
            hasNoLiveRegionInHierarchy(exitButtonNode.fetchSemanticsNode()),
        )

        exitButtonNode.performClick()
        composeRule.runOnIdle {
            assertFalse(fullscreen.value)
        }
    }

    @Test
    fun fullscreenWindowLeavesActivityOrientationUnchanged() {
        val fullscreen = mutableStateOf(true)
        composeRule.runOnIdle { composeRule.activity.requestedOrientation = SCREEN_ORIENTATION_UNSPECIFIED }
        composeRule.setContent {
            if (fullscreen.value) {
                Dialog(onDismissRequest = { fullscreen.value = false }) {
                    FullscreenWindow()
                    Text("全屏")
                }
            }
        }

        composeRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_UNSPECIFIED, composeRule.activity.requestedOrientation)
            composeRule.activity.requestedOrientation = SCREEN_ORIENTATION_USER
            fullscreen.value = false
        }
        composeRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_USER, composeRule.activity.requestedOrientation)
        }
    }
}
