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
    /** The message-field text each held caption's send took out of the field, by chat. */
    private var tookDrafts = emptyMap<String, Set<String>>()

    /** A held caption, and the field texts its sends took (see [giveBack]). */
    data class Returned(val caption: String, val tookDrafts: Set<String>)

    /** The generation captured when a photo send starts. */
    fun generation(): Long = synchronized(lock) { currentGeneration }

    /**
     * Return [caption] to [key], unless a wipe happened since this send started. [tookDraft] is the
     * message-field text the send took into the caption ("" if none): a field Android saved with
     * exactly that text gets the caption in its place rather than in front of it.
     */
    fun giveBack(key: String, caption: String, generation: Long, tookDraft: String = "") {
        if (caption.isEmpty()) return
        synchronized(lock) {
            if (generation != currentGeneration) return@synchronized
            val previous = _held.value[key]
            val returned = if (previous == null) caption else caption + 10.toChar() + previous
            if (tookDraft.isNotEmpty()) tookDrafts = tookDrafts + (key to (tookDrafts[key].orEmpty() + tookDraft))
            _held.value = _held.value + (key to returned)
        }
    }

    /** Take and remove the caption held for [key], if any. */
    fun take(key: String): String? = takeReturned(key)?.caption

    /** Take and remove what is held for [key], if anything. */
    fun takeReturned(key: String): Returned? = synchronized(lock) {
        val map = _held.value
        val caption = map[key] ?: return@synchronized null
        val took = tookDrafts[key].orEmpty()
        _held.value = map - key
        tookDrafts = tookDrafts - key
        Returned(caption, took)
    }

    /** Clear held captions and invalidate any send that started before this wipe. */
    fun clear() {
        synchronized(lock) {
            currentGeneration++
            tookDrafts = emptyMap()
            _held.value = emptyMap()
        }
    }
}

/**
 * Puts captions returned to [key] in front of this field's text; runs until cancelled. A field holding
 * exactly the text a send took into the caption gets the caption in its place, so it doesn't show
 * twice (Android can save the field before the send takes the text out of it). Anything else in the
 * field, such as words typed since, stays after the caption.
 */
internal suspend fun TextFieldState.takeReturnedCaptions(key: String) {
    ReturnedCaptions.held.collect { map ->
        if (key in map) {
            ReturnedCaptions.takeReturned(key)?.let { (returned, tookDrafts) ->
                val typed = text.toString().trim()
                if (typed.isNotEmpty() && typed in tookDrafts) replaceText(returned) else putInFront(returned)
            }
        }
    }
}

/**
 * The message field's [typed] text, if the photo preview's [caption] took it (it started with it): "" if
 * not. Taken means still there as whole words, so "Hej" is in "Titta! Hej" but "ok" isn't in "Look at this".
 */
internal fun tookDraft(typed: String, caption: String): String =
    if (typed.isNotEmpty() && Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(typed) + "(?![\\p{L}\\p{N}])").containsMatchIn(caption)) typed else ""
