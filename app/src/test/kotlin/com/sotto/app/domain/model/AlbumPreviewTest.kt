package com.sotto.app.domain.model

import com.sotto.app.R
import com.sotto.app.ui.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Test

/** An album as one line of a chat list or notification. */
class AlbumPreviewTest {

    private data class Row(val id: String, val album: String? = null)

    private fun merged(vararg rows: Row) = mergeAlbums(rows.toList()) { it.album }.map { line -> line.map { it.id } }

    @Test
    fun `an album's photos are one line, where the last of them came`() {
        // An HD album's photos arrive as their uploads finish: with other messages between.
        assertEquals(
            listOf(listOf("t1"), listOf("t2"), listOf("a0", "a1", "a2"), listOf("t3")),
            merged(Row("a0", "A"), Row("t1"), Row("a1", "A"), Row("t2"), Row("a2", "A"), Row("t3")),
        )
    }

    @Test
    fun `two albums stay apart, and messages that aren't in one are lines of their own`() {
        assertEquals(
            listOf(listOf("t1"), listOf("a0", "a1"), listOf("b0", "b1"), listOf("p")),
            merged(Row("t1"), Row("a0", "A"), Row("b0", "B"), Row("a1", "A"), Row("b1", "B"), Row("p")),
        )
    }

    @Test
    fun `one photo of an album is a line of one`() {
        assertEquals(listOf(listOf("a0"), listOf("t1")), merged(Row("a0", "A"), Row("t1")))
    }

    @Test
    fun `an album's line holds at most MAX_ALBUM photos, and more are lines of their own`() {
        val rows = (0 until MediaPayload.MAX_ALBUM + 2).map { Row("a$it", "A") }.toTypedArray()
        assertEquals(
            listOf((0 until MediaPayload.MAX_ALBUM).map { "a$it" }, listOf("a10"), listOf("a11")),
            merged(*rows),
        )
    }

    @Test
    fun `the line counts the photos and carries the caption`() {
        val label = UiText.plural(R.plurals.chat_media_photos, 5)
        assertEquals(label, albumPreviewUiText(5, ""))
        assertEquals(label, albumPreviewUiText(5, "  "))
        assertEquals(UiText.res(R.string.chat_media_with_caption, label, "Sjön"), albumPreviewUiText(5, " Sjön "))
    }
}
