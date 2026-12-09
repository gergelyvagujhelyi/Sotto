package com.sotto.app.data.local.dao

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a chat's notification lists and counts, by the DAO's own SQL on a real database.
 *
 * A received message stays 'DELIVERED' until its read receipt has gone out, so one that was read
 * without a connection is still 'DELIVERED': "read without a connection" below is such a row.
 */
class UnreadSqlTest {
    private val db = ScratchDb()

    @After
    fun close() = db.close()

    private fun chat(id: String, unread: Int) =
        db.insert("conversations", "id" to id, "contactId" to "contact of $id", "unreadCount" to unread, "isApproved" to 1)

    private fun group(id: String, unread: Int) = db.insert("groups", "id" to id, "unreadCount" to unread)

    /** A received message, stored now (after every earlier one), whatever time [at] the relay gave it. */
    private fun received(text: String, chat: String, at: Long, state: String = "DELIVERED", from: String = "astrid") = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to from, "recipientId" to "me",
        "plaintext" to text, "state" to state, "timestamp" to at, "isOutgoing" to 0,
    )

    private fun sent(text: String, chat: String, at: Long, state: String) = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to "me", "recipientId" to "astrid",
        "plaintext" to text, "state" to state, "timestamp" to at, "isOutgoing" to 1,
    )

    private fun listed(chat: String, limit: Int = 25) =
        db.query(UNSEEN_INCOMING_TEXTS_SQL, "conversationId" to chat, "limit" to limit).map { it[0] }

    private fun listedInGroup(group: String, limit: Int = 25) =
        db.query(UNSEEN_GROUP_TEXTS_SQL, "groupId" to group, "limit" to limit).map { "${it[0]}: ${it[1]}" }

    private fun toNotify(id: String) = db.query(UNREAD_TO_NOTIFY_SQL, "id" to id).single().single()

    private fun countsAsUnread(chat: String, text: String, unread: Int) =
        db.query(COUNTS_AS_UNREAD_SQL, "chatId" to chat, "messageId" to "$chat/$text", "unread" to unread).single().single() == 1L

    private fun unreadOf(table: String, id: String) = db.query("SELECT unreadCount FROM $table WHERE id = :id", "id" to id).single().single()

    @Test
    fun `a notification lists what came since the chat was opened, not what was read without a connection`() {
        chat("c1", unread = 1)
        received("Ett", "c1", at = 10) // read without a connection
        received("Två", "c1", at = 20) // read without a connection
        received("Tre", "c1", at = 30) // came after the chat was closed
        assertEquals(listOf("Tre"), listed("c1"))
        assertEquals(1L, toNotify("c1"))
    }

    @Test
    fun `the unread ones are the last to arrive, whatever time the relay gave them`() {
        chat("c1", unread = 1)
        received("Nyare", "c1", at = 30) // read without a connection
        received("Fördröjt", "c1", at = 20) // held back: here after it, with an earlier time
        assertEquals(listOf("Fördröjt"), listed("c1"))
    }

    @Test
    fun `the listed messages are in the order of their times`() {
        chat("c1", unread = 2)
        received("Sent", "c1", at = 30)
        received("Tidigt", "c1", at = 20)
        assertEquals(listOf("Tidigt", "Sent"), listed("c1"))
    }

    @Test
    fun `more unread messages than asked for gives the last of them`() {
        chat("c1", unread = 3)
        received("Ett", "c1", at = 10)
        received("Två", "c1", at = 20)
        received("Tre", "c1", at = 30)
        assertEquals(listOf("Två", "Tre"), listed("c1", limit = 2))
        assertEquals(3L, toNotify("c1"))
    }

    @Test
    fun `the user's own messages and messages marked seen are never listed`() {
        chat("c1", unread = 2)
        received("Läst", "c1", at = 10, state = "SEEN")
        sent("Mitt", "c1", at = 20, state = "DELIVERED")
        received("Oläst", "c1", at = 30)
        assertEquals(listOf("Oläst"), listed("c1"))
        assertEquals(1L, toNotify("c1"))
    }

    @Test
    fun `a chat that counts nothing as unread lists nothing`() {
        chat("c1", unread = 0)
        received("Ett", "c1", at = 10) // read without a connection
        assertEquals(emptyList<Any?>(), listed("c1"))
        assertEquals(0L, toNotify("c1"))
    }

    @Test
    fun `another chat's count and messages don't matter`() {
        chat("c1", unread = 1)
        chat("c2", unread = 5)
        received("Ett", "c1", at = 10)
        received("Annat", "c2", at = 20)
        assertEquals(listOf("Ett"), listed("c1"))
        assertEquals(1L, toNotify("c1"))
    }

    @Test
    fun `a group's notification lists what the group counts as unread, with who wrote it`() {
        group("g1", unread = 2)
        received("Ett", "g1", at = 10, from = "astrid") // read without a connection
        received("Två", "g1", at = 20, from = "bjorn")
        received("Tre", "g1", at = 30, from = "astrid")
        assertEquals(listOf("bjorn: Två", "astrid: Tre"), listedInGroup("g1"))
        assertEquals(2L, toNotify("g1"))
    }

    @Test
    fun `a group that counts nothing as unread lists nothing`() {
        group("g1", unread = 0)
        received("Ett", "g1", at = 10)
        assertEquals(emptyList<Any?>(), listedInGroup("g1"))
        assertEquals(0L, toNotify("g1"))
    }

    @Test
    fun `the number is never more than there are messages for it`() {
        // A new contact's "wants to connect" has been counted, and is no message.
        chat("c1", unread = 2)
        received("Hej", "c1", at = 10)
        assertEquals(1L, toNotify("c1"))
        assertEquals(listOf("Hej"), listed("c1"))
    }

    @Test
    fun `a message counts as unread when it is among the last to arrive that its chat counts`() {
        chat("c1", unread = 1)
        received("Ett", "c1", at = 30) // read without a connection
        received("Två", "c1", at = 20) // the unread one: the last to arrive, whatever its time
        assertTrue(countsAsUnread("c1", "Två", unread = 1))
        assertFalse(countsAsUnread("c1", "Ett", unread = 1))
        assertTrue(countsAsUnread("c1", "Ett", unread = 2))
        assertFalse(countsAsUnread("c1", "Två", unread = 0))
        assertFalse(countsAsUnread("c1", "Två", unread = -1))
    }

    @Test
    fun `a seen message, the user's own and another chat's never count as unread`() {
        chat("c1", unread = 3)
        received("Läst", "c1", at = 10, state = "SEEN")
        sent("Mitt", "c1", at = 20, state = "DELIVERED")
        received("Annat", "c2", at = 30)
        assertFalse(countsAsUnread("c1", "Läst", unread = 3))
        assertFalse(countsAsUnread("c1", "Mitt", unread = 3))
        assertFalse(countsAsUnread("c1", "Annat", unread = 3))
        assertFalse(countsAsUnread("c1", "Finns inte", unread = 3))
    }

    @Test
    fun `fewer unread messages, and never fewer than none`() {
        chat("c1", unread = 2)
        chat("c2", unread = 2)
        group("g1", unread = 3)
        db.run(LOWER_UNREAD_SQL, "conversationId" to "c1", "by" to 1)
        assertEquals(1L, unreadOf("conversations", "c1"))
        db.run(LOWER_UNREAD_SQL, "conversationId" to "c1", "by" to 5)
        assertEquals(0L, unreadOf("conversations", "c1"))
        assertEquals(2L, unreadOf("conversations", "c2"))
        db.run(LOWER_GROUP_UNREAD_SQL, "id" to "g1", "by" to 2)
        assertEquals(1L, unreadOf("groups", "g1"))
        db.run(LOWER_GROUP_UNREAD_SQL, "id" to "g1", "by" to 2)
        assertEquals(0L, unreadOf("groups", "g1"))
    }

    @Test
    fun `after the one unread message is unsent, nothing that was read is listed or counted in its place`() {
        chat("c1", unread = 1)
        received("Ett", "c1", at = 10) // read without a connection
        received("Två", "c1", at = 20) // read without a connection
        received("Tre", "c1", at = 30)
        // What the app does when the unsend comes: ask, empty the message, count one fewer.
        assertTrue(countsAsUnread("c1", "Tre", unread = 1))
        db.run("UPDATE messages SET state = 'UNSENT', plaintext = '' WHERE id = :id", "id" to "c1/Tre")
        db.run(LOWER_UNREAD_SQL, "conversationId" to "c1", "by" to 1)
        assertEquals(emptyList<Any?>(), listed("c1"))
        assertEquals(0L, toNotify("c1"))
        assertEquals(0L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `what is neither a chat nor a group counts nothing`() {
        received("Ett", "nowhere", at = 10)
        assertEquals(0L, toNotify("nowhere"))
        assertEquals(emptyList<Any?>(), listed("nowhere"))
        assertEquals(emptyList<Any?>(), listedInGroup("nowhere"))
    }
}
