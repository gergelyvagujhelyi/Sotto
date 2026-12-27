package com.sotto.app.ui.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.sotto.app.ui.components.DaySeparator
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** The space a day header's row leaves above its label. */
internal val DAY_HEADER_TOP = 14.dp

/** Where the floating day rests below the top bar, and the least it keeps from the next label. */
private val PIN = 8.dp

/** The edge around the floating label, in the background's colour. */
private val EDGE = 2.dp

private const val LINGER_MS = 1_500L

/** A row on screen: its index (0 is the newest) and its top edge, in pixels from the list's top. */
internal data class RowOnScreen(val index: Int, val top: Int)

/** The day at the top of the screen, and the top of the next day's label below it, if on screen. */
internal data class DayAtTop(val header: ChatRow.DayHeader, val nextLabelTop: Int?)

/**
 * The day of the messages at the top of the screen. [visible] goes from the bottom up, like
 * [newestFirst]. A day whose label has reached [pin] counts as the one at the top. Null above the
 * first day (the encryption notice), and when there is nothing to show.
 */
internal fun dayAtTop(newestFirst: List<ChatRow>, visible: List<RowOnScreen>, headerPadding: Int, pin: Int): DayAtTop? {
    val topmost = visible.lastOrNull() ?: return null
    var nextLabelTop: Int? = null
    // From the bottom up: the first label at or above the pin is the day's, the last one below it is the next.
    for (row in visible) {
        val header = newestFirst.getOrNull(row.index) as? ChatRow.DayHeader ?: continue
        val labelTop = row.top + headerPadding
        if (labelTop <= pin) return DayAtTop(header, nextLabelTop)
        nextLabelTop = labelTop
    }
    // The day began above the screen.
    for (i in topmost.index + 1 until newestFirst.size) {
        (newestFirst[i] as? ChatRow.DayHeader)?.let { return DayAtTop(it, nextLabelTop) }
    }
    return null
}

/** Which day floats over the top of the chat, and how visible it is. */
@Stable
internal class FloatingDayState(day: State<DayAtTop?>, alpha: State<Float>) {
    val day by day
    val alpha by alpha

    /** The day's own label in the list gives way to the floating one, which rests on top of it. */
    fun labelAlpha(key: String): Float = if (day?.header?.key == key) 1f - alpha else 1f
}

/**
 * Shows while the list scrolls and a moment longer. Not while [followingNewest]: the list then
 * moves by itself, for a new message.
 */
@Composable
internal fun rememberFloatingDay(
    listState: LazyListState,
    newestFirst: List<ChatRow>,
    followingNewest: () -> Boolean,
): FloatingDayState {
    val following by rememberUpdatedState(followingNewest)
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress && !following() }.collectLatest { scrolling ->
            if (!scrolling) delay(LINGER_MS)
            shown = scrolling
        }
    }
    val alpha = animateFloatAsState(if (shown) 1f else 0f, tween(if (shown) 120 else 250), label = "floatingDay")
    val density = LocalDensity.current
    val day = remember(listState, newestFirst, density) {
        val padding = with(density) { DAY_HEADER_TOP.roundToPx() }
        val pin = with(density) { PIN.roundToPx() }
        derivedStateOf {
            val info = listState.layoutInfo
            // The list is laid out from the bottom up, and so are its offsets.
            val visible = info.visibleItemsInfo.map { RowOnScreen(it.index, info.viewportEndOffset - it.offset - it.size) }
            dayAtTop(newestFirst, visible, padding, pin)
        }
    }
    return remember(day, alpha) { FloatingDayState(day, alpha) }
}

/** The label itself; the next day's label pushes it out at the top. */
@Composable
internal fun BoxScope.FloatingDay(state: FloatingDayState) {
    // Only the label recomposes; the position and the fade are read while drawing.
    val label by remember(state) { derivedStateOf { state.day?.header?.label } }
    Box(
        Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .clipToBounds()
            // A screen reader has the labels in the list.
            .clearAndSetSemantics {},
        contentAlignment = Alignment.TopCenter,
    ) {
        label?.let {
            DaySeparator(
                label = it,
                modifier = Modifier
                    .graphicsLayer {
                        alpha = state.alpha
                        // The height includes the space above the label.
                        val next = state.day?.nextLabelTop
                        translationY = if (next == null) 0f else (next - size.height - PIN.toPx()).coerceAtMost(0f)
                    }
                    .padding(top = PIN - EDGE),
                // Its fill is that of the received bubbles it passes over: an edge keeps it apart.
                labelModifier = Modifier.border(EDGE, MaterialTheme.colorScheme.background, CircleShape).padding(EDGE),
            )
        }
    }
}
