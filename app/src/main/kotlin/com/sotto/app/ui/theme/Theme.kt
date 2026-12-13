package com.sotto.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp

/**
 * Colours Material's scheme has no slot for: the chat bubbles, cards, and the success and
 * warning tones. Taken from the [androidx.compose.material3.ColorScheme] where it has a fitting
 * role.
 * Read them through [SottoTheme.colors].
 */
@Immutable
data class SottoColors(
    /** Sent bubbles, with their text, time and tick colours. */
    val bubbleOutgoing: Color,
    val onBubbleOutgoing: Color,
    val bubbleOutgoingMeta: Color,
    val bubbleOutgoingTick: Color,
    val bubbleIncoming: Color,
    /**
     * The read tick: a bright teal, so "read" stands apart from the dim sent and delivered
     * ticks by hue and brightness, not only tint.
     */
    val readTick: Color,
    /** Cards and grouped tiles (TileGroup), a step off the background. */
    val card: Color,
    /** The round circle behind a row's icon (IconCircle): the background's black, darker than the tile it sits on. */
    val iconCircle: Color,
    val success: Color,
    val warning: Color,
)

object SottoTheme {
    val colors: SottoColors
        @Composable @ReadOnlyComposable get() = LocalSottoColors.current
}

// Neutral greys (no hue) for every surface, like Athena's look: Sotto's blue (Material 3's tones
// for #3E91FF) is only the accent: buttons, switches, links, the sent bubble. Secondary and
// tertiary are greys too, so nothing else picks up a tint. surfaceTint is clear: raised surfaces
// (dialogs, menus) don't turn bluish either.
/**
 * The app's only look: pure black (saves battery on OLED screens), cards and raised surfaces a
 * little lighter. There is no light mode. colors.xml's window colours must match it
 * (WindowColorTest).
 */
internal val DarkColors = darkColorScheme(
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
    background = Color.Black,
    onBackground = Color(0xFFE5E5E5),
    surface = Color.Black,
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
    surfaceBright = Color(0xFF2A2A2A),
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0B0B0B),
    surfaceContainer = Color(0xFF161616),
    surfaceContainerHigh = Color(0xFF202020),
    surfaceContainerHighest = Color(0xFF2B2B2B),
)

private val SottoColorsDark = DarkColors.let { scheme ->
    SottoColors(
        bubbleOutgoing = scheme.primaryContainer,
        onBubbleOutgoing = scheme.onPrimaryContainer,
        bubbleOutgoingMeta = scheme.onPrimaryContainer.copy(alpha = 0.65f),
        bubbleOutgoingTick = scheme.onPrimaryContainer.copy(alpha = 0.5f),
        bubbleIncoming = scheme.surfaceContainerHigh,
        readTick = Color(0xFF5EF2D6),
        card = scheme.surfaceContainer,
        iconCircle = scheme.background,
        success = Color(0xFF34D399),
        warning = Color(0xFFFBBF24),
    )
}

private val LocalSottoColors = staticCompositionLocalOf { SottoColorsDark }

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
 * The app theme: black, neutral greys and Sotto's blue as the accent, whatever the phone's
 * light/dark setting or wallpaper. System bars stay transparent (edge-to-edge) with light icons,
 * set by each activity's enableEdgeToEdge.
 */
@Composable
fun SottoTheme(content: @Composable () -> Unit) {
    val view = LocalView.current
    val systemOff = remember(view) { !view.isInEditMode && systemAnimationsOff(view.context) }
    CompositionLocalProvider(
        LocalReduceMotion provides systemOff,
        LocalSottoColors provides SottoColorsDark,
    ) {
        MaterialTheme(
            colorScheme = DarkColors,
            typography = AppTypography,
            shapes = AppShapes,
            content = content,
        )
    }
}
