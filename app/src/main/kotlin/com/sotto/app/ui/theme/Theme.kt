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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.WeakHashMap

/**
 * Colours Material's scheme has no slot for: the chat bubbles, cards, and the
 * success and warning tones. Taken from the [ColorScheme] where it has a fitting role.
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
     * The read tick: a bright teal (deeper in the light theme), so "read" stands apart from
     * the dim sent and delivered ticks by hue and brightness, not only tint.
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

// One fixed blue scheme on every phone, like a Galaxy's default colours: Material 3's tones
// for a One UI style blue (#3E91FF), with neutral greys a touch towards blue.
private val DarkColors = darkColorScheme(
    primary = Color(0xFFA9C7FF),
    onPrimary = Color(0xFF002F65),
    primaryContainer = Color(0xFF00458F),
    onPrimaryContainer = Color(0xFFD6E3FF),
    inversePrimary = Color(0xFF005CBB),
    secondary = Color(0xFFBCC7DC),
    onSecondary = Color(0xFF263141),
    secondaryContainer = Color(0xFF3C4758),
    onSecondaryContainer = Color(0xFFD8E3F8),
    tertiary = Color(0xFFDBBCE1),
    onTertiary = Color(0xFF3F2844),
    tertiaryContainer = Color(0xFF573E5C),
    onTertiaryContainer = Color(0xFFF8D8FE),
    background = Color(0xFF111318),
    onBackground = Color(0xFFE2E2E9),
    surface = Color(0xFF111318),
    onSurface = Color(0xFFE2E2E9),
    surfaceVariant = Color(0xFF44474F),
    onSurfaceVariant = Color(0xFFC4C6D0),
    surfaceTint = Color(0xFFA9C7FF),
    inverseSurface = Color(0xFFE2E2E9),
    inverseOnSurface = Color(0xFF2E3036),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF8E9099),
    outlineVariant = Color(0xFF44474F),
    scrim = Color.Black,
    surfaceBright = Color(0xFF37393E),
    surfaceDim = Color(0xFF111318),
    surfaceContainerLowest = Color(0xFF0C0E13),
    surfaceContainerLow = Color(0xFF191C20),
    surfaceContainer = Color(0xFF1D2024),
    surfaceContainerHigh = Color(0xFF282A2F),
    surfaceContainerHighest = Color(0xFF33353A),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF005CBB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E3FF),
    onPrimaryContainer = Color(0xFF001B3E),
    inversePrimary = Color(0xFFA9C7FF),
    secondary = Color(0xFF545F71),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD8E3F8),
    onSecondaryContainer = Color(0xFF111C2B),
    tertiary = Color(0xFF6F5575),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF8D8FE),
    onTertiaryContainer = Color(0xFF29132D),
    background = Color(0xFFF9F9FF),
    onBackground = Color(0xFF1A1B20),
    surface = Color(0xFFF9F9FF),
    onSurface = Color(0xFF1A1B20),
    surfaceVariant = Color(0xFFE0E2EC),
    onSurfaceVariant = Color(0xFF44474F),
    surfaceTint = Color(0xFF005CBB),
    inverseSurface = Color(0xFF2E3036),
    inverseOnSurface = Color(0xFFF0F0F7),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    outline = Color(0xFF74777F),
    outlineVariant = Color(0xFFC4C6D0),
    scrim = Color.Black,
    surfaceBright = Color(0xFFF9F9FF),
    surfaceDim = Color(0xFFD9D9E0),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF3F3FA),
    surfaceContainer = Color(0xFFEDEDF4),
    surfaceContainerHigh = Color(0xFFE8E7EF),
    surfaceContainerHighest = Color(0xFFE2E2E9),
)

val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/**
 * The app theme: one fixed blue scheme (the same on every phone, whatever its wallpaper);
 * follows the system light/dark mode.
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
    val scheme = if (darkTheme) DarkColors else LightColors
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
