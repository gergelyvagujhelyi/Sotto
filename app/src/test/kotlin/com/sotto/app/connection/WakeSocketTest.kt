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

    @Before
    fun setUp() {
        mockkStatic(SystemClock::class, Log::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000 }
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

    /** The relay: answers a sign-in after [signInAnswerMs], then hands over the call it kept. */
    private fun relayAnswersSignInAfter(signInAnswerMs: Long): CompletableFuture<Unit> {
        val signedIn = CompletableFuture<Unit>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                relaySockets += webSocket
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!text.contains("\"auth\"")) return
                relayTimer.schedule({
                    webSocket.send("""{"type": "auth_ok", "relay_version": "0.7.42", "app_ready": true}""")
                    webSocket.send(
                        """{"type": "call_offer", "sender_id": "caller", "call_id": "call-1", """ +
                            """"encrypted_payload": "e", "signature": "s", "pqc_signature": "p", "kem_ciphertext": "k"}""",
                    )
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
        val listener = listening.launch { offer.complete(socket.incomingCallSignals.first()) }

        // SottoApp.onCreate, in a process the push started: nothing on screen, no background connection.
        socket.connect()
        policy.start(mockk<Application>(relaxed = true))

        val got = withTimeoutOrNull(12_000) {
            while (!offer.isDone) kotlinx.coroutines.delay(50)
            offer.get()
        }
        listener.cancel()
        assertNotNull("the call offer the relay kept never reached the app: its socket was closed before the sign-in was answered", got)
        assertEquals("call-1", got!!.callId)
    }
}
