package com.sotto.app.ui.chat

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.TextureView
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.sotto.app.R
import com.sotto.app.call.CallManager
import com.sotto.app.data.media.EncryptedMedia
import com.sotto.app.domain.model.FileState
import com.sotto.app.domain.model.MediaKind
import com.sotto.app.domain.model.Message
import com.sotto.app.media.EncryptedDataSource
import com.sotto.app.media.PhotoSaver
import com.sotto.app.media.VideoSaver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A video whose file is on this phone: a tap plays it. (Ours is from the start; one that didn't go out is sent again by a tap.) */
internal val Message.playsHere: Boolean
    get() = media?.let {
        it.kind == MediaKind.FILE && it.mime.startsWith("video/") &&
            if (isOutgoing) it.fileState != FileState.UNSENT else it.fileState == FileState.READY
    } == true

/** What the controls show of [player]. */
@OptIn(UnstableApi::class)
@Stable
private class Playback(val player: ExoPlayer) : Player.Listener {
    /** Playing, or about to once enough is read. */
    var playing by mutableStateOf(false)
        private set

    /** Set to play, though another app may hold the sound for a moment: what the button changes. */
    var wanted by mutableStateOf(false)
        private set
    var loading by mutableStateOf(true)
        private set
    var ended by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var firstFrame by mutableStateOf(false)
        private set

    /** 0 while unknown: some videos don't say. */
    var durationMs by mutableLongStateOf(0L)
        private set

    /** Some videos have no index: moving in them would start them over. */
    var canSeek by mutableStateOf(false)
        private set
    var ratio by mutableFloatStateOf(0f)
        private set

    override fun onEvents(player: Player, events: Player.Events) {
        val state = player.playbackState
        // A picture this phone can't decode may not even be among the tracks. The player would play
        // the sound alone, over black, or nothing at all, and call that no error.
        val tracks = player.currentTracks
        val read = !tracks.isEmpty || state == Player.STATE_READY || state == Player.STATE_ENDED
        if (!failed && read && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, /* allowExceedsCapabilities = */ true)) fail()
        ended = state == Player.STATE_ENDED
        // Another app that needs the sound for a moment holds it: not playing then either.
        wanted = !failed && player.playWhenReady && !ended
        playing = wanted && (state == Player.STATE_READY || state == Player.STATE_BUFFERING) &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        loading = state == Player.STATE_BUFFERING
        if (player.duration != C.TIME_UNSET) durationMs = player.duration
        canSeek = player.isCurrentMediaItemSeekable
    }

    /** No size: the picture went with its surface, and the preview is shown until there's a new one. */
    override fun onSurfaceSizeChanged(width: Int, height: Int) {
        if (width == 0 && height == 0) firstFrame = false
    }

    private fun fail() {
        failed = true
        player.stop()
    }

    override fun onPlayerError(error: PlaybackException) = fail()

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (videoSize.width > 0 && videoSize.height > 0) {
            ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        }
    }

    override fun onRenderedFirstFrame() {
        firstFrame = true
    }
}

@OptIn(UnstableApi::class)
private fun newPlayer(context: Context, media: EncryptedMedia): ExoPlayer = ExoPlayer.Builder(context)
    .setMediaSourceFactory(ProgressiveMediaSource.Factory { EncryptedDataSource(media) })
    // Read from the phone, so little has to be ready ahead. The default may take 125 MB.
    .setLoadControl(
        DefaultLoadControl.Builder().setTargetBufferBytes(BUFFER_BYTES).setPrioritizeTimeOverSizeThresholds(false).build(),
    )
    .setAudioAttributes(
        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
        /* handleAudioFocus = */ true,
    )
    .setHandleAudioBecomingNoisy(true)
    .build()

private const val BUFFER_BYTES = 24 * 1024 * 1024

/** How long the controls stay while it plays. */
private const val CONTROLS_MS = 3_000L

/**
 * [message]'s video full screen, played from its encrypted file: decrypted in memory, never to the
 * disk. A tap shows and hides the controls: back, open in another app and save to the phone at the
 * top, play and the position at the bottom. Turning the phone goes on where it was; leaving Sotto pauses it.
 */
@Composable
internal fun VideoViewer(
    message: Message,
    encryptedFile: suspend (String) -> EncryptedMedia?,
    saver: VideoSaving,
    onOpenWith: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val res = LocalResources.current
    val dismiss by rememberUpdatedState(onDismiss)
    var positionMs by rememberSaveable { mutableLongStateOf(0L) }
    var wantsPlay by rememberSaveable { mutableStateOf(true) }
    var media by remember { mutableStateOf<EncryptedMedia?>(null) }
    var playback by remember { mutableStateOf<Playback?>(null) }

    LaunchedEffect(Unit) {
        media = encryptedFile(message.id)
        if (media == null) {
            Toast.makeText(context, res.getString(R.string.chat_error_file_not_here), Toast.LENGTH_SHORT).show()
            dismiss()
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Made, stopped and released in one place, so none is left playing with nothing to stop it.
    media?.let { file ->
        DisposableEffect(file, lifecycle) {
            val player = newPlayer(context.applicationContext, file)
            val shown = Playback(player)
            player.addListener(shown)
            playback = shown
            var turning = false
            player.addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!turning) wantsPlay = playWhenReady
                }
            })
            // Sotto may have been left while the file was looked up. In a call, it would be heard there.
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || CallManager.live.value) wantsPlay = false
            player.setMediaItem(MediaItem.fromUri("sotto:video"), positionMs)
            player.playWhenReady = wantsPlay
            player.prepare()
            var left = false
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    // The phone being turned stops the screen too: it plays on in the new one.
                    turning = context.activity()?.isChangingConfigurations == true
                    positionMs = player.currentPosition
                    player.pause()
                    // The decoder is let go: another app may need it. A video without an index would start over.
                    if (player.isCurrentMediaItemSeekable) player.stop()
                    left = true
                } else if (event == Lifecycle.Event.ON_START && left) {
                    left = false
                    if (!shown.failed && player.playbackState == Player.STATE_IDLE) {
                        player.seekTo(positionMs)
                        player.prepare()
                    }
                }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                playback = null
                player.release()
            }
        }
    }
    playback?.let { current ->
        // A ringing call isn't always a screen of its own, and its ringtone doesn't stop other sound.
        LaunchedEffect(current) {
            CallManager.live.collect { if (it) current.player.pause() }
        }
        LaunchedEffect(current, current.playing) {
            while (current.playing) {
                positionMs = current.player.currentPosition
                delay(200)
            }
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val view = LocalView.current
        val playing = playback?.playing == true
        DisposableEffect(view, playing) {
            view.keepScreenOn = playing
            onDispose { view.keepScreenOn = false }
        }
        var controls by remember { mutableStateOf(true) }
        var dragging by remember { mutableStateOf<Float?>(null) }
        // Counts what the user does with the controls: each time they stay a while longer.
        var touches by remember { mutableLongStateOf(0L) }
        val accessibility = LocalAccessibilityManager.current
        val failed = playback?.failed == true
        // Stopped, or at its end: how to go on has to be seen.
        LaunchedEffect(playing) { if (!playing) controls = true }
        LaunchedEffect(controls, playing, dragging != null, touches) {
            // With TalkBack they stay: moving from one to the next isn't a touch, and takes its time.
            val explored = context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
            if (controls && playing && dragging == null && !explored) {
                // Longer, or for good, when the user's accessibility settings say so.
                delay(accessibility?.calculateRecommendedTimeoutMillis(CONTROLS_MS, containsIcons = true, containsControls = true) ?: CONTROLS_MS)
                controls = false
            }
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = stringResource(R.string.chat_video_controls)) {
                    // Not from under a finger on the position bar.
                    if (dragging == null) controls = !controls
                },
            contentAlignment = Alignment.Center,
        ) {
            playback?.let { Picture(it, message) }
            if (failed) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.background(Color.Black.copy(alpha = 0.6f)).padding(24.dp)) {
                    Text(stringResource(R.string.chat_video_cant_play), color = Color.White, textAlign = TextAlign.Center)
                    TextButton(onClick = onOpenWith) { Text(stringResource(R.string.chat_video_open_with)) }
                }
            } else if (playback?.loading != false) {
                CircularProgressIndicator(color = Color.White)
            }
            if (controls || failed) {
                Row(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.4f))
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.chat_video_close), tint = Color.White)
                    }
                    Row {
                        IconButton(onClick = onOpenWith) {
                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, stringResource(R.string.chat_video_open_with), tint = Color.White)
                        }
                        SaveButton(message, saver) { touches++ }
                    }
                }
            }
            val shown = playback
            if (controls && !failed && shown != null) {
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.4f))
                        // Between the buttons, a tap doesn't hide them.
                        .clickable(remember { MutableInteractionSource() }, indication = null) { touches++ }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = {
                        touches++
                        if (shown.wanted) {
                            shown.player.pause()
                        } else {
                            if (shown.ended) shown.player.seekTo(0)
                            shown.player.play()
                        }
                    }) {
                        Icon(
                            if (shown.wanted) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            stringResource(if (shown.wanted) R.string.chat_voice_pause else R.string.chat_voice_play),
                            tint = Color.White,
                        )
                    }
                    val length = shown.durationMs
                    val known = length > 0
                    val at = dragging?.toLong() ?: if (!known) positionMs else if (shown.ended) length else positionMs.coerceIn(0L, length)
                    val position = if (known) "${clock(at)} / ${clock(length)}" else clock(at)
                    val label = stringResource(R.string.chat_video_position)
                    Text(clock(at), style = MaterialTheme.typography.labelMedium, color = Color.White)
                    Slider(
                        value = if (known) at.toFloat() else 0f,
                        onValueChange = { dragging = it },
                        onValueChangeFinished = {
                            dragging?.let {
                                positionMs = it.toLong()
                                shown.player.seekTo(positionMs)
                            }
                            dragging = null
                            touches++
                        },
                        valueRange = 0f..length.coerceAtLeast(1L).toFloat(),
                        enabled = known && shown.canSeek,
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                            disabledThumbColor = Color.White.copy(alpha = 0.6f), disabledActiveTrackColor = Color.White.copy(alpha = 0.6f),
                            disabledInactiveTrackColor = Color.White.copy(alpha = 0.3f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                            .semantics {
                                contentDescription = label
                                stateDescription = position
                            },
                    )
                    if (known) Text(clock(length), style = MaterialTheme.typography.labelMedium, color = Color.White, modifier = Modifier.padding(end = 8.dp))
                }
            }
        }
    }
}

/** The video, and until its first frame the preview from its bubble. */
@Composable
private fun Picture(playback: Playback, message: Message) {
    val ratio = playback.ratio
    // A TextureView, not a SurfaceView: it's part of the window, so Sotto's screenshot block covers it.
    AndroidView(
        factory = { TextureView(it).also(playback.player::setVideoTextureView) },
        modifier = if (ratio > 0f) Modifier.aspectRatio(ratio) else Modifier.fillMaxSize(),
    )
    if (!playback.firstFrame) {
        val thumb = message.media?.thumbnail
        val preview = remember(message.id) {
            thumb?.let { runCatching { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
        }
        if (preview != null) Image(preview, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun SaveButton(message: Message, saver: VideoSaving, onTap: () -> Unit) {
    val saving = message.id in saver.saving
    IconButton(
        onClick = {
            onTap()
            saver.save(message)
        },
        enabled = !saving,
    ) {
        if (saving) {
            val label = stringResource(R.string.chat_video_saving)
            CircularProgressIndicator(Modifier.size(22.dp).semantics { contentDescription = label }, color = Color.White, strokeWidth = 2.dp)
        } else {
            Icon(Icons.Rounded.Download, stringResource(R.string.chat_photo_save), tint = Color.White)
        }
    }
}

private tailrec fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()

/** The videos being saved, by message id, and what saves them: neither goes with the screen when the phone is turned. */
private val videosBeingSaved = mutableStateListOf<String>()
private val savingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** Saves videos; [saving] holds the messages whose video is on its way out. */
internal class VideoSaving(val saving: List<String>, val save: (Message) -> Unit)

/**
 * Saves a video outside Sotto, as [rememberPhotoSaver] a photo: to the gallery, before Android 10 to a
 * place the user picks. Finished even if the chat is closed meanwhile.
 */
@Composable
internal fun rememberVideoSaver(host: ChatMedia): VideoSaving {
    val context = LocalContext.current.applicationContext
    val res = LocalResources.current
    val saving = videosBeingSaved
    var pickingId by rememberSaveable { mutableStateOf<String?>(null) }

    fun say(text: Int) = Toast.makeText(context, res.getString(text), Toast.LENGTH_SHORT).show()

    fun save(id: String, savedText: Int, write: suspend (EncryptedMedia?) -> Boolean) {
        if (id in saving) return
        saving.add(id)
        savingScope.launch {
            val saved = try {
                write(host.encryptedFile(id))
            } catch (_: Exception) {
                false
            } finally {
                saving.remove(id)
            }
            say(if (saved) savedText else R.string.chat_error_video_not_saved)
        }
    }

    // Read once the place is picked: one that was unsent or disappeared meanwhile isn't saved.
    val picker = rememberLauncherForActivityResult(PickMediaPlace()) { target ->
        val id = pickingId
        pickingId = null
        if (target != null && id != null) {
            save(id, R.string.chat_file_saved) { video -> PhotoSaver.writeToPicked(context, target, video?.let { it::writeTo }) }
        }
    }

    return VideoSaving(saving) { message ->
        val mime = message.media?.mime.orEmpty()
        val sentAt = message.timestamp.toEpochMilliseconds()
        if (Build.VERSION.SDK_INT >= 29) {
            save(message.id, R.string.chat_video_saved) { video ->
                video != null && VideoSaver.toGallery(context.contentResolver, video, mime, sentAt)
            }
        } else if (pickingId == null && message.id !in saving) {
            pickingId = message.id
            try {
                picker.launch(VideoSaver.typeOf(mime).first to VideoSaver.fileName(mime, sentAt))
            } catch (_: ActivityNotFoundException) {
                pickingId = null
                say(R.string.chat_error_video_not_saved)
            }
        }
    }
}
