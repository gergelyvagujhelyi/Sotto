package com.sotto.app.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.SavedStateHandleSaveableApi
import androidx.lifecycle.viewmodel.compose.saveable

/** What a chat's composer holds, kept under [key] when Android ends the app in the background. */
@OptIn(SavedStateHandleSaveableApi::class)
internal fun SavedStateHandle.composerState(key: String): TextFieldState =
    saveable(key, saver = DraftSaver) { TextFieldState() }

/**
 * The text and the cursor. Compose's own saver also keeps what was typed and deleted, for undo: a
 * few long pastes of it can be more than Android lets an app save, and the app would crash.
 */
private val DraftSaver = listSaver<TextFieldState, Any>(
    save = { listOf(it.text.toString(), it.selection.start, it.selection.end) },
    restore = { (text, start, end) -> TextFieldState(text as String, TextRange(start as Int, end as Int)) },
)

/**
 * Text taken out of the [composer] to go as a photo's caption. Until a photo has it, it is kept
 * under [key]: it comes back when none does, also after Android ended the app in between.
 */
internal class TextInFlight(private val saved: SavedStateHandle, private val key: String, private val composer: TextFieldState) {
    private val texts get() = saved.get<ArrayList<String>>(key).orEmpty()

    init {
        texts.asReversed().forEach(::putBack)
        saved[key] = ArrayList<String>()
    }

    fun take(text: String) {
        saved[key] = ArrayList(texts + text)
        composer.replaceText("")
    }

    /** [text] went with a photo. */
    fun arrived(text: String) {
        saved[key] = ArrayList(texts - text)
    }

    /** No photo took [text] along: it goes in front of what was typed meanwhile. */
    fun failed(text: String) {
        arrived(text)
        putBack(text)
    }

    private fun putBack(text: String) {
        val since = composer.text.toString()
        composer.replaceText(if (since.isBlank()) text else "$text\n$since")
    }
}

/** Puts [text] in place of what was typed. No undo brings back a message that was sent. */
@OptIn(ExperimentalFoundationApi::class)
internal fun TextFieldState.replaceText(text: String) {
    setTextAndPlaceCursorAtEnd(text)
    undoState.clearHistory()
}
