package com.videoextractor.app.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(
    primary = Color(0xFF006551),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFA2F5DE),
    onPrimaryContainer = Color(0xFF00382D),
    inversePrimary = Color(0xFF50EDC6),
    secondary = Color(0xFF385E66),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCBE7EB),
    onSecondaryContainer = Color(0xFF103740),
    tertiary = Color(0xFF795000),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDEA1),
    onTertiaryContainer = Color(0xFF422B00),
    background = Color(0xFFF2F9F8),
    onBackground = Color(0xFF08272E),
    surface = Color.White,
    onSurface = Color(0xFF08272E),
    surfaceVariant = Color(0xFFDCECEB),
    onSurfaceVariant = Color(0xFF38565C),
    surfaceDim = Color(0xFFD3E3E2),
    surfaceBright = Color.White,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF2F9F8),
    surfaceContainer = Color(0xFFEDF5F4),
    surfaceContainerHigh = Color(0xFFE6F1F0),
    surfaceContainerHighest = Color(0xFFDCECEB),
    inverseSurface = Color(0xFF103740),
    inverseOnSurface = Color(0xFFF3F9F8),
    outline = Color(0xFF597479),
    outlineVariant = Color(0xFFB4CCCF),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF50EDC6),
    onPrimary = Color(0xFF08272E),
    primaryContainer = Color(0xFF005142),
    onPrimaryContainer = Color(0xFFA2F5DE),
    inversePrimary = Color(0xFF006551),
    secondary = Color(0xFFB3CBD0),
    onSecondary = Color(0xFF08272E),
    secondaryContainer = Color(0xFF244B53),
    onSecondaryContainer = Color(0xFFCBE7EB),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF422B00),
    tertiaryContainer = Color(0xFF624000),
    onTertiaryContainer = Color(0xFFFFDEA1),
    background = Color(0xFF08272E),
    onBackground = Color(0xFFF3F9F8),
    surface = Color(0xFF103740),
    onSurface = Color(0xFFF3F9F8),
    surfaceVariant = Color(0xFF16444C),
    onSurfaceVariant = Color(0xFFB3CBD0),
    surfaceDim = Color(0xFF08272E),
    surfaceBright = Color(0xFF204A52),
    surfaceContainerLowest = Color(0xFF041E24),
    surfaceContainerLow = Color(0xFF0C2E36),
    surfaceContainer = Color(0xFF103740),
    surfaceContainerHigh = Color(0xFF133D46),
    surfaceContainerHighest = Color(0xFF16444C),
    inverseSurface = Color(0xFFDCECEB),
    inverseOnSurface = Color(0xFF08272E),
    outline = Color(0xFF7AA5AC),
    outlineVariant = Color(0xFF3A6169),
    error = Color(0xFFFFA49C),
    onError = Color(0xFF450A0A),
)

@Composable
fun VideoExtractorTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (dark) DarkColors else LightColors
    }

    MaterialTheme(colorScheme = colors, content = content)
}
