package com.sotto.app.data.repository

import com.sotto.app.crypto.KeyManager
import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.ScratchDb
import com.sotto.app.data.local.dao.SqlConversationDao
import com.sotto.app.data.local.dao.SqlGroupDao
import com.sotto.app.data.local.dao.SqlMessageDao
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.ReceiptRequest
import com.sotto.app.domain.model.PrivacySettings
import com.sotto.app.domain.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Reading a chat or a group (ReceiptManager) on a real database: what it marks seen, which read
 * receipts it sends, and which it keeps owed when they can't go out (#113).
 */
class ReadReceiptSqlTest {
    private val db = ScratchDb()
    private val messageDao = SqlMessageDao(db)
    private val conversationDao: ConversationDao = mockk()
    private val blocked = mutableSetOf<String>()
    private val blockedUserDao: BlockedUserDao = mockk {
        coEvery { isBlocked(any()) } answers { firstArg<String>() in blocked }
    }
    private var receiptsOn = true
    private val settings: SettingsRepository = mockk {
        every { getPrivacySettings() } answers { flowOf(PrivacySettings(readReceipts = receiptsOn)) }
    }
    private val keyManager: KeyManager = mockk {
        every { getUserId() } returns "me"
        every { sign(any()) } returns byteArrayOf(1)
    }
    /** The receipts the relay took, and whether it can be reached. */
    private val sent = mutableListOf<ReceiptRequest>()
    private var online = true
    /** While set, a receipt's send waits for it: a slow connection. */
    private var hold: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private val api: ApiService = mockk {
        coEvery { sendReceipt(any()) } coAnswers {
            hold?.await()
            if (!online) throw java.io.IOException("No connection")
            sent += firstArg<ReceiptRequest>()
        }
    }
    private val receipts = ReceiptManager(
        messageDao, conversationDao, mockk(), blockedUserDao, api, keyManager, mockk(),
        { settings }, mockk(), { mockk() },
    )
    private val now = System.currentTimeMillis()

    @Before
    fun androidStatics() {
        mockkStatic(android.util.Base64::class, android.util.Log::class)
        every { android.util.Base64.encodeToString(any(), any()) } returns "c2ln"
        every { android.util.Log.w(any(), any<String>()) } returns 0
    }

    @After
    fun close() {
        unmockkStatic(android.util.Base64::class, android.util.Log::class)
        db.close()
    }

    private fun chat(id: String, unread: Int, approved: Boolean = true) {
        db.insert("conversations", "id" to id, "contactId" to "contact of $id", "unreadCount" to unread, "isApproved" to if (approved) 1 else 0)
        coEvery { conversationDao.getByIdOnce(id) } returns
            ConversationEntity(id, "astrid", "Astrid", null, null, unread, isEncrypted = true, isApproved = approved)
    }

    private fun group(id: String, unread: Int) = db.insert("groups", "id" to id, "unreadCount" to unread)

    private fun received(text: String, chat: String, at: Long = now, from: String = "astrid", group: Boolean = false) = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to from, "recipientId" to "me",
        "plaintext" to text, "state" to "DELIVERED", "timestamp" to at, "isOutgoing" to 0,
        "groupId" to (if (group) chat else null), "relayId" to (if (group) "relay-$text" else null),
    )

    /** A message of the user's own, delivered: its tick is the receipts' to change, never reading's. */
    private fun sent(text: String, chat: String) = db.insert(
        "messages", "id" to "$chat/$text", "conversationId" to chat, "senderId" to "me", "recipientId" to "astrid",
        "plaintext" to text, "state" to "DELIVERED", "timestamp" to now, "isOutgoing" to 1,
    )

    /** [text]'s state, and whether its read receipt is owed. */
    private fun stateOf(chat: String, text: String) =
        db.query("SELECT state, receiptOwed FROM messages WHERE id = :id", "id" to "$chat/$text").single().let { it[0] to (it[1] == 1L) }

    private fun unreadOf(table: String, id: String) = db.query("SELECT unreadCount FROM $table WHERE id = :id", "id" to id).single().single()

    private suspend fun listed(chat: String) = messageDao.getUnseenIncomingTexts(chat, 25).map { it.text }

    @Test
    fun `a message read without a connection is marked seen, and no longer counts as unread`() = runTest {
        chat("c1", unread = 0)
        received("Läst", "c1")
        online = false

        receipts.markConversationRead("c1")

        assertEquals("SEEN" to true, stateOf("c1", "Läst"))
        assertEquals(emptyList<ReceiptRequest>(), sent)
        // Not listed, not counted: a count left one too high (#115) is put right at the next sweep.
        // Up to 0.7.52 it stayed 'DELIVERED', and the count stayed too high with it.
        db.run("UPDATE conversations SET unreadCount = 1 WHERE id = 'c1'")
        assertEquals(listOf("c1"), SqlConversationDao(db).lowerCountsLeftTooHigh())
        assertEquals(0L, unreadOf("conversations", "c1"))
        assertEquals(emptyList<String>(), listed("c1"))
        assertEquals(0, messageDao.unreadToNotify("c1"))
    }

    @Test
    fun `the receipt it owes goes out the next time the chat is read, once`() = runTest {
        chat("c1", unread = 0)
        received("Läst", "c1", at = now - 1_000)
        online = false
        receipts.markConversationRead("c1")

        online = true
        received("Ny", "c1")
        receipts.markConversationRead("c1")

        assertEquals(listOf(listOf("c1/Ny", "c1/Läst")), sent.map { it.messageIds })
        assertEquals("SEEN" to false, stateOf("c1", "Läst"))
        assertEquals("SEEN" to false, stateOf("c1", "Ny"))
        receipts.markConversationRead("c1")
        assertEquals(1, sent.size)
    }

    @Test
    fun `a message read without a connection and then unsent owes no receipt`() = runTest {
        chat("c1", unread = 0)
        received("Ångrat", "c1")
        online = false
        receipts.markConversationRead("c1")

        messageDao.wipeReceivedUnsent("c1", "c1/Ångrat")
        online = true
        receipts.markConversationRead("c1")

        assertEquals("UNSENT" to false, stateOf("c1", "Ångrat"))
        assertEquals(emptyList<ReceiptRequest>(), sent)
    }

    @Test
    fun `a chat read with a connection sends its receipt at once, and leaves the user's own messages alone`() = runTest {
        chat("c1", unread = 0)
        received("Hej", "c1")
        sent("Mitt", "c1")

        receipts.markConversationRead("c1")

        assertEquals(listOf(listOf("c1/Hej")), sent.map { it.messageIds })
        assertEquals("SEEN" to false, stateOf("c1", "Hej"))
        assertEquals("DELIVERED" to false, stateOf("c1", "Mitt"))
    }

    @Test
    fun `more owed receipts than one receipt names all go out in one read`() = runTest {
        chat("c1", unread = 0)
        repeat(150) { received("m$it", "c1", at = now - 150 + it) }

        receipts.markConversationRead("c1")

        assertEquals(listOf(100, 50), sent.map { it.messageIds.size })
        assertEquals(0L, db.query("SELECT COUNT(*) FROM messages WHERE receiptOwed = 1 OR state = 'DELIVERED'").single().single())
    }

    @Test
    fun `with read receipts off a message is seen and owes nothing, and a receipt that was owed is dropped`() = runTest {
        chat("c1", unread = 0)
        received("Läst", "c1")
        online = false
        receipts.markConversationRead("c1")
        assertEquals("SEEN" to true, stateOf("c1", "Läst"))

        receiptsOn = false
        online = true
        received("Ny", "c1")
        receipts.markConversationRead("c1")

        assertEquals(emptyList<ReceiptRequest>(), sent)
        assertEquals("SEEN" to false, stateOf("c1", "Läst"))
        assertEquals("SEEN" to false, stateOf("c1", "Ny"))
    }

    @Test
    fun `turning read receipts on sends none for messages read while they were off`() = runTest {
        chat("c1", unread = 0)
        received("Läst", "c1")
        // As the update to database 22 leaves a message 0.7.52 no longer counted, receipts off or on.
        db.run("UPDATE messages SET state = 'SEEN', receiptOwed = 1 WHERE id = 'c1/Läst'")
        receiptsOn = false

        receipts.receiptsTurningOn()
        receiptsOn = true
        receipts.markConversationRead("c1")

        assertEquals(emptyList<ReceiptRequest>(), sent)
        assertEquals("SEEN" to false, stateOf("c1", "Läst"))
    }

    /**
     * A slow send of chat a's receipt holds the reads' turn while [during] runs; then receipts are
     * turned on as Settings does (receiptsTurningOn, then the setting saved) and the send ends.
     */
    private fun kotlinx.coroutines.test.TestScope.whileASendIsSlow(during: suspend kotlinx.coroutines.test.TestScope.() -> Unit) {
        chat("a", unread = 0)
        received("Långsam", "a")
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        hold = slow
        launch { receipts.markConversationRead("a") }
        testScheduler.advanceUntilIdle()
        launch { during() }
        testScheduler.advanceUntilIdle()
        launch {
            receipts.receiptsTurningOn()
            receiptsOn = true
        }
        testScheduler.advanceUntilIdle()
        hold = null
        slow.complete(Unit)
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun `a chat read while receipts were off sends nothing, even when its turn comes as they are turned on again`() = runTest {
        chat("b", unread = 0)
        whileASendIsSlow {
            receiptsOn = false
            received("Sven", "b")
            launch { receipts.markConversationRead("b") }
        }

        assertEquals(listOf(listOf("a/Långsam")), sent.map { it.messageIds })
        assertEquals("SEEN" to false, stateOf("b", "Sven"))
    }

    @Test
    fun `a read asked for with receipts on sends nothing for a message that came while they were off`() = runTest {
        chat("b", unread = 0)
        whileASendIsSlow {
            launch { receipts.markConversationRead("b") }
            testScheduler.advanceUntilIdle()
            receiptsOn = false
            received("Sven", "b")
            launch { receipts.markConversationRead("b") }
        }

        assertEquals(listOf(listOf("a/Långsam")), sent.map { it.messageIds })
        assertEquals("SEEN" to false, stateOf("b", "Sven"))
    }

    @Test
    fun `a request's messages are seen without a receipt, and so are a blocked contact's`() = runTest {
        chat("c1", unread = 1, approved = false)
        received("Hej", "c1")
        receipts.markConversationRead("c1")
        assertEquals("SEEN" to false, stateOf("c1", "Hej"))

        chat("c2", unread = 1)
        received("Hej", "c2")
        blocked += "astrid"
        receipts.markConversationRead("c2")
        assertEquals("SEEN" to false, stateOf("c2", "Hej"))
        assertEquals(emptyList<ReceiptRequest>(), sent)
    }

    @Test
    fun `a message older than a week is seen without a receipt`() = runTest {
        chat("c1", unread = 0)
        received("Gammalt", "c1", at = now - 8L * 24 * 60 * 60 * 1000)
        online = false

        receipts.markConversationRead("c1")

        assertEquals("SEEN" to false, stateOf("c1", "Gammalt"))
    }

    @Test
    fun `a group message read without a connection is seen, and its receipt goes out next time to its sender`() = runTest {
        group("g1", unread = 0)
        received("Ett", "g1", from = "astrid", group = true)
        received("Två", "g1", from = "bjorn", group = true)
        received("Blockerad", "g1", from = "cecilia", group = true)
        blocked += "cecilia"
        online = false

        receipts.markGroupRead("g1")

        assertEquals("SEEN" to true, stateOf("g1", "Ett"))
        assertEquals("SEEN" to true, stateOf("g1", "Två"))
        // No receipt goes to someone blocked: nothing owed.
        assertEquals("SEEN" to false, stateOf("g1", "Blockerad"))
        db.run("UPDATE groups SET unreadCount = 1 WHERE id = 'g1'")
        assertEquals(listOf("g1"), SqlGroupDao(db).lowerCountsLeftTooHigh())
        assertEquals(0L, unreadOf("groups", "g1"))

        online = true
        receipts.markGroupRead("g1")

        assertEquals(setOf("astrid" to listOf("relay-Ett"), "bjorn" to listOf("relay-Två")), sent.map { it.recipientId to it.messageIds }.toSet())
        assertEquals("SEEN" to false, stateOf("g1", "Ett"))
        assertEquals("SEEN" to false, stateOf("g1", "Två"))
    }

    @Test
    fun `with read receipts off a group's messages are seen and owe nothing`() = runTest {
        group("g1", unread = 1)
        received("Ett", "g1", group = true)
        receiptsOn = false

        receipts.markGroupRead("g1")

        assertEquals("SEEN" to false, stateOf("g1", "Ett"))
        assertEquals(emptyList<ReceiptRequest>(), sent)
    }
}
