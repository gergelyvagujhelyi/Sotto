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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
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
    // A bubble that holds or double-taps takes the taps on its text's links too (BubbleLinks).
    val takesLinkTaps = onLongClick != null || onDoubleClick != null
    val links = remember { BubbleLinks() }
    val openLink = rememberLinkOpener()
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
                    takesLinkTaps -> Modifier.combinedClickable(
                        onClickLabel = null,
                        onLongClickLabel = if (onLongClick != null) stringResource(R.string.chat_react) else null,
                        // A hold or a double tap uses its press: none is left for a single tap's link.
                        onLongClick = onLongClick?.let { hold ->
                            {
                                links.used()
                                hold()
                            }
                        },
                        onDoubleClick = onDoubleClick?.let { doubleTap ->
                            {
                                links.used()
                                doubleTap()
                            }
                        },
                        onClick = {
                            // A tap on a link in the text opens it; anywhere else it does the bubble's own.
                            val link = links.tappedLink(doubleTapTimeout)
                            if (link != null) openLink(link.url) else onClick?.invoke()
                        },
                    ).then(Modifier.notePresses(links))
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
                bubbleLinks = if (takesLinkTaps) links else null,
                openLink = openLink,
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
    /**
     * The bubble takes the taps on the links ([BubbleLinks]): holding and double-tapping work the same
     * anywhere on it, and its tap opens the link it landed on. Null: each link takes its own taps and
     * opens at once.
     */
    bubbleLinks: BubbleLinks? = null,
    /** Opens a link's address ([rememberLinkOpener]). */
    openLink: (String) -> Unit = {},
    meta: @Composable () -> Unit,
) {
    // Written during the text's own measure pass and read right after it in the
    // same pass, so this must not be snapshot state.
    val textLayout = remember { arrayOfNulls<TextLayoutResult>(1) }
    val found = remember(text, links) { if (links) findLinks(text) else emptyList() }
    val shown = if (bubbleLinks != null) rememberUnderlined(text, found) else rememberLinked(text, found, color, openLink)
    // TalkBack can't tap a link whose taps the bubble takes: each is an action on the text ("Open x.se").
    // Android has room for 32 actions on one item, and Compose throws past that: a message that is a
    // list of addresses offers its first few.
    val actionLinks = found.take(MAX_LINK_ACTIONS)
    val openLabels = actionLinks.map { stringResource(R.string.chat_open_link, text.substring(it.range)) }
    if (bubbleLinks != null) SideEffect { bubbleLinks.found = found }
    Layout(
        content = {
            Text(
                text = shown,
                style = style,
                color = color,
                onTextLayout = {
                    textLayout[0] = it
                    bubbleLinks?.layout = it
                },
                modifier = if (bubbleLinks == null || found.isEmpty()) {
                    Modifier
                } else {
                    Modifier
                        .notePressesOnText(bubbleLinks)
                        .semantics {
                            customActions = actionLinks.mapIndexed { i, link ->
                                CustomAccessibilityAction(openLabels[i]) {
                                    openLink(link.url)
                                    true
                                }
                            }
                        }
                },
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
 * A bubble's taps on the links in its text. A bubble that holds or double-taps takes every press on
 * its text, a link's too (the links have no taps of their own then: [rememberUnderlined]), so
 * holding and double-tapping work the same anywhere on it, and so does its tap's wait for a second
 * one. Its single tap opens the link it landed on ([tappedLink]), or else does the bubble's own.
 */
private class BubbleLinks {
    /** The text's layout, from its last measure. */
    var layout: TextLayoutResult? = null

    /** The links in the text. */
    var found: List<FoundLink> = emptyList()

    /** The press on the text going on now, or the last one ([notePressesOnText]). */
    var current: TextPress? = null

    /**
     * The last press on the text that ended as a tap the bubble may still act on: its lift (anywhere:
     * the bubble counts a lift off the text, on itself, too) was taken by the bubble, which takes the
     * lifts it acts on, so not one it cancelled (slid off it, scrolled); not held or double-tapped
     * ([used]); null once a press came after it ([notePresses]), which either is that tap's second
     * one or comes after its single tap already ran. When it was lifted (pointer uptime): [tapUp].
     */
    var tap: TextPress? = null
    var tapUp = -1L

    /**
     * A lift on the text that the bubble is acting on right now (between the text's Main pass and its
     * Final pass): a bubble without a double tap runs its single tap at once, before the text can see
     * that the bubble took the lift.
     */
    var lift: TextPress? = null
    var liftUp = -1L

    /** The bubble held or double-tapped: the press going on was no single tap, nor the one before it. */
    fun used() {
        current?.used = true
        tap = null
        lift = null
    }

    /**
     * The link the bubble's single tap, coming now, landed on, if any; the tap is forgotten. One lifted
     * longer ago than the double-tap time and a moment ([LINK_TAP_SLACK_MS]) isn't this tap: that
     * comes from TalkBack or a keyboard, which open no link (TalkBack has an action per link).
     */
    fun tappedLink(doubleTapTimeout: Long): FoundLink? {
        val (press, up) = tap?.let { it to tapUp } ?: lift?.let { it to liftUp } ?: return null
        tap = null
        lift = null
        if (SystemClock.uptimeMillis() - up > doubleTapTimeout + LINK_TAP_SLACK_MS) return null
        return layout?.let { linkAt(it, found, press.position) }
    }
}

/** A press on a bubble's text: where it went down (the text's coordinates), and whether the bubble held or double-tapped with it. */
private class TextPress(val position: Offset) {
    var used = false
}

/**
 * How late after the double-tap time a bubble's single tap may still come for a tap (a busy main
 * thread: a slow phone opening a chat can be seconds late). A click later than that comes from
 * TalkBack or a keyboard, with no tap of its own.
 */
private const val LINK_TAP_SLACK_MS = 5_000L

/** How many links of a message TalkBack offers to open (Android has room for 32 actions on one item). */
private const val MAX_LINK_ACTIONS = 16

/**
 * Notes each press on the text in [links], taking nothing: where it went down, and once it is
 * lifted as a tap, that it is one ([BubbleLinks.tap]). The lift is noted in the Main pass, before
 * the bubble (a parent) acts on it ([BubbleLinks.lift]), and kept in the Final pass if the bubble
 * took it. A press the list scrolled or a swipe took (a move consumed) is none.
 */
private fun Modifier.notePressesOnText(links: BubbleLinks): Modifier =
    pointerInput(links) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            if (down.isConsumed) return@awaitEachGesture
            val press = TextPress(down.position)
            links.current = press
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Main).changes.firstOrNull { it.id == down.id }
                    ?: return@awaitEachGesture
                if (!change.pressed) {
                    if (press.used) return@awaitEachGesture
                    links.lift = press
                    links.liftUp = change.uptimeMillis
                    val taken = awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == down.id }?.isConsumed == true
                    if (links.lift === press) {
                        links.lift = null
                        if (taken && !press.used) {
                            links.tap = press
                            links.tapUp = change.uptimeMillis
                        }
                    }
                    return@awaitEachGesture
                }
                if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) return@awaitEachGesture
            }
        }
    }

/**
 * Forgets the tap noted on the text once the bubble gets another press, on the text or not: that
 * one is the tap's second (the bubble's double tap or hold uses both), or comes after the tap's
 * single tap already ran. One case is left as it falls: a second finger down within the double-tap
 * minimum (40 ms) after the lift, which the bubble ignores but still takes the lift of. That press
 * takes the tap's place, so the tap's single tap opens the link under the second finger, if any, or
 * does the bubble's own action; lifted after that single tap, it stays the tap until the next press,
 * for a keyboard or TalkBack click within the time [BubbleLinks.tappedLink] allows. Guessing the
 * bubble's own state there only made the two disagree. Placed inside the bubble's combinedClickable:
 * it sees each press in the Main pass after the text and before the bubble.
 */
private fun Modifier.notePresses(links: BubbleLinks): Modifier =
    pointerInput(links) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            if (down.isConsumed) return@awaitEachGesture
            links.tap = null
        }
    }

/** The link in [links] whose characters [position] (the text's own coordinates) is on, if any. */
private fun linkAt(layout: TextLayoutResult, links: List<FoundLink>, position: Offset): FoundLink? {
    val offset = layout.getOffsetForPosition(position)
    val length = layout.layoutInput.text.length
    // The character under the finger: the one after the caret position or the one before it.
    for (o in listOf(offset, offset - 1)) {
        if (o !in 0 until length || !layout.getBoundingBox(o).contains(position)) continue
        links.firstOrNull { o in it.range }?.let { return it }
    }
    return null
}

/** Opens a link's address; with nothing to open it, a toast says so instead of the app crashing. */
@Composable
private fun rememberLinkOpener(): (String) -> Unit {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val res = LocalResources.current
    return remember(uriHandler, context, res) {
        { url ->
            try {
                uriHandler.openUri(url)
            } catch (_: IllegalArgumentException) {
                // No browser (or other app) for it.
                Toast.makeText(context, res.getString(R.string.chat_no_app_for_link), Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** [text] with its links [found] underlined, and nothing else: the bubble takes their taps ([BubbleLinks]). */
@Composable
private fun rememberUnderlined(text: String, found: List<FoundLink>): AnnotatedString =
    remember(text, found) {
        if (found.isEmpty()) return@remember AnnotatedString(text)
        buildAnnotatedString {
            append(text)
            for (link in found) {
                addStyle(SpanStyle(textDecoration = TextDecoration.Underline), link.range.first, link.range.last + 1)
            }
        }
    }

/**
 * [text] with its links [found] underlined and opening on tap ([openLink]), for a bubble that
 * neither holds nor double-taps: a link's tap goes to the link, not to the bubble, at once.
 */
@Composable
private fun rememberLinked(text: String, found: List<FoundLink>, color: Color, openLink: (String) -> Unit): AnnotatedString =
    remember(text, found, color, openLink) {
        if (found.isEmpty()) return@remember AnnotatedString(text)
        val styles = TextLinkStyles(
            style = SpanStyle(textDecoration = TextDecoration.Underline),
            pressedStyle = SpanStyle(textDecoration = TextDecoration.Underline, background = color.copy(alpha = 0.2f)),
        )
        buildAnnotatedString {
            append(text)
            for (link in found) {
                addLink(LinkAnnotation.Url(link.url, styles) { openLink(link.url) }, link.range.first, link.range.last + 1)
            }
        }
    }
