package com.sotto.app.data.remote

import com.sotto.app.connection.RelayConfig
import com.sotto.app.crypto.KeyManager
import com.sotto.app.data.remote.dto.BootstrapRequest
import com.sotto.app.data.remote.dto.SendMessageRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/** KtorApiService against a local relay stand-in that answers from a script. */
class RelayRetryTest {
    /**
     * What the stand-in does with each request in turn: an HTTP status, [DROP] to hang up,
     * [STALL] to take the request and never answer (a dead connection), or [SLOW] to answer 200 late.
     */
    private val script = ConcurrentLinkedQueue<Int>()
    private val auth = Collections.synchronizedList(mutableListOf<String>())
    private lateinit var server: ServerSocket
    private lateinit var api: KtorApiService
    private var tokens = 0
    private val deliveryLog = mockk<com.sotto.app.connection.DeliveryLog>(relaxed = true)
    /** Released at the end, so stalled connections close. */
    private val stalled = java.util.concurrent.CountDownLatch(1)

    @Before
    fun setUp() {
        server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                // A thread per connection: a stalled one mustn't hold up the next.
                thread(isDaemon = true) { socket.use { s ->
                    val input = s.getInputStream().bufferedReader()
                    var length = 0
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toInt()
                        if (line.startsWith("Authorization:", true)) auth += line.substringAfter(':').trim()
                    }
                    repeat(length) { input.read() }
                    val status = script.poll() ?: 200
                    if (status == DROP) return@use // hang up without an answer
                    if (status == STALL) { stalled.await(); return@use }
                    if (status == SLOW) Thread.sleep(1_000)
                    val body = when (status) {
                        200, SLOW -> """{"message_id":"r1","timestamp":5,"user_id":"me","share_code":"x"}"""
                        429 -> """{"detail":"Rate limit exceeded"}"""
                        else -> """{"detail":"down"}"""
                    }
                    s.getOutputStream().write(
                        ("HTTP/1.1 ${if (status < 0) 200 else status} X\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n" +
                            "Connection: close\r\n\r\n$body").toByteArray()
                    )
                } }
            }
        }
        val keyManager = mockk<KeyManager>(relaxed = true) {
            every { generateAuthToken(any()) } answers { "token-${++tokens}" }
        }
        val relay = mockk<RelayConfig> { every { baseUrl } returns "http://127.0.0.1:${server.localPort}" }
        api = KtorApiService(keyManager, mockk(relaxed = true), relay, mockk(relaxed = true), deliveryLog)
    }

    @After
    fun tearDown() {
        stalled.countDown()
        api.close()
        server.close()
    }

    private val message = SendMessageRequest(recipientId = "peer", encryptedBody = "AA==", nonce = "AA==", clientMessageId = "m1")

    @Test
    fun `a message the relay answers 503 to is sent again and goes through`() = runBlocking {
        script += 503
        assertEquals(5L, api.sendMessage(message).timestamp)
        assertEquals(2, auth.size)
        assertNotEquals("each attempt has a fresh token", auth[0], auth[1])
    }

    @Test
    fun `a message whose connection drops is sent again and goes through`() = runBlocking {
        script += DROP
        assertEquals(5L, api.sendMessage(message).timestamp)
        assertEquals(2, auth.size)
    }

    @Test
    fun `a relay that stays down fails the send after a few tries`() = runBlocking {
        repeat(10) { script += 503 }
        val result = runCatching { api.sendMessage(message) }
        assertTrue(result.isFailure)
        assertEquals(3, auth.size)
    }

    @Test
    fun `fetching pending messages is retried`() = runBlocking {
        script += 502
        script += 200
        runCatching { api.fetchPendingMessages() } // body isn't a list here; only the attempts count
        assertEquals(2, auth.size)
    }

    @Test
    fun `the rate limit is not retried`() = runBlocking {
        script += 429
        val result = runCatching { api.sendMessage(message) }
        assertTrue(result.exceptionOrNull() is RateLimitedException)
        assertEquals(1, auth.size)
    }

    @Test
    fun `sign-up is never sent twice - it uses up an invite`() = runBlocking {
        script += 503
        val result = runCatching {
            api.bootstrapIdentity(BootstrapRequest(publicSigningKey = "a", publicIdentityKey = "b", pqcEncapsulationKey = "", inviteCode = "i"))
        }
        assertTrue(result.isFailure)
        // Sign-up sends no token: count the requests the stand-in answered instead.
        assertEquals(0, script.size)
        assertEquals(0, auth.size)
    }

    @Test
    fun `a send the relay never answers goes again on a fresh connection`() = runBlocking {
        api.sendHedgeAfterMs = 300
        script += STALL
        val started = System.nanoTime()
        assertEquals(5L, api.sendMessage(message).timestamp)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("answered by the second try, not the 30 s timeout (took $tookMs ms)", tookMs < 5_000)
        assertEquals(2, auth.size)
        assertNotEquals("each try has its own token", auth[0], auth[1])
        io.mockk.verify(exactly = 1) { deliveryLog.secondTryAnswered(any()) } // Diagnostics shows it
    }

    @Test
    fun `the connections that got through take over from the dead ones`() = runBlocking {
        api.sendHedgeAfterMs = 300
        val before = api.currentLine()
        script += STALL
        api.sendMessage(message)
        val after = api.currentLine()
        assertNotEquals("later requests go on the line that answered", before, after)
        // The next send goes on it, with no second try (a long wait, so a slow machine can't make one).
        api.sendHedgeAfterMs = 30_000
        api.sendMessage(message.copy(clientMessageId = "m2"))
        assertEquals(3, auth.size)
        assertEquals(after, api.currentLine())
    }

    @Test
    fun `a photo is never sent twice - it may still be going up on a slow line`() = runBlocking {
        api.sendHedgeAfterMs = 300
        script += SLOW
        val photo = message.copy(encryptedBody = "A".repeat(200 * 1024))
        assertEquals(5L, api.sendMessage(photo).timestamp)
        assertEquals(1, auth.size)
    }

    @Test
    fun `a first try that answers in the end keeps its line`() = runBlocking {
        api.sendHedgeAfterMs = 300
        val before = api.currentLine()
        script += SLOW // the first try answers after 1 s
        script += STALL // the second never does
        assertEquals(5L, api.sendMessage(message).timestamp)
        assertEquals(before, api.currentLine())
        io.mockk.verify(exactly = 0) { deliveryLog.secondTryAnswered(any()) }
    }

    @Test
    fun `a slow answer goes twice and counts once`() = runBlocking {
        api.sendHedgeAfterMs = 300
        script += SLOW
        script += SLOW
        assertEquals(5L, api.sendMessage(message).timestamp)
        assertEquals(2, auth.size)
    }

    @Test
    fun `a message without a client id never goes twice - the relay would keep both`() = runBlocking {
        api.sendHedgeAfterMs = 300
        script += SLOW
        assertEquals(5L, api.sendMessage(message.copy(clientMessageId = "")).timestamp)
        assertEquals(1, auth.size)
    }

    private companion object {
        const val DROP = -1
        const val STALL = -2
        const val SLOW = -3
    }
}
