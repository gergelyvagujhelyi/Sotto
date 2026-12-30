package com.sotto.app.data.repository

import android.content.Context
import com.sotto.app.crypto.ContactKeyVerifier
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.SessionResetSender
import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.PendingMessageDto
import com.sotto.app.domain.model.ProfilePayload
import com.sotto.app.domain.model.ReactionPayload
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Deleting a chat, rejecting a request, removing a contact or blocking just as something from them
 * is being taken in (#154). It was looked at before that, and stored after: it brought a rejected
 * request back, or lay in a chat that was gone.
 */
class DeleteWhileReceivingTest {
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val contactDao = mockk<ContactDao>(relaxed = true)
    private val blockedUserDao = mockk<BlockedUserDao>(relaxed = true)
    private val apiService = mockk<ApiService>(relaxed = true)
    private val cryptoEngine = mockk<CryptoEngine>(relaxed = true)
    private val keyManager = mockk<KeyManager>(relaxed = true)
    private val pqcProvider = mockk<PqcProvider>(relaxed = true)
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val keyVerifier = mockk<ContactKeyVerifier>(relaxed = true)
    private val newcomersKeys = com.sotto.app.crypto.KeyCheck.Unknown(
        com.sotto.app.crypto.VerifiedKeys("peer", ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(1184) { 4 }, ByteArray(1952) { 3 }),
    )
    private val arrivals = ArrivalTurn()
    private lateinit var repo: MessageRepositoryImpl
    private lateinit var chats: ConversationRepositoryImpl

    /** The rows, as the database holds them. */
    private var contact: ContactEntity? = ContactEntity(
        userId = "peer", displayName = "Astrid",
        publicIdentityKey = ByteArray(32) { 1 }, publicSigningKey = ByteArray(32) { 2 },
        pqcSigningKey = ByteArray(1952) { 3 },
    )
    private var chat: ConversationEntity? = null
    private var blocked = false
    private val rows = mutableMapOf<String, MessageEntity>()

    /** They're in a group with the user. */
    private var inGroup = false

    private fun chat(approved: Boolean) = ConversationEntity(
        id = "conv", contactId = "peer", contactDisplayName = "Astrid", lastMessagePreview = null,
        lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true, isApproved = approved,
    )

    private fun b64(bytes: ByteArray) = java.util.Base64.getEncoder().encodeToString(bytes)

    @Before
    fun setUp() {
        mockkStatic(android.util.Base64::class)
        every { android.util.Base64.encodeToString(any(), any()) } answers { b64(firstArg()) }
        every { android.util.Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>())
        }
        mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any(), any<String>()) } returns 0
        every { android.util.Log.e(any(), any(), any()) } returns 0
        every { android.util.Log.i(any(), any()) } returns 0

        every { keyManager.getUserId() } returns "me"
        every { keyManager.getLastControlTimestamp(any()) } returns 0L
        coEvery { cryptoEngine.verify(any(), any(), any()) } returns true
        every { pqcProvider.verify(any(), any(), any()) } returns true
        coEvery { cryptoEngine.sessionInfo(any()) } returns null
        coEvery { keyVerifier.check("peer") } returns newcomersKeys
        coEvery { contactDao.getByUserId("peer") } answers { contact }
        coEvery { contactDao.upsert(any()) } answers { contact = firstArg() }
        coEvery { contactDao.delete("peer") } answers { contact = null }
        coEvery { contactDao.setGroupOnly("peer") } answers { contact = contact?.copy(groupOnly = true) }
        coEvery { blockedUserDao.isBlocked("peer") } answers { blocked }
        coEvery { blockedUserDao.block(any()) } answers { blocked = true }
        coEvery { conversationDao.getByContactId("peer") } answers { chat }
        coEvery { conversationDao.getByIdOnce(any()) } answers { chat?.takeIf { it.id == firstArg<String>() } }
        coEvery { conversationDao.getOrInsert(any()) } answers { (chat ?: firstArg<ConversationEntity>().also { chat = it }).id }
        coEvery { conversationDao.delete(any()) } answers { if (chat?.id == firstArg<String>()) chat = null }
        coEvery { messageDao.getById(any()) } answers { rows[firstArg()] }
        coEvery { messageDao.insert(any()) } answers { firstArg<MessageEntity>().let { rows[it.id] = it } }
        coEvery { messageDao.deleteAllForConversation(any()) } answers {
            rows.values.removeAll { it.conversationId == firstArg<String>() }
        }

        repo = MessageRepositoryImpl(
            messageDao = messageDao,
            conversationDao = conversationDao,
            contactDao = contactDao,
            apiService = apiService,
            cryptoEngine = cryptoEngine,
            keyManager = keyManager,
            pqcProvider = pqcProvider,
            sessionResetSender = mockk<SessionResetSender>(relaxed = true),
            notificationManager = notifications,
            keyVerifier = keyVerifier,
            settingsRepository = javax.inject.Provider { throw IllegalStateException("no settings in this test") },
            blockedUserDao = blockedUserDao,
            contactNames = mockk<ContactNameStore>(relaxed = true),
            mediaStore = mockk<com.sotto.app.data.media.MediaStore>(relaxed = true),
            fileDrop = mockk<com.sotto.app.data.media.FileDrop>(relaxed = true),
            transfers = mockk<com.sotto.app.worker.FileTransfers>(relaxed = true),
            context = mockk<Context>(relaxed = true),
            groups = javax.inject.Provider { mockk<GroupRepositoryImpl>(relaxed = true) },
            resend = mockk<com.sotto.app.worker.ResendScheduler>(relaxed = true),
            backgroundOffers = mockk<com.sotto.app.connection.BackgroundOfferStore>(relaxed = true),
            receiveRetries = ReceiveRetries.inMemory(),
            deliveryLog = mockk<com.sotto.app.connection.DeliveryLog>(relaxed = true),
            calls = javax.inject.Provider { mockk(relaxed = true) },
            arrivals = arrivals,
        )
        chats = ConversationRepositoryImpl(
            conversationDao = conversationDao,
            messageDao = messageDao,
            contactDao = contactDao,
            notificationManager = dagger.Lazy { notifications },
            blockedUserDao = blockedUserDao,
            messages = dagger.Lazy { repo },
            arrivals = arrivals,
            owedNames = mockk(relaxed = true),
            groupDao = mockk(relaxed = true) { coEvery { sharesActiveGroup("peer") } answers { inGroup } },
        )
    }

    @After
    fun tearDown() = unmockkAll()

    private fun incoming(id: String, signature: String = b64(ByteArray(64))) = PendingMessageDto(
        messageId = id, senderId = "peer",
        encryptedBody = b64(byteArrayOf(1, 2, 3)), nonce = b64("""{"dh":"x"}""".toByteArray()),
        signature = signature, pqcSignature = b64(ByteArray(8)), timestamp = 1_000L,
    )

    private suspend fun receive(text: String, message: PendingMessageDto = incoming("m1")) {
        coEvery { cryptoEngine.decrypt(any(), any()) } returns text.toByteArray()
        coEvery { apiService.fetchPendingMessages() } returns listOf(message)
        repo.fetchPendingAndWait()
    }

    /**
     * [remove] is asked for first and [text] comes in while it waits: both wait for a turn that is
     * going on, the message with its look at the sender already behind it.
     */
    private fun TestScope.removedWhileReceiving(
        text: String,
        message: PendingMessageDto = incoming("m1"),
        remove: suspend () -> Unit,
    ) {
        val other = CompletableDeferred<Unit>()
        launch { arrivals.take { other.await() } }
        runCurrent()
        launch { remove() }
        runCurrent()
        val receiving = launch { receive(text, message) }
        runCurrent()
        assertTrue("The message waits for its turn", receiving.isActive)
        other.complete(Unit)
        runCurrent()
        assertTrue(receiving.isCompleted)
    }

    private fun nothingLeft() {
        assertEquals(null, chat)
        assertTrue(rows.isEmpty())
        coVerify(exactly = 0) { notifications.showMessageNotification(any(), any(), any(), any(), any(), any()) }
        // Taken all the same: the relay needn't send it again.
        coVerify { apiService.acknowledgeMessages(match { "m1" in it.messageIds }) }
    }

    private suspend fun called(callId: String = "c1", stranger: ContactEntity? = null) =
        repo.noteUnacceptedCall("peer", callId, at = 1_000L, stranger = stranger)

    @Test
    fun `a stranger's call makes a request with a missed call in it, once per call`() = runTest {
        val stranger = contact!!
        contact = null
        called(stranger = stranger)
        called(stranger = stranger)

        assertEquals(false, chat?.isApproved)
        assertEquals("peer", contact?.userId)
        assertEquals("CALL_MISSED", rows.values.single().state)
        assertEquals(chat?.id, rows["call-c1"]?.conversationId)
        coVerify(exactly = 1) { notifications.showMissedCallNotification("peer", "Astrid", chat!!.id, false, unaccepted = true) }

        // Their next call goes in the same request, and Accept makes it a chat.
        called("c2")
        assertEquals(2, rows.size)
        assertEquals(false, chat?.isApproved)
    }

    /** #246: it made an accepted chat. */
    @Test
    fun `a call from a group's stranger makes a request, not an accepted chat`() = runTest {
        contact = contact!!.copy(groupOnly = true)
        called()

        assertEquals(false, chat?.isApproved)
        assertEquals(true, contact?.groupOnly)
    }

    @Test
    fun `accepting takes Tried to call you away`() = runTest {
        called()
        chats.approveConversation(chat!!.id)
        io.mockk.verify(exactly = 1) { notifications.cancelMissedCalls("peer") }
    }

    /** Their keys are the group's too: without them the user's messages there no longer reach them. */
    @Test
    fun `rejecting a group's stranger keeps them for the group`() = runTest {
        contact = contact!!.copy(groupOnly = true)
        inGroup = true
        called()
        chats.rejectMessageRequest(chat!!.id)

        assertEquals(null, chat)
        assertEquals(true, contact?.groupOnly)

        // The user has left the group: they're forgotten, like any stranger.
        inGroup = false
        called("c2")
        chats.rejectMessageRequest(chat!!.id)
        assertEquals(null, contact)
    }

    @Test
    fun `rejecting someone who called before they shared a group keeps them for the group`() = runTest {
        contact = null
        called(stranger = ContactEntity("peer", "Astrid", ByteArray(32), ByteArray(32)))
        inGroup = true
        chats.rejectMessageRequest(chat!!.id)

        assertEquals(null, chat)
        assertEquals(true, contact?.groupOnly)
    }

    @Test
    fun `a call whose request was rejected before it could be noted doesn't bring it back`() = runTest {
        contact = contact!!.copy(groupOnly = true)
        repo.noteUnacceptedCall("peer", "c1", at = 1_000L, hadRequest = true)
        assertEquals(null, chat)
        assertTrue(rows.isEmpty())
    }

    @Test
    fun `a call isn't taken for a scan of the live QR code, a message may be`() = runTest {
        mockkObject(com.sotto.app.ui.contacts.LiveQrWatch)
        called()
        io.mockk.verify(exactly = 0) { com.sotto.app.ui.contacts.LiveQrWatch.newRequest(any(), any(), any()) }
        chats.rejectMessageRequest(chat!!.id)
        contact = ContactEntity("peer", "Astrid", ByteArray(32), ByteArray(32))
        receive("Hej")
        io.mockk.verify(exactly = 1) { com.sotto.app.ui.contacts.LiveQrWatch.newRequest(any(), any(), any()) }
    }

    @Test
    fun `a call noted just after the user accepted them is an ordinary missed call`() = runTest {
        chat = chat(approved = true)
        called()
        coVerify(exactly = 1) { notifications.showMissedCallNotification(any(), any(), any(), unaccepted = false) }
    }

    @Test
    fun `a call going out accepts a request, and someone without a chat`() = runTest {
        chat = chat(approved = false)
        coEvery { conversationDao.approve(any()) } answers { chat = chat?.copy(isApproved = true) }
        assertTrue(chats.acceptByCalling("peer", hadChat = true))
        assertEquals(true, chat?.isApproved)
        assertEquals("A contact already", false, chats.acceptByCalling("peer", hadChat = true))

        chat = null
        assertTrue(chats.acceptByCalling("peer", hadChat = false))
        assertEquals(true, chat?.isApproved)

        chat = chat(approved = false)
        blocked = true
        assertEquals(false, chats.acceptByCalling("peer", hadChat = true))
        assertEquals(false, chat?.isApproved)
    }

    @Test
    fun `only deleting the chat as the call goes out doesn't undo accepting, rejecting a group's member does`() = runTest {
        chat = chat(approved = true)
        chats.deleteConversation("conv")
        assertTrue(chats.acceptByCalling("peer", hadChat = true))
        assertEquals(true, chat?.isApproved)

        inGroup = true
        chat = chat(approved = false)
        chats.rejectMessageRequest("conv")
        assertEquals(true, contact?.groupOnly)
        assertEquals(false, chats.acceptByCalling("peer", hadChat = true))
        assertEquals(null, chat)
    }

    /** Reject is asked for first, and the call goes out while both wait for their turn. */
    @Test
    fun `someone rejected or removed as the call to them goes out stays so`() = runTest {
        for (approved in listOf(false, true)) {
            contact = ContactEntity("peer", "Astrid", ByteArray(32), ByteArray(32))
            chat = chat(approved)
            val other = CompletableDeferred<Unit>()
            launch { arrivals.take { other.await() } }
            runCurrent()
            launch { if (approved) chats.removeContact("peer") else chats.rejectMessageRequest("conv") }
            runCurrent()
            var accepted: Boolean? = null
            launch { accepted = chats.acceptByCalling("peer", hadChat = true) }
            runCurrent()
            other.complete(Unit)
            runCurrent()
            assertEquals(false, accepted)
            assertEquals(null, chat)
        }
    }

    @Test
    fun `a call the user declined is noted without a notification`() = runTest {
        repo.noteUnacceptedCall("peer", "c1", at = 1_000L, stranger = null, notify = false)
        assertEquals(false, chat?.isApproved)
        coVerify(exactly = 0) { notifications.showMissedCallNotification(any(), any(), any(), any()) }
    }

    /** Their contact stays for the group, so it's the request that tells. */
    @Test
    fun `a group's stranger's message or call on its way as their request is rejected doesn't bring it back`() = runTest {
        contact = contact!!.copy(groupOnly = true)
        inGroup = true
        chat = chat(approved = false)
        removedWhileReceiving("Hej") { chats.rejectMessageRequest("conv") }
        nothingLeft()

        chat = chat(approved = false)
        // Their name, with the request rejected while it is being decrypted.
        coEvery { cryptoEngine.decrypt(any(), any()) } coAnswers {
            chats.rejectMessageRequest("conv")
            com.sotto.app.domain.model.ProfilePayload.encode("Linnea").toByteArray()
        }
        coEvery { apiService.fetchPendingMessages() } returns listOf(incoming("m1"))
        repo.fetchPendingAndWait()
        nothingLeft()

        chat = chat(approved = false)
        val other = CompletableDeferred<Unit>()
        launch { arrivals.take { other.await() } }
        runCurrent()
        launch { chats.rejectMessageRequest("conv") }
        runCurrent()
        launch { called() }
        runCurrent()
        other.complete(Unit)
        runCurrent()
        assertEquals(null, chat)
        assertTrue(rows.isEmpty())
    }

    @Test
    fun `a call noted as its request is rejected or blocked doesn't bring it back`() = runTest {
        for (remove in listOf<suspend () -> Unit>({ chats.rejectMessageRequest("conv") }, { chats.blockUser("peer", "Astrid") })) {
            contact = contact ?: ContactEntity("peer", "Astrid", ByteArray(32), ByteArray(32))
            chat = chat(approved = false)
            val other = CompletableDeferred<Unit>()
            launch { arrivals.take { other.await() } }
            runCurrent()
            launch { remove() }
            runCurrent()
            launch { called() }
            runCurrent()
            other.complete(Unit)
            runCurrent()
            assertEquals(null, chat)
            assertEquals(null, contact)
            assertTrue(rows.isEmpty())
        }
        coVerify(exactly = 0) { notifications.showMissedCallNotification(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a message on its way as its request is rejected doesn't bring the request back`() = runTest {
        chat = chat(approved = false)
        removedWhileReceiving("Hej") { chats.rejectMessageRequest("conv") }

        nothingLeft()
        assertEquals(null, contact)
    }

    @Test
    fun `a message on its way as its request is blocked doesn't bring the request back`() = runTest {
        chat = chat(approved = false)
        removedWhileReceiving("Hej") { chats.blockUser("peer", "Astrid") }

        nothingLeft()
        assertEquals(null, contact)
    }

    @Test
    fun `a message on its way as its contact is removed doesn't bring them back`() = runTest {
        chat = chat(approved = true)
        removedWhileReceiving("Hej") { chats.removeContact("peer") }

        nothingLeft()
        assertEquals(null, contact)
    }

    @Test
    fun `a message on its way as a contact is blocked isn't stored in their chat`() = runTest {
        chat = chat(approved = true)
        removedWhileReceiving("Hej") { chats.blockUser("peer", "Astrid") }

        assertEquals("conv", chat?.id)
        assertTrue(rows.isEmpty())
        coVerify(exactly = 0) { notifications.showMessageNotification(any(), any(), any(), any(), any(), any()) }
    }

    /** The contact stays, and what they write after the delete starts a new chat: it isn't lost. */
    @Test
    fun `a message on its way as its chat is deleted starts a new chat`() = runTest {
        chat = chat(approved = true)
        removedWhileReceiving("Hej") { chats.deleteConversation("conv") }

        assertNotEquals(null, chat)
        assertNotEquals("conv", chat?.id)
        assertEquals(chat?.id, rows["m1"]?.conversationId)
        coVerify { notifications.showMessageNotification("peer", any(), "Hej", chat!!.id, any(), any()) }
    }

    @Test
    fun `a delete waits for a message being stored, and takes it with the chat, also when its screen goes`() = runTest {
        chat = chat(approved = true)
        val storing = CompletableDeferred<Unit>()
        coEvery { conversationDao.updatePreview(any(), any(), any(), any()) } coAnswers { storing.await() }
        val receiving = launch { receive("Hej") }
        runCurrent()
        assertEquals("conv", rows["m1"]?.conversationId)

        val delete = launch { chats.deleteConversation("conv") }
        runCurrent()
        assertEquals("conv", chat?.id)
        delete.cancel()
        storing.complete(Unit)
        receiving.join()
        delete.join()

        assertEquals(null, chat)
        assertTrue(rows.isEmpty())
        // After the message's own.
        io.mockk.coVerifyOrder {
            notifications.showMessageNotification("peer", any(), "Hej", "conv", any(), any())
            notifications.cancelNotification("conv", "peer")
        }
    }

    @Test
    fun `a name on its way as its contact is removed makes no new request`() = runTest {
        removedWhileReceiving(ProfilePayload.encode("Astrid")) { chats.removeContact("peer") }

        nothingLeft()
    }

    @Test
    fun `a message that can't be shown doesn't bring a rejected request back`() = runTest {
        chat = chat(approved = false)
        removedWhileReceiving("", incoming("m1", signature = "")) { chats.rejectMessageRequest("conv") }

        nothingLeft()
    }

    @Test
    fun `a request rejected while its sender's keys are looked up doesn't come back`() = runTest {
        chat = chat(approved = false)
        // Signed with keys we don't have: the relay is asked for them, and meanwhile it's rejected.
        coEvery { cryptoEngine.verify(any(), any(), any()) } returnsMany listOf(false, true)
        coEvery { keyVerifier.check("peer") } coAnswers {
            chats.rejectMessageRequest("conv")
            newcomersKeys
        }
        receive("Hej")

        nothingLeft()
        assertEquals(null, contact)
    }

    @Test
    fun `a request without a contact that is rejected isn't brought back by another message that can't be shown`() = runTest {
        contact = null
        chat = chat(approved = false)
        removedWhileReceiving("", incoming("m1", signature = "")) { chats.rejectMessageRequest("conv") }

        nothingLeft()
    }

    @Test
    fun `a stranger's message that can't be shown still makes a request with a note`() = runTest {
        contact = null
        receive("", incoming("m1", signature = ""))

        assertEquals(false, chat?.isApproved)
        assertEquals("REJECTED", rows["m1"]?.state)
    }

    @Test
    fun `a screen left while its delete waits isn't told that it's done`() = runTest {
        chat = chat(approved = true)
        val other = CompletableDeferred<Unit>()
        launch { arrivals.take { other.await() } }
        runCurrent()
        var wentBack = false
        val screen = launch {
            chats.deleteConversation("conv")
            wentBack = true
        }
        runCurrent()
        screen.cancel()
        other.complete(Unit)
        screen.join()

        assertEquals(null, chat)
        assertEquals(false, wentBack)
    }

    /** Accepted while offline, so their keys were never saved: no contact, but no request either. */
    @Test
    fun `a message on its way as an accepted chat without a contact is deleted starts a new chat`() = runTest {
        contact = null
        chat = chat(approved = true)
        removedWhileReceiving("Hej") { chats.deleteConversation("conv") }

        assertNotEquals(null, chat)
        assertNotEquals("conv", chat?.id)
        assertEquals(chat?.id, rows["m1"]?.conversationId)
    }

    @Test
    fun `a contact removed right after their file offer was stored isn't added again by the answer`() = runTest {
        chat = chat(approved = true)
        val storing = CompletableDeferred<Unit>()
        coEvery { conversationDao.updatePreview(any(), any(), any(), any()) } coAnswers { storing.await() }
        val receiving = launch { receive(com.sotto.app.domain.model.FilePayload.encode("", ByteArray(32), "Kvitto.pdf", "application/pdf", 10, "", direct = true)) }
        runCurrent()
        assertEquals("direct", rows["m1"]?.mediaState)
        val remove = launch { chats.removeContact("peer") }
        runCurrent()
        // The removal, next in turn, is done before the answer is looked at.
        coEvery { blockedUserDao.isBlocked("peer") } coAnswers { kotlinx.coroutines.yield(); blocked }
        storing.complete(Unit)
        receiving.join()
        remove.join()

        assertEquals(null, contact)
        assertEquals(null, chat)
        coVerify(exactly = 0) { apiService.sendMessage(any()) }
    }

    /** The same, removed a step later: the answer itself doesn't save them either. */
    @Test
    fun `word about a file to someone who isn't a contact any more saves no contact`() = runTest {
        chat = chat(approved = true)
        rows["m1"] = MessageEntity(
            id = "m1", conversationId = "conv", senderId = "peer", recipientId = "me", encryptedBody = ByteArray(0),
            nonce = ByteArray(0), plaintext = "", state = "SEEN", timestamp = 1L, expiresAt = null, isOutgoing = false,
            mediaKind = "file", mediaState = "ready",
        )
        // The store's copy comes for a file that is here: the sender is told again that we have it.
        coEvery { apiService.deleteAttachment(any()) } answers { contact = null }
        receive(com.sotto.app.domain.model.FileUpdatePayload.encode("m1", STORE_ID), incoming("m2"))

        assertEquals(null, contact)
        coVerify { apiService.deleteAttachment(STORE_ID) }
        coVerify(exactly = 0) { apiService.sendMessage(any()) }
    }

    private fun reactionToOwnMessage(): String {
        chat = chat(approved = true)
        rows["own"] = MessageEntity(
            id = "own", conversationId = "conv", senderId = "me", recipientId = "peer", encryptedBody = ByteArray(0),
            nonce = ByteArray(0), plaintext = "Hej", state = "SENT", timestamp = 1L, expiresAt = null, isOutgoing = true,
        )
        coEvery { messageDao.getOutgoingIds("conv", any()) } returns listOf("own")
        return ReactionPayload.encode(ReceiptManager.relayMessageId("me", "own"), "\u2764\ufe0f", mine = false)
    }

    @Test
    fun `a reaction on its way as its chat is deleted posts no notification for it`() = runTest {
        removedWhileReceiving(reactionToOwnMessage()) { chats.deleteConversation("conv") }

        nothingLeft()
        coVerify(exactly = 0) { messageDao.setTheirReaction(any(), any()) }
    }

    @Test
    fun `a reaction with nothing deleted is stored and notified`() = runTest {
        removedWhileReceiving(reactionToOwnMessage()) { }

        coVerify { messageDao.setTheirReaction("own", any()) }
        coVerify { notifications.showMessageNotification("peer", any(), any(), "conv", isReaction = true, reactionTo = "own") }
    }

    @Test
    fun `someone blocked as their first message comes in doesn't become a contact`() = runTest {
        contact = null
        removedWhileReceiving("Hej") { chats.blockUser("peer", "Astrid") }

        nothingLeft()
        assertEquals(null, contact)
    }

    private companion object {
        const val STORE_ID = "3f2b5c1e111142228333944455556666"
    }
}
