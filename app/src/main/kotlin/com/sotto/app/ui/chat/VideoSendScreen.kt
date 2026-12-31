package com.sotto.app.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.sotto.app.R
import com.sotto.app.data.repository.MessageRepositoryImpl
import com.sotto.app.media.VideoChoice

/**
 * A picked video before it's sent: a frame of it, whether it goes compressed or as it is, and the
 * caption with Send. Drawn over the chat as [PhotoSendScreen] is.
 */
@Composable
fun VideoSendScreen(video: PickedVideo, onSend: () -> Unit) {
    val info = video.info
    val choice = video.choice
    val waiting = !video.sending
    BackHandler(onBack = video::back)
    // The message field underneath may still have the keyboard: what's typed would go there, unseen.
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.clearFocus() }
    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            // Touches stop here: nothing reaches the chat underneath.
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown().consume() } }
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        IconButton(
            onClick = video::back,
            enabled = waiting,
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top))
                .padding(8.dp),
        ) {
            Icon(
                Icons.Rounded.Close,
                contentDescription = stringResource(R.string.chat_photo_dont_send),
                tint = Color.White,
            )
        }
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            val frame = remember(info) { info?.frame?.asImageBitmap() }
            val label = stringResource(R.string.chat_video_to_send)
            when {
                info == null -> CircularProgressIndicator(color = Color.White)
                frame != null -> Image(frame, contentDescription = label, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                else -> Icon(Icons.Rounded.Movie, contentDescription = label, tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(56.dp))
            }
            if (info != null && info.durationMs > 0) {
                Text(
                    clock(info.durationMs),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(12.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (info != null && choice != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (waiting) Quality(video, info.size, choice) else CircularProgressIndicator(color = Color.White, modifier = Modifier.size(24.dp))
            }
        }
        CaptionBar(
            caption = video.caption,
            sendLabel = stringResource(R.string.chat_video_send),
            enabled = waiting,
            canSend = waiting && choice != null && choice != VideoChoice.TooLarge,
            onSend = onSend,
        )
    }
}

@Composable
private fun Quality(video: PickedVideo, size: Long, choice: VideoChoice) {
    val original = stringResource(R.string.chat_video_original)
    when (choice) {
        VideoChoice.TooLarge -> Note(
            stringResource(R.string.chat_video_too_large, (MessageRepositoryImpl.MAX_FILE_BYTES / (1024 * 1024)).toInt()),
        )
        VideoChoice.AsItIs -> Note(if (size > 0) "$original · ${byteSize(size)}" else original)
        is VideoChoice.Compress -> Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QualityOption(
                stringResource(R.string.chat_video_compressed),
                stringResource(R.string.chat_video_about_size, byteSize(choice.plan.estimatedBytes)),
                selected = !video.original,
                modifier = Modifier.weight(1f),
            ) { video.original = false }
            QualityOption(
                original,
                when {
                    !choice.originalFits -> stringResource(R.string.chat_video_size_too_large, byteSize(size))
                    size > 0 -> byteSize(size)
                    else -> ""
                },
                selected = video.original,
                enabled = choice.originalFits,
                modifier = Modifier.weight(1f),
            ) { video.original = true }
        }
    }
}

@Composable
private fun Note(text: String) =
    Text(text, style = MaterialTheme.typography.bodyMedium, color = Color.White, textAlign = TextAlign.Center)

@Composable
private fun QualityOption(
    name: String,
    size: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val color = when {
        selected -> Color.Black
        enabled -> Color.White
        else -> Color.White.copy(alpha = 0.6f)
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) Color.White else Color.White.copy(alpha = 0.16f))
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(name, style = MaterialTheme.typography.labelLarge, color = color, textAlign = TextAlign.Center)
        if (size.isNotEmpty()) Text(size, style = MaterialTheme.typography.labelSmall, color = color, textAlign = TextAlign.Center)
    }
}
