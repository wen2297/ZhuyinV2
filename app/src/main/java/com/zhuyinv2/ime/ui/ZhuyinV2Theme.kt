package com.zhuyinv2.ime.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.zhuyinv2.ime.prefs.ThemeMode

@Immutable
data class KeyboardPalette(
    val boardBackground: Color,
    val stripBackground: Color,
    val keySurface: Color,
    val keySurfacePressed: Color,
    val keyActionSurface: Color,
    val keyPrimaryAccent: Color,
    val keyPrimaryOnAccent: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textDimmed: Color,
    /** 41-key dimming: much lighter than nine-grid (Gboard does not dim at all). */
    val textDimmed41: Color,
    val hairlineDivider: Color,
)

val LocalKeyboardPalette = staticCompositionLocalOf {
    lightKeyboardPalette(Color(0xFF2563EB))
}

private fun lightKeyboardPalette(accent: Color): KeyboardPalette = KeyboardPalette(
    boardBackground = Color(0xFFF2F4F7),
    stripBackground = Color(0xFFFFFFFF),
    keySurface = Color(0xFFFFFFFF),
    keySurfacePressed = Color(0xFFE4E8F0),
    keyActionSurface = Color(0xFFE5E9F0),
    keyPrimaryAccent = accent,
    keyPrimaryOnAccent = Color.White,
    textPrimary = Color(0xFF14171F),
    textSecondary = Color(0xFF5A6270),
    textDimmed = Color(0xFF14171F).copy(alpha = 0.36f),
    textDimmed41 = Color(0xFF14171F).copy(alpha = 0.58f),
    hairlineDivider = Color(0xFFDCE1EA),
)

private fun amoledDarkKeyboardPalette(accent: Color): KeyboardPalette = KeyboardPalette(
    boardBackground = Color(0xFF000000),
    stripBackground = Color(0xFF0A0A0C),
    keySurface = Color(0xFF17181C),
    keySurfacePressed = Color(0xFF282B33),
    keyActionSurface = Color(0xFF1F2127),
    keyPrimaryAccent = accent,
    keyPrimaryOnAccent = Color(0xFF000000),
    textPrimary = Color(0xFFF4F6FA),
    textSecondary = Color(0xFF9AA3B2),
    textDimmed = Color(0xFFF4F6FA).copy(alpha = 0.34f),
    textDimmed41 = Color(0xFFF4F6FA).copy(alpha = 0.55f),
    hairlineDivider = Color(0xFF262930),
)

private val FallbackLightColors: ColorScheme = lightColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color.White,
    surface = Color(0xFFF8FAFC),
    background = Color(0xFFF2F4F7),
)

private val FallbackAmoledDarkColors: ColorScheme = darkColorScheme(
    primary = Color(0xFF7CB2FF),
    onPrimary = Color(0xFF001B3E),
    surface = Color(0xFF0A0A0C),
    background = Color(0xFF000000),
)

@Composable
fun ZhuyinV2Theme(
    themeMode: ThemeMode,
    content: @Composable () -> Unit,
) {
    val useDark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK_AMOLED -> true
    }

    val context = LocalContext.current
    val colorScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (useDark) {
            dynamicDarkColorScheme(context).copy(
                background = Color(0xFF000000),
                surface = Color(0xFF0A0A0C),
            )
        } else {
            dynamicLightColorScheme(context)
        }
    } else {
        if (useDark) FallbackAmoledDarkColors else FallbackLightColors
    }

    val palette = if (useDark) {
        amoledDarkKeyboardPalette(colorScheme.primary)
    } else {
        lightKeyboardPalette(colorScheme.primary)
    }

    CompositionLocalProvider(LocalKeyboardPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content,
        )
    }
}
