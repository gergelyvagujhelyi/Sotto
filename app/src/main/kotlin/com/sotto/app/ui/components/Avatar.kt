package com.sotto.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// One flat colour per person, so the same contact looks the same on every screen and
// people in a group tell apart. All dark enough for white initials.
private val AvatarColors = listOf(
    Color(0xFF6D4AE0),
    Color(0xFF0B7BC0),
    Color(0xFF0E8A5F),
    Color(0xFFC2410C),
    Color(0xFFBE2F6E),
    Color(0xFF4F55D8),
    Color(0xFF0F7F78),
    Color(0xFF9A5B0F),
)

/** A flat disc with initials. The colour is picked from [seed] (use the contact id). */
@Composable
fun Avatar(
    name: String,
    modifier: Modifier = Modifier,
    seed: String = name,
    size: Dp = 48.dp,
) {
    val color = remember(seed) { AvatarColors[Math.floorMod(seed.hashCode(), AvatarColors.size)] }
    // Sized from dp, not sp, so initials stay inside the disc at any font scale.
    val fontSize = with(LocalDensity.current) { (size * 0.38f).toSp() }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(color)
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initials(name),
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = fontSize,
            maxLines = 1,
            // The line exactly as tall as the letters: the inherited body line height (23 sp) around
            // a 6 sp letter put it low in the small read circles. The rest of the inherited style
            // (its letter spacing) stays.
            style = androidx.compose.material3.LocalTextStyle.current.copy(
                lineHeight = fontSize,
                lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                    alignment = androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                    trim = androidx.compose.ui.text.style.LineHeightStyle.Trim.Both,
                ),
            ),
        )
    }
}

/** Up to two initials; surrogate-pair safe so emoji names don't render half a glyph. */
internal fun initials(name: String): String {
    val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    fun first(word: String) = word.substring(0, Character.charCount(word.codePointAt(0)))
    return when (words.size) {
        0 -> "?"
        1 -> first(words[0]).uppercase()
        else -> (first(words[0]) + first(words[1])).uppercase()
    }
}
