package com.sotto.app.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

/**
 * Padding above and below that gives way. Where there is less height than the content and its
 * padding need together (a text field over the keyboard, with the phone on its side), ordinary
 * padding keeps its share and the content gets what is left: a line of text with 14 dp over and
 * under it was cut down to its lower third. Here the content is served first, and the padding
 * has what is left, above and below alike.
 *
 * For content that is as high as what is in it (a line of text, a row of buttons). Content
 * that fills whatever height it is offered would leave the padding nothing, room or no room.
 */
internal fun Modifier.paddingThatGivesWay(top: Dp, bottom: Dp): Modifier {
    require(top >= 0.dp && bottom >= 0.dp) { "Padding must be non-negative" }
    return layout { measurable, constraints ->
        val topPx = top.roundToPx()
        val bottomPx = bottom.roundToPx()
        val padding = topPx + bottomPx
        val placeable = measurable.measure(constraints.forContentBefore(padding))
        val height = constraints.constrainHeight(placeable.height + padding)
        layout(placeable.width, height) {
            placeable.placeRelative(0, paddingAbove(height - placeable.height, topPx, bottomPx))
        }
    }
}

/**
 * What the content is measured with, before its [padding]: it may have all the height there
 * is (ordinary padding takes its share off first, which is what cut the text). As with
 * ordinary padding, what it is asked to fill at least is less by the padding.
 */
internal fun Constraints.forContentBefore(padding: Int): Constraints =
    copy(minHeight = (minHeight - padding).coerceAtLeast(0))

/**
 * Of the [spare] height around the content, how much goes above it: [top] where both paddings
 * fit, otherwise its share of what there is.
 */
internal fun paddingAbove(spare: Int, top: Int, bottom: Int): Int = when {
    spare >= top + bottom -> top
    spare <= 0 -> 0
    else -> (spare.toLong() * top / (top + bottom)).toInt()
}
