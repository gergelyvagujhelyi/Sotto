package com.sotto.app.ui.chat

import com.sotto.app.domain.model.MediaKind
import com.sotto.app.domain.model.Message
import com.sotto.app.domain.model.MessageMedia
import com.sotto.app.domain.model.MessageState
import com.sotto.app.ui.components.DateFormats
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ChatRowsTest {
    private val dates = DateFormats(
        today = "Today", yesterday = "Yesterday", locale = Locale.ENGLISH,
        weekday = "EEEE", dayThisYear = "EEE, d MMM", dayOtherYear = "d MMM yyyy",
        listThisYear = "dd MMM", listOtherYear = "dd/MM/yyyy",
    )
    private val start = Instant.parse("2026-06-19T10:00:00Z")
    private val album = "0123456789abcdef0123456789abcdef"

    private fun msg(
        id: String,
        second: Int,
        text: String = "",
        album: String? = null,
        index: Int = 0,
        from: String = "me",
        state: MessageState = MessageState.SENT,
    ): Message {
        val unsent = state.isUnsent
        return Message(
            id = id, conversationId = "c", senderId = from, recipientId = "you", plaintext = if (unsent) "" else text,
            state = state, timestamp = Instant.fromEpochMilliseconds(start.toEpochMilliseconds() + second * 1_000L),
            isOutgoing = from == "me",
            media = if (unsent) null else MessageMedia(MediaKind.PHOTO, "image/jpeg", album = album, albumIndex = index),
            album = album,
        )
    }

    private fun entries(messages: List<Message>) =
        buildChatRows(messages, showEncryptionNotice = false, today = LocalDate(2026, 6, 19), dates = dates)
            .filterIsInstance<ChatRow.Entry>()

    @Test
    fun `an album's photos are one row in album order, where the latest arrived`() {
        // An HD album: photo 2's upload finished first, and a message came between the photos.
        val rows = entries(
            listOf(
                msg("p2", 1, album = album, index = 2),
                msg("t", 2, text = "Hej!", from = "you").copy(media = null),
                msg("p0", 3, text = "Midsommar", album = album, index = 0),
                msg("p1", 4, album = album, index = 1),
            ),
        )
        // The album's row comes after the message, with its last photo.
        assertEquals(listOf("t", "p0"), rows.map { it.message.id })
        assertEquals(listOf("p0", "p1", "p2"), rows[1].album.map { it.id })
        assertEquals("Midsommar", rows[1].message.plaintext)
        assertTrue(rows[1].holds("p2") && rows[1].holds("p0") && !rows[1].holds("t"))
        // One key while its photos arrive, whichever came first.
        assertEquals(rows[1].key, entries(listOf(msg("p2", 1, album = album, index = 2), msg("p0", 3, album = album, index = 0)))[0].key)
    }

    @Test
    fun `a photo on its own, another sender's photos and an unsent album are rows of their own`() {
        val rows = entries(
            listOf(
                msg("solo", 0),
                msg("a0", 1, album = album, index = 0),
                msg("a1", 2, album = album, index = 1),
                // The same album id from someone else isn't ours.
                msg("b0", 3, album = album, index = 0, from = "you"),
                msg("b1", 4, album = album, index = 1, from = "you"),
                msg("u0", 5, album = "f".repeat(32), state = MessageState.UNSENT),
                msg("u1", 6, album = "f".repeat(32), state = MessageState.UNSENT),
            ),
        )
        assertEquals(listOf("solo", "a0", "b0", "u0"), rows.map { it.message.id })
        assertEquals(emptyList<Message>(), rows[0].album)
        assertEquals(listOf("a0", "a1"), rows[1].album.map { it.id })
        assertEquals(listOf("b0", "b1"), rows[2].album.map { it.id })
        assertEquals(listOf("u0", "u1"), rows[3].album.map { it.id })
    }

    @Test
    fun `a photo unsent from an album leaves the rest as the album`() {
        val rows = entries(
            listOf(
                msg("a0", 1, album = album, index = 0),
                msg("a1", 2, album = album, index = 1, state = MessageState.UNSENT),
                msg("a2", 3, album = album, index = 2),
            ),
        )
        assertEquals(listOf("a1", "a0"), rows.map { it.message.id })
        assertEquals(listOf("a0", "a2"), rows[1].album.map { it.id })
        // One unsent photo alone is an ordinary "unsent a message" row.
        assertEquals(emptyList<Message>(), rows[0].album)
    }

    @Test
    fun `an album shows at most ten photos, the rest on their own`() {
        val photos = (0 until 12).map { msg("p$it", it, album = album, index = it.coerceAtMost(9)) }
        val rows = entries(photos)
        val albumRow = rows.single { it.album.isNotEmpty() }
        assertEquals(10, albumRow.album.size)
        assertEquals(3, rows.size)
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
    }
}
