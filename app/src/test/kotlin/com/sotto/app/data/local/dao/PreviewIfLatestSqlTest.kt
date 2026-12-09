package com.sotto.app.data.local.dao

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** A chat's line for something told of late (a missed call, #126), by the DAO's own SQL on a real database. */
class PreviewIfLatestSqlTest {
    private val db = ScratchDb()

    @After
    fun close() = db.close()

    private fun chat(id: String, preview: String?, at: Long?) = db.insert(
        "conversations", "id" to id, "contactId" to "contact of $id", "lastMessagePreview" to preview,
        "lastMessageTimestamp" to at, "unreadCount" to 2, "isApproved" to 1,
    )

    private fun update(id: String, at: Long) =
        db.run(UPDATE_PREVIEW_IF_LATEST_SQL, "conversationId" to id, "preview" to "Missed call", "timestamp" to at)

    private fun line(id: String) =
        db.query("SELECT lastMessagePreview, lastMessageTimestamp, unreadCount FROM conversations WHERE id = :id", "id" to id).single()

    @Test
    fun `it becomes the line of a chat whose last message is older`() {
        chat("c1", "Hej", 1_000)
        update("c1", 2_000)
        assertEquals(listOf("Missed call", 2_000L, 2L), line("c1"))
    }

    @Test
    fun `it becomes the line of a chat with nothing in it yet`() {
        chat("c1", null, null)
        update("c1", 2_000)
        assertEquals(listOf("Missed call", 2_000L, 2L), line("c1"))
    }

    @Test
    fun `a newer message keeps its line`() {
        chat("c1", "Ring me back", 3_000)
        update("c1", 2_000)
        assertEquals(listOf("Ring me back", 3_000L, 2L), line("c1"))
    }

    @Test
    fun `it fills a line the sweep emptied, whatever time that line had`() {
        // A disappearing message at 3 000 was the line; the sweep deleted it, emptied the line and kept its time.
        chat("c1", null, 3_000)
        update("c1", 2_000)
        assertEquals(listOf("Missed call", 2_000L, 2L), line("c1"))
    }
}
