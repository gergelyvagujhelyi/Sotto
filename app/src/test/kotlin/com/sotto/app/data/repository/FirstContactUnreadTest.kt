package com.sotto.app.data.repository

import android.content.Context
import com.sotto.app.R
import com.sotto.app.crypto.ContactKeyVerifier
import com.sotto.app.crypto.KeyCheck
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.SessionResetSender
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.data.local.dao.BlockedUserDao
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.local.entity.ConversationEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.PendingMessageDto
import com.sotto.app.domain.model.MissedCallPayload
import com.sotto.app.domain.model.ProfilePayload
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * What the chat list counts as unread when someone new gets in touch. Their name comes first
 * and makes the message request, with "Wants to connect" where the last message would be;
 * that line is no message, so only what they write counts.
 */
class FirstContactUnreadTest {
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val contactDao = mockk<ContactDao>(relaxed = true)
    private val apiService = mockk<ApiService>(relaxed = true)
    private val cryptoEngine = mockk<CryptoEngine>(relaxed = true)
    private val keyManager = mockk<KeyManager>(relaxed = true)
    private val pqcProvider = mockk<PqcProvider>(relaxed = true)
    private val keyVerifier = mockk<ContactKeyVerifier>(relaxed = true)
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    private val calls = mockk<com.sotto.app.call.CallManager>(relaxed = true)
    /** The turn a request being accepted takes too (ConversationRepositoryImpl). */
    private val arrivals = ArrivalTurn()
    private lateinit var repo: MessageRepositoryImpl

    /** The newcomer and their chat's row, as the database would hold them: neither exists yet. */
    private var contact: ContactEntity? = null
    private var chat: ConversationEntity? = null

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

        // Nobody we know: the relay's keys for them are trusted on first use.
        coEvery { keyVerifier.check("peer") } returns KeyCheck.Unknown(
            VerifiedKeys("peer", ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(1184) { 4 }, ByteArray(1952) { 3 }),
        )
        coEvery { contactDao.getByUserId("peer") } answers { contact }
        coEvery { contactDao.upsert(any()) } answers { contact = firstArg() }
        coEvery { conversationDao.getByContactId("peer") } answers { chat }
        coEvery { conversationDao.getByIdOnce(any()) } answers { chat?.takeIf { it.id == firstArg<String>() } }
        coEvery { conversationDao.getOrInsert(any()) } answers {
            val row = chat ?: firstArg<ConversationEntity>().also { chat = it }
            row.id
        }
        coEvery { conversationDao.updatePreview(any(), any(), any(), any()) } answers {
            val row = chat!!
            assertEquals(row.id, firstArg<String>())
            chat = row.copy(
                lastMessagePreview = secondArg(),
                lastMessageTimestamp = thirdArg(),
                unreadCount = row.unreadCount + arg<Int>(3),
            )
        }

        repo = MessageRepositoryImpl(
            messageDao = mockk<MessageDao>(relaxed = true) { coEvery { getById(any()) } returns null },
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
            blockedUserDao = mockk<BlockedUserDao>(relaxed = true) { coEvery { isBlocked(any()) } returns false },
            contactNames = mockk<ContactNameStore>(relaxed = true),
            mediaStore = mockk<com.sotto.app.data.media.MediaStore>(relaxed = true),
            fileDrop = mockk<com.sotto.app.data.media.FileDrop>(relaxed = true),
            transfers = mockk<com.sotto.app.worker.FileTransfers>(relaxed = true),
            context = mockk<Context>(relaxed = true) {
                every { getString(R.string.chat_preview_wants_to_connect) } returns "Wants to connect"
            },
            groups = javax.inject.Provider { mockk<GroupRepositoryImpl>(relaxed = true) },
            resend = mockk<com.sotto.app.worker.ResendScheduler>(relaxed = true),
            backgroundOffers = mockk<com.sotto.app.connection.BackgroundOfferStore>(relaxed = true),
            receiveRetries = ReceiveRetries.inMemory(),
            deliveryLog = mockk<com.sotto.app.connection.DeliveryLog>(relaxed = true),
            calls = javax.inject.Provider { calls },
            arrivals = arrivals,
        )
    }

    @After
    fun tearDown() = unmockkAll()

    private fun fromPeer(id: String) = PendingMessageDto(
        messageId = id, senderId = "peer",
        encryptedBody = b64(byteArrayOf(1, 2, 3)), nonce = b64("""{"dh":"x"}""".toByteArray()),
        signature = b64(ByteArray(64)), pqcSignature = b64(ByteArray(8)), timestamp = 1_000L,
    )

    /** The relay hands over these, in this order: what each says once decrypted. */
    private suspend fun receive(vararg decrypted: String) {
        coEvery { cryptoEngine.decrypt(any(), any()) } returnsMany decrypted.map { it.toByteArray() }
        coEvery { apiService.fetchPendingMessages() } returns decrypted.indices.map { fromPeer("m$it") }
        repo.fetchPendingAndWait()
    }

    @Test
    fun `a newcomer's name and first message are one unread message, not two`() = runTest {
        receive(ProfilePayload.encode("Cecilia"), "Hej Astrid")

        assertEquals("Hej Astrid", chat?.lastMessagePreview)
        assertEquals(1, chat?.unreadCount)
    }

    @Test
    fun `a newcomer's name alone makes a request and a notification, with nothing unread`() = runTest {
        receive(ProfilePayload.encode("Cecilia"))

        assertEquals("Wants to connect", chat?.lastMessagePreview)
        assertEquals(false, chat?.isApproved)
        assertEquals(0, chat?.unreadCount)
        coVerify { notifications.showMessageNotification("peer", any(), "Wants to connect", chat!!.id) }
    }

    @Test
    fun `each message a newcomer writes counts once`() = runTest {
        receive(ProfilePayload.encode("Cecilia"), "Hej Astrid", "Är du där?")

        assertEquals("Är du där?", chat?.lastMessagePreview)
        assertEquals(2, chat?.unreadCount)
    }

    @Test
    fun `a newcomer added here just as their name comes in gets no Wants to connect notification`() = runTest {
        // Another turn is going on (#112); the name waits for it, and makes no chat meanwhile.
        val other = kotlinx.coroutines.CompletableDeferred<Unit>()
        val accept = launch { arrivals.take { other.await() } }
        runCurrent()
        val receiving = launch { receive(ProfilePayload.encode("Cecilia")) }
        runCurrent()
        assertEquals(null, chat)

        // The user adds them here meanwhile: their chat is made accepted (getOrCreateConversation),
        // and a "Wants to connect" posted now would stay, with no request to answer.
        chat = ConversationEntity(
            id = "conv", contactId = "peer", contactDisplayName = "Cecilia", lastMessagePreview = null,
            lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true, isApproved = true,
        )
        other.complete(Unit)
        accept.join()
        receiving.join()

        assertEquals("Wants to connect", chat?.lastMessagePreview)
        coVerify(exactly = 0) { notifications.showMessageNotification(any(), any(), any(), any(), any(), any()) }
    }

    private fun known(verified: Boolean) = ContactEntity(
        userId = "peer", displayName = "Cecilia",
        publicIdentityKey = ByteArray(32) { 1 }, publicSigningKey = ByteArray(32) { 2 },
        pqcSigningKey = ByteArray(1952) { 3 }, verified = verified,
    )

    /**
     * A contact whose chat was deleted here (the contact stays) and who added the user again.
     * Verified, they need no request: the chat is back at once. Its line is no more a message
     * than a request's is (or a missed call's, which isn't counted either).
     */
    @Test
    fun `a verified contact's name alone makes a chat at once, with a notification and nothing unread`() = runTest {
        contact = known(verified = true)

        receive(ProfilePayload.encode("Cecilia"))

        assertEquals("Wants to connect", chat?.lastMessagePreview)
        assertEquals(true, chat?.isApproved)
        assertEquals(0, chat?.unreadCount)
        coVerify { notifications.showMessageNotification("peer", any(), "Wants to connect", chat!!.id) }
    }

    @Test
    fun `a name from someone who has a chat already leaves the chat list as it is`() = runTest {
        contact = known(verified = false)
        val before = ConversationEntity(
            id = "conv", contactId = "peer", contactDisplayName = "Cecilia", lastMessagePreview = "Hej",
            lastMessageTimestamp = 500L, unreadCount = 0, isEncrypted = true,
        )
        chat = before

        receive(ProfilePayload.encode("Cecilia"))

        assertEquals(before, chat)
        coVerify(exactly = 0) { notifications.showMessageNotification(any(), any(), any(), any(), any(), any()) }
    }

    /** A contact's call that never rang here (#126) goes to the call history, at the relay's time for it. */
    @Test
    fun `a contact's notice of a call that didn't ring goes to the call history`() = runTest {
        contact = known(verified = false)

        receive(MissedCallPayload.encode(CALL))

        coVerify { calls.recordMissedCallNotice("peer", CALL, 1_000L) }
        assertEquals(null, chat)
    }

    /** As when a stranger's call rings and is missed: no trace, and they don't become a contact. */
    @Test
    fun `a newcomer's notice of a call that didn't ring makes no contact and no chat`() = runTest {
        receive(MissedCallPayload.encode(CALL))

        assertEquals(null, contact)
        assertEquals(null, chat)
        coVerify(exactly = 0) { calls.recordMissedCallNotice(any(), any(), any()) }
        coVerify(exactly = 0) { notifications.showMessageNotification(any(), any(), any(), any(), any(), any()) }
    }

    private companion object {
        const val CALL = "3f2b5c1e-1111-4222-8333-944455556666.1765300000000"
    }
}
