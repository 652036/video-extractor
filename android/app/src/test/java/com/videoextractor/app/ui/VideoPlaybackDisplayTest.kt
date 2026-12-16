package com.videoextractor.app.ui

import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
import android.view.View
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.media3.ui.R as MediaR
import com.videoextractor.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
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

    @Test
    @Suppress("DEPRECATION")
    fun usesDisplayGeometryIncludingRotationAndPixelAspectRatio() {
        assertEquals(SCREEN_ORIENTATION_SENSOR_LANDSCAPE, fullscreenOrientation(VideoSize(1920, 1080)))
        assertEquals(SCREEN_ORIENTATION_SENSOR_PORTRAIT, fullscreenOrientation(VideoSize(1080, 1920)))
        assertEquals(SCREEN_ORIENTATION_SENSOR_PORTRAIT, fullscreenOrientation(VideoSize(1080, 1080)))
        assertEquals(SCREEN_ORIENTATION_SENSOR_PORTRAIT, fullscreenOrientation(VideoSize(1920, 1080, 90, 1f)))
        assertEquals(SCREEN_ORIENTATION_SENSOR_LANDSCAPE, fullscreenOrientation(VideoSize(1080, 1920, 270, 1f)))
        assertEquals(SCREEN_ORIENTATION_SENSOR_LANDSCAPE, fullscreenOrientation(VideoSize(720, 1080, 0, 2f)))
        assertNull(fullscreenOrientation(VideoSize.UNKNOWN))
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
    fun delaysOrientationUntilMetadataAndRestoresPreviousSettingOnExit() {
        val fullscreen = mutableStateOf(true)
        val size = mutableStateOf(VideoSize.UNKNOWN)
        composeRule.runOnIdle { composeRule.activity.requestedOrientation = SCREEN_ORIENTATION_UNSPECIFIED }
        composeRule.setContent {
            if (fullscreen.value) {
                Dialog(onDismissRequest = { fullscreen.value = false }) {
                    FullscreenWindow(fullscreenOrientation(size.value))
                    Text("全屏")
                }
            }
        }

        composeRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_UNSPECIFIED, composeRule.activity.requestedOrientation)
            size.value = VideoSize(1920, 1080)
        }
        composeRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_SENSOR_LANDSCAPE, composeRule.activity.requestedOrientation)
            size.value = VideoSize(1080, 1920)
        }
        composeRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_SENSOR_PORTRAIT, composeRule.activity.requestedOrientation)
            fullscreen.value = false
        }
        composeRule.runOnIdle {
            assertEquals(SCREEN_ORIENTATION_UNSPECIFIED, composeRule.activity.requestedOrientation)
        }
    }
}
