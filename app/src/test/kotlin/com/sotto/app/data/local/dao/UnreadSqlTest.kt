package com.sotto.app.data.local.dao

import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a chat's notification lists and counts, by the DAO's own SQL on a real database.
 *
 * A received message is 'DELIVERED' until it is read, and 'SEEN' from then on (one read while its
 * read receipt couldn't go out is 'SEEN' with the receipt owed). One that came as its chat was
 * being closed wasn't counted, and may not have been marked seen: "not counted" below is such a
 * row. Up to 0.7.52 a message read without a connection stayed 'DELIVERED' too.
 */
class UnreadSqlTest {
    private val db = ScratchDb()
    private val dao = SqlMessageDao(db)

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

    /** A received message read while its read receipt couldn't go out: seen, the receipt owed. */
    private fun readOffline(text: String, chat: String, at: Long) = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to "astrid", "recipientId" to "me",
        "plaintext" to text, "state" to "SEEN", "timestamp" to at, "isOutgoing" to 0, "receiptOwed" to 1,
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

    private fun countsAsUnread(chat: String, text: String) =
        db.query(COUNTS_AS_UNREAD_SQL, "chatId" to chat, "messageId" to "$chat/$text").single().single() == 1L

    private fun setUnread(table: String, id: String, unread: Int) =
        db.run("UPDATE $table SET unreadCount = :unread WHERE id = :id", "unread" to unread, "id" to id)

    private fun stateOf(chat: String, text: String) =
        db.query("SELECT state, plaintext FROM messages WHERE id = :id", "id" to "$chat/$text").single()

    private fun unreadOf(table: String, id: String) = db.query("SELECT unreadCount FROM $table WHERE id = :id", "id" to id).single().single()

    @Test
    fun `a notification lists what came since the chat was opened, not what came while it was open`() {
        chat("c1", unread = 1)
        received("Ett", "c1", at = 10) // not counted
        received("Två", "c1", at = 20) // not counted
        received("Tre", "c1", at = 30) // came after the chat was closed
        assertEquals(listOf("Tre"), listed("c1"))
        assertEquals(1L, toNotify("c1"))
    }

    @Test
    fun `messages read without a connection are neither listed nor counted, whatever the count`() {
        // Up to 0.7.52 they weren't marked seen, and a count too high listed and counted them.
        chat("c1", unread = 2)
        readOffline("Ett", "c1", at = 10)
        received("Två", "c1", at = 20)
        assertEquals(listOf("Två"), listed("c1"))
        assertEquals(1L, toNotify("c1"))
    }

    @Test
    fun `the unread ones are the last to arrive, whatever time the relay gave them`() {
        chat("c1", unread = 1)
        received("Nyare", "c1", at = 30) // not counted
        received("Fördröjt", "c1", at = 20) // held back: here after it, with an earlier time
        assertEquals(listOf("Fördröjt"), listed("c1"))
    }

    @Test
    fun `the listed messages are in the order they arrived, the last to arrive last`() {
        // The last one is the line a folded notification shows: the one that just came, not
        // one held back that came late with an earlier time.
        chat("c1", unread = 2)
        received("Sent", "c1", at = 30)
        received("Tidigt", "c1", at = 20)
        assertEquals(listOf("Sent", "Tidigt"), listed("c1"))
    }

    @Test
    fun `a group's listed messages are in the order they arrived too`() {
        group("g1", unread = 2)
        received("Sent", "g1", at = 30, from = "bjorn")
        received("Tidigt", "g1", at = 20, from = "cecilia")
        assertEquals(listOf("bjorn: Sent", "cecilia: Tidigt"), listedInGroup("g1"))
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
        received("Ett", "c1", at = 10) // not counted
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
        received("Ett", "g1", at = 10, from = "astrid") // not counted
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
    fun `a message counts as unread when it is among the last to arrive, as many as its chat counts`() {
        chat("c1", unread = 1)
        received("Ett", "c1", at = 30) // not counted
        received("Två", "c1", at = 20) // the unread one: the last to arrive, whatever its time
        assertTrue(countsAsUnread("c1", "Två"))
        assertFalse(countsAsUnread("c1", "Ett"))
        setUnread("conversations", "c1", 2)
        assertTrue(countsAsUnread("c1", "Ett"))
        setUnread("conversations", "c1", 0)
        assertFalse(countsAsUnread("c1", "Två"))
    }

    @Test
    fun `in a group it is the group's count that says`() {
        group("g1", unread = 1)
        received("Ett", "g1", at = 10) // not counted
        received("Två", "g1", at = 20)
        assertTrue(countsAsUnread("g1", "Två"))
        assertFalse(countsAsUnread("g1", "Ett"))
    }

    @Test
    fun `a seen message, the user's own and another chat's never count as unread`() {
        chat("c1", unread = 3)
        received("Läst", "c1", at = 10, state = "SEEN")
        sent("Mitt", "c1", at = 20, state = "DELIVERED")
        received("Annat", "c2", at = 30)
        assertFalse(countsAsUnread("c1", "Läst"))
        assertFalse(countsAsUnread("c1", "Mitt"))
        // The other chat's message, asked of this chat.
        assertFalse(db.query(COUNTS_AS_UNREAD_SQL, "chatId" to "c1", "messageId" to "c2/Annat").single().single() == 1L)
        assertFalse(countsAsUnread("c1", "Finns inte"))
    }

    @Test
    fun `a count below nothing lists and counts nothing`() {
        // Nothing writes one; a LIMIT below nothing would be no limit at all.
        chat("c1", unread = -1)
        group("g1", unread = -1)
        received("Ett", "c1", at = 10)
        received("Två", "g1", at = 20)
        assertEquals(emptyList<Any?>(), listed("c1"))
        assertEquals(emptyList<Any?>(), listedInGroup("g1"))
        assertFalse(countsAsUnread("c1", "Ett"))
        assertFalse(countsAsUnread("g1", "Två"))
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
    fun `after the one unread message is unsent, nothing that was read is listed or counted in its place`() = runTest {
        chat("c1", unread = 1)
        received("Ett", "c1", at = 10) // not counted
        received("Två", "c1", at = 20) // not counted
        received("Tre", "c1", at = 30)

        assertTrue(dao.wipeReceivedUnsent("c1", "c1/Tre"))

        assertEquals(listOf<Any?>("UNSENT", ""), stateOf("c1", "Tre"))
        assertEquals(0L, unreadOf("conversations", "c1"))
        assertEquals(emptyList<Any?>(), listed("c1"))
        assertEquals(0L, toNotify("c1"))
    }

    @Test
    fun `an unsent message that was read is emptied, and the count stays`() = runTest {
        chat("c1", unread = 1)
        received("Läst utan nät", "c1", at = 10) // not counted
        received("Sedd", "c1", at = 20, state = "SEEN")
        received("Oläst", "c1", at = 30)

        assertFalse(dao.wipeReceivedUnsent("c1", "c1/Läst utan nät"))
        assertFalse(dao.wipeReceivedUnsent("c1", "c1/Sedd"))

        assertEquals(listOf<Any?>("UNSENT", ""), stateOf("c1", "Läst utan nät"))
        assertEquals(listOf<Any?>("UNSENT", ""), stateOf("c1", "Sedd"))
        assertEquals(1L, unreadOf("conversations", "c1"))
        assertEquals(listOf("Oläst"), listed("c1"))
    }

    @Test
    fun `an unsend for a message that is gone takes nothing off the count`() = runTest {
        // Its time ran out in the moment the unsend came: whatever deleted it has counted it off.
        chat("c1", unread = 1)
        received("Oläst", "c1", at = 30)

        assertFalse(dao.wipeReceivedUnsent("c1", "c1/Borta"))

        assertEquals(1L, unreadOf("conversations", "c1"))
    }

    @Test
    fun `an unsent unread group message comes off the group's count`() = runTest {
        group("g1", unread = 2)
        chat("c1", unread = 2)
        received("Ett", "g1", at = 10)
        received("Två", "g1", at = 20)

        assertTrue(dao.wipeReceivedUnsent("g1", "g1/Ett"))

        assertEquals(1L, unreadOf("groups", "g1"))
        assertEquals(2L, unreadOf("conversations", "c1"))
        assertEquals(listOf("astrid: Två"), listedInGroup("g1"))
    }

    @Test
    fun `the cap leaves a count no higher than the messages that aren't marked seen`() {
        // As versions before this one left it: an unread message disappeared and stayed in the count.
        chat("c1", unread = 3)
        received("Oläst", "c1", at = 10)
        received("Sedd", "c1", at = 20, state = "SEEN")
        sent("Mitt", "c1", at = 30, state = "DELIVERED")
        chat("c2", unread = 1)
        received("Ett", "c2", at = 10)
        received("Två", "c2", at = 20)
        group("g1", unread = 2)

        db.run(CAP_UNREAD_TO_UNSEEN_SQL, "conversationId" to "c1")
        db.run(CAP_UNREAD_TO_UNSEEN_SQL, "conversationId" to "c2")
        db.run(CAP_GROUP_UNREAD_TO_UNSEEN_SQL, "id" to "g1")

        assertEquals(1L, unreadOf("conversations", "c1"))
        // Never raised: the second message here came while the chat was open.
        assertEquals(1L, unreadOf("conversations", "c2"))
        assertEquals(0L, unreadOf("groups", "g1"))
    }

    @Test
    fun `what is neither a chat nor a group counts nothing`() {
        received("Ett", "nowhere", at = 10)
        assertEquals(0L, toNotify("nowhere"))
        assertEquals(emptyList<Any?>(), listed("nowhere"))
        assertEquals(emptyList<Any?>(), listedInGroup("nowhere"))
    }

    private fun stands(message: String, reactor: String) = kotlinx.coroutines.runBlocking { dao.reactionStands(message, reactor) }

    @Test
    fun `a reaction a notification keeps stands while it isn't taken back and its message is there`() {
        chat("c1", unread = 0)
        sent("Mitt", "c1", at = 10, state = "SEEN")
        db.run("UPDATE messages SET theirReaction = '❤️' WHERE id = 'c1/Mitt'")
        assertTrue(stands("c1/Mitt", "astrid"))
        // Taken back, or the message unsent (which empties its reactions): it no longer stands.
        db.run("UPDATE messages SET theirReaction = NULL WHERE id = 'c1/Mitt'")
        assertFalse(stands("c1/Mitt", "astrid"))
        // Deleted (its time ran out).
        assertFalse(stands("c1/Borta", "astrid"))
    }

    @Test
    fun `a group reaction stands for the member who made it, while its message is there`() {
        group("g1", unread = 0)
        db.insert(
            "messages", "id" to "g1/Mitt", "conversationId" to "g1", "senderId" to "me", "recipientId" to "",
            "plaintext" to "Mitt", "state" to "SEEN", "timestamp" to 10L, "isOutgoing" to 1, "groupId" to "g1",
        )
        db.insert("group_reactions", "messageId" to "g1/Mitt", "reactorId" to "bjorn", "emoji" to "👍")
        assertTrue(stands("g1/Mitt", "bjorn"))
        assertFalse(stands("g1/Mitt", "cecilia"))
        db.run("DELETE FROM group_reactions WHERE reactorId = 'bjorn'")
        assertFalse(stands("g1/Mitt", "bjorn"))
        // A reaction left behind by a deleted message (until it is pruned) doesn't stand.
        db.insert("group_reactions", "messageId" to "g1/Borta", "reactorId" to "bjorn", "emoji" to "👍")
        assertFalse(stands("g1/Borta", "bjorn"))
    }
}
