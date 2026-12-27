package com.sotto.app.ui.call

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** How far the button goes along with the finger. */
private val FOLLOW = 72.dp

/** A slide this long can be taken back... */
private val COMMITTED = 48.dp

/** ...by returning this near to where it began. */
private val TAKEN_BACK = 24.dp

/**
 * Whether letting go after a slide answers: [farthest] is the most the finger was away from where
 * it went down, [end] where it let go. Any slide does, however short (a finger that slips a little
 * meant to press), except one brought back to where it began, or let go [onDecline].
 */
internal fun slideAnswers(farthest: Float, end: Float, onDecline: Boolean, committed: Float, takenBack: Float): Boolean =
    !onDecline && (farthest < committed || end > takenBack)

/** A button that also takes a press that moves, in any direction, as Accept does. */
internal class SlideState(private val scope: CoroutineScope) {
    private val offset = Animatable(Offset.Zero, Offset.VectorConverter)

    /** Where the button taking the slide is, and where Decline is: a slide that ends there is no answer. */
    var button: LayoutCoordinates? = null
    var decline: LayoutCoordinates? = null

    /** Whether [position] (in the button's own coordinates) is on Decline. */
    fun isOnDecline(position: Offset): Boolean {
        val from = button?.takeIf { it.isAttached } ?: return false
        val to = decline?.takeIf { it.isAttached } ?: return false
        return to.boundsInRoot().contains(from.localToRoot(position))
    }

    /** Where the finger has taken the button; it follows no farther than [FOLLOW]. */
    fun Modifier.followsSlide(): Modifier = graphicsLayer {
        val distance = offset.value.getDistance()
        val scale = if (distance > FOLLOW.toPx()) FOLLOW.toPx() / distance else 1f
        translationX = offset.value.x * scale
        translationY = offset.value.y * scale
    }

    fun moveTo(to: Offset) {
        scope.launch { offset.snapTo(to) }
    }

    fun springBack() {
        scope.launch { offset.animateTo(Offset.Zero) }
    }
}

@Composable
internal fun rememberSlideState(): SlideState {
    val scope = rememberCoroutineScope()
    return remember(scope) { SlideState(scope) }
}

/**
 * Takes a press that moves: past the touch slop, or off the button by however little. One that does
 * neither stays a click for the clickable around this. While not [enabled] nothing is taken, nor is
 * a touch that began then.
 */
@Composable
internal fun Modifier.slides(state: SlideState, enabled: Boolean, onSlide: () -> Unit): Modifier {
    val answer by rememberUpdatedState(onSlide)
    return onGloballyPositioned { state.button = it }.pointerInput(state, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var sliding = false
            var farthest = 0f
            // Ends with the finger lifted: true. False when Android took the touch away.
            var lifted = false
            var last = down.position
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (change.isConsumed) break
                last = change.position
                val moved = (last - down.position).getDistance()
                farthest = maxOf(farthest, moved)
                if (moved > viewConfiguration.touchSlop || change.isOutOfBounds(size, extendedTouchPadding)) sliding = true
                if (sliding) {
                    change.consume()
                    state.moveTo(last - down.position)
                }
                if (!change.pressed) {
                    lifted = true
                    break
                }
            }
            if (!sliding) return@awaitEachGesture
            state.springBack()
            val end = (last - down.position).getDistance()
            if (lifted && slideAnswers(farthest, end, state.isOnDecline(last), COMMITTED.toPx(), TAKEN_BACK.toPx())) answer()
        }
    }
}
