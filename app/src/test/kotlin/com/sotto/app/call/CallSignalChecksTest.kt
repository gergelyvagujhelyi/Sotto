package com.sotto.app.call

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.sotto.app.connection.CallNotRung
import com.sotto.app.connection.DeliveryLog
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.remote.WebSocketClient
import com.sotto.app.data.remote.dto.CallSignalDto
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.domain.model.MessageState
import com.sotto.app.domain.repository.MessageRepository
import com.sotto.app.notification.ChatNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * How the call manager checks an incoming call's signals: their signatures away from the main
 * thread (#123), a call's signals applied in the order they came all the same, and an offer
 * from a phone whose clock is as far off as the relay allows ringing (#124), with Diagnostics
 * saying why one that doesn't ring didn't. And a call that never rang on the other phone: the
 * caller tells it, and the phone told puts it in its call history once (#126).
 *
 * The real call manager, with a main thread of its own (a single thread, as on the phone) and
 * stand-ins for the rest. The caller is a contact; its signatures are plain text, and the
 * stand-in checks say they check out.
 */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
class CallSignalChecksTest {
    private lateinit var mainThread: ExecutorCoroutineDispatcher
    private lateinit var mainThreadOf: Thread
    private val ringer = mockk<IncomingRinger>(relaxed = true)
    private val deliveryLog = mockk<DeliveryLog>(relaxed = true)
    /** The threads the signature checks ran on. */
    private val checkThreads = CopyOnWriteArrayList<Thread>()
    /** Stand-in Ed25519 check, per signature (the text of the signal's signature). */
    private var ed25519: (String) -> Boolean = { true }
    /** The caller's ML-DSA key as stored on the phone (empty: a contact stored without it). */
    private var storedMlDsaKey = byteArrayOf(3)
    /** What the relay's key lookup says (a stand-in: it is asked only when a check fails or a key is missing). */
    private var keyLookup: com.sotto.app.crypto.KeyCheck = com.sotto.app.crypto.KeyCheck.Mismatch("the stand-in's")
    /** The relay's answer to a lookup of [STRANGER]'s keys: none until a test gives one. */
    private val strangerLookup = kotlinx.coroutines.CompletableDeferred<com.sotto.app.crypto.KeyCheck>()
    private val strangerAsked = CountDownLatch(1)
    private var manager: CallManager? = null
    /** The user added Sixten ([UNVERIFIED]). */
    @Volatile private var sixtenAdded = false
    /** The chat with [NO_CHAT], a group's member, once calling them made it. */
    @Volatile private var madeChat: com.sotto.app.data.local.entity.ConversationEntity? = null
    /** What reading [NO_CHAT] or [STRANGER] from the database throws. */
    @Volatile private var contactFails: Exception? = null
    /** [STRANGER] as the user stored them since. */
    @Volatile private var strangerStored: ContactEntity? = null
    /** Where the notice of a call that didn't ring goes. */
    private val messages = mockk<MessageRepository>(relaxed = true)
    /** The chats' messages as the database holds them, by id: what the call history has. */
    private val history = ConcurrentHashMap<String, MessageEntity>()
    private val messageDao = mockk<MessageDao>(relaxed = true) {
        coEvery { getById(any()) } answers { history[firstArg()] }
        coEvery { insert(any()) } answers { firstArg<MessageEntity>().let { history[it.id] = it } }
    }
    private val notifications = mockk<ChatNotificationManager>(relaxed = true)
    /** The relay, as the call manager sends to it. */
    private val api = mockk<com.sotto.app.data.remote.ApiService>(relaxed = true)
    /** The call endings owed when the app starts (what it kept on disk the last time). */
    private var owedAtStart: List<OwedEndSignal> = emptyList()
    /** The status of the call when an ending was kept on disk, per call. */
    private val callWhenOwed = ConcurrentHashMap<String, String>()
    private var current: CallManager? = null
    /** Whether the relay socket is connected, as the call manager sees it. */
    private val relayConnected = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val owed = mockk<OwedEndSignals>(relaxed = true) {
        every { due(any()) } answers { owedAtStart }
        every { owe(any()) } answers {
            callWhenOwed[firstArg<OwedEndSignal>().callId] = current?.callState?.value?.status?.name ?: "none"
        }
    }

    @Before
    fun setUp() {
        mockkStatic(SystemClock::class, Log::class, Base64::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000 }
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        every { Base64.decode(any<String>(), any()) } answers { firstArg<String>().toByteArray() }
        every { Base64.encodeToString(any(), any()) } answers { String(firstArg<ByteArray>()) }
        mainThread = newSingleThreadContext("main")
        mainThreadOf = runBlocking(mainThread) { Thread.currentThread() }
        Dispatchers.setMain(mainThread)
    }

    @After
    fun tearDown() {
        try {
            manager?.stop()
            // What the main thread is in the middle of (the end of a call) finishes before
            // Dispatchers.Main goes: a task queued behind it runs.
            runBlocking(mainThread) {}
        } finally {
            Dispatchers.resetMain()
            mainThread.close()
            unmockkStatic(SystemClock::class, Log::class, Base64::class)
        }
    }

    private fun callManager(): CallManager {
        val context = mockk<Context>(relaxed = true) {
            every { getSystemService(Context.AUDIO_SERVICE) } returns mockk<AudioManager>(relaxed = true)
            every { getSystemService(android.net.wifi.WifiManager::class.java) } returns mockk(relaxed = true)
        }
        val caller = ContactEntity(
            userId = CALLER,
            displayName = "Astrid",
            publicIdentityKey = byteArrayOf(1),
            publicSigningKey = byteArrayOf(2),
            pqcSigningKey = storedMlDsaKey,
        )
        val contacts = mockk<ContactDao>(relaxed = true) {
            coEvery { getByUserId(CALLER) } returns caller
            coEvery { getByUserId(OTHER_CALLER) } returns caller.copy(userId = OTHER_CALLER, displayName = "Björn", verified = true)
            coEvery { getByUserId(STRANGER) } answers {
                contactFails?.let { throw it }
                strangerStored
            }
            coEvery { getByUserId(GROUP_MEMBER) } returns caller.copy(userId = GROUP_MEMBER, displayName = "Linnea", groupOnly = true)
            coEvery { upsert(any()) } answers { firstArg<ContactEntity>().let { if (it.userId == STRANGER) strangerStored = it } }
            coEvery { getByUserId(NO_CHAT) } answers {
                contactFails?.let { throw it }
                caller.copy(userId = NO_CHAT, displayName = "Elin", groupOnly = true)
            }
            coEvery { getByUserId(UNVERIFIED) } answers { caller.copy(userId = UNVERIFIED, displayName = "Sixten", verified = sixtenAdded) }
        }
        val signatures = mockk<CryptoEngine>(relaxed = true) {
            coEvery { verify(any(), any(), any()) } answers {
                checkThreads += Thread.currentThread()
                ed25519(String(secondArg<ByteArray>()))
            }
        }
        val pqcSignatures = mockk<PqcProvider>(relaxed = true) {
            every { verify(any(), any(), any()) } answers {
                checkThreads += Thread.currentThread()
                true
            }
        }
        val socket = mockk<WebSocketClient>(relaxed = true) {
            every { incomingCallSignals } returns emptyFlow()
            every { connected } returns relayConnected
        }
        // Made on the main thread, as the app does: what it starts there runs once it is made.
        return runBlocking(mainThread) { CallManager(
            context = context,
            apiService = api,
            keyManager = mockk<KeyManager>(relaxed = true) { every { getUserId() } returns "me" },
            cryptoEngine = signatures,
            classicalKeyAgreement = mockk(relaxed = true),
            pqcProvider = pqcSignatures,
            webSocketClient = socket,
            contactDao = contacts,
            messageDao = messageDao,
            conversationDao = mockk<ConversationDao>(relaxed = true) {
                coEvery { getByContactId(any()) } returns null
                // The caller has a chat with the user.
                coEvery { getByContactId(CALLER) } returns com.sotto.app.data.local.entity.ConversationEntity(
                    id = CHAT, contactId = CALLER, contactDisplayName = "Astrid", lastMessagePreview = null,
                    lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true,
                )
                coEvery { getByContactId(GROUP_MEMBER) } returns com.sotto.app.data.local.entity.ConversationEntity(
                    id = "group-chat", contactId = GROUP_MEMBER, contactDisplayName = "Linnea", lastMessagePreview = null,
                    lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true,
                )
                coEvery { getByContactId(NO_CHAT) } answers { madeChat }
                coEvery { getByContactId(STRANGER) } answers { madeChat }
                coEvery { getOrInsert(any()) } returns CHAT
                coEvery { getByIdOnce(any()) } returns null
            },
            notificationManager = notifications,
            keyVerifier = mockk<com.sotto.app.crypto.ContactKeyVerifier>(relaxed = true) {
                coEvery { check(any()) } answers { keyLookup }
                coEvery { check(STRANGER) } coAnswers {
                    strangerAsked.countDown()
                    strangerLookup.await()
                }
            },
            callNotifier = mockk(relaxed = true),
            blockedUserDao = mockk(relaxed = true),
            networkMonitor = mockk(relaxed = true),
            settingsRepository = mockk(relaxed = true),
            ringer = ringer,
            inPersonVerifier = mockk(relaxed = true),
            deliveryLog = deliveryLog,
            messages = javax.inject.Provider { messages },
            owedEndSignals = owed,
            groupCalls = mockk(relaxed = true),
            groupDao = mockk(relaxed = true),
        ) }.also { manager = it; current = it }
    }

    private fun signal(type: String, callId: String = CALL, signature: String = type, from: String = CALLER) = CallSignalDto(
        senderId = from,
        signalType = type,
        callId = callId,
        encryptedPayload = "e",
        signature = signature,
        pqcSignature = "p",
        kemCiphertext = "k",
    )

    /** The call manager's call once it is [status], or null if it isn't within [WAIT_MS]. */
    private fun CallManager.awaitCall(status: CallStatus) = runBlocking {
        withTimeoutOrNull(WAIT_MS) { callState.first { it?.status == status } }
    }

    @Test
    fun `an offer's signatures are checked away from the main thread`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        assertNotNull("The phone should ring", made.awaitCall(CallStatus.RINGING))
        assertEquals("Both signatures were checked", 2, checkThreads.size)
        assertTrue("Checked on the main thread: $checkThreads", checkThreads.none { it === mainThreadOf })
    }

    @Test
    fun `only a call from someone the user added or accepted may fill the screen`() {
        // Astrid has an accepted chat.
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        assertEquals(true, made.awaitCall(CallStatus.RINGING)?.fromTrusted)
    }

    @Test
    fun `a call from someone who is only stored, not accepted, doesn't ring but is noted`() {
        // Sixten is on this phone (from a request or a group), but the user never accepted them.
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", from = UNVERIFIED))
        coVerify(timeout = WAIT_MS, exactly = 1) { messages.noteUnacceptedCall(UNVERIFIED, CALL, any(), null) }
        // For Sixten it rings and nobody picks up.
        coVerify(timeout = WAIT_MS, exactly = 1) { api.sendCallSignal(match { it.signalType == "call_ringing" && it.callId == CALL }) }
        assertNull(made.callState.value)
        // No accepted chat comes of it (#246): the next call doesn't ring either.
        made.handleIncomingSignal(signal("call_offer", callId = REDIAL, signature = "redial", from = UNVERIFIED))
        coVerify(timeout = WAIT_MS, exactly = 1) { messages.noteUnacceptedCall(UNVERIFIED, REDIAL, any(), null) }
        assertNull(made.callState.value)
        coVerify(exactly = 0) { messageDao.insert(any()) }
    }

    @Test
    fun `a call from someone not accepted that is over already is noted, and they are told nothing`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_hangup", from = UNVERIFIED))
        made.handleIncomingSignal(signal("call_offer", from = UNVERIFIED))
        coVerify(timeout = WAIT_MS, exactly = 1) { messages.noteUnacceptedCall(UNVERIFIED, CALL, any(), null) }
        settle()
        coVerify(exactly = 0) { api.sendCallSignal(any()) }
        assertNull(made.callState.value)
    }

    @Test
    fun `a call from someone not accepted during another call leaves that call alone, and isn't answered with busy`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        assertNotNull(made.awaitCall(CallStatus.RINGING))
        made.handleIncomingSignal(signal("call_offer", callId = REDIAL, signature = "sixten", from = UNVERIFIED))
        coVerify(timeout = WAIT_MS, exactly = 1) { messages.noteUnacceptedCall(UNVERIFIED, REDIAL, any(), null) }
        made.handleIncomingSignal(signal("call_hangup", callId = REDIAL, signature = "sixten's end", from = UNVERIFIED))
        settle()
        assertEquals(CALL, made.callState.value?.callId)
        assertEquals(CallStatus.RINGING, made.callState.value?.status)
        coVerify(exactly = 0) { api.sendCallSignal(match { it.signalType == "call_busy" }) }
    }

    @Test
    fun `calling someone from their request while they call too settles on their call`() {
        val made = callManager()
        runBlocking(mainThread) { made.offerSentForTest(OUR_CALL, UNVERIFIED, "Sixten") }
        made.handleIncomingSignal(signal("call_offer", callId = "0", from = UNVERIFIED)) // the smaller id wins
        val ringing = runBlocking { withTimeoutOrNull(WAIT_MS) { made.callState.first { it?.callId == "0" } } }
        assertEquals(CallStatus.RINGING, ringing?.status)
        // Still not accepted: it can't fill the screen or go direct.
        assertEquals(false, ringing?.fromTrusted)
    }

    @Test
    fun `calling someone from their request while they call too settles on our call`() {
        val made = callManager()
        runBlocking(mainThread) { made.offerSentForTest(OUR_CALL, UNVERIFIED, "Sixten") }
        made.handleIncomingSignal(signal("call_offer", callId = "~", from = UNVERIFIED))
        settle()
        assertEquals(OUR_CALL, made.callState.value?.callId)
        coVerify(exactly = 0) { messages.noteUnacceptedCall(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `someone added while an earlier signal is still being checked rings`() {
        val offerChecked = CountDownLatch(1)
        ed25519 = { signature ->
            if (signature == "first") {
                // Sixten's offer has been looked at, and waits for its turn: now the user adds him.
                offerChecked.await(WAIT_MS, TimeUnit.MILLISECONDS)
                Thread.sleep(200)
                sixtenAdded = true
            } else offerChecked.countDown()
            true
        }
        val made = callManager()
        made.handleIncomingSignal(signal("call_hangup", callId = REDIAL, signature = "first"))
        made.handleIncomingSignal(signal("call_offer", from = UNVERIFIED))
        assertEquals(UNVERIFIED, made.awaitCall(CallStatus.RINGING)?.peerId)
    }

    /** Their phone would wait for this one to ring for their call, whose offer is gone. */
    @Test
    fun `calling back someone whose call didn't ring declines that call first, once`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", from = UNVERIFIED))
        coVerify(timeout = WAIT_MS, exactly = 1) { messages.noteUnacceptedCall(UNVERIFIED, CALL, any(), null) }
        runBlocking(mainThread) {
            made.endUnacceptedCallOf(OTHER_CALLER)
            made.endUnacceptedCallOf(UNVERIFIED)
            made.endUnacceptedCallOf(UNVERIFIED)
        }
        io.mockk.verify(exactly = 1) { owed.owe(match { it.callId == CALL && it.peerId == UNVERIFIED && it.type == "call_reject" }) }
        io.mockk.verify(exactly = 1) { owed.owe(any()) }
    }

    @Test
    fun `calling back someone who has hung up declines nothing`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", from = UNVERIFIED))
        coVerify(timeout = WAIT_MS, exactly = 1) { messages.noteUnacceptedCall(UNVERIFIED, CALL, any(), null) }
        made.handleIncomingSignal(signal("call_hangup", from = UNVERIFIED))
        settle()
        runBlocking(mainThread) { made.endUnacceptedCallOf(UNVERIFIED) }
        io.mockk.verify(exactly = 0) { owed.owe(any()) }
    }

    @Test
    fun `our call giving way to theirs still accepts them`() {
        var accepted = 0
        val made = callManager()
        runBlocking(mainThread) { made.offerSentForTest(OUR_CALL, UNVERIFIED, "Sixten", onOffering = { accepted++ }) }
        made.handleIncomingSignal(signal("call_offer", callId = "0", from = UNVERIFIED))
        runBlocking { withTimeoutOrNull(WAIT_MS) { made.callState.first { it?.callId == "0" } } }
        assertEquals(1, runBlocking(mainThread) { accepted })
    }

    @Test
    fun `a call to a group's member ended before their chat was made goes in it all the same`() {
        val made = callManager()
        runBlocking(mainThread) { made.offerSentForTest(OUR_CALL, NO_CHAT, "Elin") }
        made.hangup()
        Thread.sleep(200)
        coVerify(exactly = 0) { messageDao.insert(any()) }
        madeChat = com.sotto.app.data.local.entity.ConversationEntity(
            id = "elin-chat", contactId = NO_CHAT, contactDisplayName = "Elin", lastMessagePreview = null,
            lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true,
        )
        coVerify(timeout = WAIT_MS, exactly = 1) { messageDao.insert(match { it.id == "call-$OUR_CALL" }) }
    }

    @Test
    fun `a database error while a caller is looked at again is noted, and doesn't end the app`() {
        strangerLookup.complete(
            com.sotto.app.crypto.KeyCheck.Unknown(
                com.sotto.app.crypto.VerifiedKeys(STRANGER, byteArrayOf(1), byteArrayOf(2), byteArrayOf(4), byteArrayOf(3)),
            ),
        )
        ed25519 = {
            contactFails = IllegalStateException("closed")
            true
        }
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", from = STRANGER))
        io.mockk.verify(timeout = WAIT_MS, exactly = 1) { deliveryLog.callNotRung(com.sotto.app.connection.CallNotRung.ERROR, any(), any()) }
    }

    /** A first message that can't be read makes a request without a contact. */
    @Test
    fun `someone accepted whose keys were never stored rings, but not direct`() {
        strangerKeys()
        madeChat = com.sotto.app.data.local.entity.ConversationEntity(
            id = "chat", contactId = STRANGER, contactDisplayName = "Maja", lastMessagePreview = null,
            lastMessageTimestamp = null, unreadCount = 0, isEncrypted = true,
        )
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", from = STRANGER))
        assertEquals(STRANGER, made.awaitCall(CallStatus.RINGING)?.peerId)
        assertEquals(false, runBlocking(mainThread) { made.peerTrustedForTest() })
        assertEquals(STRANGER, strangerStored?.userId)
    }

    @Test
    fun `calls that cross with someone whose keys aren't stored store them`() {
        strangerKeys()
        val made = callManager()
        runBlocking(mainThread) { made.offerSentForTest(OUR_CALL, STRANGER, "Maja") }
        made.handleIncomingSignal(signal("call_offer", callId = "0", from = STRANGER))
        runBlocking { withTimeoutOrNull(WAIT_MS) { made.callState.first { it?.callId == "0" } } }
        settle()
        assertEquals(STRANGER, strangerStored?.userId)
        assertEquals(false, strangerStored?.verified)
    }

    private fun strangerKeys() = strangerLookup.complete(
        com.sotto.app.crypto.KeyCheck.Unknown(
            com.sotto.app.crypto.VerifiedKeys(STRANGER, byteArrayOf(1), byteArrayOf(2), byteArrayOf(4), byteArrayOf(3)),
        ),
    )

    /** The relay picks the keys looked up: they don't count once the user has the real ones. */
    @Test
    fun `a call from someone added while their keys were looked up rings only if signed with the keys added`() {
        strangerLookup.complete(
            com.sotto.app.crypto.KeyCheck.Unknown(
                com.sotto.app.crypto.VerifiedKeys(STRANGER, byteArrayOf(1), byteArrayOf(2), byteArrayOf(4), byteArrayOf(3)),
            ),
        )
        for (signingKey in listOf<Byte>(9, 2)) {
            strangerStored = null
            // Added while the signature is being checked, after the lookup.
            ed25519 = {
                strangerStored = ContactEntity(STRANGER, "Maja", byteArrayOf(1), byteArrayOf(signingKey), byteArrayOf(3), verified = true)
                true
            }
            val made = callManager()
            made.handleIncomingSignal(signal("call_offer", from = STRANGER))
            if (signingKey == 2.toByte()) assertEquals(STRANGER, made.awaitCall(CallStatus.RINGING)?.peerId)
            else {
                settle()
                assertEquals(null, made.callState.value)
            }
        }
        coVerify(exactly = 0) { messages.noteUnacceptedCall(any(), any(), any(), any(), any(), any()) }
    }

    /** Calling accepts them, so their crossing offer finds them accepted: that call stays relayed. */
    @Test
    fun `calls that cross go direct only with someone accepted before`() {
        sixtenAdded = true
        for (before in listOf(false, true, null)) { // null: not looked at yet, so not accepted by our call
            val made = callManager()
            runBlocking(mainThread) { made.offerSentForTest(OUR_CALL, UNVERIFIED, "Sixten", trusted = before) }
            made.handleIncomingSignal(signal("call_offer", callId = "0", from = UNVERIFIED))
            assertEquals("0", runBlocking { withTimeoutOrNull(WAIT_MS) { made.callState.first { it?.status == CallStatus.RINGING && it.callId == "0" } } }?.callId)
            assertEquals(before != false, runBlocking(mainThread) { made.peerTrustedForTest() })
            made.rejectCall()
        }
    }

    /** Time for what must not happen to happen. */
    private fun settle() {
        Thread.sleep(200)
        runBlocking(mainThread) {}
    }

    @Test
    fun `a call from someone known only from a group may not fill the screen, even with a chat`() {
        // Linnea called before 0.10.4: the missed call gave her an accepted chat (#246).
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", from = GROUP_MEMBER))
        val ringing = made.awaitCall(CallStatus.RINGING)
        assertNotNull("The phone should ring", ringing)
        assertEquals(false, ringing?.fromTrusted)
    }

    @Test
    fun `a call signed with new keys rings although another check has just taken them up`() {
        // Signed with keys this phone doesn't have yet; their old ones endorse them.
        val checks = java.util.concurrent.atomic.AtomicInteger()
        ed25519 = { checks.incrementAndGet() > 1 }
        keyLookup = com.sotto.app.crypto.KeyCheck.Known(
            mockk(relaxed = true),
            ContactEntity(CALLER, "Astrid", byteArrayOf(4), byteArrayOf(5), pqcSigningKey = byteArrayOf(6)),
            rotated = false,
        )
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        assertNotNull("The phone should ring", made.awaitCall(CallStatus.RINGING))
    }

    @Test
    fun `a hangup whose checks are done before its offer's still comes after the offer`() {
        val hangupChecked = CountDownLatch(1)
        ed25519 = { signature ->
            if (signature == "call_hangup") {
                hangupChecked.countDown()
            } else {
                // The offer's check is done only after the hangup's, and a moment more: long
                // enough for the hangup to be back on the main thread first.
                hangupChecked.await(WAIT_MS, TimeUnit.MILLISECONDS)
                Thread.sleep(200)
            }
            true
        }
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        made.handleIncomingSignal(signal("call_hangup"))
        // In the order they came: the phone rang, and the hangup ended that call. The other way
        // round the hangup would wait for an offer, which would then show as missed without
        // ringing: there'd be no call to end.
        val ended = made.awaitCall(CallStatus.ENDED)
        assertEquals(CALL, ended?.callId)
        assertEquals(CallDirection.INCOMING, ended?.direction)
    }

    @Test
    fun `a redial whose checks are done before the hangup's still comes after the hangup`() {
        val redialChecked = CountDownLatch(1)
        ed25519 = { signature ->
            when (signature) {
                "redial" -> redialChecked.countDown()
                "call_hangup" -> {
                    // The hangup's check is done only after the redial's, and a moment more.
                    redialChecked.await(WAIT_MS, TimeUnit.MILLISECONDS)
                    Thread.sleep(200)
                }
            }
            true
        }
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        made.handleIncomingSignal(signal("call_hangup"))
        made.handleIncomingSignal(signal("call_offer", callId = REDIAL, signature = "redial"))
        // In the order they came: the first call ended, then the redial rang. The other way round
        // the redial would find the first call ringing and get "busy".
        val ringing = runBlocking {
            withTimeoutOrNull(WAIT_MS) { made.callState.first { it?.callId == REDIAL && it.status == CallStatus.RINGING } }
        }
        assertNotNull("The redial should ring; the call is ${made.callState.value}", ringing)
    }

    @Test
    fun `someone else's call whose checks are done before a hangup's still comes after the hangup`() {
        val otherChecked = CountDownLatch(1)
        ed25519 = { signature ->
            when (signature) {
                "other" -> otherChecked.countDown()
                "call_hangup" -> {
                    otherChecked.await(WAIT_MS, TimeUnit.MILLISECONDS)
                    Thread.sleep(200)
                }
            }
            true
        }
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        made.handleIncomingSignal(signal("call_hangup"))
        made.handleIncomingSignal(signal("call_offer", callId = REDIAL, signature = "other", from = OTHER_CALLER))
        // The first call ended, then the other one rang; the other way round it would get "busy".
        val ringing = runBlocking {
            withTimeoutOrNull(WAIT_MS) { made.callState.first { it?.peerId == OTHER_CALLER && it.status == CallStatus.RINGING } }
        }
        assertNotNull("The other call should ring; the call is ${made.callState.value}", ringing)
    }

    @Test
    fun `a stranger's call doesn't ring but is noted, with their keys, and comes after an earlier hangup`() {
        strangerLookup.complete(
            com.sotto.app.crypto.KeyCheck.Unknown(
                com.sotto.app.crypto.VerifiedKeys(STRANGER, byteArrayOf(1), byteArrayOf(2), byteArrayOf(4), byteArrayOf(3)),
            ),
        )
        ed25519 = { signature ->
            if (signature == "call_hangup") {
                // The hangup's check is done only after the stranger's keys were looked up.
                strangerAsked.await(WAIT_MS, TimeUnit.MILLISECONDS)
                Thread.sleep(200)
            }
            true
        }
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        made.handleIncomingSignal(signal("call_hangup"))
        made.handleIncomingSignal(signal("call_offer", callId = REDIAL, signature = "stranger", from = STRANGER))
        coVerify(timeout = WAIT_MS, exactly = 1) {
            messages.noteUnacceptedCall(STRANGER, REDIAL, any(), match { it?.userId == STRANGER && !it.verified })
        }
        assertEquals("The first call had ended", CallStatus.ENDED, made.callState.value?.status ?: CallStatus.ENDED)
    }

    @Test
    fun `a call doesn't wait for a stranger's signal whose keys are being looked up`() {
        val made = callManager()
        // The relay doesn't answer the lookup of the stranger's keys.
        made.handleIncomingSignal(signal("call_ice_candidate", from = STRANGER))
        made.handleIncomingSignal(signal("call_offer"))
        assertNotNull("The phone should ring", made.awaitCall(CallStatus.RINGING))
    }

    @Test
    fun `an offer from a phone whose clock is 9 minutes behind rings`() {
        // The relay lets each phone's clock be 5 minutes off: two phones can be 10 apart.
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", callId = "$UUID.${System.currentTimeMillis() - 9 * 60_000}"))
        assertNotNull("The phone should ring", made.awaitCall(CallStatus.RINGING))
    }

    @Test
    fun `an offer from a phone whose clock is 9 minutes ahead rings`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", callId = "$UUID.${System.currentTimeMillis() + 9 * 60_000}"))
        assertNotNull("The phone should ring", made.awaitCall(CallStatus.RINGING))
    }

    @Test
    fun `an offer from 20 minutes ago doesn't ring, and Diagnostics says why`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", callId = "$UUID.${System.currentTimeMillis() - 20 * 60_000}"))
        verify(timeout = WAIT_MS) {
            deliveryLog.callNotRung(CallNotRung.CLOCK, match { it in 20 * 60_000L..21 * 60_000L }, any())
        }
        assertNull(made.callState.value)
    }

    @Test
    fun `an offer whose signature doesn't check out doesn't ring, and Diagnostics says why`() {
        ed25519 = { false }
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        verify(timeout = WAIT_MS) { deliveryLog.callNotRung(CallNotRung.SIGNATURE, any(), any()) }
        assertNull(made.callState.value)
    }

    @Test
    fun `an offer 14 minutes ahead of the phone's clock doesn't ring, and Diagnostics says it was ahead`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer", callId = "$UUID.${System.currentTimeMillis() + 14 * 60_000}"))
        verify(timeout = WAIT_MS) {
            deliveryLog.callNotRung(CallNotRung.CLOCK, match { it in -14 * 60_000L..-13 * 60_000L }, any())
        }
        assertNull(made.callState.value)
    }

    @Test
    fun `an offer from a contact whose ML-DSA key can't be looked up is said to lack keys`() {
        storedMlDsaKey = byteArrayOf()
        keyLookup = com.sotto.app.crypto.KeyCheck.Unavailable
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        verify(timeout = WAIT_MS) { deliveryLog.callNotRung(CallNotRung.NO_KEYS, any(), any()) }
        assertNull(made.callState.value)
    }

    @Test
    fun `an offer whose signature fails while the caller's new keys can't be looked up is said to lack keys`() {
        ed25519 = { false }
        keyLookup = com.sotto.app.crypto.KeyCheck.Unavailable
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        verify(timeout = WAIT_MS) { deliveryLog.callNotRung(CallNotRung.NO_KEYS, any(), any()) }
        assertNull(made.callState.value)
    }

    @Test
    fun `another signal that doesn't check out leaves Diagnostics alone`() {
        ed25519 = { false }
        callManager().handleIncomingSignal(signal("call_ice_candidate"))
        // Dropped (its keys weren't changed ones either): Diagnostics would have been told by now.
        verify(timeout = WAIT_MS) { Log.w(any(), match<String> { it.startsWith("Call signal signature verification failed") }, any()) }
        verify(exactly = 0) { deliveryLog.callNotRung(any(), any(), any()) }
    }

    // --- A call that never rang on the other phone (#126)

    /** Our call [OUR_CALL] to [CALLER], its offer out, as the call screen starts it. */
    private fun CallManager.calling() = runBlocking(mainThread) { offerSentForTest(OUR_CALL, CALLER, "Astrid") }

    /** The user hangs up, on the main thread as the call screen does. */
    private fun CallManager.hangUp() = runBlocking(mainThread) { hangup() }

    /**
     * No missed-call notice went out. The notice is sent from a coroutine of its own once the call
     * has ended, so there is nothing to wait for when it rightly isn't sent: a moment is given for
     * one that wrongly is. (A slow machine can only make this miss a notice, never fail wrongly.)
     */
    private fun assertNoNotice() {
        Thread.sleep(300)
        coVerify(exactly = 0) { messages.sendMissedCallNotice(any(), any()) }
    }

    /** Waits until the call is in its chat's history: what is decided as it ends has been, by then. */
    private fun awaitRecorded(callId: String): MessageEntity? = runBlocking {
        withTimeoutOrNull(WAIT_MS) {
            while (history["call-$callId"] == null) kotlinx.coroutines.delay(5)
            history["call-$callId"]
        }
    }

    @Test
    fun `the recipient timing out after an answer and a late ringing signal is not a missed call`() {
        val made = callManager()
        made.calling()
        made.handleIncomingSignal(signal("call_answer", callId = OUR_CALL))
        made.handleIncomingSignal(signal("call_ringing", callId = OUR_CALL))
        made.handleIncomingSignal(signal("call_hangup", callId = OUR_CALL))
        assertEquals(MessageState.CALL_FAILED.name, awaitRecorded(OUR_CALL)?.state)
    }

    @Test
    fun `a call of ours that nothing came back for tells the other phone it was missed`() {
        val made = callManager()
        made.calling()
        made.hangUp()
        coVerify(timeout = WAIT_MS) { messages.sendMissedCallNotice(CALLER, OUR_CALL) }
    }

    @Test
    fun `a call of ours that rang on the other phone tells it nothing`() {
        val made = callManager()
        made.calling()
        made.handleIncomingSignal(signal("call_ringing", callId = OUR_CALL))
        assertNotNull("The other phone should ring", made.awaitCall(CallStatus.RINGING))
        made.hangUp()
        assertNotNull(awaitRecorded(OUR_CALL))
        assertNoNotice()
    }

    @Test
    fun `a call of ours ended while the other phone's ringing is still being checked tells it nothing`() {
        val hungUp = CountDownLatch(1)
        ed25519 = { signature ->
            // The ringing's check is held until the user has hung up.
            if (signature == "call_ringing") hungUp.await(WAIT_MS, TimeUnit.MILLISECONDS)
            true
        }
        val made = callManager()
        made.calling()
        made.handleIncomingSignal(signal("call_ringing", callId = OUR_CALL))
        made.hangUp()
        hungUp.countDown()
        assertNotNull(awaitRecorded(OUR_CALL))
        assertNoNotice()
    }

    @Test
    fun `a call of ours the other phone was busy for tells it nothing`() {
        val made = callManager()
        made.calling()
        made.handleIncomingSignal(signal("call_busy", callId = OUR_CALL))
        assertEquals(MessageState.CALL_OUTGOING_MISSED.name, awaitRecorded(OUR_CALL)?.state)
        coVerify(exactly = 0) { messages.sendMissedCallNotice(any(), any()) }
    }

    @Test
    fun `a call told of goes in the history as missed, at the time it started, with a notification`() {
        val made = callManager()
        val started = System.currentTimeMillis() - 90_000
        val callId = "$UUID.$started"
        runBlocking { made.recordMissedCallNotice(CALLER, callId, sentAt = started + 61_000) }
        val row = history["call-$callId"]
        assertEquals(MessageState.CALL_MISSED.name, row?.state)
        assertEquals(started, row?.timestamp)
        assertEquals(CALLER, row?.senderId)
        coVerify { notifications.showMissedCallNotification(CALLER, "Astrid", CHAT) }
    }

    @Test
    fun `a call told of by someone known only from a group adds nothing`() {
        val made = callManager()
        val callId = "$UUID.${System.currentTimeMillis()}"
        runBlocking { made.recordMissedCallNotice(GROUP_MEMBER, callId, System.currentTimeMillis()) }
        coVerify(exactly = 0) { messageDao.insert(any()) }
        coVerify(exactly = 0) { notifications.showMissedCallNotification(any(), any(), any()) }
    }

    @Test
    fun `a call told of by someone not verified whose chat is gone adds nothing`() {
        val made = callManager()
        val callId = "$UUID.${System.currentTimeMillis()}"
        runBlocking { made.recordMissedCallNotice(UNVERIFIED, callId, System.currentTimeMillis()) }
        coVerify(exactly = 0) { messageDao.insert(any()) }
        coVerify(exactly = 0) { notifications.showMissedCallNotification(any(), any(), any()) }
    }

    @Test
    fun `a call told of twice is in the history once`() {
        val made = callManager()
        val callId = "$UUID.${System.currentTimeMillis()}"
        runBlocking {
            listOf(
                async(Dispatchers.Default) { made.recordMissedCallNotice(CALLER, callId, System.currentTimeMillis()) },
                async(Dispatchers.Default) { made.recordMissedCallNotice(CALLER, callId, System.currentTimeMillis()) },
            ).awaitAll()
        }
        coVerify(exactly = 1) { messageDao.insert(match { it.id == "call-$callId" }) }
        coVerify(exactly = 1) { notifications.showMissedCallNotification(any(), any(), any()) }
    }

    @Test
    fun `a call told of that is in the history already adds nothing`() {
        val made = callManager()
        val callId = "$UUID.${System.currentTimeMillis()}"
        // It rang here, and was answered.
        history["call-$callId"] = MessageEntity(
            id = "call-$callId", conversationId = CHAT, senderId = CALLER, recipientId = "me",
            encryptedBody = ByteArray(0), nonce = ByteArray(0), plaintext = "42",
            state = MessageState.CALL_INCOMING.name, timestamp = 1L, expiresAt = null, isOutgoing = false,
        )
        runBlocking { made.recordMissedCallNotice(CALLER, callId, System.currentTimeMillis()) }
        assertEquals(MessageState.CALL_INCOMING.name, history["call-$callId"]?.state)
        coVerify(exactly = 0) { messageDao.insert(any()) }
        coVerify(exactly = 0) { notifications.showMissedCallNotification(any(), any(), any()) }
    }

    @Test
    fun `a call told of while it rings here is left to the call`() {
        val made = callManager()
        val callId = "$UUID.${System.currentTimeMillis()}"
        made.handleIncomingSignal(signal("call_offer", callId = callId))
        assertNotNull("The phone should ring", made.awaitCall(CallStatus.RINGING))
        runBlocking { made.recordMissedCallNotice(CALLER, callId, System.currentTimeMillis()) }
        assertNull(history["call-$callId"])
        coVerify(exactly = 0) { notifications.showMissedCallNotification(any(), any(), any()) }
    }

    @Test
    fun `a call told of before its offer comes doesn't ring when the offer does`() {
        val made = callManager()
        val callId = "$UUID.${System.currentTimeMillis()}"
        runBlocking { made.recordMissedCallNotice(CALLER, callId, System.currentTimeMillis()) }
        made.handleIncomingSignal(signal("call_offer", callId = callId))
        // The offer is taken as one whose call is over: it would look for the call in the history.
        coVerify(timeout = WAIT_MS, exactly = 2) { messageDao.getById("call-$callId") }
        assertNull(made.callState.value)
        coVerify(exactly = 1) { messageDao.insert(any()) }
        coVerify(exactly = 1) { notifications.showMissedCallNotification(any(), any(), any()) }
    }

    @Test
    fun `a call told of while its entry from ringing here is being written isn't written twice`() {
        // The call's entry is held up on its way to the database (only the first write of it).
        val writing = java.util.concurrent.CountDownLatch(1)
        val written = kotlinx.coroutines.CompletableDeferred<Unit>()
        val firstWrite = java.util.concurrent.atomic.AtomicBoolean(true)
        coEvery { messageDao.insert(any()) } coAnswers {
            val row = firstArg<MessageEntity>()
            if (row.id == "call-$CALL" && firstWrite.getAndSet(false)) {
                writing.countDown()
                written.await()
            }
            history[row.id] = row
        }
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        assertNotNull("The phone should ring", made.awaitCall(CallStatus.RINGING))
        made.handleIncomingSignal(signal("call_hangup"))
        assertTrue("The call's entry should be on its way", writing.await(WAIT_MS, TimeUnit.MILLISECONDS))
        // The caller calls again at once: this phone's call is that one now.
        made.handleIncomingSignal(signal("call_offer", callId = REDIAL, signature = "redial"))
        runBlocking { withTimeoutOrNull(WAIT_MS) { made.callState.first { it?.callId == REDIAL } } }
        runBlocking { made.recordMissedCallNotice(CALLER, CALL, System.currentTimeMillis()) }
        written.complete(Unit)
        assertNotNull(awaitRecorded(CALL))
        coVerify(exactly = 1) { messageDao.insert(match { it.id == "call-$CALL" }) }
        coVerify(exactly = 1) { notifications.showMissedCallNotification(any(), any(), any()) }
    }

    @Test
    fun `a call told of has the time in its id, unless that time can't be the call's`() {
        val sentAt = 1_765_300_000_000L
        assertEquals(sentAt - 70_000, missedCallTime("$UUID.${sentAt - 70_000}", sentAt))
        // The caller's clock ahead of the relay's.
        assertEquals(sentAt, missedCallTime("$UUID.${sentAt + 60_000}", sentAt))
        assertEquals(sentAt, missedCallTime("$UUID.${sentAt - MISSED_CALL_NOTICE_WINDOW_MS - 1}", sentAt))
        assertEquals(sentAt, missedCallTime("call-1", sentAt))
    }

    // --- The signal that ends a call (2026-12-12: a hangup that never went out)

    /** What the call manager sent to the relay: "type callId recipient". */
    private fun sentToRelay(): List<String> = mutableListOf<com.sotto.app.data.remote.dto.CallSignalRequest>().also { sent ->
        coVerify(atLeast = 0) { api.sendCallSignal(capture(sent)) }
    }.map { "${it.signalType} ${it.callId} ${it.recipientId}" }

    @Test
    fun `ICE failure before connecting tells the peer once before tearing down the call`() {
        val made = callManager()
        val ice = made.calling()
        made.handleIncomingSignal(signal("call_answer", callId = OUR_CALL))
        assertNotNull(runBlocking { withTimeoutOrNull(WAIT_MS) { made.callState.first { it?.answered == true } } })
        runBlocking(mainThread) {
            repeat(2) { ice(org.webrtc.PeerConnection.IceConnectionState.FAILED) }
        }
        assertEquals(MessageState.CALL_FAILED.name, awaitRecorded(OUR_CALL)?.state)
        assertEquals(CallStatus.CONNECTING.name, callWhenOwed[OUR_CALL])
        coVerify(timeout = WAIT_MS) { owed.paid(OUR_CALL) }
        assertEquals(1, sentToRelay().count { it == "call_hangup $OUR_CALL $CALLER" })
    }

    @Test
    fun `a hangup is kept on disk before the call is taken down, and forgotten once the relay has it`() {
        val made = callManager()
        made.calling()
        made.hangUp()
        coVerify(timeout = WAIT_MS) { owed.paid(OUR_CALL) }
        assertTrue("Kept while the call was still on: ${callWhenOwed[OUR_CALL]}", callWhenOwed[OUR_CALL] in LIVE)
        assertTrue(sentToRelay().toString(), "call_hangup $OUR_CALL $CALLER" in sentToRelay())
        // The call's service waits for it: counted from before the call ended until it was sent.
        verify { owed.started() }
        verify(timeout = WAIT_MS) { owed.finished() }
    }

    @Test
    fun `a hangup the relay refused stays owed`() {
        coEvery { api.sendCallSignal(any()) } throws com.sotto.app.data.remote.ApiHttpException(429, "Rate limit exceeded")
        val made = callManager()
        made.calling()
        made.hangUp()
        verify(timeout = WAIT_MS) { owed.finished() }
        verify(exactly = 0) { owed.paid(any()) }
    }

    @Test
    fun `a decline is kept on disk before the call is taken down`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_offer"))
        assertNotNull(made.awaitCall(CallStatus.RINGING))
        runBlocking(mainThread) { made.rejectCall() }
        coVerify(timeout = WAIT_MS) { owed.paid(CALL) }
        assertTrue("Kept while the call was still on: ${callWhenOwed[CALL]}", callWhenOwed[CALL] in LIVE)
        assertTrue("call_reject $CALL $CALLER" in sentToRelay())
    }

    @Test
    fun `a hangup owed when the app last ended goes out as it starts`() {
        owedAtStart = listOf(OwedEndSignal("ended-call", CALLER, "call_hangup", System.currentTimeMillis() - 5_000, senderId = "me"))
        callManager()
        coVerify(timeout = WAIT_MS) { owed.paid("ended-call") }
        assertTrue(sentToRelay().toString(), "call_hangup ended-call $CALLER" in sentToRelay())
    }

    @Test
    fun `a reconnect of a call this phone doesn't have is answered with a hangup, once for a burst of them`() {
        val made = callManager()
        made.handleIncomingSignal(signal("call_ice_restart", callId = "gone", signature = "restart 1"))
        coVerify(timeout = WAIT_MS) { api.sendCallSignal(match { it.signalType == "call_hangup" && it.callId == "gone" && it.recipientId == CALLER }) }
        // The other phone asks again a moment later: one answer is enough for now.
        made.handleIncomingSignal(signal("call_ice_restart", callId = "gone", signature = "restart 2"))
        Thread.sleep(300)
        assertEquals(listOf("call_hangup gone $CALLER"), sentToRelay())
        // Not kept on disk: it isn't this phone's call to end.
        verify(exactly = 0) { owed.owe(any()) }
    }

    @Test
    fun `a hangup that failed goes out when the relay socket connects again`() {
        owedAtStart = listOf(OwedEndSignal("ended-call", CALLER, "call_hangup", System.currentTimeMillis() - 5_000, senderId = "me"))
        // Refused at the start (a key rotation was pending, say), then let through.
        coEvery { api.sendCallSignal(any()) } throws com.sotto.app.data.remote.ApiHttpException(401, "Unauthorized") andThen
            mockk<com.sotto.app.data.remote.dto.CallSignalResponse>(relaxed = true)
        callManager()
        verify(timeout = WAIT_MS) { owed.finished() }
        verify(exactly = 0) { owed.paid(any()) }
        relayConnected.value = true
        coVerify(timeout = WAIT_MS) { owed.paid("ended-call") }
    }

    @Test
    fun `a hangup the relay refused for a moment is tried again while nothing else changes`() {
        // Refused once (a key rotation pending), then let through; the socket and the network
        // stay as they are, so only the retry can send it.
        coEvery { api.sendCallSignal(any()) } throws com.sotto.app.data.remote.ApiHttpException(401, "Unauthorized") andThen
            mockk<com.sotto.app.data.remote.dto.CallSignalResponse>(relaxed = true)
        val made = callManager()
        made.calling()
        every { owed.due(any()) } answers { listOf(OwedEndSignal(OUR_CALL, CALLER, "call_hangup", System.currentTimeMillis(), senderId = "me")) }
        made.hangUp()
        coVerify(timeout = WAIT_MS) { owed.paid(OUR_CALL) }
        assertEquals(listOf("call_hangup $OUR_CALL $CALLER", "call_hangup $OUR_CALL $CALLER"), sentToRelay())
    }

    @Test
    fun `a hangup refused for good is forgotten, not tried again`() {
        // The other account is gone.
        coEvery { api.sendCallSignal(any()) } throws com.sotto.app.data.remote.ApiHttpException(404, "Not found")
        val made = callManager()
        made.calling()
        made.hangUp()
        coVerify(timeout = WAIT_MS) { owed.paid(OUR_CALL) }
        Thread.sleep(300)
        assertEquals(listOf("call_hangup $OUR_CALL $CALLER"), sentToRelay())
    }

    @Test
    fun `a hangup owed by an account deleted since isn't sent by the new one`() {
        owedAtStart = listOf(OwedEndSignal("old-call", CALLER, "call_hangup", System.currentTimeMillis() - 5_000, senderId = "old me"))
        callManager()
        coVerify(timeout = WAIT_MS) { owed.paid("old-call") }
        Thread.sleep(300)
        assertEquals(emptyList<String>(), sentToRelay())
    }

    @Test
    fun `a stranger's reconnect isn't answered`() {
        strangerLookup.complete(
            com.sotto.app.crypto.KeyCheck.Unknown(
                com.sotto.app.crypto.VerifiedKeys(STRANGER, byteArrayOf(1), byteArrayOf(2), byteArrayOf(4), byteArrayOf(3)),
            ),
        )
        val made = callManager()
        made.handleIncomingSignal(signal("call_ice_restart", callId = "made-up", signature = "restart", from = STRANGER))
        // A contact's reconnect after it, answered: the stranger's was handled by then.
        made.handleIncomingSignal(signal("call_ice_restart", callId = "gone", signature = "contact's"))
        coVerify(timeout = WAIT_MS) { api.sendCallSignal(match { it.callId == "gone" }) }
        Thread.sleep(300)
        assertEquals(listOf("call_hangup gone $CALLER"), sentToRelay())
    }

    @Test
    fun `reconnects of many made-up calls from one contact get one answer`() {
        val made = callManager()
        repeat(5) { made.handleIncomingSignal(signal("call_ice_restart", callId = "made-up-$it", signature = "restart $it")) }
        coVerify(timeout = WAIT_MS) { api.sendCallSignal(match { it.signalType == "call_hangup" }) }
        Thread.sleep(300)
        assertEquals(1, sentToRelay().size)
    }

    @Test
    fun `a reconnect of the call this phone has isn't answered with a hangup`() {
        val made = callManager()
        made.calling()
        made.handleIncomingSignal(signal("call_ice_restart", callId = OUR_CALL, signature = "restart"))
        Thread.sleep(300)
        assertTrue(sentToRelay().toString(), sentToRelay().none { it.startsWith("call_hangup") })
    }

    @Test
    fun `someone else's reconnect of this phone's call isn't answered`() {
        val made = callManager()
        made.calling()
        made.handleIncomingSignal(signal("call_ice_restart", callId = OUR_CALL, signature = "restart", from = OTHER_CALLER))
        Thread.sleep(300)
        assertTrue(sentToRelay().toString(), sentToRelay().none { it.startsWith("call_hangup") })
    }

    @Test
    fun `answers to reconnects come once in five seconds per call`() {
        val answers = EndedCallAnswers()
        assertTrue(answers.answerDue("a|1", 1_000))
        assertTrue("Another call", answers.answerDue("b|2", 1_000))
        assertTrue(!answers.answerDue("a|1", 5_999))
        assertTrue("Again once five seconds have passed", answers.answerDue("a|1", 6_000))
        // The clock set back: what can't be dated doesn't hold an answer back.
        assertTrue(answers.answerDue("b|2", 500))
    }

    private companion object {
        const val CALLER = "caller"
        const val OTHER_CALLER = "other-caller"
        /** Not a contact: their keys are looked up on the relay. */
        const val STRANGER = "stranger"
        const val NO_CHAT = "no-chat"
        /** Known only from a group they share with the user (ContactEntity.groupOnly). */
        const val GROUP_MEMBER = "group-member"
        /** A contact not verified, with no chat on the phone (it was deleted). */
        const val UNVERIFIED = "unverified"
        /** Without a time at its end, so never too old to ring for. */
        const val CALL = "call-1"
        const val REDIAL = "call-2"
        const val UUID = "3f2b5c1e-1111-4222-8333-944455556666"
        const val WAIT_MS = 10_000L
        /** A call of ours. */
        const val OUR_CALL = "$UUID.1765300000000"
        const val CHAT = "chat"
        /** The statuses of a call that isn't over, by name. */
        val LIVE = setOf(CallStatus.RINGING.name, CallStatus.CONNECTING.name, CallStatus.CONNECTED.name)
    }
}
