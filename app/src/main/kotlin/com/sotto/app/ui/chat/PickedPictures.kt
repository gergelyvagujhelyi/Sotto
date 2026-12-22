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
import com.sotto.app.domain.model.MediaPayload
import com.sotto.app.media.PhotoShrinker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The pictures waiting in a chat's photo preview, at most [MediaPayload.MAX_ALBUM]. They belong to
 * the chat, not its screen: one being copied isn't lost when the phone is turned. [scope] is the
 * chat's. What still waits when it ends may be wanted again, as Android also ends it when it only
 * clears away the screen: the copies go when a chat is opened that doesn't have them.
 */
class PickedPictures(
    private val context: Context,
    private val saved: SavedStateHandle,
    private val scope: CoroutineScope,
    private val composer: TextFieldState,
) {
    /** What goes with them. It starts out as the message field's text each time a preview opens. */
    val caption: TextFieldState = saved.composerState("picked_caption")

    private val before = saved.get<ArrayList<String>>(KEY).orEmpty().map(Uri::parse)

    // A copy from before Android ended the app is gone: nothing is left of it to send.
    var uris by mutableStateOf(before.filter(PhotoShrinker::isStillHere))
        private set

    /** They came through a text field, so the keyboard is open and the next words are the caption. */
    var fromKeyboard by mutableStateOf(false)
        private set

    /** What has to live until its pictures are copied. */
    private val borrowed = mutableSetOf<Any>()

    init {
        if (before.isNotEmpty() && uris.isEmpty()) {
            // Their caption isn't lost with them: it goes into the message field, whose text it started with.
            val text = caption.text.toString()
            val typed = composer.text.toString().trim()
            if (text.isNotBlank()) {
                if (text.contains(typed)) composer.replaceText(text) else composer.putInFront(text)
            }
            show(emptyList())
        }
        PhotoShrinker.claimPicked(uris)
        scope.coroutineContext.job.invokeOnCompletion { PhotoShrinker.leavePicked(uris) }
    }

    /** The photo picker's choice, in place of any before. */
    fun choose(picked: List<Uri>) {
        // A picker may name a photo twice; it goes once.
        val distinct = picked.distinct()
        if (distinct.isEmpty()) return
        // Older phones' pickers don't enforce the limit: the first ones are kept, and the user hears it.
        if (distinct.size > MediaPayload.MAX_ALBUM) sayLimit()
        val replaced = uris
        show(distinct.take(MediaPayload.MAX_ALBUM))
        fromKeyboard = false
        PhotoShrinker.releasePicked(replaced - uris.toSet())
    }

    /**
     * Pictures from the keyboard, the clipboard or another app, beside those waiting already. They
     * are lent only while [lender] is held, so they are copied at once.
     */
    fun receive(received: List<Uri>, lender: Any) {
        borrowed += lender
        scope.launch {
            // Copied even if the chat closes meanwhile, to know what to delete then.
            withContext(NonCancellable) {
                val copies = PhotoShrinker.copyPicked(context, received.take(MediaPayload.MAX_ALBUM))
                borrowed -= lender
                val here = copies.filterNotNull()
                if (!scope.coroutineContext.job.isActive) {
                    PhotoShrinker.releasePicked(here)
                    return@withContext
                }
                if (here.size < copies.size) say(context.getString(R.string.chat_error_photo_unreadable))
                if (here.isEmpty()) return@withContext
                if (uris.isEmpty()) fromKeyboard = true
                val all = uris + here
                show(all.take(MediaPayload.MAX_ALBUM))
                PhotoShrinker.releasePicked(all.drop(MediaPayload.MAX_ALBUM))
                if (received.size > MediaPayload.MAX_ALBUM || all.size > MediaPayload.MAX_ALBUM) sayLimit()
            }
        }
    }

    /** The preview is gone and the keyboard is the message field's again. */
    fun keyboardTaken() {
        fromKeyboard = false
    }

    fun remove(uri: Uri) {
        show(uris - uri)
        PhotoShrinker.releasePicked(listOf(uri))
    }

    fun clear() = PhotoShrinker.releasePicked(take())

    /** All of them, to send: whoever takes them deletes the copies. */
    fun take(): List<Uri> = uris.also {
        show(emptyList())
        caption.replaceText("")
    }

    /**
     * [pictures], taken to send, were refused: back into the preview with their [text]. False if the
     * chat was closed meanwhile: then the pictures are let go, and [text] is the caller's to keep.
     */
    fun putBack(pictures: List<Uri>, text: String): Boolean {
        if (!scope.coroutineContext.job.isActive) {
            // The chat was closed meanwhile: there is no preview to go back to.
            PhotoShrinker.releasePicked(pictures)
            return false
        }
        val alone = uris.isEmpty()
        val all = pictures + uris
        show(all.take(MediaPayload.MAX_ALBUM))
        if (alone) caption.replaceText(text) else if (text.isNotBlank()) caption.putInFront(text)
        PhotoShrinker.releasePicked(all.drop(MediaPayload.MAX_ALBUM))
        return true
    }

    private fun startCaption() = caption.replaceText(composer.text.toString().trim())

    private fun show(list: List<Uri>) {
        if (uris.isEmpty() && list.isNotEmpty()) startCaption()
        uris = list
        saved[KEY] = ArrayList(list.map { it.toString() })
    }

    private fun sayLimit() =
        say(context.resources.getQuantityString(R.plurals.chat_photos_limit, MediaPayload.MAX_ALBUM, MediaPayload.MAX_ALBUM))

    /** A toast: the preview covers the chat's own messages. */
    fun say(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val KEY = "picked_pictures"
    }
}
