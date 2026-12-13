package com.sotto.app.ui.theme

import android.app.Activity
import android.os.Build
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toDrawable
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
    /** Cards and grouped tiles (TileGroup), a step off the background. */
    val card: Color,
    /** The round circle behind a row's icon (IconCircle): darker than the tile it sits on, as the background is. */
    val iconCircle: Color,
    val success: Color,
    val warning: Color,
)

private fun sottoColors(scheme: ColorScheme, dark: Boolean) = SottoColors(
    isDark = dark,
    bubbleOutgoing = scheme.primaryContainer,
    onBubbleOutgoing = scheme.onPrimaryContainer,
    bubbleOutgoingMeta = scheme.onPrimaryContainer.copy(alpha = 0.65f),
    bubbleOutgoingTick = scheme.onPrimaryContainer.copy(alpha = 0.5f),
    // White in light mode, like the cards: a light grey bubble barely stood off the light grey background.
    bubbleIncoming = if (dark) scheme.surfaceContainerHigh else scheme.surfaceContainer,
    readTick = if (dark) Color(0xFF5EF2D6) else Color(0xFF0E9F8A),
    card = scheme.surfaceContainer,
    iconCircle = if (dark) scheme.background else scheme.surfaceContainerHigh,
    success = if (dark) Color(0xFF34D399) else Color(0xFF0F9F6E),
    warning = if (dark) Color(0xFFFBBF24) else Color(0xFFB7791F),
)

private val LocalSottoColors = staticCompositionLocalOf { sottoColors(DarkColors, dark = true) }

object SottoTheme {
    val colors: SottoColors
        @Composable @ReadOnlyComposable get() = LocalSottoColors.current
}

// Neutral greys (no hue) for every surface, like Athena's look: Sotto's blue (Material 3's tones
// for #3E91FF) is only the accent: buttons, switches, links, the sent bubble. Secondary and
// tertiary are greys too, so nothing else picks up a tint. surfaceTint is clear: raised surfaces
// (dialogs, menus) don't turn bluish either.
/**
 * The call screen's colour while the app is light (DarkGreyColors' surfaceContainerLowest).
 * values-notnight-v31/colors.xml's call_window_background, the call's launch window while the
 * app is light, must match it (WindowColorTest).
 */
internal val CallScreenColor = Color(0xFF101010)

/**
 * Dark grey: the screens that are dark in light mode too (a call, the QR scanner) while the app
 * is light. The app's own dark mode is [DarkColors], on black.
 */
private val DarkGreyColors = darkColorScheme(
    primary = Color(0xFFA9C7FF),
    onPrimary = Color(0xFF002F65),
    primaryContainer = Color(0xFF00458F),
    onPrimaryContainer = Color(0xFFD6E3FF),
    inversePrimary = Color(0xFF005CBB),
    secondary = Color(0xFFC6C6C6),
    onSecondary = Color(0xFF2F2F2F),
    secondaryContainer = Color(0xFF454545),
    onSecondaryContainer = Color(0xFFE2E2E2),
    tertiary = Color(0xFFC6C6C6),
    onTertiary = Color(0xFF2F2F2F),
    tertiaryContainer = Color(0xFF454545),
    onTertiaryContainer = Color(0xFFE2E2E2),
    background = Color(0xFF161616),
    onBackground = Color(0xFFE5E5E5),
    surface = Color(0xFF161616),
    onSurface = Color(0xFFE5E5E5),
    surfaceVariant = Color(0xFF474747),
    onSurfaceVariant = Color(0xFFC2C2C2),
    surfaceTint = Color.Transparent,
    inverseSurface = Color(0xFFE5E5E5),
    inverseOnSurface = Color(0xFF303030),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF919191),
    outlineVariant = Color(0xFF474747),
    scrim = Color.Black,
    surfaceBright = Color(0xFF3A3A3A),
    surfaceDim = Color(0xFF161616),
    surfaceContainerLowest = CallScreenColor,
    surfaceContainerLow = Color(0xFF1C1C1C),
    surfaceContainer = Color(0xFF242424),
    surfaceContainerHigh = Color(0xFF2D2D2D),
    surfaceContainerHighest = Color(0xFF383838),
)

/**
 * The dark mode: pure black (saves battery on OLED screens), cards and raised surfaces a little
 * lighter. values/colors.xml's window colours must match it (WindowColorTest).
 */
internal val DarkColors = DarkGreyColors.copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceBright = Color(0xFF2A2A2A),
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0B0B0B),
    surfaceContainer = Color(0xFF161616),
    surfaceContainerHigh = Color(0xFF202020),
    surfaceContainerHighest = Color(0xFF2B2B2B),
)

/** The light mode. values-notnight-v31/colors.xml's window_background must match it (WindowColorTest). */
internal val LightColors = lightColorScheme(
    primary = Color(0xFF005CBB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E3FF),
    onPrimaryContainer = Color(0xFF001B3E),
    inversePrimary = Color(0xFFA9C7FF),
    secondary = Color(0xFF5E5E5E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE2E2E2),
    onSecondaryContainer = Color(0xFF1B1B1B),
    tertiary = Color(0xFF5E5E5E),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE2E2E2),
    onTertiaryContainer = Color(0xFF1B1B1B),
    background = Color(0xFFF2F2F2),
    onBackground = Color(0xFF1B1B1B),
    surface = Color(0xFFF2F2F2),
    onSurface = Color(0xFF1B1B1B),
    surfaceVariant = Color(0xFFE2E2E2),
    onSurfaceVariant = Color(0xFF474747),
    surfaceTint = Color.Transparent,
    inverseSurface = Color(0xFF303030),
    inverseOnSurface = Color(0xFFF1F1F1),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    outline = Color(0xFF777777),
    outlineVariant = Color(0xFFC7C7C7),
    scrim = Color.Black,
    surfaceBright = Color(0xFFF9F9F9),
    surfaceDim = Color(0xFFDADADA),
    surfaceContainerLowest = Color.White,
    // Bottom sheets' colour (ModalBottomSheet): grey enough that white QR frames and buttons show on them.
    surfaceContainerLow = Color(0xFFEDEDED),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFE8E8E8),
    surfaceContainerHighest = Color(0xFFE0E0E0),
)

/** The grouped-tile look (TileGroup): large outer corners, small ones between tiles, 2dp apart. */
object TilesShape {
    val group = RoundedCornerShape(24.dp)
    val tile = RoundedCornerShape(6.dp)
    val gap = 2.dp
}

val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/**
 * The app theme: neutral greys with Sotto's blue as the accent (the same on every phone, whatever
 * its wallpaper); light or dark as Settings > Theme says ([ThemeSetting]), and the dark one is on
 * pure black. System bars stay transparent (edge-to-edge) and only their icons are tinted.
 */
@Composable
fun SottoTheme(
    darkTheme: Boolean = rememberAppDarkTheme(),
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
        AppTheme(scheme = if (darkTheme) DarkColors else LightColors, darkTheme = darkTheme, content = content)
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
    // Black like the rest of the app when it is dark; light mode keeps these screens dark grey.
    AppTheme(scheme = if (appIsDark) DarkColors else DarkGreyColors, darkTheme = true, content = content)
}

@Composable
private fun AppTheme(scheme: ColorScheme, darkTheme: Boolean, content: @Composable () -> Unit) {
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

private const val TRANSPARENT = android.graphics.Color.TRANSPARENT
/** The scrims behind light-mode navigation buttons on Android 8-9 (androidx.activity's own). */
private const val LIGHT_NAV_SCRIM = 0xE6FFFFFF.toInt()
private const val DARK_NAV_SCRIM = 0x801B1B1B.toInt()

/**
 * Edge-to-edge bars in the theme's look: their icon colours, and the scrims Android 8-9 draws
 * behind them (from these styles, not from the theme). Again whenever the theme changes. A
 * forced-dark screen shown meanwhile (the QR scanner) keeps its light icons.
 */
fun ComponentActivity.applySystemBars(dark: Boolean) {
    if (dark) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(TRANSPARENT),
        )
    } else {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(TRANSPARENT, TRANSPARENT),
            // androidx.activity paints a light style's scrim as the navigation bar's colour on
            // every Android version. Android 10+ gets a transparent bar, as before 0.7.57; only
            // Android 8-9, which draws nothing behind the buttons itself, gets the scrim.
            navigationBarStyle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                SystemBarStyle.light(TRANSPARENT, TRANSPARENT)
            } else {
                SystemBarStyle.light(LIGHT_NAV_SCRIM, DARK_NAV_SCRIM)
            },
        )
    }
    if ((forcedDarkScreens[window] ?: 0) > 0) {
        WindowCompat.getInsetsController(window, window.decorView).setBarIcons(light = false)
    }
}

/**
 * The window behind Compose (seen during screen transitions) in the theme's background. The
 * window Android shows while the app opens can't read the setting before Android 12: it's black
 * there (colors.xml), and this puts it right once Compose runs.
 */
@Composable
fun WindowBackgroundFollows(dark: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val color = if (dark) DarkColors.background else LightColors.background
        window.setBackgroundDrawable(color.toArgb().toDrawable())
    }
}
