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
 * Captions on their way out with a photo. Until a photo has one, it is kept under [key]: it goes
 * into the [composer] when none does, also after Android ended the app in between ([restore]).
 */
internal class CaptionsInFlight(private val saved: SavedStateHandle, private val key: String, private val composer: TextFieldState) {
    /** Each caption after the time its send started. */
    private var entries: List<Pair<Long, String>>
        get() = saved.get<ArrayList<String>>(key).orEmpty().map { it.substringBefore(' ').toLong() to it.substringAfter(' ') }
        set(value) {
            saved[key] = ArrayList(value.map { (started, caption) -> "$started $caption" })
        }

    /**
     * Those left from before Android ended the app go back, but not one [isStored] finds in the
     * chat: what was saved may be from before its photo went out.
     */
    suspend fun restore(isStored: suspend (caption: String, started: Long) -> Boolean) {
        for ((started, caption) in entries.asReversed()) {
            if (isStored(caption, started)) arrived(caption, started) else failed(caption, started)
        }
    }

    fun start(caption: String, started: Long) {
        entries = entries + (started to caption)
    }

    /** [caption] went with a photo. */
    fun arrived(caption: String, started: Long) {
        entries = entries - (started to caption)
    }

    /** No photo took [caption] along: it goes in front of what was typed meanwhile. */
    fun failed(caption: String, started: Long) {
        arrived(caption, started)
        val since = composer.text.toString()
        composer.replaceText(if (since.isBlank()) caption else "$caption\n$since")
    }
}

/** Puts [text] in place of what was typed. No undo brings back a message that was sent. */
@OptIn(ExperimentalFoundationApi::class)
internal fun TextFieldState.replaceText(text: String) {
    setTextAndPlaceCursorAtEnd(text)
    undoState.clearHistory()
}
