package com.sotto.app.ui.chat

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Hd
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.util.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.repeatOnLifecycle
import com.sotto.app.R
import com.sotto.app.domain.model.MediaKind
import com.sotto.app.domain.model.Message
import com.sotto.app.media.PhotoSaver
import com.sotto.app.media.VoicePlayer
import com.sotto.app.ui.components.LocalBubbleGestures
import com.sotto.app.ui.components.receiveImages
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** What the chat's bubbles need for media: decrypting a message's media, and the one voice player. */
@Stable
class ChatMedia(
    val load: suspend (messageId: String) -> ByteArray?,
    val player: VoicePlayer,
    val openPhoto: (messageId: String) -> Unit,
    /** A file's bubble was tapped: download it, or open it once it's here. */
    val onFile: (Message) -> Unit = {},
    /** Stop our file on its way; the last argument is called if that failed. */
    val onCancelSend: (Message, () -> Unit) -> Unit = { _, _ -> },
    /** File transfers under way, by message id (0..1). */
    val fileProgress: State<Map<String, Float>> = androidx.compose.runtime.mutableStateOf(emptyMap()),
    /** The messages whose video isn't compressed yet. */
    val uncompressed: State<Set<String>> = androidx.compose.runtime.mutableStateOf(emptySet()),
    /** An HD photo's full-size copy, once it's on this phone. */
    val loadHd: suspend (messageId: String) -> ByteArray? = { null },
    /** A file on this phone, for saving a video. */
    val encryptedFile: suspend (messageId: String) -> com.sotto.app.data.media.EncryptedMedia? = { null },
    /** Whose GIFs don't come down by themselves; null while that isn't known ([fetchesGifsOf]). */
    val blockedIds: State<Set<String>?> = androidx.compose.runtime.mutableStateOf(null),
    /** Returns once a GIF may come by itself: on Wi-Fi, not on mobile data. */
    val awaitMayFetchByItself: suspend () -> Unit = { kotlinx.coroutines.awaitCancellation() },
    /** Fetch this GIF, which nobody tapped: it stops trying once the phone leaves Wi-Fi. */
    val onFetchByItself: (Message) -> Unit = {},
)

val LocalChatMedia = staticCompositionLocalOf<ChatMedia?> { null }

@Composable
fun ProvideChatMedia(media: ChatMedia, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalChatMedia provides media, content = content)
}

/** The media part of [message]'s bubble, above its caption; nothing for a text message. */
@Composable
internal fun BubbleMedia(message: Message, contentColor: Color) {
    val media = message.media ?: return
    when (media.kind) {
        MediaKind.VOICE -> VoiceMessage(message, contentColor)
        MediaKind.PHOTO -> PhotoThumb(message)
        MediaKind.FILE -> FileCard(message, contentColor)
    }
}

/**
 * A tap on media in a bubble does [onClick]; holding it reacts and (with [doubleTap])
 * double-tapping hearts it, as on the rest of the bubble.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.mediaClickable(
    enabled: Boolean = true,
    onClickLabel: String? = null,
    role: Role? = null,
    doubleTap: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    val gestures = LocalBubbleGestures.current
    return combinedClickable(
        enabled = enabled,
        onClickLabel = onClickLabel,
        role = role,
        onLongClickLabel = if (gestures.onLongClick != null) stringResource(R.string.chat_react) else null,
        onLongClick = gestures.onLongClick,
        onDoubleClick = if (doubleTap) gestures.onDoubleClick else null,
        onClick = onClick,
    )
}

/**
 * The delivery state a bubble shows. A file's message can go out before the file does (it's
 * offered phone to phone first), so for our files the ticks follow the file: the clock while
 * it's still only on this phone, failed when it couldn't go anywhere, one tick while it waits
 * in the relay's store, and delivered (or seen) once it's on the contact's phone.
 */
internal val Message.shownState: com.sotto.app.domain.model.MessageState
    get() {
        val m = media
        if (!isOutgoing || m == null || m.kind != MediaKind.FILE) return state
        val reached = state == com.sotto.app.domain.model.MessageState.SENT ||
            state == com.sotto.app.domain.model.MessageState.DELIVERED ||
            state == com.sotto.app.domain.model.MessageState.SEEN
        if (!reached) return state // still sending its message, or that failed
        return when (m.fileState) {
            com.sotto.app.domain.model.FileState.RECEIVED -> state
            // A group's file: up for every member; the ticks follow their copies (ADR-35).
            com.sotto.app.domain.model.FileState.READY -> state
            com.sotto.app.domain.model.FileState.SENT -> com.sotto.app.domain.model.MessageState.SENT
            com.sotto.app.domain.model.FileState.UNSENT -> com.sotto.app.domain.model.MessageState.FAILED
            else -> com.sotto.app.domain.model.MessageState.SENDING
        }
    }

/** "1.4 MB" */
internal fun byteSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}

@Composable
private fun FileCard(message: Message, contentColor: Color) {
    val host = LocalChatMedia.current ?: return
    val media = message.media ?: return
    val progress = host.fileProgress.value[message.id]
    val state = media.fileState
    val uncompressed = message.id in host.uncompressed.value
    val icon = when {
        media.mime.startsWith("video/") -> Icons.Rounded.Movie
        media.mime.startsWith("audio/") -> Icons.Rounded.AudioFile
        media.mime == "application/pdf" -> Icons.Rounded.PictureAsPdf
        media.mime.startsWith("image/") -> Icons.Rounded.Image
        else -> Icons.Rounded.Description
    }
    val shown = when {
        uncompressed && message.state == com.sotto.app.domain.model.MessageState.FAILED -> stringResource(R.string.chat_file_not_compressed)
        uncompressed && progress != null -> stringResource(R.string.chat_file_compressing_percent, (progress * 100).toInt())
        progress != null && message.isOutgoing -> stringResource(R.string.chat_file_sending_percent, (progress * 100).toInt())
        progress != null -> stringResource(R.string.chat_file_downloading_percent, (progress * 100).toInt())
        state == com.sotto.app.domain.model.FileState.UPLOADING -> stringResource(
            if (message.state == com.sotto.app.domain.model.MessageState.FAILED) R.string.chat_file_not_uploaded else R.string.chat_file_waiting_upload,
        )
        state == com.sotto.app.domain.model.FileState.DOWNLOADING -> stringResource(R.string.chat_file_waiting_download)
        state == com.sotto.app.domain.model.FileState.DIRECT -> stringResource(
            if (message.isOutgoing) R.string.chat_file_sending_directly else R.string.chat_file_coming_directly,
        )
        state == com.sotto.app.domain.model.FileState.REMOTE -> stringResource(R.string.chat_file_tap_to_download)
        state == com.sotto.app.domain.model.FileState.GONE -> stringResource(R.string.chat_file_gone)
        state == com.sotto.app.domain.model.FileState.UNSENT -> stringResource(R.string.chat_file_not_uploaded)
        message.isOutgoing && state == com.sotto.app.domain.model.FileState.SENT -> stringResource(R.string.chat_file_not_downloaded_yet)
        message.isOutgoing && state == com.sotto.app.domain.model.FileState.RECEIVED -> stringResource(R.string.chat_file_delivered)
        else -> stringResource(if (message.playsHere) R.string.chat_video_tap_to_play else R.string.chat_file_tap_to_open)
    }
    // On its way: the circle shows how far it is, and its cross stops it.
    val cancellable = message.isOutgoing && message.shownState == com.sotto.app.domain.model.MessageState.SENDING &&
        (state == com.sotto.app.domain.model.FileState.UPLOADING || state == com.sotto.app.domain.model.FileState.DIRECT)
    // The cross was tapped; it may take a moment, as a message just going out isn't stopped halfway.
    var cancelling by remember(message.id, message.state) { mutableStateOf(false) }
    val cancel = {
        cancelling = true
        host.onCancelSend(message) { cancelling = false }
    }
    val status = if (cancelling && cancellable) stringResource(R.string.chat_file_cancelling) else shown
    // Our own file is on this phone from the start: it opens while it's still being sent, but not
    // a video before it's compressed.
    val tappable = (message.isOutgoing && !uncompressed) || (
        !message.isOutgoing && progress == null && state != com.sotto.app.domain.model.FileState.GONE &&
            state != com.sotto.app.domain.model.FileState.DOWNLOADING &&
            state != com.sotto.app.domain.model.FileState.DIRECT
        )
    val thumb = remember(message.id, media.thumbnail?.size) {
        media.thumbnail?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
    }
    if (thumb != null) {
        // A video or picture: its preview, with the file's line under it.
        Box(
            Modifier
                .width(FileWidth)
                .aspectRatio((thumb.width.toFloat() / thumb.height).coerceIn(0.6f, 1.8f))
                .clip(RoundedCornerShape(14.dp))
                .mediaClickable(enabled = tappable, onClickLabel = status) { host.onFile(message) },
            contentAlignment = Alignment.Center,
        ) {
            Image(thumb, contentDescription = media.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center,
            ) {
                if (cancellable) {
                    CancelCircle(progress, cancelling, Color.White, Modifier.fillMaxSize(), cancel)
                } else if (progress != null) {
                    CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(32.dp), strokeWidth = 3.dp, color = Color.White)
                } else {
                    Icon(
                        when {
                            state == com.sotto.app.domain.model.FileState.REMOTE -> Icons.Rounded.Download
                            media.mime.startsWith("video/") -> Icons.Rounded.PlayArrow
                            else -> Icons.Rounded.Image
                        },
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            if (media.durationMs > 0) {
                Text(
                    clock(media.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        Text(
            if (uncompressed) status else "${media.name.ifBlank { stringResource(R.string.chat_file) }} · ${byteSize(media.size)} · $status",
            style = MaterialTheme.typography.labelSmall,
            color = contentColor.copy(alpha = 0.75f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier
                .width(FileWidth)
                .padding(top = 4.dp, bottom = 2.dp),
        )
        return
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .width(FileWidth)
            .clip(RoundedCornerShape(14.dp))
            .background(contentColor.copy(alpha = 0.08f))
            .mediaClickable(enabled = tappable, onClickLabel = status) { host.onFile(message) }
            .padding(10.dp),
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(contentColor.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            if (cancellable) {
                CancelCircle(progress, cancelling, contentColor, Modifier.fillMaxSize(), cancel)
            } else if (progress != null) {
                CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(28.dp), strokeWidth = 3.dp, color = contentColor)
            } else {
                Icon(
                    if (state == com.sotto.app.domain.model.FileState.REMOTE) Icons.Rounded.Download else icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                media.name.ifBlank { stringResource(R.string.chat_file) },
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            Text(
                if (uncompressed) status else "${byteSize(media.size)} · $status",
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.75f),
            )
        }
    }
}

/** A circle that fills with [progress], or turns while there's none to show, with a cross that stops it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CancelCircle(progress: Float?, cancelling: Boolean, color: Color, modifier: Modifier = Modifier, onCancel: () -> Unit) {
    val hold = LocalBubbleGestures.current.onLongClick
    Box(
        modifier
            .clip(CircleShape)
            // Only a short tap cancels: without something to do when it's held, that counts as a tap.
            .combinedClickable(enabled = !cancelling, role = Role.Button, onLongClick = hold ?: {}, onClick = onCancel),
        contentAlignment = Alignment.Center,
    ) {
        val ring = Modifier.fillMaxSize().padding(3.dp)
        val track = color.copy(alpha = 0.25f)
        if (progress != null && progress > 0f && !cancelling) {
            CircularProgressIndicator(progress = { progress }, modifier = ring, strokeWidth = 3.dp, color = color, trackColor = track)
        } else {
            CircularProgressIndicator(modifier = ring, strokeWidth = 3.dp, color = color, trackColor = track)
        }
        if (!cancelling) Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.chat_file_cancel), tint = color, modifier = Modifier.size(22.dp))
    }
}

private val FileWidth = 252.dp

/** mm:ss */
internal fun clock(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun VoiceMessage(message: Message, contentColor: Color) {
    val host = LocalChatMedia.current ?: return
    val player = host.player
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val current = player.currentId == message.id
    val playing = current && player.isPlaying
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val total = message.media?.durationMs?.takeIf { it > 0 } ?: 0L

    LaunchedEffect(playing) {
        while (playing) {
            player.tick()
            delay(80)
        }
    }
    val progress = if (current && total > 0) (player.positionMs.toFloat() / total).coerceIn(0f, 1f) else 0f
    val shown by animateFloatAsState(progress, label = "voiceProgress")

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .width(VoiceWidth)
            .padding(bottom = 2.dp),
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(contentColor.copy(alpha = 0.14f))
                // No double tap here: play starts at once.
                .mediaClickable(role = Role.Button, onClickLabel = stringResource(if (playing) R.string.chat_voice_pause else R.string.chat_voice_play), doubleTap = false) {
                    if (loading) return@mediaClickable
                    scope.launch {
                        loading = true
                        try {
                            val audio = host.load(message.id)
                            if (audio == null) {
                                failed = true
                            } else {
                                failed = false
                                player.toggle(message.id, audio)
                            }
                        } catch (_: Exception) {
                            failed = true
                        } finally {
                            loading = false
                        }
                    }
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                },
            contentAlignment = Alignment.Center,
        ) {
            when {
                loading -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = contentColor)
                else -> Icon(
                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(if (playing) R.string.chat_voice_pause_description else R.string.chat_voice_play_description),
                    tint = contentColor,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(contentColor.copy(alpha = 0.22f)),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(shown)
                        .background(contentColor.copy(alpha = 0.85f)),
                )
            }
            Spacer(Modifier.height(5.dp))
            Text(
                text = when {
                    failed -> stringResource(R.string.chat_voice_cant_play)
                    current -> clock(player.positionMs) + (if (total > 0) " / " + clock(total) else "")
                    else -> if (total > 0) clock(total) else stringResource(R.string.chat_voice_message)
                },
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.75f),
            )
        }
    }
}

private val VoiceWidth = 232.dp

/** Decoded photos, by message id, so scrolling back doesn't decrypt and decode again. */
private object PhotoCache {
    private val cache = object : LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    fun get(key: String): ImageBitmap? = cache.get(key)
    fun put(key: String, value: ImageBitmap) {
        cache.put(key, value)
    }
}

/** Decodes [bytes] at most about [maxSide] px on the long side. */
private fun decode(bytes: ByteArray, maxSide: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    return bitmap?.asImageBitmap()
}

@Composable
private fun rememberPhoto(messageId: String, maxSide: Int, hd: Boolean = false): State<ImageBitmap?> {
    val host = LocalChatMedia.current
    val key = "$messageId@$maxSide${if (hd) "-hd" else ""}"
    return produceState(PhotoCache.get(key), key) {
        if (value != null || host == null) return@produceState
        value = withContext(Dispatchers.Default) {
            (if (hd) host.loadHd(messageId) else host.load(messageId))?.let { decode(it, maxSide) }
        }?.also { PhotoCache.put(key, it) }
        if (value == null && !hd) failedPhotos.add(messageId)
    }
}

private val failedPhotos = java.util.Collections.synchronizedSet(HashSet<String>())

/** Moving pictures up to this size come down by themselves on Wi-Fi and play in the chat; a larger one waits for a tap. */
private const val MOVING_AUTO_BYTES = 5L * 1024 * 1024

/** Those asked for by themselves since the app started: one that failed waits for a tap. */
private val movingAsked = java.util.Collections.synchronizedSet(HashSet<String>())

/** Whether the photo's full-size copy is on this phone (ours is from the start). */
private val Message.hdHere: Boolean
    get() = media?.hd == true && (isOutgoing || media.fileState == com.sotto.app.domain.model.FileState.READY)

/** What to say when a photo with a full-size copy is saved without it: of a GIF, that leaves a still. */
private val Message.savedWithoutHdText: Int?
    get() = when {
        media?.hd != true -> null
        media.moving -> R.string.chat_gif_saved_still
        else -> R.string.chat_photo_saved_normal
    }

/**
 * [message]'s moving picture, playing; null when it isn't one, or it isn't here yet. Fetches a small
 * one: only on Wi-Fi (also once the phone is back on it), or on any network when the user opened it:
 * [opened] is true until that has asked for it, once each time it's opened.
 */
@Composable
private fun rememberMoving(message: Message?, wanted: Boolean = true, opened: androidx.compose.runtime.MutableState<Boolean>? = null): androidx.compose.ui.graphics.painter.Painter? {
    val host = LocalChatMedia.current
    val media = message?.media
    val moving = host != null && media?.moving == true && wanted
    if (moving && media.hd && playsMovingPictures) {
        val fetch = fetchesGifsOf(message.senderId, host.blockedIds.value)
        val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(message.id, media.fileState, fetch, opened) {
            if (!fetch || message.isOutgoing || media.fileState != com.sotto.app.domain.model.FileState.REMOTE ||
                media.size > MOVING_AUTO_BYTES
            ) {
                return@LaunchedEffect
            }
            if (opened != null) {
                if (opened.value) {
                    opened.value = false
                    host.onFile(message)
                }
            } else if (message.id !in movingAsked) {
                // Waits for Wi-Fi only while the chat is on screen.
                lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                    host.awaitMayFetchByItself()
                    if (movingAsked.add(message.id)) host.onFetchByItself(message)
                }
            }
        }
    }
    return rememberMovingPainter(message?.id.orEmpty(), wanted = moving && (!media.hd || message.hdHere)) {
        if (media?.hd == true) host?.loadHd(message.id) else message?.let { host?.load(it.id) }
    }
}

/** In a photo's corner: "HD", or "GIF" on a moving picture that isn't moving here. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.PhotoBadge(text: String, description: String, margin: androidx.compose.ui.unit.Dp) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(margin)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .semantics { contentDescription = description },
    )
}

@Composable
private fun PhotoThumb(message: Message) {
    val host = LocalChatMedia.current ?: return
    val media = message.media ?: return
    val ratio = if (media.width > 0 && media.height > 0) {
        (media.width.toFloat() / media.height).coerceIn(0.5f, 2f)
    } else {
        4f / 3f
    }
    val photo by rememberPhoto(message.id, maxSide = 720)
    // With Android's "Remove animations" on, it plays only once opened.
    val playHere = media.size <= MOVING_AUTO_BYTES && !com.sotto.app.ui.theme.LocalReduceMotion.current
    val moving = rememberMoving(message, wanted = playHere)
    val photoLabel = stringResource(if (media.moving) R.string.chat_gif else R.string.chat_photo)
    Box(
        Modifier
            .widthIn(min = 180.dp, max = 280.dp)
            .aspectRatio(ratio)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            .mediaClickable(onClickLabel = stringResource(if (media.moving) R.string.chat_gif_open else R.string.chat_photo_open)) { host.openPhoto(message.id) }
            .semantics { contentDescription = photoLabel },
        contentAlignment = Alignment.Center,
    ) {
        val p = photo
        if (moving != null) {
            Image(moving, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else if (p != null) {
            Image(p, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(
                if (message.id in failedPhotos) Icons.Rounded.BrokenImage else Icons.Rounded.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(32.dp),
            )
        }
        if (media.moving) {
            if (!playHere || (media.hd && !message.hdHere)) PhotoBadge("GIF", photoLabel, 8.dp)
        } else if (media.hd) {
            PhotoBadge("HD", stringResource(R.string.chat_photo_hd_description), 8.dp)
        }
    }
}

/**
 * Photos sent together (one album, MessageMedia.album) in one bubble: two to a row, the
 * first across the whole width when there's an odd number. A tap opens that photo; holding
 * or double-tapping any of them acts on the album's bubble, as on a single photo.
 */
@Composable
internal fun AlbumGrid(photos: List<Message>) {
    val label = pluralStringResource(R.plurals.chat_album, photos.size, photos.size)
    val rows = remember(photos) {
        val odd = photos.size % 2 == 1
        buildList {
            if (odd) add(photos.subList(0, 1))
            addAll(photos.drop(if (odd) 1 else 0).chunked(2))
        }
    }
    Column(
        Modifier
            .width(264.dp)
            .clip(RoundedCornerShape(14.dp))
            .semantics { contentDescription = label },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                row.forEach { photo ->
                    AlbumTile(photo, Modifier.weight(1f).aspectRatio(if (row.size == 1) 2f else 1f))
                }
            }
        }
    }
}

@Composable
private fun AlbumTile(message: Message, modifier: Modifier) {
    val host = LocalChatMedia.current ?: return
    val photo by rememberPhoto(message.id, maxSide = 480)
    Box(
        modifier
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            .mediaClickable(onClickLabel = stringResource(R.string.chat_photo_open)) { host.openPhoto(message.id) },
        contentAlignment = Alignment.Center,
    ) {
        val p = photo
        if (p != null) {
            Image(p, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(
                if (message.id in failedPhotos) Icons.Rounded.BrokenImage else Icons.Rounded.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
        }
        // Several at once in one bubble would be restless: an album's GIFs play once opened.
        if (message.media?.moving == true) {
            PhotoBadge("GIF", stringResource(R.string.chat_gif), 6.dp)
        } else if (message.media?.hd == true) {
            PhotoBadge("HD", stringResource(R.string.chat_photo_hd_description), 6.dp)
        }
    }
}

/**
 * Photos full screen: the one tapped, and for an album its other photos a swipe away, in the
 * album's order, with "2 / 5" at the top. Pinch or double-tap to zoom, drag to move a zoomed
 * photo (a swipe moves to the next photo only while the shown one isn't zoomed), Back or ← to
 * close, and a button at the top right that saves the shown photo to the phone.
 * [photos] are the album's (or just the tapped one); [onShown] hears which one is shown, so
 * the viewer comes back on it after a rotation. [onSave] is [rememberPhotoSaver]'s.
 */
@Composable
fun PhotoViewer(photos: List<Message>, startId: String, onShown: (String) -> Unit, onSave: (Message) -> Unit, onDismiss: () -> Unit) {
    // [startId] follows the photo shown (onShown); this one is what the user tapped in the chat.
    val tappedId = rememberSaveable { startId }
    val opened = rememberSaveable { mutableStateOf(true) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // The tapped photo alone when it isn't in the list (it went meanwhile): as before albums.
        val start = photos.indexOfFirst { it.id == startId }
        val ids = if (start >= 0) photos.map { it.id } else listOf(startId)
        val pager = rememberPagerState(initialPage = start.coerceAtLeast(0)) { ids.size }
        val shown by rememberUpdatedState(onShown)
        LaunchedEffect(pager, ids) {
            snapshotFlow { pager.currentPage }.collect { page -> ids.getOrNull(page)?.let(shown) }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(pager, Modifier.fillMaxSize(), key = { ids[it] }) { page ->
                ViewerPage(ids[page], photos.getOrNull(page)?.takeIf { start >= 0 }, opened = opened.takeIf { ids[page] == tappedId })
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp),
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.chat_photo_close), tint = Color.White)
            }
            photos.getOrNull(pager.currentPage)?.takeIf { start >= 0 }?.let { photo ->
                IconButton(
                    onClick = { onSave(photo) },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                ) {
                    Icon(Icons.Rounded.Download, contentDescription = stringResource(R.string.chat_photo_save), tint = Color.White)
                }
            }
            if (ids.size > 1) {
                val number = pager.currentPage + 1
                val description = stringResource(R.string.chat_photo_number, number, ids.size)
                Text(
                    text = stringResource(R.string.chat_photo_position, number, ids.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 20.dp)
                        .semantics { contentDescription = description },
                )
            }
        }
    }
}

/** A photo read for saving; [lessText]: what to say when it's less than the user may expect, a string resource. */
private class PhotoToSave(val bytes: ByteArray, val lessText: Int?)

/** Asks where to save a file of this type and name. The exact type keeps a second one's name a picture's: "x (1).jpg". */
internal class PickMediaPlace : ActivityResultContract<Pair<String, String>, Uri?>() {
    private val create = ActivityResultContracts.CreateDocument("image/*")
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        create.createIntent(context, input.second).setType(input.first)
    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = create.parseResult(resultCode, intent)
}

/**
 * Saves a photo outside Sotto as the viewer shows it: the HD copy once it's on this phone, the
 * normal one until then. To the gallery; before Android 10 that needs access to all the phone's
 * files, so there the user picks the place instead. Says how it went in a toast, as the viewer
 * covers the chat's messages and may be closed by then. For the chat screen, not the viewer: that
 * one goes with its message, maybe while a place is being picked.
 */
@Composable
internal fun rememberPhotoSaver(host: ChatMedia): (Message) -> Unit {
    val context = LocalContext.current.applicationContext
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    // Being saved, by message id: a second tap on one does nothing, another photo waits its turn.
    val saving = remember { HashSet<String>() }
    val turn = remember { Mutex() }
    // The photo a place is being picked for. It's read again once the place is picked: one that was
    // unsent or disappeared meanwhile isn't saved. (Android may also restart the app meanwhile.)
    var pickingId by rememberSaveable { mutableStateOf<String?>(null) }
    var pickingHd by rememberSaveable { mutableStateOf(false) }
    var pickingLessText by rememberSaveable { mutableStateOf<Int?>(null) }

    // [hd]: the full-size copy is here; [lessText]: what to say when it's saved without that one.
    suspend fun read(messageId: String, hd: Boolean, lessText: Int?): PhotoToSave? = withContext(Dispatchers.Default) {
        runCatching {
            // As in the viewer, one that isn't a picture gives way to the normal copy.
            val full = if (hd) host.loadHd(messageId)?.takeIf { PhotoSaver.pictureMime(it) != null } else null
            if (full != null) PhotoToSave(full, lessText = null) else host.load(messageId)?.let { PhotoToSave(it, lessText) }
        }.getOrNull()
    }

    fun say(saved: Boolean, photo: PhotoToSave?, savedText: Int) {
        val text = if (saved) photo?.lessText ?: savedText else R.string.chat_error_photo_not_saved
        Toast.makeText(context, res.getString(text), Toast.LENGTH_SHORT).show()
    }

    // Started at once and finished even if the chat is closed meanwhile.
    fun toTheEnd(block: suspend () -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { block() } }
    }

    val picker = rememberLauncherForActivityResult(PickMediaPlace()) { target ->
        val id = pickingId
        pickingId = null
        if (target != null && id != null) {
            toTheEnd {
                val photo = read(id, pickingHd, pickingLessText)
                say(PhotoSaver.toPicked(context, photo?.bytes, target), photo, R.string.chat_file_saved)
            }
        }
    }

    fun pickPlace(message: Message) {
        if (pickingId != null || !saving.add(message.id)) return
        scope.launch {
            try {
                val hd = message.hdHere
                val lessText = message.savedWithoutHdText
                val photo = read(message.id, hd, lessText)
                val mime = photo?.let { PhotoSaver.pictureMime(it.bytes) }
                if (mime == null) {
                    say(false, photo, R.string.chat_file_saved)
                } else if (pickingId == null) {
                    pickingId = message.id
                    pickingHd = hd
                    pickingLessText = lessText
                    try {
                        picker.launch(mime to PhotoSaver.fileName(mime, message.timestamp.toEpochMilliseconds()))
                    } catch (_: android.content.ActivityNotFoundException) {
                        pickingId = null
                        say(false, photo, R.string.chat_file_saved)
                    }
                }
            } finally {
                saving.remove(message.id)
            }
        }
    }

    return { message ->
        if (Build.VERSION.SDK_INT < 29) {
            pickPlace(message)
        } else if (saving.add(message.id)) {
            toTheEnd {
                turn.withLock {
                    val photo = read(message.id, message.hdHere, message.savedWithoutHdText)
                    val saved = photo != null &&
                        PhotoSaver.toGallery(context.contentResolver, photo.bytes, message.timestamp.toEpochMilliseconds())
                    saving.remove(message.id)
                    say(saved, photo, R.string.chat_photo_saved)
                }
            }
        }
    }
}

/** How far a double tap zooms a photo in the viewer. */
private const val DOUBLE_TAP_ZOOM = 2.5f

/** One photo of the viewer: its own zoom, and the HD copy's button. */
@Composable
private fun ViewerPage(messageId: String, message: Message?, opened: androidx.compose.runtime.MutableState<Boolean>?) {
    val host = LocalChatMedia.current
    val media = message?.media
    // An HD photo's full-size copy is shown once it's on this phone; until then the normal one.
    val hdHere = message?.hdHere == true
    val normal by rememberPhoto(messageId, maxSide = 2048)
    // A moving picture's full-size copy is the moving one; until it plays, its still is shown.
    val moving = rememberMoving(message, opened = opened)
    val full by rememberPhoto(messageId, maxSide = 4096, hd = hdHere && media?.moving != true)
    val photo = if (hdHere) full ?: normal else normal
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    // The double tap's zoom while it runs; a pinch or drag stops it where it is.
    var zoomAnimation by remember { mutableStateOf<Job?>(null) }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                // Two fingers zoom; one finger moves a zoomed photo. A one-finger drag of a photo
                // that isn't zoomed is left to the pager, which turns to the next photo.
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // A finger never holds quite still: one that has hardly moved is still a tap.
                    // Taken as a drag, it stopped the double tap that zooms a zoomed photo out.
                    var dragging = false
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (!dragging) {
                            dragging = fingers > 1 || event.changes.any {
                                it.id == down.id && (it.position - down.position).getDistance() > viewConfiguration.touchSlop
                            }
                        }
                        // Only a finger that moved: the double tap's own lift comes through here
                        // too, after its zoom has started, and mustn't stop it.
                        if (dragging && (fingers > 1 || scale > 1f) && event.changes.any { it.positionChanged() }) {
                            zoomAnimation?.cancel()
                            scale = (scale * event.calculateZoom()).coerceIn(1f, 5f)
                            if (scale == 1f) {
                                offsetX = 0f
                                offsetY = 0f
                            } else {
                                val pan = event.calculatePan()
                                offsetX += pan.x
                                offsetY += pan.y
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(Unit) {
                // A double tap zooms in on the spot tapped (it stays under the finger), and back
                // out when the photo is zoomed.
                detectTapGestures(
                    onDoubleTap = { tap ->
                        val fromScale = scale
                        val fromX = offsetX
                        val fromY = offsetY
                        val toScale = if (scale > 1f) 1f else DOUBLE_TAP_ZOOM
                        val toX = (tap.x - size.width / 2f) * (1f - toScale)
                        val toY = (tap.y - size.height / 2f) * (1f - toScale)
                        zoomAnimation?.cancel()
                        zoomAnimation = scope.launch {
                            animate(0f, 1f, animationSpec = tween(250)) { t, _ ->
                                scale = lerp(fromScale, toScale, t)
                                offsetX = lerp(fromX, toX, t)
                                offsetY = lerp(fromY, toY, t)
                            }
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        val p = photo
        val zoomed = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offsetX
                translationY = offsetY
            }
        if (moving != null) {
            Image(moving, contentDescription = stringResource(R.string.chat_gif), contentScale = ContentScale.Fit, modifier = zoomed)
        } else if (p != null) {
            Image(
                p,
                contentDescription = stringResource(if (media?.moving == true) R.string.chat_gif else R.string.chat_photo),
                contentScale = ContentScale.Fit,
                modifier = zoomed,
            )
        } else {
            CircularProgressIndicator(color = Color.White)
        }
        // A phone that can't play a GIF has nothing to gain from the moving one.
        if (message != null && media?.hd == true && !hdHere && (!media.moving || playsMovingPictures)) {
            val progress = host?.fileProgress?.value?.get(messageId + "-hd")
            val gone = media.fileState == com.sotto.app.domain.model.FileState.GONE
            val queued = media.fileState == com.sotto.app.domain.model.FileState.DOWNLOADING
            Text(
                text = when {
                    progress != null -> stringResource(
                        if (media.moving) R.string.chat_gif_downloading_percent else R.string.chat_hd_downloading_percent, (progress * 100).toInt(),
                    )
                    queued -> stringResource(if (media.moving) R.string.chat_gif_downloading else R.string.chat_hd_downloading)
                    gone -> stringResource(if (media.moving) R.string.chat_gif_gone else R.string.chat_hd_gone)
                    else -> stringResource(if (media.moving) R.string.chat_gif_download else R.string.chat_hd_download, byteSize(media.size))
                },
                style = MaterialTheme.typography.labelLarge,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 48.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.White.copy(alpha = 0.18f))
                    .clickable(enabled = progress == null && !gone && !queued) { host?.onFile?.invoke(message) }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            )
        }
    }
}

/** The composer's attach button: a photo (inline), a video or any file (through the relay's store). */
@Composable
internal fun AttachButton(enabled: Boolean, onPhoto: () -> Unit, onVideo: () -> Unit, onFile: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.size(48.dp)) {
            Icon(
                Icons.Rounded.AttachFile,
                contentDescription = stringResource(R.string.chat_attach),
                tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
            )
        }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_attach_photo)) },
                leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null) },
                onClick = {
                    open = false
                    onPhoto()
                },
            )
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_attach_video)) },
                leadingIcon = { Icon(Icons.Rounded.Movie, contentDescription = null) },
                onClick = {
                    open = false
                    onVideo()
                },
            )
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_attach_file)) },
                leadingIcon = { Icon(Icons.Rounded.Description, contentDescription = null) },
                onClick = {
                    open = false
                    onFile()
                },
            )
        }
    }
}

/** Where a voice recording is: held down, locked hands-free, or not at all. */
enum class RecordState { IDLE, HOLDING, LOCKED }

/**
 * The microphone in place of Send while the composer is empty. Hold to record, let go to
 * send, slide left to cancel, slide up to lock and keep recording hands-free, as in
 * WhatsApp. [onDrag] reports how far it's slid (px, negative = left/up) for the bar.
 */
@Composable
internal fun MicButton(
    enabled: Boolean,
    state: RecordState,
    onPress: () -> Boolean,
    onRelease: () -> Unit,
    onCancel: () -> Unit,
    onLock: () -> Unit,
    onDrag: (dx: Float, dy: Float) -> Unit,
) {
    val density = LocalDensity.current
    val cancelAt = with(density) { CancelSlide.toPx() }
    val lockAt = with(density) { LockSlide.toPx() }
    val holding = state == RecordState.HOLDING
    val grow by animateFloatAsState(if (holding) 1.35f else 1f, label = "micGrow")
    val micLabel = stringResource(R.string.chat_mic_description)
    // The gesture below lives as long as `enabled` doesn't change: it calls the latest callbacks.
    val press by rememberUpdatedState(onPress)
    val release by rememberUpdatedState(onRelease)
    val cancel by rememberUpdatedState(onCancel)
    val lock by rememberUpdatedState(onLock)
    val drag by rememberUpdatedState(onDrag)
    val current by rememberUpdatedState(state)
    Box(
        modifier = Modifier
            .size(52.dp)
            .graphicsLayer {
                scaleX = grow
                scaleY = grow
            }
            .clip(CircleShape)
            .background(
                if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
            )
            .semantics { contentDescription = micLabel }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!press()) return@awaitEachGesture
                    down.consume()
                    // Ended by letting go, sliding to cancel or lock, or the touch going away.
                    var ended = false
                    var stillDown = false
                    // The recording started (the state shown has caught up with the press).
                    var started = false
                    try {
                        while (!ended) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                // The touch was taken away (another window, say): nobody chose to
                                // send, so the recording goes.
                                cancel()
                                ended = true
                                break
                            }
                            if (current != RecordState.IDLE) {
                                started = true
                            } else if (started) {
                                // It ended without the finger lifting (the length limit sent it, or
                                // the app went to the background): the rest of this touch is nothing.
                                change.consume()
                                ended = true
                                stillDown = change.pressed
                                break
                            }
                            val dx = change.position.x - down.position.x
                            val dy = change.position.y - down.position.y
                            // Android cancelled the touch (the notification shade, a call): Compose
                            // makes it an "up" someone already took. Not letting go: thrown away.
                            val cancelled = !change.pressed && change.isConsumed
                            change.consume()
                            if (cancelled) {
                                cancel()
                                ended = true
                            } else if (!change.pressed) {
                                release()
                                ended = true
                            } else if (dx < -cancelAt) {
                                cancel()
                                ended = true
                                stillDown = true
                            } else if (dy < -lockAt) {
                                lock()
                                ended = true
                                stillDown = true
                            } else {
                                drag(dx.coerceAtMost(0f), dy.coerceAtMost(0f))
                            }
                        }
                    } finally {
                        // The gesture stopped mid-hold (the button left the screen): no recording
                        // may go on without a finger on it.
                        if (!ended) cancel()
                    }
                    // A cancel or lock ends the hold while the finger is still down: swallow the
                    // rest of this touch. After letting go there's nothing left of it; waiting
                    // here would swallow the next press instead (the mic seemed dead after a
                    // recording, every other time).
                    if (stillDown) {
                        while (true) {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                            if (event.changes.none { it.pressed }) break
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Mic,
            contentDescription = null,
            tint = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(24.dp),
        )
    }
}

private val CancelSlide = 120.dp
private val LockSlide = 90.dp

/**
 * Takes the text field's place while recording: a pulsing dot, the time, and either
 * "‹ Slide to cancel" with a lock hint (held), or a Delete button (locked).
 */
@Composable
internal fun RecordingBar(
    state: RecordState,
    elapsedMs: Long,
    level: Float,
    slideX: Float,
    slideY: Float,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(colors.surfaceContainerHigh)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val pulse by animateFloatAsState(0.55f + 0.45f * level, label = "recLevel")
        Box(
            Modifier
                .size(12.dp)
                .graphicsLayer {
                    scaleX = pulse
                    scaleY = pulse
                }
                .clip(CircleShape)
                .background(colors.error),
        )
        Spacer(Modifier.width(10.dp))
        Text(clock(elapsedMs), style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
        Spacer(Modifier.weight(1f))
        if (state == RecordState.LOCKED) {
            // Send is the big button beside the bar.
            IconButton(onClick = onDelete) {
                Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.chat_recording_delete), tint = colors.error)
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.offset { IntOffset((slideX * 0.6f).roundToInt(), 0) },
            ) {
                Text(stringResource(R.string.chat_recording_slide_to_cancel), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.offset { IntOffset(0, (slideY * 0.4f).roundToInt()) },
                ) {
                    Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                    Icon(Icons.Rounded.Lock, contentDescription = stringResource(R.string.chat_recording_slide_to_lock), tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

/**
 * Picked photos before they're sent, as in WhatsApp: the chosen photo, an HD switch at the
 * top (off: the shrunk photos only; on: also their full-size copies), and the caption with
 * Send. With several, a strip of them under the photo picks which one shows, and a button
 * at the top takes it out ([onRemove]). Drawn over the chat in the app's own window (not a
 * dialog), so the system bars and the keyboard are kept clear the same way the composer
 * keeps them clear.
 */
@Composable
fun PhotoSendScreen(
    uris: List<android.net.Uri>,
    caption: androidx.compose.foundation.text.input.TextFieldState,
    initialHd: Boolean,
    /** The keyboard is open already: what is typed next is the caption. */
    focusCaption: Boolean,
    /** More pictures, sent by the keyboard or pasted into the caption. */
    onImages: (List<android.net.Uri>, lender: Any) -> Unit,
    onRemove: (android.net.Uri) -> Unit,
    onSend: (caption: String, hd: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val captionFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { if (focusCaption) runCatching { captionFocus.requestFocus() } }
    var hd by remember { mutableStateOf(initialHd) }
    var shownUri by remember { mutableStateOf(uris.first()) }
    // The shown one was taken out: the one now in its place (or the last).
    val shown = shownUri.takeIf { it in uris } ?: uris.last()
    // Read (true) with the picture, or null when this phone can't decode it (HEIC on some phones).
    val preview by produceState<Pair<Boolean, ImageBitmap?>>(false to null, shown) {
        // Not the last one while this one is read: what's shown is what the bin takes out.
        value = false to null
        value = true to withContext(Dispatchers.Default) {
            runCatching { com.sotto.app.media.PhotoShrinker.decodeUpright(context, shown, 2048)?.asImageBitmap() }.getOrNull()
        }
    }
    val moving = rememberMovingPainter(shown, wanted = true) { com.sotto.app.media.PhotoShrinker.movingPicture(context, shown)?.bytes }
    androidx.activity.compose.BackHandler(onBack = onDismiss)
    Column(
        modifier
            .fillMaxSize()
            .background(Color.Black)
            // Touches stop here: nothing reaches the chat underneath.
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown().consume() } }
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top))
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onDismiss) {
                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.chat_photo_dont_send), tint = Color.White)
            }
            Spacer(Modifier.weight(1f))
            if (uris.size > 1) {
                IconButton(
                    onClick = {
                        val index = uris.indexOf(shown)
                        shownUri = uris.getOrNull(index + 1) ?: uris.getOrNull(index - 1) ?: shown
                        onRemove(shown)
                    },
                ) {
                    Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.chat_photo_remove), tint = Color.White)
                }
                Spacer(Modifier.width(8.dp))
            }
            // The quality switch: HD sends the full-size copy too. A moving picture goes as it is either way.
            if (moving == null || uris.size > 1) {
                val hdColors = if (hd) Color.White to Color.Black else Color.White.copy(alpha = 0.16f) to Color.White
                val hdState = stringResource(if (hd) R.string.chat_photo_hd_on else R.string.chat_photo_hd_off)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(hdColors.first)
                        .clickable(role = Role.Switch, onClickLabel = stringResource(if (hd) R.string.chat_photo_send_standard else R.string.chat_photo_send_hd)) { hd = !hd }
                        .semantics { contentDescription = hdState }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Rounded.Hd, contentDescription = null, tint = hdColors.second, modifier = Modifier.size(26.dp))
                }
            }
        }
        // The photo takes whatever room is left between the two bars.
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            val (read, p) = preview
            when {
                moving != null -> Image(moving, contentDescription = stringResource(R.string.chat_gif_to_send), contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                p != null -> Image(p, contentDescription = stringResource(R.string.chat_photo_to_send), contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                read -> Icon(
                    Icons.Rounded.BrokenImage,
                    contentDescription = stringResource(R.string.chat_error_photo_unreadable),
                    tint = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.size(56.dp),
                )
                else -> CircularProgressIndicator(color = Color.White)
            }
        }
        if (uris.size > 1) {
            androidx.compose.foundation.lazy.LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
            ) {
                items(uris.size, key = { uris[it].toString() }) { i ->
                    val uri = uris[i]
                    PickedPhotoThumb(
                        uri = uri,
                        selected = uri == shown,
                        label = stringResource(R.string.chat_photo_number, i + 1, uris.size),
                        onClick = { shownUri = uri },
                    )
                }
            }
        }
        CaptionBar(
            caption = caption,
            sendLabel = pluralStringResource(R.plurals.chat_photos_send, uris.size, uris.size),
            onSend = { onSend(caption.text.toString().trim(), hd) },
            fieldModifier = Modifier.focusRequester(captionFocus).receiveImages(onImages),
        )
    }
}

/** The caption and Send under a picked photo or video. */
@Composable
internal fun CaptionBar(
    caption: androidx.compose.foundation.text.input.TextFieldState,
    sendLabel: String,
    onSend: () -> Unit,
    fieldModifier: Modifier = Modifier,
    enabled: Boolean = true,
    canSend: Boolean = true,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime).only(WindowInsetsSides.Bottom))
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.TextField(
            state = caption,
            enabled = enabled,
            placeholder = { Text(stringResource(R.string.chat_photo_caption_hint)) },
            lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
            shape = RoundedCornerShape(24.dp),
            colors = androidx.compose.material3.TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                disabledIndicatorColor = Color.Transparent,
            ),
            modifier = Modifier.weight(1f).then(fieldModifier),
        )
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier
                .size(52.dp)
                .graphicsLayer { alpha = if (canSend) 1f else 0.4f }
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .clickable(enabled = canSend, role = Role.Button, onClickLabel = sendLabel, onClick = onSend),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.ArrowUpward, contentDescription = sendLabel, tint = MaterialTheme.colorScheme.onPrimary)
        }
    }
}

/** One of several picked photos in [PhotoSendScreen]'s strip; the [selected] one is outlined. */
@Composable
private fun PickedPhotoThumb(uri: android.net.Uri, selected: Boolean, label: String, onClick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val thumb by produceState<Pair<Boolean, ImageBitmap?>>(false to null, uri) {
        value = true to withContext(Dispatchers.Default) {
            runCatching { com.sotto.app.media.PhotoShrinker.decodeUpright(context, uri, 192)?.asImageBitmap() }.getOrNull()
        }
    }
    Box(
        Modifier
            .size(56.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.16f))
            .then(
                if (selected) Modifier.border(2.dp, Color.White, RoundedCornerShape(10.dp)) else Modifier,
            )
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics {
                contentDescription = label
                this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        val (read, p) = thumb
        when {
            p != null -> Image(p, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            read -> Icon(Icons.Rounded.BrokenImage, contentDescription = null, tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(24.dp))
        }
    }
}
