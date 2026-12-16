package com.videoextractor.app.ui

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemThemeTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "notnight")
    fun dayModeUsesSystemLightColors() {
        assertSystemColors(Configuration.UI_MODE_NIGHT_NO, dynamicLightColorScheme(composeRule.activity))
    }

    @Test
    @Config(qualifiers = "night")
    fun nightModeUsesSystemDarkColors() {
        assertSystemColors(Configuration.UI_MODE_NIGHT_YES, dynamicDarkColorScheme(composeRule.activity))
    }

    private fun assertSystemColors(nightMode: Int, expected: ColorScheme) {
        val configuration = composeRule.activity.resources.configuration
        assertEquals(nightMode, configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)

        lateinit var actual: ColorScheme
        composeRule.setContent {
            VideoExtractorTheme {
                val colors = MaterialTheme.colorScheme
                SideEffect { actual = colors }
            }
        }
        composeRule.runOnIdle {
            assertEquals(expected.background, actual.background)
            assertEquals(expected.onBackground, actual.onBackground)
            assertEquals(expected.surfaceContainer, actual.surfaceContainer)
            assertEquals(expected.primary, actual.primary)
            assertEquals(expected.onPrimary, actual.onPrimary)
            assertEquals(expected.tertiary, actual.tertiary)
        }
    }
}
