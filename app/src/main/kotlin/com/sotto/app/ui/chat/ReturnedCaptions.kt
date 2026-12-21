package com.sotto.app.ui.chat

import androidx.compose.foundation.text.input.TextFieldState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Captions a photo send gave back (no photo took them), app-wide by chat, until that chat's
 * message field takes them (#191). Only in memory. A wipe invalidates captions from sends
 * already in progress, so they cannot be restored after the wipe.
 */
object ReturnedCaptions {
    private val lock = Any()
    private var currentGeneration = 0L
    private val _held = MutableStateFlow<Map<String, String>>(emptyMap())
    val held: StateFlow<Map<String, String>> = _held

    /** The generation captured when a photo send starts. */
    fun generation(): Long = synchronized(lock) { currentGeneration }

    /** Return [caption] to [key], unless a wipe happened since this send started. */
    fun giveBack(key: String, caption: String, generation: Long) {
        if (caption.isEmpty()) return
        synchronized(lock) {
            if (generation != currentGeneration) return@synchronized
            val previous = _held.value[key]
            val returned = if (previous == null) caption else caption + 10.toChar() + previous
            _held.value = _held.value + (key to returned)
        }
    }

    /** Take and remove the caption held for [key], if any. */
    fun take(key: String): String? = synchronized(lock) {
        val map = _held.value
        val caption = map[key]
        if (caption != null) _held.value = map - key
        caption
    }

    /** Clear held captions and invalidate any send that started before this wipe. */
    fun clear() {
        synchronized(lock) {
            currentGeneration++
            _held.value = emptyMap()
        }
    }
}

/**
 * Puts captions returned to [key] in front of this field's text; runs until cancelled. A caption that
 * starts with the field's text replaces it instead, so it doesn't show twice: the preview's caption
 * starts as the field's text, and Android can save the field before a send takes the text out of it.
 * Only at the start: words typed since ("ok" while "Look at this" was being sent) stay.
 */
internal suspend fun TextFieldState.takeReturnedCaptions(key: String) {
    ReturnedCaptions.held.collect { map ->
        if (key in map) {
            ReturnedCaptions.take(key)?.let { returned ->
                val typed = text.toString().trim()
                if (typed.isNotEmpty() && returned.startsWith(typed)) replaceText(returned) else putInFront(returned)
            }
        }
    }
}
