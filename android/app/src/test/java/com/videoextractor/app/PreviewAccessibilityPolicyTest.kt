package com.videoextractor.app

import android.app.Application
import android.view.View
import com.videoextractor.app.ui.ExtractorViewModel
import com.videoextractor.app.ui.PreviewAccessibilityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreviewAccessibilityPolicyTest {

    @Test
    fun touchExplorationDisablesControllerAutoHide() {
        assertEquals(
            PreviewAccessibilityPolicy.TOUCH_EXPLORATION_CONTROLLER_TIMEOUT_MS,
            PreviewAccessibilityPolicy.controllerShowTimeoutMs(isTouchExplorationEnabled = true),
        )
        assertFalse(PreviewAccessibilityPolicy.controllerHideOnTouch(isTouchExplorationEnabled = true))

        assertEquals(
            PreviewAccessibilityPolicy.DEFAULT_CONTROLLER_TIMEOUT_MS,
            PreviewAccessibilityPolicy.controllerShowTimeoutMs(isTouchExplorationEnabled = false),
        )
        assertTrue(PreviewAccessibilityPolicy.controllerHideOnTouch(isTouchExplorationEnabled = false))
    }

    @Test
    fun playerImportantForAccessibilityHidesDescendantsOnPlaybackError() {
        assertEquals(
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
            PreviewAccessibilityPolicy.playerImportantForAccessibility(hasPlaybackError = true),
        )
        assertEquals(
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,
            PreviewAccessibilityPolicy.playerImportantForAccessibility(hasPlaybackError = false),
        )
    }

    @Test
    fun viewModelEnableAndDisablePreviewTransitionsState() {
        val app: Application = RuntimeEnvironment.getApplication()
        val vm = ExtractorViewModel(app)

        assertFalse(vm.state.value.previewEnabled)

        vm.enablePreview()
        assertTrue(vm.state.value.previewEnabled)

        vm.disablePreview()
        assertFalse(vm.state.value.previewEnabled)
    }
}
