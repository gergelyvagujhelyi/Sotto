package com.sotto.app.data.local.dao

import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Messages deleted because their time ran out, or because the history limit took them: what
 * that does to the unread counts, by the DAO's own SQL and its own sweep on a real database.
 *
 * A received message is 'DELIVERED' until it is read, and 'SEEN' from then on (one read while its
 * read receipt couldn't go out is 'SEEN' with the receipt owed). One that came as its chat was
 * being closed wasn't counted, and may not have been marked seen: "not counted" below is such a
 * row. Up to 0.7.52 a message read without a connection stayed 'DELIVERED' too.
 */
class SweepSqlTest {
    private val db = ScratchDb()
    private val dao = SqlMessageDao(db)
    private val chats = SqlConversationDao(db)
    private val groups = SqlGroupDao(db)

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

    /** A received message read while its read receipt couldn't go out: seen, the receipt owed. */
    private fun readOffline(text: String, chat: String, at: Long = 10, expiresAt: Long? = null) = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to "astrid", "recipientId" to "me",
        "plaintext" to text, "state" to "SEEN", "timestamp" to at, "expiresAt" to expiresAt, "isOutgoing" to 0, "receiptOwed" to 1,
    )

    private fun sent(text: String, chat: String, at: Long = 10, expiresAt: Long? = null) = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to "me", "recipientId" to "astrid",
        "plaintext" to text, "state" to "DELIVERED", "timestamp" to at, "expiresAt" to expiresAt, "isOutgoing" to 1,
    )

    private fun unreadOf(table: String, id: String) = db.query("SELECT unreadCount FROM $table WHERE id = :id", "id" to id).single().single()

    /** The chat list's line for [chat]: [text], at the time [at] (the message's own time, if it names one). */
    private fun line(chat: String, text: String, at: Long) =
        db.run("UPDATE conversations SET lastMessagePreview = :text, lastMessageTimestamp = :at WHERE id = :id", "text" to text, "at" to at, "id" to chat)

    private fun lineOf(chat: String) = db.query("SELECT lastMessagePreview FROM conversations WHERE id = :id", "id" to chat).single().single()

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
    fun `messages that weren't counted go without a count changing or a chat being named`() = runTest {
        // Nothing unread: both came while the chat was open.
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
        received("Läst", "c1", expiresAt = 100) // not counted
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
    fun `a group's count that is higher than the messages there are for it is put right`() = runTest {
        // As versions before this one left it: an unread message disappeared and stayed in the count.
        group("g1", unread = 3)
        received("Oläst", "g1")
        received("Sedd", "g1", state = "SEEN")
        sent("Mitt", "g1")
        group("tom", unread = 1)

        assertEquals(setOf("g1", "tom"), groups.lowerCountsLeftTooHigh().toSet())

        assertEquals(1L, unreadOf("groups", "g1"))
        assertEquals(0L, unreadOf("groups", "tom"))
    }

    @Test
    fun `a group's count that isn't too high is left as it is, and no chat's is touched`() = runTest {
        // The second message came while the group was open: one unread, two not marked seen.
        group("g1", unread = 1)
        received("Ett", "g1")
        received("Två", "g1")
        // A chat's count is the other statement's.
        chat("ny", unread = 1)

        // None named, and so no notification touched.
        assertEquals(emptyList<String>(), groups.lowerCountsLeftTooHigh())

        assertEquals(1L, unreadOf("groups", "g1"))
        assertEquals(1L, unreadOf("conversations", "ny"))
    }

    @Test
    fun `a chat's count that is higher than the messages there are for it is put right, a request's too`() = runTest {
        // An unread message disappeared under a version before 0.7.49 and stayed in the count.
        chat("c1", unread = 2)
        received("Oläst", "c1")
        received("Sedd", "c1", state = "SEEN")
        sent("Mitt", "c1")
        chat("tom", unread = 1)
        // A request from before 0.7.49 counted its "Wants to connect", which is no message.
        db.insert("conversations", "id" to "ny", "contactId" to "contact of ny", "unreadCount" to 2, "isApproved" to 0)
        received("Hej", "ny")

        assertEquals(setOf("c1", "tom", "ny"), chats.lowerCountsLeftTooHigh().toSet())

        assertEquals(1L, unreadOf("conversations", "c1"))
        assertEquals(0L, unreadOf("conversations", "tom"))
        assertEquals(1L, unreadOf("conversations", "ny"))
    }

    @Test
    fun `a count left too high is put right where messages read without a connection wait for their receipt`() = runTest {
        // Up to 0.7.52 these weren't marked seen until their receipt went out, and the count stayed
        // one too high with them (#113).
        chat("c1", unread = 2)
        readOffline("Läst", "c1")
        received("Oläst", "c1")
        group("g1", unread = 1)
        readOffline("Läst", "g1")

        assertEquals(listOf("c1"), chats.lowerCountsLeftTooHigh())
        assertEquals(listOf("g1"), groups.lowerCountsLeftTooHigh())

        assertEquals(1L, unreadOf("conversations", "c1"))
        assertEquals(0L, unreadOf("groups", "g1"))
    }

    @Test
    fun `a message read without a connection goes without a count changing`() = runTest {
        chat("c1", unread = 1)
        readOffline("Läst", "c1", expiresAt = 100)
        received("Oläst", "c1", expiresAt = 900)

        assertEquals(Swept(deleted = 1, lostUnread = emptyList()), dao.sweepExpired(now = 500))

        assertEquals(1L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `a chat's count that isn't too high is left as it is`() = runTest {
        // The second message came while the chat was open: one unread, two not marked seen.
        chat("c1", unread = 1)
        received("Ett", "c1")
        received("Två", "c1")
        chat("noll", unread = 0)
        group("g1", unread = 5)

        // None named, and so no notification touched.
        assertEquals(emptyList<String>(), chats.lowerCountsLeftTooHigh())

        assertEquals(1L, unreadOf("conversations", "c1"))
        assertEquals(5L, unreadOf("groups", "g1"))
    }

    /** The receive path counting a message it has stored: [UPDATE_PREVIEW_SQL] (or a group's) with one more unread. */
    private fun counted(table: String, id: String, text: String) = if (table == "groups") {
        db.run(UPDATE_GROUP_PREVIEW_SQL, "id" to id, "preview" to text, "timestamp" to 10, "unreadDelta" to 1)
    } else {
        db.run(UPDATE_PREVIEW_SQL, "conversationId" to id, "preview" to text, "timestamp" to 10, "unreadDelta" to 1)
    }

    @Test
    fun `a message stored as another one's time runs out is counted once`() = runTest {
        chat("c1", unread = 1)
        received("Borta", "c1", expiresAt = 100) // the unread one, its time up
        received("Ny", "c1", expiresAt = 900) // just stored; the receive path counts it a moment later

        // A sweep in between takes "Ny" for the chat's one unread message, and "Borta" goes
        // without the count going down (#115).
        assertEquals(Swept(deleted = 1, lostUnread = emptyList()), dao.sweepExpired(now = 500))
        counted("conversations", "c1", "Ny")

        // One unread message: "Ny". The count no longer goes to two until the next sweep.
        assertEquals(1L, unreadOf("conversations", "c1"))
        assertEquals(emptyList<String>(), chats.lowerCountsLeftTooHigh())
    }

    @Test
    fun `a group's message stored as another one's time runs out is counted once`() = runTest {
        group("g1", unread = 1)
        received("Borta", "g1", expiresAt = 100)
        received("Ny", "g1", expiresAt = 900)

        assertEquals(Swept(deleted = 1, lostUnread = emptyList()), dao.sweepExpired(now = 500))
        counted("groups", "g1", "Ny")

        assertEquals(1L, unreadOf("groups", "g1"))
        assertEquals(emptyList<String>(), groups.lowerCountsLeftTooHigh())
    }

    @Test
    fun `a message stored and taken by the history limit before it was counted isn't counted`() = runTest {
        // Held on the relay for longer than the history limit keeps messages: gone at the next sweep.
        chat("c1", unread = 0)
        received("Gammalt", "c1", at = 10)

        assertEquals(Swept(deleted = 1, lostUnread = emptyList()), dao.sweepOlderThan(beforeTimestamp = 500))
        counted("conversations", "c1", "Gammalt")

        assertEquals(0L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `a message is counted as before when nothing went in between`() = runTest {
        // Not marked seen, and not in the count. Two messages not marked
        // seen and none counted: there is room for the new one.
        chat("c1", unread = 0)
        received("Läst", "c1")
        received("Ny", "c1")
        counted("conversations", "c1", "Ny")
        assertEquals(1L, unreadOf("conversations", "c1"))

        // A count left too high isn't lowered here: that is the sweep's to do, with the notification.
        chat("c2", unread = 3)
        received("Ett", "c2")
        counted("conversations", "c2", "Ett")
        assertEquals(3L, unreadOf("conversations", "c2"))
    }

    @Test
    fun `a line that counts nothing leaves the count as it is`() = runTest {
        chat("c1", unread = 2)
        received("Ett", "c1")
        db.run(UPDATE_PREVIEW_SQL, "conversationId" to "c1", "preview" to "Mitt", "timestamp" to 20, "unreadDelta" to 0)
        assertEquals(2L, unreadOf("conversations", "c1"))
        assertEquals(listOf("Mitt", 20L), db.query("SELECT lastMessagePreview, lastMessageTimestamp FROM conversations WHERE id = 'c1'").single())
    }

    @Test
    fun `a chat whose line was a message that disappeared loses the line, and a line that names no message stays`() = runTest {
        chat("c1", unread = 0)
        received("Borta", "c1", at = 10, expiresAt = 100)
        line("c1", "Borta", at = 10)
        // Older than its line, which stays.
        chat("c2", unread = 0)
        received("Gammalt", "c2", at = 10, expiresAt = 100)
        received("Nytt", "c2", at = 20)
        line("c2", "Nytt", at = 20)
        // A request, and a chat accepted with nothing written in it yet: lines that name no message.
        db.insert("conversations", "id" to "ny", "contactId" to "contact of ny", "isApproved" to 0)
        line("ny", "Wants to connect", at = 30)
        chat("tyst", unread = 0)
        line("tyst", "Wants to connect", at = 40)

        dao.sweepExpired(now = 500)

        assertEquals(null, lineOf("c1"))
        assertEquals("Nytt", lineOf("c2"))
        assertEquals("Wants to connect", lineOf("ny"))
        assertEquals("Wants to connect", lineOf("tyst"))
    }

    @Test
    fun `the history limit takes the line of a chat whose last message it took, and no other`() = runTest {
        chat("c1", unread = 0)
        received("Gammalt", "c1", at = 10)
        line("c1", "Gammalt", at = 10)
        chat("tyst", unread = 0)
        line("tyst", "Wants to connect", at = 20)

        dao.sweepOlderThan(beforeTimestamp = 500)

        assertEquals(null, lineOf("c1"))
        assertEquals("Wants to connect", lineOf("tyst"))
    }

    @Test
    fun `the history limit takes unread messages off the count by their age`() = runTest {
        chat("c1", unread = 2)
        received("Läst, gammalt", "c1", at = 10) // not counted
        received("Oläst, gammalt", "c1", at = 20)
        received("Oläst, nytt", "c1", at = 900)
        group("g1", unread = 1)
        received("Gammalt i gruppen", "g1", at = 30)
        chat("c2", unread = 0)
        received("Läst", "c2", at = 40) // not counted

        assertEquals(Swept(deleted = 4, lostUnread = listOf("c1", "g1")), dao.sweepOlderThan(beforeTimestamp = 500))

        assertEquals(listOf("Oläst, nytt"), left("c1"))
        assertEquals(1L, unreadOf("conversations", "c1"))
        assertEquals(0L, unreadOf("groups", "g1"))
        assertEquals(0L, unreadOf("conversations", "c2"))
    }
}
