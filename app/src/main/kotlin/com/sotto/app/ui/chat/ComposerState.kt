package com.sotto.app.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.SavedStateHandleSaveableApi
import androidx.lifecycle.viewmodel.compose.saveable

/** What a chat's composer holds, kept under [key] when Android ends the app in the background. */
@OptIn(SavedStateHandleSaveableApi::class)
internal fun SavedStateHandle.composerState(key: String): TextFieldState =
    saveable(key, saver = TextFieldState.Saver) { TextFieldState() }

/** Puts [text] in place of what was typed. No undo brings back a message that was sent. */
@OptIn(ExperimentalFoundationApi::class)
internal fun TextFieldState.replaceText(text: String) {
    setTextAndPlaceCursorAtEnd(text)
    undoState.clearHistory()
}
