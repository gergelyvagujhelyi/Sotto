package com.sotto.app.call

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.sotto.app.connection.RelayConfig
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.remote.WebSocketClient
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.update.AppUpdates
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A call for a phone whose Sotto a push has just started. The app's start makes the call
 * manager, then asks for the relay connection; the connection signs in on its own threads, and
 * the relay hands over the call it kept, once. The call manager is the only one that takes call
 * signals from the socket, and it starts taking them when the main thread gets to it: a call
 * that comes before then has to wait for it.
 *
 * The real socket client against a stand-in relay and, for the tests that ring, the real call
 * manager, made in the app's order (SottoApp). There the main thread is the test's: it runs
 * nothing until the test lets it, like one that is still busy with the app's start. The caller
 * is a contact whose signatures check out (the checks themselves are stand-ins), so the offer
 * is one the phone rings for.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallSignalAtStartTest {
    private val server = MockWebServer()
    private val mainThread = StandardTestDispatcher()
    /** The relay's ends of the sockets, to close when a test is over. */
    private val relaySockets = java.util.concurrent.CopyOnWriteArrayList<WebSocket>()
    private val appUpdates = mockk<AppUpdates>(relaxed = true)
    private val ringer = mockk<IncomingRinger>(relaxed = true)
    private val keyManager = mockk<KeyManager>(relaxed = true) {
        every { getUserId() } returns "me"
        every { generateAuthToken(any()) } returns "me.1.sig.sig"
    }
    private var socket: WebSocketClient? = null
    private var manager: CallManager? = null

    @Before
    fun setUp() {
        mockkStatic(SystemClock::class, Log::class, Base64::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000 }
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        // Signatures here are plain text: "decoding" one gives its bytes, and back.
        every { Base64.decode(any<String>(), any()) } answers { firstArg<String>().toByteArray() }
        every { Base64.encodeToString(any(), any()) } answers { String(firstArg<ByteArray>()) }
        Dispatchers.setMain(mainThread)
        server.start()
        val relay = mockk<RelayConfig> { every { baseUrl } returns server.url("/").toString().trimEnd('/') }
        socket = WebSocketClient(
            relay, keyManager, mockk(relaxed = true),
            { mockk(relaxed = true) }, { mockk(relaxed = true) }, appUpdates,
        )
    }

    @After
    fun tearDown() {
        try {
            socket?.disconnect()
            relaySockets.forEach { runCatching { it.close(1001, null) } }
            // (It can complain about a socket the app had already dropped.)
            runCatching { server.shutdown() }
            // The call manager's coroutines end here, while the main thread they run on is
            // still the test's: none is left to wake up in a later test.
            manager?.stop()
            mainThread.scheduler.runCurrent()
        } finally {
            Dispatchers.resetMain()
            unmockkStatic(SystemClock::class, Log::class, Base64::class)
        }
    }

    /** The call manager as the app makes it, with the real socket client. */
    private fun callManager(): CallManager {
        val context = mockk<Context>(relaxed = true) {
            every { getSystemService(Context.AUDIO_SERVICE) } returns mockk<AudioManager>(relaxed = true)
        }
        val caller = ContactEntity(
            userId = CALLER,
            displayName = "Astrid",
            publicIdentityKey = byteArrayOf(1),
            publicSigningKey = byteArrayOf(2),
            pqcSigningKey = byteArrayOf(3),
            verified = true, // only someone the user added or accepted rings
        )
        val contacts = mockk<ContactDao>(relaxed = true) { coEvery { getByUserId(CALLER) } returns caller }
        val signatures = mockk<CryptoEngine>(relaxed = true) { coEvery { verify(any(), any(), any()) } returns true }
        val pqcSignatures = mockk<PqcProvider>(relaxed = true) { every { verify(any(), any(), any()) } returns true }
        return CallManager(
            context = context,
            apiService = mockk(relaxed = true),
            keyManager = keyManager,
            cryptoEngine = signatures,
            classicalKeyAgreement = mockk(relaxed = true),
            pqcProvider = pqcSignatures,
            webSocketClient = socket!!,
            contactDao = contacts,
            messageDao = mockk(relaxed = true),
            conversationDao = mockk(relaxed = true),
            notificationManager = mockk(relaxed = true),
            keyVerifier = mockk(relaxed = true),
            callNotifier = mockk(relaxed = true),
            blockedUserDao = mockk(relaxed = true),
            networkMonitor = mockk(relaxed = true),
            settingsRepository = mockk(relaxed = true),
            ringer = ringer,
            inPersonVerifier = mockk(relaxed = true),
            deliveryLog = mockk(relaxed = true),
            messages = { mockk(relaxed = true) },
            owedEndSignals = mockk(relaxed = true) { every { due(any()) } returns emptyList() },
            groupCalls = mockk(relaxed = true),
            groupDao = mockk(relaxed = true),
        ).also { manager = it }
    }

    /**
     * The relay: answers the sign-in and hands over the call it kept, the offer and
     * [candidates] of the caller's connection details, then says one thing more
     * ([AFTER_THE_CALL]). The socket reads in order, so once it has acted on that, it has read
     * the call.
     */
    private fun relayHandsOverACallAtSignIn(candidates: Int = 0) {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                relaySockets += webSocket
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!text.contains("\"auth\"")) return
                webSocket.send("""{"type": "auth_ok", "relay_version": "0.7.45", "app_ready": true}""")
                webSocket.send(signal("call_offer", signature = "offer"))
                repeat(candidates) { webSocket.send(signal("call_ice_candidate", signature = "candidate $it")) }
                webSocket.send("""{"type": "app_release", "version": "$AFTER_THE_CALL"}""")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
        }))
    }

    private fun signal(type: String, signature: String) =
        """{"type": "$type", "sender_id": "$CALLER", "call_id": "$CALL", "encrypted_payload": "e", """ +
            """"signature": "$signature", "pqc_signature": "p", "kem_ciphertext": "k"}"""

    /**
     * Runs what the main thread has to do until the phone rings, for [WAIT_MS] at most: the
     * signatures are checked away from it, and the call comes back to it after.
     */
    private fun runMainThreadUntilRinging(made: CallManager) {
        val until = System.nanoTime() + WAIT_MS * 1_000_000
        while (made.callState.value?.status != CallStatus.RINGING && System.nanoTime() < until) {
            mainThread.scheduler.runCurrent()
            Thread.sleep(5)
        }
    }

    private fun assertRinging(made: CallManager) {
        val call = made.callState.value
        assertTrue(
            "The phone should be ringing for the call, but its call is: $call",
            call != null && call.callId == CALL && call.direction == CallDirection.INCOMING &&
                call.status == CallStatus.RINGING,
        )
        verify { ringer.start() }
    }

    @Test
    fun `a call handed over while the main thread is still busy with the app's start rings`() {
        relayHandsOverACallAtSignIn()
        // As SottoApp does: the call manager is made, then the connection is asked for.
        val made = callManager()
        socket!!.connect()
        // The socket has signed in and read the call, and what the relay said after it.
        verify(timeout = WAIT_MS) { appUpdates.report(AFTER_THE_CALL, true) }
        assertNull(made.callState.value)
        // Only now does the main thread get to what the start left for it.
        runMainThreadUntilRinging(made)
        assertRinging(made)
    }

    @Test
    fun `a call handed over once the main thread is free rings`() {
        relayHandsOverACallAtSignIn()
        val made = callManager()
        // The main thread has done what the start left for it before the socket signs in.
        mainThread.scheduler.runCurrent()
        socket!!.connect()
        verify(timeout = WAIT_MS) { appUpdates.report(AFTER_THE_CALL, true) }
        runMainThreadUntilRinging(made)
        assertRinging(made)
    }

    @Test
    fun `all the relay keeps of a call waits for the one who reads it, in order`() = runBlocking {
        // The offer and as many connection details as the relay keeps for one phone.
        relayHandsOverACallAtSignIn(candidates = RELAY_KEEPS_AT_MOST - 1)
        val socket = socket!!
        socket.connect()
        // The socket got through all of it and on to what came after, with nobody taking the
        // call's signals yet: its reading doesn't wait for them to be taken.
        verify(timeout = WAIT_MS) { appUpdates.report(AFTER_THE_CALL, true) }
        // They are all there for the reader that comes now. They wait already, so this takes no
        // time; the limit is for a run in which they were dropped.
        val taken = withTimeoutOrNull(READ_WAIT_MS) { socket.incomingCallSignals.take(RELAY_KEEPS_AT_MOST).toList() }
        assertEquals(
            listOf("offer") + List(RELAY_KEEPS_AT_MOST - 1) { "candidate $it" },
            taken?.map { it.signature },
        )
    }

    private companion object {
        const val CALLER = "caller"
        /** Without a time at its end, so never too old to ring for (callOfferSkew). */
        const val CALL = "call-1"
        /** A version no relay has: what the stand-in relay says after the call. */
        const val AFTER_THE_CALL = "9.9.9"
        /** The relay's _MAX_PENDING_SIGNALS_PER_USER (websocket_manager.py). */
        const val RELAY_KEEPS_AT_MOST = 20
        const val WAIT_MS = 30_000L
        const val READ_WAIT_MS = 5_000L
    }
}
