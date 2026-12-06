package com.sotto.app.ui.theme

import android.app.Activity
import android.os.Build
import android.view.Window
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.WeakHashMap

/**
 * Colours Material's scheme has no slot for: the chat bubbles, cards, and the
 * success and warning tones. Every one is taken from the active [ColorScheme]
 * (the phone's own colours where it has them), so the app follows the wallpaper.
 * Read them through [SottoTheme.colors].
 */
@Immutable
data class SottoColors(
    val isDark: Boolean,
    /** Sent bubbles, with their text, time and tick colours. */
    val bubbleOutgoing: Color,
    val onBubbleOutgoing: Color,
    val bubbleOutgoingMeta: Color,
    val bubbleOutgoingTick: Color,
    val bubbleIncoming: Color,
    /**
     * The read tick: a fixed bright teal (deeper in the light theme), so "read" stands apart
     * from the dim sent and delivered ticks by hue and brightness under any wallpaper, even
     * a monochrome one where the scheme's own colours are all grey.
     */
    val readTick: Color,
    /** Cards and the round top-bar buttons, a step off the background. */
    val card: Color,
    val success: Color,
    val warning: Color,
)

private fun sottoColors(scheme: ColorScheme, dark: Boolean) = SottoColors(
    isDark = dark,
    bubbleOutgoing = scheme.primaryContainer,
    onBubbleOutgoing = scheme.onPrimaryContainer,
    bubbleOutgoingMeta = scheme.onPrimaryContainer.copy(alpha = 0.65f),
    bubbleOutgoingTick = scheme.onPrimaryContainer.copy(alpha = 0.5f),
    bubbleIncoming = scheme.surfaceContainerHigh,
    readTick = if (dark) Color(0xFF5EF2D6) else Color(0xFF0E9F8A),
    card = scheme.surfaceContainer,
    success = if (dark) Color(0xFF34D399) else Color(0xFF0F9F6E),
    warning = if (dark) Color(0xFFFBBF24) else Color(0xFFB7791F),
)

private val LocalSottoColors = staticCompositionLocalOf { sottoColors(DarkColors, dark = true) }

object SottoTheme {
    val colors: SottoColors
        @Composable @ReadOnlyComposable get() = LocalSottoColors.current
}

/** Sotto's own scheme, for phones before Android 12 (no wallpaper colours). */
private val DarkColors = darkColorScheme(
    primary = Color(0xFFA996FF),
    onPrimary = Color(0xFF1B0F5C),
    primaryContainer = Color(0xFF30267A),
    onPrimaryContainer = Color(0xFFE5DEFF),
    inversePrimary = Color(0xFF6A4CF0),
    secondary = Color(0xFF8DB8FF),
    onSecondary = Color(0xFF0B2552),
    secondaryContainer = Color(0xFF1C3264),
    onSecondaryContainer = Color(0xFFD8E5FF),
    tertiary = Color(0xFF5EEAD4),
    onTertiary = Color(0xFF00382F),
    tertiaryContainer = Color(0xFF0D4A43),
    onTertiaryContainer = Color(0xFFB7FFF1),
    background = Night1,
    onBackground = NightText,
    surface = Night1,
    onSurface = NightText,
    surfaceVariant = Night4,
    onSurfaceVariant = NightTextMuted,
    surfaceTint = Color(0xFFA996FF),
    inverseSurface = NightText,
    inverseOnSurface = Night2,
    error = Color(0xFFFF7A8F),
    onError = Color(0xFF4D0016),
    errorContainer = Color(0xFF431425),
    onErrorContainer = Color(0xFFFFD9DF),
    outline = NightOutline,
    outlineVariant = NightOutlineVariant,
    scrim = Color.Black,
    surfaceBright = Night5,
    surfaceDim = Night1,
    surfaceContainerLowest = Night0,
    surfaceContainerLow = Night2,
    surfaceContainer = Night3,
    surfaceContainerHigh = Night4,
    surfaceContainerHighest = Night5,
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF5B3FE6),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE7E1FF),
    onPrimaryContainer = Color(0xFF1E0F66),
    inversePrimary = Color(0xFFA996FF),
    secondary = Color(0xFF2F6FE8),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDDE7FF),
    onSecondaryContainer = Color(0xFF0B2A66),
    tertiary = Color(0xFF0E8F80),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFCDF5EE),
    onTertiaryContainer = Color(0xFF00413A),
    background = Day1,
    onBackground = DayText,
    surface = Day1,
    onSurface = DayText,
    surfaceVariant = Day4,
    onSurfaceVariant = DayTextMuted,
    surfaceTint = Color(0xFF5B3FE6),
    inverseSurface = Color(0xFF1C1C26),
    inverseOnSurface = Color(0xFFF2F2F8),
    error = Color(0xFFD12D4E),
    onError = Color.White,
    errorContainer = Color(0xFFFFE0E6),
    onErrorContainer = Color(0xFF5C0019),
    outline = DayOutline,
    outlineVariant = DayOutlineVariant,
    scrim = Color.Black,
    surfaceBright = Day0,
    surfaceDim = Day4,
    surfaceContainerLowest = Day0,
    surfaceContainerLow = Day2,
    surfaceContainer = Day3,
    surfaceContainerHigh = Day4,
    surfaceContainerHighest = Day5,
)

val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/**
 * The app theme: the phone's own colours (Material You, Android 12 and later), or
 * Sotto's violet scheme on older phones; follows the system light/dark mode.
 * System bars stay transparent (edge-to-edge) and only their icons are tinted.
 */
@Composable
fun SottoTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    val systemOff = remember(view) { !view.isInEditMode && systemAnimationsOff(view.context) }
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            // A forced-dark screen (a call) owns the bar icons while it is shown.
            if ((forcedDarkScreens[window] ?: 0) > 0) return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    CompositionLocalProvider(LocalReduceMotion provides systemOff) {
        AppTheme(darkTheme = darkTheme, content = content)
    }
}

/**
 * The dark look regardless of the system setting (the call screen). The bar icons
 * turn light while it is shown and go back to the app theme's once the last such
 * screen has left.
 */
@Composable
fun ForcedDarkTheme(content: @Composable () -> Unit) {
    // Read before the override below: the theme the bars return to afterwards.
    val appIsDark = SottoTheme.colors.isDark
    LightSystemBarIconsWhileShown(restoreLightIcons = !appIsDark)
    AppTheme(darkTheme = true, content = content)
}

@Composable
private fun AppTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scheme = remember(darkTheme, context) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            darkTheme -> DarkColors
            else -> LightColors
        }
    }
    CompositionLocalProvider(LocalSottoColors provides remember(scheme, darkTheme) { sottoColors(scheme, darkTheme) }) {
        MaterialTheme(
            colorScheme = scheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content,
        )
    }
}

/**
 * How many forced-dark screens each window is showing. Counted rather than saving
 * and restoring the previous icon colours: when a new call screen opens while the
 * last one is still animating out, a saved "previous" value would be stale.
 */
private val forcedDarkScreens = WeakHashMap<Window, Int>()

@Composable
private fun LightSystemBarIconsWhileShown(restoreLightIcons: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val restore by rememberUpdatedState(restoreLightIcons)
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window ?: return@DisposableEffect onDispose {}
        val controller = WindowCompat.getInsetsController(window, view)
        forcedDarkScreens[window] = (forcedDarkScreens[window] ?: 0) + 1
        controller.setBarIcons(light = false)
        onDispose {
            val remaining = (forcedDarkScreens[window] ?: 1) - 1
            if (remaining > 0) {
                forcedDarkScreens[window] = remaining
            } else {
                forcedDarkScreens.remove(window)
                controller.setBarIcons(light = restore)
            }
        }
    }
}

private fun WindowInsetsControllerCompat.setBarIcons(light: Boolean) {
    isAppearanceLightStatusBars = light
    // Below API 29 edge-to-edge keeps an opaque light scrim behind the navigation
    // buttons in light mode; light (white) buttons would vanish on it, so those
    // stay as the app theme set them.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) isAppearanceLightNavigationBars = light
}
