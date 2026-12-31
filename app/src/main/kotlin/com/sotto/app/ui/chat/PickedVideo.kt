package com.sotto.app.ui.chat

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import com.sotto.app.R
import com.sotto.app.data.media.QueuedVideos
import com.sotto.app.data.repository.MessageRepositoryImpl
import com.sotto.app.domain.usecase.SendMessageUseCase
import com.sotto.app.media.VideoChoice
import com.sotto.app.media.VideoInfo
import com.sotto.app.media.VideoPlan
import com.sotto.app.media.VideoShrinker
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.resolve
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * The video waiting in a chat's video preview. It belongs to the chat ([scope]), not its screen,
 * so turning the phone doesn't close the preview. It stays there, caption and all, until its
 * message is in the chat; compressing it is the background job's (TransferWorker).
 */
class PickedVideo(
    private val context: Context,
    private val saved: SavedStateHandle,
    private val scope: CoroutineScope,
    private val composer: TextFieldState,
    /** The chat, as [ReturnedCaptions] knows it. */
    private val chat: String,
) {
    /** Whether the message is [inChat] now, and what there is to say, if anything. */
    class Delivery(val inChat: Boolean, val problem: UiText?)

    var uri by mutableStateOf<Uri?>(null)
        private set

    /** Null while it's read. */
    var info by mutableStateOf<VideoInfo?>(null)
        private set
    var choice by mutableStateOf<VideoChoice?>(null)
        private set

    /** Send it as it is, though it could be compressed. */
    var original by mutableStateOf(false)

    /** Send was tapped: its message is being made. */
    var sending by mutableStateOf(false)
        private set

    /** Starts out as the message field's text. */
    val caption: TextFieldState = saved.composerState("picked_video_caption")

    private var reading: Job? = null

    init {
        scope.coroutineContext.job.invokeOnCompletion { if (!sending) QueuedVideos.previews.remove(this) }
        // Android ended the app with the preview open. The video has to be picked again (it may not
        // be read any more), but the caption goes into the message field, whose text it started with.
        if (saved.get<Boolean>(KEY) == true) {
            val text = caption.text.toString()
            val typed = composer.text.toString().trim()
            if (text.isNotBlank()) {
                if (text.contains(typed)) composer.replaceText(text) else composer.putInFront(text)
            }
            close()
        }
    }

    fun choose(picked: Uri) {
        if (sending) return
        reading?.cancel()
        uri = picked
        QueuedVideos.previews[this] = picked
        saved[KEY] = true
        info = null
        choice = null
        original = false
        caption.replaceText(composer.text.toString().trim())
        reading = scope.launch {
            val read = VideoShrinker.read(context, picked)
            choice = VideoChoice.of(read, MessageRepositoryImpl.MAX_FILE_BYTES)
            info = read
        }
    }

    /** Closes the preview, unless its message is being made. */
    fun back() {
        if (sending) return
        reading?.cancel()
        close()
    }

    private fun close() {
        uri = null
        QueuedVideos.previews.remove(this)
        saved[KEY] = false
        info = null
        choice = null
        caption.replaceText("")
    }

    /**
     * Hands it to [deliver], with how to compress it (null: as it is) and its caption. The last
     * argument is for saying it's in the chat before [deliver] is done: the preview closes then.
     */
    fun send(deliver: suspend (Uri, VideoInfo, VideoPlan?, String, inChat: () -> Unit) -> Delivery) {
        val source = uri ?: return
        val video = info ?: return
        val how = choice ?: return
        if (sending || how == VideoChoice.TooLarge) return
        val text = caption.text.toString().trim()
        if (text.length > SendMessageUseCase.MAX_MESSAGE_LENGTH) {
            say(UiText.plural(R.plurals.chat_error_caption_too_long, SendMessageUseCase.MAX_MESSAGE_LENGTH))
            return
        }
        val typed = composer.text.toString().trim()
        val plan = (how as? VideoChoice.Compress)?.plan?.takeUnless { original && how.originalFits }
        sending = true
        saved[KEY] = false // if Android ends the app now, it isn't a draft: it's being sent
        // The caption took the message field's text. Gone from there now, not once it's sent: a
        // screen Android saves in between would bring back what went out.
        val took = tookDraft(typed, text)
        if (took.isNotEmpty()) composer.replaceText("")
        var showing = true
        fun done() {
            if (!showing) return
            showing = false
            close()
            sending = false
        }
        val generation = ReturnedCaptions.generation()
        // Not stopped when the chat is left: if it fails then, the user hears it and gets the caption back.
        scope.launch(NonCancellable) {
            try {
                val delivery = deliver(source, video, plan, text) { scope.launch { done() } }
                delivery.problem?.let(::say)
                if (delivery.inChat) done()
                else if (!scope.isActive) ReturnedCaptions.giveBack(chat, text, generation, took)
            } finally {
                if (!scope.isActive) QueuedVideos.previews.remove(this@PickedVideo)
                if (showing) {
                    sending = false
                    saved[KEY] = true
                    // Not sent: back where it was, for when the preview is closed.
                    if (took.isNotEmpty() && composer.text.isEmpty()) composer.replaceText(typed)
                }
            }
        }
    }

    /** A toast: the preview covers the chat's own messages. */
    private fun say(text: UiText) = Toast.makeText(context, text.resolve(context), Toast.LENGTH_LONG).show()

    private companion object {
        const val KEY = "picked_video"
    }
}
