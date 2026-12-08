package com.sotto.app.connection

import android.app.Application
import android.os.SystemClock
import android.util.Log
import com.sotto.app.call.CallManager
import com.sotto.app.crypto.KeyManager
import com.sotto.app.data.remote.WebSocketClient
import com.sotto.app.data.remote.dto.CallSignalDto
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.PrivacySettings
import com.sotto.app.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A call to a phone whose app isn't running: the relay keeps the call and pushes, the push
 * starts Sotto in the background, Sotto connects its socket, and the relay hands the call over
 * once the socket has signed in. The real socket client and the real connection policy, against
 * a stand-in relay that takes its time to answer the sign-in (a slow network, a busy relay).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WakeSocketTest {
    private val server = MockWebServer()
    private val mainThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val relayTimer = Executors.newSingleThreadScheduledExecutor()
    private val listening = CoroutineScope(Dispatchers.Default)
    /** The relay's ends of the sockets, to close when a test is over. */
    private val relaySockets = java.util.concurrent.CopyOnWriteArrayList<WebSocket>()
    private lateinit var socket: WebSocketClient
    private lateinit var policy: RelayConnectionPolicy
    /** Added to the phone's uptime clock: a test moves it on to stand for time spent paused. */
    @Volatile private var clockAheadMs = 0L
    /** Sign-ins the relay has seen. */
    private val signIns = java.util.concurrent.atomic.AtomicInteger()

    @Before
    fun setUp() {
        mockkStatic(SystemClock::class, Log::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000 + clockAheadMs }
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        Dispatchers.setMain(mainThread)
        server.start()

        val keyManager = mockk<KeyManager>(relaxed = true) {
            every { getUserId() } returns "me"
            every { generateAuthToken(any()) } returns "me.1.sig.sig"
        }
        val relay = mockk<RelayConfig> { every { baseUrl } returns server.url("/").toString().trimEnd('/') }
        socket = WebSocketClient(
            relay, keyManager, mockk(relaxed = true),
            { mockk(relaxed = true) }, { mockk(relaxed = true) }, mockk(relaxed = true),
        )
        val settings = mockk<SettingsRepository> {
            every { getPrivacySettings() } returns flowOf(PrivacySettings(backgroundConnection = false))
        }
        val callManager = mockk<CallManager> { every { callState } returns MutableStateFlow<CallState?>(null) }
        val network = mockk<DefaultNetworkMonitor> { every { defaultNetwork } returns MutableStateFlow<Long?>(null) }
        policy = RelayConnectionPolicy(socket, settings, { callManager }, network, ActiveTransfers())
    }

    @After
    fun tearDown() {
        socket.disconnect()
        listening.cancel()
        relayTimer.shutdownNow()
        relaySockets.forEach { runCatching { it.close(1001, null) } }
        try {
            server.shutdown()
        } catch (_: java.io.IOException) {
            // A socket the app had already dropped: nothing left to wait for.
        }
        Dispatchers.resetMain()
        mainThread.close()
        unmockkStatic(SystemClock::class, Log::class)
    }

    /**
     * The relay: answers a sign-in after [signInAnswerMs], then hands over the call it kept.
     * [callKept] false: it kept none, so its answer is the last thing it says on the socket (a
     * test that then moves the clock on knows when the relay last spoke).
     */
    private fun relayAnswersSignInAfter(signInAnswerMs: Long, callKept: Boolean = true): CompletableFuture<Unit> {
        val signedIn = CompletableFuture<Unit>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                relaySockets += webSocket
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!text.contains("\"auth\"")) return
                signIns.incrementAndGet()
                relayTimer.schedule({
                    webSocket.send("""{"type": "auth_ok", "relay_version": "0.7.42", "app_ready": true}""")
                    if (callKept) {
                        webSocket.send(
                            """{"type": "call_offer", "sender_id": "caller", "call_id": "call-1", """ +
                                """"encrypted_payload": "e", "signature": "s", "pqc_signature": "p", "kem_ciphertext": "k"}""",
                        )
                    }
                    signedIn.complete(Unit)
                }, signInAnswerMs, TimeUnit.MILLISECONDS)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
        }))
        return signedIn
    }

    @Test
    fun `a call still reaches a phone whose push-started app takes three seconds to sign in`() = runBlocking {
        relayAnswersSignInAfter(3_000)
        // The call manager listens from the app's start (SottoApp creates it eagerly).
        val offer = CompletableFuture<CallSignalDto>()
        val listener = listening.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            offer.complete(socket.incomingCallSignals.first())
        }

        // SottoApp.onCreate, in a process the push started: nothing on screen, no background connection.
        socket.connect()
        policy.start(mockk<Application>(relaxed = true))

        val got = withTimeoutOrNull(WAIT_MS) {
            while (!offer.isDone) kotlinx.coroutines.delay(50)
            offer.get()
        }
        listener.cancel()
        assertNotNull("the call offer the relay kept never reached the app: its socket was closed before the sign-in was answered", got)
        assertEquals("call-1", got!!.callId)
    }

    /** Until [what] holds: true, or false after [timeoutMs] (wide, for a slow or busy machine). */
    private suspend fun waitFor(timeoutMs: Long, what: () -> Boolean): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (!what()) kotlinx.coroutines.delay(25)
            true
        } == true

    @Test
    fun `a call's push replaces an open socket the relay hasn't spoken on for a while`() = runBlocking {
        relayAnswersSignInAfter(0, callKept = false)
        relayAnswersSignInAfter(0, callKept = false)
        socket.connect()
        assertEquals(true, waitFor(WAIT_MS) { socket.connected.value })

        // Quiet for 40 s: it may be dead without the app knowing (a network that forgot it, or
        // Android paused Sotto past the relay's patience). The relay hands a call over only at
        // a sign-in, and the next ping would find out too late.
        clockAheadMs += 40_000
        socket.connectForWake(forCall = true)

        assertEquals("the call's push relied on a socket that only looked open", true, waitFor(WAIT_MS) { signIns.get() == 2 })
    }

    @Test
    fun `a close that asks just after a call's push replaced the session leaves the new connection alone`() = runBlocking {
        relayAnswersSignInAfter(0, callKept = false)
        relayAnswersSignInAfter(0, callKept = false)
        socket.connect()
        assertEquals(true, waitFor(WAIT_MS) { socket.connected.value })
        clockAheadMs += 40_000

        // The push's thread replaces the old session, and a close asks right behind it, before
        // the new connection's first step: that step waits for the client's lock (the client's
        // own monitor), which this thread holds across the three calls.
        val (afterWork, leavingScreen) = synchronized(socket) {
            socket.connectForWake(forCall = true)
            socket.closeIfClosable() to socket.closeUnlessPushWork()
        }

        assertEquals("the close didn't leave the new connection its time", true, afterWork > 0 && leavingScreen > 0)
        assertEquals("the new connection was closed", true, waitFor(WAIT_MS) { signIns.get() == 2 })
    }

    @Test
    fun `a push leaves a socket that works`() = runBlocking {
        relayAnswersSignInAfter(0)
        relayAnswersSignInAfter(0)
        socket.connect()
        assertEquals(true, waitFor(WAIT_MS) { socket.connected.value })

        // A call's push just after the sign-in: what the relay kept may be on its way over this
        // socket right now. And a message's push long after: its messages come by fetch.
        clockAheadMs += 2_000
        socket.connectForWake(forCall = true)
        clockAheadMs += 60_000
        socket.connectForWake(forCall = false)

        kotlinx.coroutines.delay(1_000)
        assertEquals(1, signIns.get())
        assertEquals(true, socket.connected.value)
    }

    @Test
    fun `a call's push leaves a socket that carries a call`() = runBlocking {
        relayAnswersSignInAfter(0)
        relayAnswersSignInAfter(0)
        socket.connect()
        assertEquals(true, waitFor(WAIT_MS) { socket.connected.value })

        // The relay kept the call and closed the phone's sockets; Sotto connected again by
        // itself, got the call and rings. The call's push comes half a minute late: the socket
        // has been quiet, but the call is here, and the caller's candidates come over it.
        socket.callActive = true
        clockAheadMs += 40_000
        socket.connectForWake(forCall = true)

        kotlinx.coroutines.delay(1_000)
        assertEquals(1, signIns.get())
        assertEquals(true, socket.connected.value)
    }

    @Test
    fun `a push whose session did its work doesn't pass for the reason of a later connection`() = runBlocking {
        relayAnswersSignInAfter(0)
        relayNeverAnswers()
        socket.connectForWake(forCall = false)
        assertEquals(true, waitFor(WAIT_MS) { socket.connected.value })

        // Sotto was opened from the notification, so nothing closed the socket and nobody asked
        // about the push. 20 s on, the phone changes networks and the socket connects again.
        clockAheadMs += 20_000
        socket.ensureConnected()
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 2 })

        // Leaving the screen now closes that connection at once: it isn't the push's.
        assertEquals(0L, socket.pushWorkLeftMs())
        assertEquals(0L, socket.closeUnlessPushWork())
    }

    @Test
    fun `closing the socket forgets the push it was open for`() = runBlocking {
        relayAnswersSignInAfter(0)
        relayNeverAnswers()
        socket.connectForWake(forCall = false)
        assertEquals(true, waitFor(WAIT_MS) { socket.connected.value })
        clockAheadMs += 7_000
        assertEquals(0L, socket.closeIfClosable()) // the push's work done: closed

        // Sotto is opened 13 s later on a slow network and left again: that connection isn't
        // the push's, so leaving the screen closes it at once.
        clockAheadMs += 13_000
        socket.connect()
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 2 })
        assertEquals(0L, socket.pushWorkLeftMs())
        assertEquals(0L, socket.closeUnlessPushWork())
    }

    @Test
    fun `a push leaves a sign-in that has waited twelve seconds, coming on screen tries afresh`() = runBlocking {
        relayNeverAnswers()
        relayNeverAnswers()
        socket.connect()
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 1 })
        clockAheadMs += 12_000

        socket.connectForWake(forCall = true) // the answer may still come: a stalled line
        kotlinx.coroutines.delay(500)
        assertEquals(1, signIns.get())

        socket.connectUnlessWorking() // Sotto comes on screen: a fresh connection usually gets through
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 2 })
    }

    private companion object {
        /** How long a test waits for something that must happen. Wide: a build machine can be slow. */
        const val WAIT_MS = 30_000L
    }

    /**
     * The relay takes the sign-in and never answers it (a stalled line). [openAfterMs]: how long
     * the WebSocket itself takes to open (a slow network).
     */
    private fun relayNeverAnswers(openAfterMs: Long = 0) {
        server.enqueue(MockResponse().setHeadersDelay(openAfterMs, TimeUnit.MILLISECONDS).withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                relaySockets += webSocket
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("\"auth\"")) signIns.incrementAndGet()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
        }))
    }

    @Test
    fun `coming on screen tries afresh once the whole try has taken ten seconds, however short its sign-in part`() = runBlocking {
        relayNeverAnswers(openAfterMs = 1_000)
        relayNeverAnswers()
        socket.connect()
        // A weak network: the WebSocket takes 8 s to open. The clock moves on while it does:
        // once the relay has the request (the try has begun), and before it answers it.
        assertEquals(true, waitFor(WAIT_MS) { server.requestCount == 1 })
        clockAheadMs += 8_000
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 1 })
        // …and the sign-in has had no answer for 4 s when Sotto comes on screen: the try is 12 s
        // old, and a fresh connection usually gets through where this one hangs.
        clockAheadMs += 4_000
        socket.connectUnlessWorking()
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 2 })
    }

    @Test
    fun `a push that finds a session open gives it its six seconds from the push`() = runBlocking {
        relayAnswersSignInAfter(0, callKept = false)
        socket.connect()
        assertEquals(true, waitFor(WAIT_MS) { socket.connected.value })
        clockAheadMs += 2_000

        // A message's push, two seconds into a session that works: nothing is connected anew,
        // and what the relay says on this session next must still find it.
        socket.connectForWake(forCall = false)
        clockAheadMs += 5_000 // the session is 7 s old, the push 5 s
        assertEquals(true, socket.closeIfClosable() > 0)
        clockAheadMs += 1_001
        assertEquals(0L, socket.closeIfClosable())
        assertEquals(1, signIns.get())
    }

    @Test
    fun `a push's work goes on when its connection moves to another network`() = runBlocking {
        relayNeverAnswers()
        relayNeverAnswers()
        socket.connectForWake(forCall = true)
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 1 })
        clockAheadMs += 3_000

        // The phone changes networks while the push's socket is signing in: the connection is
        // made again on the new one (RelayConnectionPolicy), and it is still the push's.
        socket.ensureConnected()
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 2 })
        assertEquals(true, socket.pushWorkLeftMs() > 0)
        assertEquals(true, socket.closeUnlessPushWork() > 0)
    }

    @Test
    fun `a push gives a connection that is still signing in its time again`() = runBlocking {
        relayNeverAnswers()
        socket.connect()
        assertEquals(true, waitFor(WAIT_MS) { signIns.get() == 1 })

        // Half a minute into a sign-in on a stalled line, a call's push comes: the sign-in is
        // left to go on, and counts as begun now. Its close found it "at it for over 40 s" a
        // quarter of a minute later and cut it off.
        clockAheadMs += 30_000
        socket.connectForWake(forCall = false)
        clockAheadMs += 15_000

        assertEquals(true, socket.pushWorkLeftMs() > 0)
        assertEquals(true, socket.closeUnlessPushWork() > 0) // Sotto leaving the screen, a transfer ending
        assertEquals(true, socket.closeIfClosable() > 0) // the push's own close
        assertEquals(1, signIns.get())
    }

    @Test
    fun `a push's work is over once its session was open for six seconds, also after that session drops`() = runBlocking {
        relayAnswersSignInAfter(0)
        relayNeverAnswers()
        socket.connectForWake(forCall = false)
        assertEquals(true, waitFor(WAIT_MS) { socket.connected.value })
        assertEquals(true, socket.pushWorkLeftMs() > 0)

        clockAheadMs += 10_000 // the session has been open long enough
        relaySockets.forEach { it.close(1001, null) } // then the line drops, and the socket connects again
        assertEquals(true, waitFor(WAIT_MS) { !socket.connected.value && signIns.get() == 2 })

        // That reconnect isn't the push's any more: leaving the screen closes it at once.
        assertEquals(0L, socket.pushWorkLeftMs())
        assertEquals(0L, socket.closeUnlessPushWork())
    }

}
