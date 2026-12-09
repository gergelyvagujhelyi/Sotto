package com.sotto.app.data.local.dao

import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Messages deleted because their time ran out, or because the history limit took them: what
 * that does to the unread counts, by the DAO's own SQL and its own sweep on a real database.
 *
 * A received message stays 'DELIVERED' until its read receipt has gone out, so one that was read
 * without a connection is still 'DELIVERED': "read without a connection" below is such a row.
 */
class SweepSqlTest {
    private val db = ScratchDb()
    private val dao = SqlMessageDao(db)

    @After
    fun close() = db.close()

    private fun chat(id: String, unread: Int) =
        db.insert("conversations", "id" to id, "contactId" to "contact of $id", "unreadCount" to unread, "isApproved" to 1)

    private fun group(id: String, unread: Int) = db.insert("groups", "id" to id, "unreadCount" to unread)

    /** A received message, stored now (after every earlier one). */
    private fun received(text: String, chat: String, at: Long = 10, expiresAt: Long? = null, state: String = "DELIVERED") = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to "astrid", "recipientId" to "me",
        "plaintext" to text, "state" to state, "timestamp" to at, "expiresAt" to expiresAt, "isOutgoing" to 0,
    )

    private fun sent(text: String, chat: String, at: Long = 10, expiresAt: Long? = null) = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to "me", "recipientId" to "astrid",
        "plaintext" to text, "state" to "DELIVERED", "timestamp" to at, "expiresAt" to expiresAt, "isOutgoing" to 1,
    )

    private fun unreadOf(table: String, id: String) = db.query("SELECT unreadCount FROM $table WHERE id = :id", "id" to id).single().single()

    private fun left(chat: String) = db.query("SELECT plaintext FROM messages WHERE conversationId = :chat ORDER BY rowid", "chat" to chat).map { it[0] }

    @Test
    fun `an unread message whose time ran out goes, and its chat counts one fewer`() = runTest {
        chat("c1", unread = 2)
        received("Borta", "c1", expiresAt = 100)
        received("Kvar", "c1", expiresAt = 900)

        assertEquals(Swept(deleted = 1, lostUnread = listOf("c1")), dao.sweepExpired(now = 500))

        assertEquals(listOf("Kvar"), left("c1"))
        assertEquals(1L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `messages read without a connection go without a count changing or a chat being named`() = runTest {
        // Nothing unread: both were read, and wait for their receipt.
        chat("c1", unread = 0)
        received("Ett", "c1", expiresAt = 100)
        received("Två", "c1", expiresAt = 100)
        // One unread, which stays; the one read before it goes.
        chat("c2", unread = 1)
        received("Läst", "c2", expiresAt = 100)
        received("Oläst", "c2", expiresAt = 900)

        assertEquals(Swept(deleted = 3, lostUnread = emptyList()), dao.sweepExpired(now = 500))

        assertEquals(0L, unreadOf("conversations", "c1"))
        assertEquals(1L, unreadOf("conversations", "c2"))
    }

    @Test
    fun `only the unread ones among the messages that go come off the count`() = runTest {
        chat("c1", unread = 2)
        received("Läst", "c1", expiresAt = 100) // read without a connection
        received("Oläst, borta", "c1", expiresAt = 100)
        received("Oläst, kvar", "c1", expiresAt = 900)

        assertEquals(Swept(deleted = 2, lostUnread = listOf("c1")), dao.sweepExpired(now = 500))

        assertEquals(1L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `a new contact's request keeps the one it counts for wanting to connect`() = runTest {
        // "Wants to connect" has been counted, and is no message; their first message was, too.
        chat("c1", unread = 2)
        received("Hej", "c1", expiresAt = 100)

        assertEquals(Swept(deleted = 1, lostUnread = listOf("c1")), dao.sweepExpired(now = 500))

        assertEquals(1L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `a group's unread messages come off the group's count`() = runTest {
        group("g1", unread = 2)
        received("Ett", "g1", expiresAt = 100)
        received("Två", "g1", expiresAt = 100)
        chat("c1", unread = 1)
        received("Kvar", "c1", expiresAt = 900)

        assertEquals(Swept(deleted = 2, lostUnread = listOf("g1")), dao.sweepExpired(now = 500))

        assertEquals(0L, unreadOf("groups", "g1"))
        assertEquals(1L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `seen messages and the user's own go without a count changing`() = runTest {
        chat("c1", unread = 1)
        received("Läst", "c1", expiresAt = 100, state = "SEEN")
        sent("Mitt", "c1", expiresAt = 100)
        received("Oläst", "c1", expiresAt = 900)

        assertEquals(Swept(deleted = 2, lostUnread = emptyList()), dao.sweepExpired(now = 500))

        assertEquals(listOf("Oläst"), left("c1"))
        assertEquals(1L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `a sweep with nothing due changes nothing`() = runTest {
        chat("c1", unread = 1)
        received("Kvar", "c1", expiresAt = 900)
        received("Utan tid", "c1")

        assertEquals(Swept(deleted = 0, lostUnread = emptyList()), dao.sweepExpired(now = 500))

        assertEquals(listOf("Kvar", "Utan tid"), left("c1"))
        assertEquals(1L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `the history limit takes unread messages off the count by their age`() = runTest {
        chat("c1", unread = 2)
        received("Läst, gammalt", "c1", at = 10) // read without a connection
        received("Oläst, gammalt", "c1", at = 20)
        received("Oläst, nytt", "c1", at = 900)
        group("g1", unread = 1)
        received("Gammalt i gruppen", "g1", at = 30)
        chat("c2", unread = 0)
        received("Läst", "c2", at = 40) // read without a connection

        assertEquals(Swept(deleted = 4, lostUnread = listOf("c1", "g1")), dao.sweepOlderThan(beforeTimestamp = 500))

        assertEquals(listOf("Oläst, nytt"), left("c1"))
        assertEquals(1L, unreadOf("conversations", "c1"))
        assertEquals(0L, unreadOf("groups", "g1"))
        assertEquals(0L, unreadOf("conversations", "c2"))
    }
}

/** [MessageDao]'s sweeps on a [ScratchDb]: each query here runs the DAO's own SQL, and the sweeps are the DAO's own. */
private class SqlMessageDao(private val db: ScratchDb, rest: MessageDao = mockk()) : MessageDao by rest {
    private fun count(sql: String, vararg args: Pair<String, Any?>) = (db.query(sql, *args).single().single() as Long).toInt()

    override suspend fun chatsCountingUnread() =
        db.query(CHATS_COUNTING_UNREAD_SQL).map { UnreadCount(it[0] as String, (it[1] as Long).toInt()) }
    override suspend fun unreadExpiredIn(chatId: String, unread: Int, now: Long) =
        count(UNREAD_EXPIRED_SQL, "chatId" to chatId, "unread" to unread, "now" to now)
    override suspend fun unreadOlderThanIn(chatId: String, unread: Int, beforeTimestamp: Long) =
        count(UNREAD_OLDER_THAN_SQL, "chatId" to chatId, "unread" to unread, "beforeTimestamp" to beforeTimestamp)
    override suspend fun lowerChatUnread(conversationId: String, by: Int) { db.run(LOWER_UNREAD_SQL, "conversationId" to conversationId, "by" to by) }
    override suspend fun lowerGroupUnread(id: String, by: Int) { db.run(LOWER_GROUP_UNREAD_SQL, "id" to id, "by" to by) }
    override suspend fun deleteExpired(now: Long) = db.run(DELETE_EXPIRED_SQL, "now" to now)
    override suspend fun deleteAllOlderThan(beforeTimestamp: Long) = db.run(DELETE_ALL_OLDER_THAN_SQL, "beforeTimestamp" to beforeTimestamp)

    // The interface's own bodies, not the delegate's.
    override suspend fun sweepExpired(now: Long) = super.sweepExpired(now)
    override suspend fun sweepOlderThan(beforeTimestamp: Long) = super.sweepOlderThan(beforeTimestamp)
}
