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
internal val DraftSaver = listSaver<TextFieldState, Any>(
    save = { listOf(it.text.toString(), it.selection.start, it.selection.end) },
    restore = { (text, start, end) -> TextFieldState(text as String, TextRange(start as Int, end as Int)) },
)

/** Puts [text], taken out before, back: in front of what was typed meanwhile. */
internal fun TextFieldState.putBack(text: String) {
    val since = this.text.toString()
    replaceText(if (since.isBlank()) text else "$text\n$since")
}

/** Puts [text] in place of what was typed. No undo brings back a message that was sent. */
@OptIn(ExperimentalFoundationApi::class)
internal fun TextFieldState.replaceText(text: String) {
    setTextAndPlaceCursorAtEnd(text)
    undoState.clearHistory()
}
