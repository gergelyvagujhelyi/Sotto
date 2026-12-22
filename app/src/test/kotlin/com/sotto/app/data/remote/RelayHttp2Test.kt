package com.sotto.app.data.remote

import com.sotto.app.connection.RelayConfig
import com.sotto.app.crypto.KeyManager
import com.sotto.app.data.remote.dto.CallSignalRequest
import com.sotto.app.data.remote.dto.SendMessageRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * KtorApiService against an HTTP/2 stand-in, as the relay speaks: every request shares one
 * connection, so a second try only helps if it gets a connection of its own.
 */
class RelayHttp2Test {
    private val server = MockWebServer().apply { protocols = listOf(Protocol.H2_PRIOR_KNOWLEDGE) }
    private lateinit var api: KtorApiService
    private var tokens = 0

    @Before
    fun setUp() {
        server.start()
        relayEngineForTests = { protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE)) }
        val keyManager = mockk<KeyManager>(relaxed = true) {
            every { generateAuthToken(any()) } answers { "token-${++tokens}" }
        }
        val relay = mockk<RelayConfig> { every { baseUrl } returns server.url("/").toString().trimEnd('/') }
        api = KtorApiService(keyManager, mockk(relaxed = true), relay, mockk(relaxed = true), mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        api.close()
        relayEngineForTests = null
        server.shutdown()
    }

    private fun ok() = MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
        .setBody("""{"message_id":"r1","timestamp":5}""")

    private fun message(id: String) = SendMessageRequest(recipientId = "peer", encryptedBody = "AA==", nonce = "AA==", clientMessageId = id)

    @Test
    fun `a second try opens a connection of its own, and later sends stay on it`() = runBlocking {
        server.enqueue(ok()) // opens the line's connection
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) // swallowed, as on a dead connection
        server.enqueue(ok()) // the second try
        server.enqueue(ok()) // the next send

        // A short wait only for the send meant to stall: a slow first send in a cold JVM mustn't go twice.
        api.sendMessage(message("m1"))
        api.sendHedgeAfterMs = 300
        val started = System.nanoTime()
        assertEquals(5L, api.sendMessage(message("m2")).timestamp)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("answered by the second try, not the 30 s timeout (took $tookMs ms)", tookMs < 5_000)
        api.sendHedgeAfterMs = 30_000
        api.sendMessage(message("m3"))

        val warmUp = server.takeRequest(1, TimeUnit.SECONDS)!!
        val swallowed = server.takeRequest(1, TimeUnit.SECONDS)!!
        val second = server.takeRequest(1, TimeUnit.SECONDS)!!
        val next = server.takeRequest(1, TimeUnit.SECONDS)!!
        // sequenceNumber counts requests on their connection: 0 is a new connection.
        assertEquals(0, warmUp.sequenceNumber)
        assertEquals("the swallowed send went on the line's connection", 1, swallowed.sequenceNumber)
        assertEquals("the second try opened a connection of its own", 0, second.sequenceNumber)
        assertEquals("the next send went on the connection that answered", 1, next.sequenceNumber)
        assertNotEquals(swallowed.getHeader("Authorization"), second.getHeader("Authorization"))
    }

    private fun delivered() = MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
        .setBody("""{"delivered":true}""")

    private fun signal(type: String) = CallSignalRequest(recipientId = "peer", signalType = type, callId = "c1", encryptedPayload = "AA==")

    @Test
    fun `a call signal swallowed by a dead connection goes on a fresh one, and the call's next signals follow it`() = runBlocking {
        server.enqueue(delivered()) // opens the line's connection
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) // swallowed, as on 2026-12-19
        server.enqueue(delivered()) // the second try
        server.enqueue(delivered()) // the next signal

        api.sendCallSignal(signal("call_ringing"))
        api.signalHedgeAfterMs = 300
        val started = System.nanoTime()
        assertTrue(api.sendCallSignal(signal("call_answer")).delivered)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("answered by the second try, not the 10 s timeout (took $tookMs ms)", tookMs < 5_000)
        api.signalHedgeAfterMs = 30_000
        api.sendCallSignal(signal("call_ice_candidate"))

        val warmUp = server.takeRequest(1, TimeUnit.SECONDS)!!
        val swallowed = server.takeRequest(1, TimeUnit.SECONDS)!!
        val second = server.takeRequest(1, TimeUnit.SECONDS)!!
        val next = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals(0, warmUp.sequenceNumber)
        assertEquals("the swallowed answer went on the line's connection", 1, swallowed.sequenceNumber)
        assertEquals("the second try opened a connection of its own", 0, second.sequenceNumber)
        assertEquals("the same signal both times", swallowed.body.readUtf8(), second.body.readUtf8())
        assertEquals("the next signal went on the connection that answered", 1, next.sequenceNumber)
        assertNotEquals(swallowed.getHeader("Authorization"), second.getHeader("Authorization"))
    }

    private fun iceServers() = MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
        .setBody("""{"ice_servers":[{"urls":"turn:192.0.2.1:3478?transport=udp","username":"u","credential":"c"}]}""")

    @Test
    fun `a call whose first request is swallowed asks again on a fresh connection, and its offer goes on that one`() = runBlocking {
        server.enqueue(delivered()) // opens the line's connection
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) // swallowed, as on 2026-12-22
        server.enqueue(iceServers()) // the second try
        server.enqueue(delivered()) // the offer

        api.sendCallSignal(signal("call_hangup"))
        api.iceHedgeAfterMs = 300
        val started = System.nanoTime()
        assertEquals(listOf("turn:192.0.2.1:3478?transport=udp"), api.getIceServers().iceServers.map { it.urls })
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("answered by the second try, not the 10 s timeout (took $tookMs ms)", tookMs < 5_000)
        assertTrue(api.sendCallSignal(signal("call_offer")).delivered)

        server.takeRequest(1, TimeUnit.SECONDS)!!
        val swallowed = server.takeRequest(1, TimeUnit.SECONDS)!!
        val second = server.takeRequest(1, TimeUnit.SECONDS)!!
        val offer = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/v1/calls/ice-servers", swallowed.path)
        assertEquals("/v1/calls/ice-servers", second.path)
        assertEquals("the second try opened a connection of its own", 0, second.sequenceNumber)
        assertEquals("/v1/calls/signal", offer.path)
        assertEquals("the offer went on the connection that answered", 1, offer.sequenceNumber)
        assertNotEquals(swallowed.getHeader("Authorization"), second.getHeader("Authorization"))
    }

    @Test
    fun `with no answer on either connection it fails in time for the call to go on`() = runBlocking {
        repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
        api.iceHedgeAfterMs = 200
        api.iceGiveUpMs = 1_500
        val started = System.nanoTime()
        val failure = runCatching { api.getIceServers() }.exceptionOrNull()
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("an ordinary failure, not a cancellation: $failure", failure is java.io.IOException)
        assertTrue("took $tookMs ms", tookMs < 5_000)
        assertEquals("asked on both", 2, server.requestCount)
    }

    @Test
    fun `an answer in time is asked for once`() = runBlocking {
        server.enqueue(iceServers())
        api.getIceServers()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a call's offer goes once, however long the relay takes`() = runBlocking {
        server.enqueue(delivered().setBodyDelay(1, TimeUnit.SECONDS)) // the relay pushing to a phone that isn't connected
        api.signalHedgeAfterMs = 100
        assertTrue(api.sendCallSignal(signal("call_offer")).delivered)
        server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("one copy of the offer", 1, server.requestCount)
    }
}
