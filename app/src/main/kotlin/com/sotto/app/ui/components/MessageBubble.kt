package com.sotto.app.ui.components

import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalViewConfiguration
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.runtime.State
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import com.sotto.app.R
import com.sotto.app.domain.model.MessageState
import com.sotto.app.ui.theme.SottoTheme
import kotlin.math.ceil

/**
 * A chat bubble. Sent messages are filled with the accent's container colour;
 * received ones with a neutral one. Consecutive messages from one side form a group: [groupedWithPrevious]
 * tightens the corner that touches the bubble above. The time (and, for sent
 * messages, the delivery state) tucks into the end of the last line when it fits.
 */
@Composable
fun MessageBubble(
    text: String,
    timestamp: String,
    isOutgoing: Boolean,
    state: MessageState,
    modifier: Modifier = Modifier,
    groupedWithPrevious: Boolean = false,
    onClick: (() -> Unit)? = null,
    /** The message this one replies to, shown above its text. */
    quote: BubbleQuote? = null,
    /** Tapping the quote: go to the original. */
    onQuoteClick: (() -> Unit)? = null,
    /** Holding the bubble: react to it. */
    onLongClick: (() -> Unit)? = null,
    /** Double-tapping the bubble: heart it (or take the heart back). */
    onDoubleClick: (() -> Unit)? = null,
    /** The emoji reactions on it, shown under its corner; null when none. */
    reactions: BubbleReactions? = null,
    /** Tapping the reactions: change or take back the user's. */
    onReactionsClick: (() -> Unit)? = null,
    /** Shown above the bubble while it's held, e.g. the reaction picker. */
    overlay: (@Composable () -> Unit)? = null,
    /** A voice message or photo, shown above the text (its caption); gets the bubble's text colour. */
    media: (@Composable (Color) -> Unit)? = null,
    /**
     * Our failed message will go again by itself (AutoResend): shown as waiting, calmly, not as
     * a red failure. A tap ([onClick]) still sends it at once.
     */
    waiting: Boolean = false,
    /** After the ticks: how far a group message got, e.g. "1/2" (groupTicks). */
    stateNote: String? = null,
    /** Under a failed (or waiting) message instead of the usual words, e.g. "Sent to 1 of 2 · …". */
    failedNote: String? = null,
    /**
     * When our message was written, in ms on this phone's clock: while it is on its way
     * ([MessageState.SENDING]) its clock shows only once [CLOCK_AFTER_MS] have passed since then.
     * Null when not known (the clock shows at once).
     */
    writtenAt: Long? = null,
) {
    val colors = MaterialTheme.colorScheme
    val waitingToSend = waiting && isOutgoing && state == MessageState.FAILED
    val failed = isOutgoing && state == MessageState.FAILED && !waitingToSend
    // Most sends are over in a few tenths of a second: until a second has passed since the message
    // was written, the clock's place stays empty, so a quick send goes straight to its tick. A
    // message waiting to go again (waitingToSend) shows its clock at once, and so does a send right
    // after a failure (a retry). Worked out as each send starts: an album's next photo, written
    // after the last one went, gets its own second. While a send lasts, [writtenAt] can change (an
    // album's photo furthest behind is another one as each goes): a clock once shown stays.
    val sending = isOutgoing && state == MessageState.SENDING
    var afterFailure by remember { mutableStateOf(false) }
    LaunchedEffect(state) { afterFailure = state == MessageState.FAILED }
    var clockShows by remember(sending) {
        mutableStateOf(!sending || clockAtOnce(afterFailure, writtenAt, System.currentTimeMillis()))
    }
    LaunchedEffect(sending) {
        if (sending && !clockShows && writtenAt != null) {
            kotlinx.coroutines.delay(clockWait(writtenAt, System.currentTimeMillis()))
            clockShows = true
        }
    }
    // A send that takes a while says so (a slow or stalled connection), not only a small clock.
    // Not for a file: its own progress shows.
    var slowSend by remember { mutableStateOf(false) }
    LaunchedEffect(state, isOutgoing) {
        slowSend = false
        if (isOutgoing && state == MessageState.SENDING && media == null) {
            kotlinx.coroutines.delay(SLOW_SEND_MS)
            slowSend = true
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start,
    ) {
        BubbleSurface(
            text = text,
            timestamp = timestamp,
            isOutgoing = isOutgoing,
            state = if (waitingToSend) MessageState.SENDING else state,
            clockShows = clockShows,
            stateNote = stateNote,
            groupedWithPrevious = groupedWithPrevious,
            onClick = onClick,
            onLongClick = onLongClick,
            onDoubleClick = onDoubleClick,
            quote = quote,
            onQuoteClick = onQuoteClick,
            media = media,
        )
        overlay?.invoke()
        if (reactions != null && !reactions.isEmpty) {
            ReactionChip(
                reactions = reactions,
                onClick = onReactionsClick,
                modifier = Modifier
                    .padding(horizontal = 10.dp)
                    // Tucked over the bubble's bottom edge, as on WhatsApp.
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints)
                        val overlap = ReactionOverlap.roundToPx()
                        layout(placeable.width, placeable.height - overlap) { placeable.place(0, -overlap) }
                    },
            )
        }
        if (failed || waitingToSend) {
            // The label says "tap to retry" (or offers to send now), so it does that too, not just the bubble.
            Text(
                text = failedNote ?: stringResource(if (waitingToSend) R.string.chat_waiting_to_send else R.string.chat_not_delivered),
                style = MaterialTheme.typography.labelSmall,
                color = if (waitingToSend) colors.onSurfaceVariant else colors.error,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        } else if (slowSend && state == MessageState.SENDING) {
            Row(
                modifier = Modifier.padding(top = 4.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.chat_sending_slow),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

/** A send still going after this long shows "Sending…" under the bubble. */
private const val SLOW_SEND_MS = 3_000L

/** A message on its way shows its clock only this long after it was written: most sends are over in a few tenths of a second. */
internal const val CLOCK_AFTER_MS = 1_000L

/** Whether a send written at [writtenAt] (ms, this phone's clock) has taken long enough by [now] to show its clock; unknown: yes. */
internal fun clockDue(writtenAt: Long?, now: Long): Boolean = writtenAt == null || now - writtenAt >= CLOCK_AFTER_MS

/** Whether a send starting now shows its clock at once: right after a failure (a retry), or once a second has passed since [writtenAt]. */
internal fun clockAtOnce(afterFailure: Boolean, writtenAt: Long?, now: Long): Boolean = afterFailure || clockDue(writtenAt, now)

/** How long a send written at [writtenAt] waits before its clock shows: never more than [CLOCK_AFTER_MS], even if the phone's clock went back. */
internal fun clockWait(writtenAt: Long, now: Long): Long = (CLOCK_AFTER_MS - (now - writtenAt)).coerceIn(0L, CLOCK_AFTER_MS)

/** How far a bubble's text sits from its top-left corner. */
private val BubbleTextInsetStart = 14.dp
private val BubbleTextInsetTop = 9.dp

/** The bubble itself: its shape, fill, text, and the time with the delivery state. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BubbleSurface(
    text: String,
    timestamp: String,
    isOutgoing: Boolean,
    state: MessageState,
    groupedWithPrevious: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    quote: BubbleQuote? = null,
    onQuoteClick: (() -> Unit)? = null,
    media: (@Composable (Color) -> Unit)? = null,
    /** After the ticks, e.g. a group message's "1/2". */
    stateNote: String? = null,
    /** False while a send is too new to show its clock (see [CLOCK_AFTER_MS]). */
    clockShows: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val sotto = SottoTheme.colors
    val failed = isOutgoing && state == MessageState.FAILED
    // Not the message itself but a note in its place (italic, no links): unreadable, or unsent.
    val unreadable = state == MessageState.REJECTED || state == MessageState.DECRYPT_FAILED || state.isUnsent

    val round = 20.dp
    val tight = 6.dp
    val shape = if (isOutgoing) {
        RoundedCornerShape(topStart = round, topEnd = if (groupedWithPrevious) tight else round, bottomEnd = tight, bottomStart = round)
    } else {
        RoundedCornerShape(topStart = if (groupedWithPrevious) tight else round, topEnd = round, bottomEnd = round, bottomStart = tight)
    }
    val bubbleTextColor = when {
        failed -> colors.onErrorContainer
        isOutgoing -> sotto.onBubbleOutgoing
        unreadable -> colors.onSurfaceVariant
        else -> colors.onSurface
    }
    val metaColor = when {
        failed -> colors.onErrorContainer.copy(alpha = 0.7f)
        isOutgoing -> sotto.bubbleOutgoingMeta
        else -> colors.onSurfaceVariant
    }
    val maxWidth = min((LocalConfiguration.current.screenWidthDp * 0.78f).dp, 420.dp)
    val taps = remember { BubbleTaps() }
    val doubleTapTimeout = LocalViewConfiguration.current.doubleTapTimeoutMillis
    val surface = when {
        failed -> Modifier.background(colors.errorContainer, shape)
        isOutgoing -> Modifier.background(sotto.bubbleOutgoing, shape)
        else -> Modifier.background(sotto.bubbleIncoming, shape)
    }
    Row(
        modifier = Modifier
            .widthIn(max = maxWidth)
            .then(modifier)
            .then(surface)
            .clip(shape)
            .then(
                when {
                    onLongClick != null || onDoubleClick != null -> Modifier.combinedClickable(
                        onClickLabel = null,
                        onLongClickLabel = if (onLongClick != null) stringResource(R.string.chat_react) else null,
                        onLongClick = onLongClick,
                        onDoubleClick = onDoubleClick?.let { doubleClick ->
                            {
                                // The bubble's double tap ends its wait, whatever watchBubbleTaps made of
                                // its taps (a busy main thread can make them disagree): no link press pairs.
                                taps.firstTapUp = -1L
                                // A tap on the bubble soon after a tap and a press on a link (which
                                // hearted already) is a third tap, not the second the bubble takes it for.
                                if (!taps.takeLinkPairing(doubleTapTimeout)) doubleClick()
                            }
                        },
                        onClick = {
                            // The bubble's wait is over: a press on a link from now on is a first tap.
                            taps.firstTapUp = -1L
                            // Unless a press on a link was this tap's second one (see [linkGestures]).
                            if (!taps.takeLinkPairing(doubleTapTimeout)) onClick?.invoke()
                        },
                    ).then(if (onDoubleClick != null) Modifier.watchBubbleTaps(taps) else Modifier)
                    onClick != null -> Modifier.clickable(onClick = onClick)
                    else -> Modifier
                },
            )
            .then(
                // A quote sits close to the bubble's edge; the text keeps its usual inset.
                if (quote == null) {
                    Modifier.padding(start = BubbleTextInsetStart, end = 12.dp, top = BubbleTextInsetTop, bottom = 8.dp)
                } else {
                    Modifier.padding(start = QuoteInset, end = QuoteInset, top = QuoteInset, bottom = 8.dp)
                },
            ),
    ) {
        QuoteAbove(
            quote = quote?.let { q ->
                {
                    QuoteBlock(
                        quote = q,
                        isOutgoing = isOutgoing,
                        textColor = bubbleTextColor,
                        onClick = onQuoteClick,
                    )
                }
            },
        ) {
            // Media alone (no caption): its time and ticks sit at the bottom end, as on WhatsApp.
            Column(horizontalAlignment = if (media != null && text.isEmpty()) Alignment.End else Alignment.Start) {
            if (media != null) {
                // Media that takes its own taps (open a photo, play) passes holding and
                // double-tapping on to the bubble.
                CompositionLocalProvider(LocalBubbleGestures provides BubbleGestures(onLongClick, onDoubleClick)) {
                    media(bubbleTextColor)
                }
            }
            TextWithTrailingMeta(
                text = text,
                style = if (unreadable) {
                    MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic)
                } else {
                    MaterialTheme.typography.bodyLarge
                },
                color = bubbleTextColor,
                links = !unreadable,
                onLongClick = onLongClick,
                onDoubleClick = onDoubleClick,
                bubbleTaps = taps,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(text = timestamp, style = MaterialTheme.typography.labelSmall, color = metaColor)
                    // Ticks sit dimmer than the time so the bright read tick stands out.
                    // An unsent message has no ticks: nobody has it any more (a clock while that's on its way).
                    if (isOutgoing && state != MessageState.UNSENT) MessageStateIcon(state, if (failed) metaColor else sotto.bubbleOutgoingTick, clockShows)
                    if (isOutgoing && stateNote != null) {
                        Text(text = stateNote, style = MaterialTheme.typography.labelSmall, color = metaColor)
                    }
                }
            }
            }
        }
    }
}

/**
 * A bubble's taps, which a link in its text needs: the bubble waits the double-tap time after a tap
 * before its single-tap action (retry, message info), and a press on a link then is never its second
 * tap, as the link takes the press.
 */
private class BubbleTaps {
    /**
     * When the bubble's last tap was lifted (pointer uptime) while a second one may still come; -1:
     * none, or the bubble's wait for one is over (its single-tap action ran).
     */
    var firstTapUp = -1L

    /**
     * When the tap was lifted whose second tap was a press on a link (pointer uptime); -1: none.
     * What the bubble does next for that tap is skipped: its single-tap action, which comes the
     * double-tap time after its lift, or, should another tap on the bubble come within that time, the
     * double tap the bubble takes the two for (the message is hearted already).
     */
    var pairedWithLink = -1L

    /**
     * Whether what the bubble does now (single-tap action or double tap) is that of a tap paired with
     * a link, which is then forgotten. One coming later isn't: the bubble dropped that tap's wait (a
     * cancelled press), so this is another tap, or TalkBack.
     */
    fun takeLinkPairing(doubleTapTimeout: Long): Boolean {
        val paired = pairedWithLink
        pairedWithLink = -1L
        return paired >= 0 && SystemClock.uptimeMillis() - paired <= doubleTapTimeout + LINK_PAIRING_SLACK_MS
    }
}

/** How late after the double-tap time the single-tap action of a tap paired with a link may come (a busy main thread). */
private const val LINK_PAIRING_SLACK_MS = 500L

/**
 * Notes [BubbleTaps.firstTapUp] as the bubble's own taps come. Placed inside the bubble's
 * combinedClickable, so it sees each press in the Main pass just before that does, and lets it be.
 * A press a child took (a link, a quote, media) isn't the bubble's.
 */
private fun Modifier.watchBubbleTaps(taps: BubbleTaps): Modifier =
    pointerInput(taps) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            if (down.isConsumed) return@awaitEachGesture
            val first = taps.firstTapUp
            taps.firstTapUp = -1L
            if (first >= 0 && down.uptimeMillis - first <= viewConfiguration.doubleTapTimeoutMillis) {
                // The bubble's own second tap (or a third, after a press on a link: the pairing stays
                // for the bubble's double tap to skip).
                return@awaitEachGesture
            }
            // A first tap: a pairing left from a tap before isn't this one's.
            taps.pairedWithLink = -1L
            // A tap: lifted in place before a long press. Moved away, scrolled or held, it isn't.
            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                waitForUpOrCancellation(PointerEventPass.Main)
            }
            if (up != null) taps.firstTapUp = up.uptimeMillis
        }
    }

/** What holding and double-tapping a bubble do, for media in it that handles its own taps. */
class BubbleGestures(val onLongClick: (() -> Unit)?, val onDoubleClick: (() -> Unit)?)

val LocalBubbleGestures = compositionLocalOf { BubbleGestures(null, null) }

/**
 * The reactions on a bubble: the contact's emoji and the user's, each null when they gave none.
 * [theirName] null: "Them".
 */
data class BubbleReactions(
    val theirs: String?,
    val mine: String?,
    val theirName: String? = null,
    /** In a group: every other member's reaction, as (name, emoji). */
    val others: List<Pair<String, String>> = emptyList(),
) {
    val isEmpty: Boolean get() = theirs == null && mine == null && others.isEmpty()
}

/** How far the reaction chip reaches up over the bubble. */
private val ReactionOverlap = 6.dp

/** The reactions under a bubble: one emoji each, or one emoji and "2" when both gave the same. */
@Composable
private fun ReactionChip(reactions: BubbleReactions, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val groupLabel = if (reactions.others.isNotEmpty()) {
        // A group: the most given emoji (up to three), and how many reacted in all.
        val all = reactions.others.map { it.second } + listOfNotNull(reactions.mine)
        val top = all.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(3).joinToString(" ") { it.key }
        if (all.size > 1) "$top ${all.size}" else top
    } else {
        null
    }
    val label = groupLabel ?: when {
        reactions.theirs != null && reactions.theirs == reactions.mine -> "${reactions.mine} 2"
        else -> listOfNotNull(reactions.theirs, reactions.mine).joinToString(" ")
    }
    val description = (reactions.others.map { (name, emoji) ->
        stringResource(R.string.chat_reaction_theirs_description, name, emoji)
    } + listOfNotNull(
        reactions.theirs?.let { emoji ->
            reactions.theirName?.let { stringResource(R.string.chat_reaction_theirs_description, it, emoji) }
                ?: stringResource(R.string.chat_reaction_theirs_description_unnamed, emoji)
        },
        reactions.mine?.let { stringResource(R.string.chat_reaction_mine_description, it) },
    )).joinToString(", ")
    Text(
        text = label,
        style = MaterialTheme.typography.bodyMedium,
        color = colors.onSurface,
        modifier = modifier
            .clip(shape)
            .background(colors.surfaceContainerHigh, shape)
            .border(1.dp, colors.outlineVariant, shape)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = stringResource(R.string.chat_reactions_show), onClick = onClick) else Modifier)
            .semantics { contentDescription = description }
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

/** What a reply bubble shows of the message it answers. [author] is "You" or the contact's name. */
data class BubbleQuote(val author: String, val text: String, val toOwn: Boolean)

/** How far a quote sits from the bubble's edge. */
private val QuoteInset = 5.dp

/**
 * [body] (the text and time) with [quote] above it, when there is one. The bubble is as
 * wide as the wider of the two (up to its limit), and the quote spans all of it.
 */
@Composable
private fun QuoteAbove(quote: (@Composable () -> Unit)?, body: @Composable () -> Unit) {
    if (quote == null) {
        body()
        return
    }
    Layout(
        content = {
            quote()
            // The text keeps its usual inset from the bubble's edge.
            Box(
                Modifier.padding(
                    start = BubbleTextInsetStart - QuoteInset,
                    end = 12.dp - QuoteInset,
                    top = 6.dp,
                ),
                propagateMinConstraints = true,
            ) { body() }
        },
    ) { measurables, constraints ->
        val wanted = measurables[0].maxIntrinsicWidth(Constraints.Infinity).coerceAtMost(constraints.maxWidth)
        val bodyPlaceable = measurables[1].measure(
            constraints.copy(minWidth = maxOf(constraints.minWidth, wanted).coerceAtMost(constraints.maxWidth)),
        )
        val quotePlaceable = measurables[0].measure(Constraints.fixedWidth(bodyPlaceable.width))
        layout(bodyPlaceable.width, quotePlaceable.height + bodyPlaceable.height) {
            quotePlaceable.placeRelative(0, 0)
            bodyPlaceable.placeRelative(0, quotePlaceable.height)
        }
    }
}

/**
 * The quoted message inside a reply: a bar in its author's colour, their name and two
 * lines of the text, over a faint tint of the bubble's text colour (so it reads on
 * either bubble, light or dark).
 */
@Composable
private fun QuoteBlock(quote: BubbleQuote, isOutgoing: Boolean, textColor: Color, onClick: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    // On a sent bubble, colours fight the fill: the bubble's own text colour reads best.
    val accent = when {
        isOutgoing -> textColor
        quote.toOwn -> colors.primary
        else -> colors.tertiary
    }
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .height(IntrinsicSize.Min)
            .clip(shape)
            .background(textColor.copy(alpha = 0.1f))
            .then(if (onClick != null) Modifier.clickable(onClickLabel = stringResource(R.string.chat_quote_go_to), onClick = onClick) else Modifier),
    ) {
        Box(
            Modifier
                .width(4.dp)
                .fillMaxHeight()
                .background(accent.copy(alpha = if (isOutgoing) 0.75f else 1f)),
        )
        Column(Modifier.weight(1f, fill = false).padding(start = 8.dp, end = 10.dp, top = 6.dp, bottom = 7.dp)) {
            Text(
                text = quote.author,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = quote.text.ifBlank { stringResource(R.string.chat_quote_fallback) },
                style = MaterialTheme.typography.bodyMedium,
                color = textColor.copy(alpha = 0.8f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Lays [meta] at the end of the text's last line when there's room, otherwise on
 * its own line below — the compact layout of modern messengers.
 */
@Composable
private fun TextWithTrailingMeta(
    text: String,
    style: TextStyle,
    color: Color,
    /** Web links in the text are underlined and open on tap. */
    links: Boolean = false,
    /** Holding the bubble; holding a link in the text does this too, not open the link. */
    onLongClick: (() -> Unit)? = null,
    /** Double-tapping the bubble; double-tapping a link in the text does this too, not open the link. */
    onDoubleClick: (() -> Unit)? = null,
    /** The bubble's own taps, so a tap on the bubble and then a quick one on a link is a double tap. */
    bubbleTaps: BubbleTaps? = null,
    meta: @Composable () -> Unit,
) {
    // Written during the text's own measure pass and read right after it in the
    // same pass, so this must not be snapshot state.
    val textLayout = remember { arrayOfNulls<TextLayoutResult>(1) }
    val linked = rememberLinked(text, color, links)
    // The latest of each, read when the gesture comes: the chat makes new actions each time it
    // recomposes, which mustn't restart a press being watched.
    val gestures = rememberUpdatedState(LinkGestures(onLongClick, onDoubleClick, linked, LocalUriHandler.current))
    Layout(
        content = {
            Text(
                text = linked,
                style = style,
                color = color,
                onTextLayout = { textLayout[0] = it },
                modifier = Modifier.linkGestures(
                    hold = onLongClick != null,
                    doubleTap = onDoubleClick != null,
                    bubbleTaps = bubbleTaps,
                    gestures = gestures,
                    layout = { textLayout[0] },
                ),
            )
            meta()
        },
    ) { measurables, constraints ->
        val textPlaceable = measurables[0].measure(constraints.copy(minWidth = 0))
        val metaPlaceable = measurables[1].measure(Constraints())
        val gap = 8.dp.roundToPx()
        val lastLineRight = textLayout[0]
            ?.takeIf { it.lineCount > 0 }
            ?.let { ceil(it.getLineRight(it.lineCount - 1)).toInt() }
            ?: textPlaceable.width
        val inlineWidth = lastLineRight + gap + metaPlaceable.width
        val inline = inlineWidth <= constraints.maxWidth
        val width = if (inline) {
            maxOf(textPlaceable.width, inlineWidth)
        } else {
            maxOf(textPlaceable.width, metaPlaceable.width)
        }.coerceIn(constraints.minWidth, constraints.maxWidth)
        val height = if (inline) {
            maxOf(textPlaceable.height, metaPlaceable.height)
        } else {
            textPlaceable.height + metaPlaceable.height
        }
        layout(width, height) {
            textPlaceable.placeRelative(0, 0)
            metaPlaceable.placeRelative(width - metaPlaceable.width, height - metaPlaceable.height)
        }
    }
}

@Composable
private fun MessageStateIcon(state: MessageState, baseTint: Color, clockShows: Boolean = true) {
    if (state == MessageState.SENDING && !clockShows) {
        // Its place is kept, so the time doesn't move when the tick comes; TalkBack still hears "Sending".
        val sending = stringResource(R.string.chat_state_sending)
        Spacer(Modifier.size(StateIconSize).semantics { contentDescription = sending })
        return
    }
    val (icon, tint) = when (state) {
        MessageState.SENDING, MessageState.UNSENDING -> Icons.Rounded.Schedule to baseTint
        MessageState.SENT -> Icons.Rounded.Done to baseTint
        MessageState.DELIVERED -> Icons.Rounded.DoneAll to baseTint
        MessageState.SEEN -> Icons.Rounded.DoneAll to SottoTheme.colors.readTick
        MessageState.FAILED -> Icons.Rounded.ErrorOutline to MaterialTheme.colorScheme.error
        MessageState.DECRYPT_FAILED -> Icons.Rounded.ErrorOutline to MaterialTheme.colorScheme.error
        MessageState.REJECTED -> Icons.Rounded.Block to MaterialTheme.colorScheme.error
        // Call/key events are rendered by their own composables — but keep the when exhaustive
        MessageState.CALL_OUTGOING, MessageState.CALL_OUTGOING_MISSED, MessageState.CALL_INCOMING, MessageState.CALL_MISSED,
        MessageState.CALL_FAILED,
        MessageState.KEY_ROTATED_LOCAL, MessageState.KEY_ROTATED_REMOTE, MessageState.ACCOUNT_DELETED, MessageState.GROUP_EVENT,
        MessageState.UNSENT ->
            Icons.Rounded.Done to baseTint
    }
    Icon(
        imageVector = icon,
        contentDescription = stringResource(
            when (state) {
                MessageState.SENDING -> R.string.chat_state_sending
                MessageState.UNSENDING -> R.string.chat_unsending
                MessageState.DELIVERED -> R.string.chat_state_delivered
                MessageState.SEEN -> R.string.chat_state_seen
                MessageState.FAILED -> R.string.chat_state_failed
                MessageState.DECRYPT_FAILED -> R.string.chat_state_decrypt_failed
                MessageState.REJECTED -> R.string.chat_state_rejected
                else -> R.string.chat_state_sent
            },
        ),
        tint = tint,
        modifier = Modifier.size(StateIconSize),
    )
}

/** The delivery state's icon after the time. */
private val StateIconSize = 15.dp


/**
 * What a link in a bubble's text passes on to the bubble, the text that has the links, and what
 * opens a link that has no action of its own.
 */
private class LinkGestures(
    val onLongClick: (() -> Unit)?,
    val onDoubleClick: (() -> Unit)?,
    val text: AnnotatedString,
    val uriHandler: UriHandler,
)

/**
 * Holding a link, or double-tapping it, does what doing so to the bubble does ([LinkGestures]: react
 * and copy; heart) instead of opening it. A link takes the press for its own tap, so the bubble never
 * sees it: this watches presses the link took.
 *  - Held as long as a long press ([hold]): the hold action runs, and the rest of the press is taken,
 *    so the link doesn't open when the finger lifts.
 *  - Lifted ([doubleTap]): the lift is taken from the link, and a second tap on the text within the
 *    double-tap time hearts the message (a second press held does what holding does). With none, the
 *    link opens then: a tap on a link waits that long, as a tap on the bubble does. A second tap
 *    elsewhere on the bubble (its time, a quote) isn't seen here: the link opens, and the bubble
 *    takes that tap as a first one. Without [doubleTap], the link opens as the finger lifts.
 *  - Within the double-tap time after a tap on the bubble ([bubbleTaps], [doubleTap]): it is that
 *    tap's second one, as it would be anywhere else on the bubble ([secondPress]), and the bubble
 *    skips that tap's single-tap action.
 * A press on the text outside a link is left to the bubble. Scrolling (moving past the touch slop)
 * or a second finger ends the watch.
 */
private fun Modifier.linkGestures(
    hold: Boolean,
    doubleTap: Boolean,
    bubbleTaps: BubbleTaps?,
    gestures: State<LinkGestures>,
    layout: () -> TextLayoutResult?,
): Modifier =
    if (!hold && !doubleTap) {
        this
    } else {
        pointerInput(hold, doubleTap, bubbleTaps) {
            awaitEachGesture {
                // Main pass: the link (a child of the text) has had it; the bubble (a parent) not yet.
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                if (!down.isConsumed) return@awaitEachGesture
                // Soon after a tap on the bubble, this press is that tap's second one, as it would be
                // anywhere else on the bubble. The link has its down, so the bubble doesn't see it.
                // Once only: a second press on a link after that is a first tap on it.
                val bubbleTap = bubbleTaps?.firstTapUp ?: -1L
                if (doubleTap && bubbleTaps != null && bubbleTap >= 0 && bubbleTaps.pairedWithLink != bubbleTap &&
                    down.uptimeMillis - bubbleTap <= viewConfiguration.doubleTapTimeoutMillis
                ) {
                    // firstTapUp stays: a tap on the bubble within that time is the third (watchBubbleTaps).
                    bubbleTaps.pairedWithLink = bubbleTap
                    secondPress(down, hold, gestures)
                    return@awaitEachGesture
                }
                // The first press. Null: still down after a long press. Otherwise it ended: lifted
                // ([lift]), or moved or got a second finger first (no lift).
                var lift: PointerInputChange? = null
                val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (event.changes.count { it.pressed } > 1) break
                        if (!change.pressed) {
                            lift = change
                            break
                        }
                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    }
                }
                if (ended == null) {
                    if (!hold) return@awaitEachGesture
                    gestures.value.onLongClick?.invoke()
                    takeRestOfPress()
                    return@awaitEachGesture
                }
                val tap = lift ?: return@awaitEachGesture
                if (!doubleTap) return@awaitEachGesture
                // Initial pass: the link never sees the lift, so it doesn't open yet.
                tap.consume()
                val second = withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                }
                if (second == null) {
                    // Only one tap: the link opens, as its own tap would have (its action; a web
                    // link without one opens as Compose would open it).
                    layout()?.let { linkAt(it, gestures.value.text, down.position) }?.let { link ->
                        link.linkInteractionListener?.onClick(link) ?: (link as? LinkAnnotation.Url)?.let {
                            try {
                                gestures.value.uriHandler.openUri(it.url)
                            } catch (_: IllegalArgumentException) {
                                // Nothing on the phone opens it.
                            }
                        }
                    }
                    return@awaitEachGesture
                }
                // The second press is ours, not the link's or the bubble's (its down is taken).
                second.consume()
                secondPress(second, hold, gestures)
            }
        }
    }

/**
 * The second press of a double tap, whose down is taken: lifted in place, it hearts the message;
 * held as long as a long press, it does what holding does ([hold]); once it moves past the touch
 * slop, it's left alone (its moves are never taken), so the list scrolls. The lift of a press lifted
 * in place is taken (Initial pass), so a link under it doesn't open.
 */
private suspend fun AwaitPointerEventScope.secondPress(
    second: PointerInputChange,
    hold: Boolean,
    gestures: State<LinkGestures>,
) {
    val lifted = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == second.id } ?: return@withTimeoutOrNull false
            if ((change.position - second.position).getDistance() > viewConfiguration.touchSlop) return@withTimeoutOrNull false
            if (!change.pressed) {
                change.consume()
                return@withTimeoutOrNull true
            }
        }
        @Suppress("UNREACHABLE_CODE")
        false
    }
    when (lifted) {
        true -> gestures.value.onDoubleClick?.invoke()
        false -> Unit
        null -> if (hold) {
            gestures.value.onLongClick?.invoke()
            takeRestOfPress()
        }
    }
}

/** Takes every change until all fingers are up (Initial pass), so nothing under the text sees them. */
private suspend fun AwaitPointerEventScope.takeRestOfPress() {
    while (currentEvent.changes.any { it.pressed }) {
        awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/** The link in [text] at [position] (the text's own coordinates), if any. */
private fun linkAt(layout: TextLayoutResult, text: AnnotatedString, position: Offset): LinkAnnotation? {
    val offset = layout.getOffsetForPosition(position)
    val links = text.getLinkAnnotations(0, text.length)
    // The character under the finger: the one after the caret position or the one before it.
    for (o in listOf(offset, offset - 1)) {
        if (o !in text.indices || !layout.getBoundingBox(o).contains(position)) continue
        links.firstOrNull { o >= it.start && o < it.end }?.let { return it.item }
    }
    return links.firstOrNull { offset >= it.start && offset <= it.end }?.item
}

/**
 * [text] with its web links ([findLinks]) underlined and opening on tap. A link's
 * tap goes to the link, not to the bubble. With nothing to open it, a toast says so
 * instead of the app crashing.
 */
@Composable
private fun rememberLinked(text: String, color: Color, enabled: Boolean): AnnotatedString {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val res = LocalResources.current
    return remember(text, color, enabled, uriHandler) {
        val found = if (enabled) findLinks(text) else emptyList()
        if (found.isEmpty()) return@remember AnnotatedString(text)
        val styles = TextLinkStyles(
            style = SpanStyle(textDecoration = TextDecoration.Underline),
            pressedStyle = SpanStyle(textDecoration = TextDecoration.Underline, background = color.copy(alpha = 0.2f)),
        )
        buildAnnotatedString {
            append(text)
            for (link in found) {
                addLink(
                    LinkAnnotation.Url(link.url, styles) {
                        try {
                            uriHandler.openUri(link.url)
                        } catch (_: IllegalArgumentException) {
                            // No browser (or other app) for it.
                            Toast.makeText(context, res.getString(R.string.chat_no_app_for_link), Toast.LENGTH_SHORT).show()
                        }
                    },
                    link.range.first,
                    link.range.last + 1,
                )
            }
        }
    }
}
