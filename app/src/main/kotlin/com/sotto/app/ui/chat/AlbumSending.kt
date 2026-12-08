package com.sotto.app.ui.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * The albums whose photos are still being read and handed over, app-wide: the sending outlives
 * the chat screen that started it (the user may leave and come back). An album can't be unsent
 * while it's here: a photo not handed over yet would still go out afterwards.
 */
object AlbumSends {
    private val _inFlight = MutableStateFlow<Set<String>>(emptySet())
    val inFlight: StateFlow<Set<String>> = _inFlight

    fun start(album: String) = _inFlight.update { it + album }
    fun end(album: String) = _inFlight.update { it - album }
}
