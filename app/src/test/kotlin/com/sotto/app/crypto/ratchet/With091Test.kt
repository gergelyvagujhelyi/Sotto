package com.sotto.app.crypto.ratchet

import com.sotto.app.crypto.AndroidClassicalKeyAgreement
import com.sotto.app.crypto.BouncyCastlePqcProvider
import com.sotto.app.crypto.KemKeyPair
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PrekeySecrets
import com.sotto.app.crypto.PublicPrekeys
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.EncryptedEnvelope
import com.sotto.app.domain.repository.KeyPair
import com.sotto.app.domain.repository.PeerKeys
import com.sotto.app.domain.repository.PrekeysMissingException
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** With 0.9.1's own session code (ratchet091), which starts chats without prekeys and the ratchet's keys if it must. */
class With091Test {
    private val classical = AndroidClassicalKeyAgreement()
    private lateinit var pqc: BouncyCastlePqcProvider
    private var time = System.currentTimeMillis()

    private inner class Peer(val userId: String, private var version: Int) {
        private val identity = classical.generateSigningKeyPair().let { sign ->
            classical.generateKeyAgreementKeyPair().let { KeyPair(sign.first, sign.second, it.first, it.second) }
        }
        private val kem = pqc.generateKemKeyPair()
        private val x = classical.generateKeyAgreementKeyPair()
        private val k: KemKeyPair = pqc.generateKemKeyPair()
        /** Whether the relay hands them out. */
        var hidden = false
        private val storage = mutableMapOf<String, ByteArray>()
        private val keyManager: KeyManager = mockk(relaxed = true) {
            every { loadIdentityKeyPair() } answers {
                KeyPair(
                    identity.publicSigningKey.copyOf(), identity.privateSigningKey.copyOf(),
                    identity.publicIdentityKey.copyOf(), identity.privateIdentityKey.copyOf(),
                )
            }
            every { getPqcDecapsulationKey() } answers { kem.decapsulationKey.copyOf() }
            every { saveSessionState(any(), any()) } answers { storage[firstArg()] = secondArg<ByteArray>().copyOf(); true }
            every { loadSessionState(any()) } answers { storage[firstArg()]?.copyOf() }
            every { loadLegacySessionState(any()) } returns null
            every { loadPrekeySecrets(ID) } answers {
                PrekeySecrets(x.first.copyOf(), x.second.copyOf(), k.encapsulationKey.copyOf(), k.decapsulationKey.copyOf())
            }
        }
        private lateinit var engine: CryptoEngine

        init {
            start()
        }

        private fun start() {
            engine = when (version) {
                81 -> com.sotto.app.crypto.ratchet081.RatchetSessionManager(classical, pqc, keyManager).let { old ->
                    // Only what the tests call: 0.8.1 has no moves.
                    mockk<CryptoEngine> {
                        io.mockk.coEvery { encrypt(any(), any()) } coAnswers { old.encrypt(firstArg(), secondArg()) }
                        io.mockk.coEvery { decrypt(any(), any()) } coAnswers { old.decrypt(firstArg(), secondArg()) }
                        io.mockk.coEvery { hasSendableSession(any()) } returns false
                    }
                }
                91 -> com.sotto.app.crypto.ratchet091.RatchetSessionManager(classical, pqc, keyManager).also { it.now = { time } }
                else -> RatchetSessionManager(classical, pqc, keyManager).also { it.now = { time } }
            }
        }

        fun update(to: Int) {
            version = to
            start()
        }

        /** Its stored sessions are gone. */
        fun lose() {
            storage.clear()
            start()
        }

        fun lower(than: Peer): Boolean = hex() < than.hex()
        private fun hex() = identity.publicIdentityKey.joinToString("") { "%02x".format(it) }

        fun keys() = PeerKeys(
            userId, identity.publicIdentityKey, kem.encapsulationKey,
            if (hidden || version == 81) null else PublicPrekeys(ID, 1L, x.first, k.encapsulationKey),
        )
        private fun known() = PeerKeys(userId, identity.publicIdentityKey)

        suspend fun send(to: Peer, text: String): EncryptedEnvelope {
            if (!engine.hasSendableSession(to.known())) return engine.encrypt(to.keys(), text.toByteArray())
            if (engine.moveNeedsKeys(to.known())) engine.offerMove(to.keys())
            return engine.encrypt(to.known(), text.toByteArray())
        }

        suspend fun receive(from: Peer, env: EncryptedEnvelope) = String(engine.decrypt(from.keys(), env))
        suspend fun reset(peer: Peer) = engine.resetSession(peer.userId)
    }

    @Before
    fun setup() {
        com.sotto.app.crypto.installBouncyCastle()
        pqc = BouncyCastlePqcProvider()
    }

    private suspend fun chat(a: Peer, b: Peer, rounds: Int = 4) = repeat(rounds) {
        assertEquals("a$it", b.receive(a, a.send(b, "a$it")))
        assertEquals("b$it", a.receive(b, b.send(a, "b$it")))
    }

    private fun header(env: EncryptedEnvelope): RatchetHeader =
        kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString(String(env.nonce))

    private suspend fun assertHasRatchet(a: Peer, b: Peer) {
        for ((from, to) in listOf(a to b, b to a)) {
            val env = from.send(to, "x")
            assertNotNull(header(env).pq)
            assertEquals("both write in one session", null, header(env).init)
            assertEquals("x", to.receive(from, env))
        }
    }

    @Test
    fun `new chats work whoever starts, also after a reset and after the update`() = runTest {
        for (oldStarts in listOf(true, false)) {
            val old = Peer("old", 91)
            val new = Peer("new", 92)
            val (first, second) = if (oldStarts) old to new else new to old
            // Several before the first answer.
            val unanswered = (1..3).map { first.send(second, "$it") }
            assertEquals("2", second.receive(first, unanswered[1]))
            chat(first, second)
            assertEquals("1", second.receive(first, unanswered[0]))
            assertEquals("3", second.receive(first, unanswered[2]))
            for (resetter in listOf(old, new)) {
                resetter.reset(if (resetter === old) new else old)
                chat(resetter, if (resetter === old) new else old)
            }
            old.update(92)
            chat(first, second)
            assertHasRatchet(first, second)
        }
    }

    @Test
    fun `both starting at once end up able to read each other`() = runTest {
        repeat(4) {
            val old = Peer("old", 91)
            val new = Peer("new", 92)
            val a = old.send(new, "a")
            val b = new.send(old, "b")
            assertEquals("b", old.receive(new, b))
            assertEquals("a", new.receive(old, a))
            chat(old, new)
            assertHasRatchet(old, new)
        }
    }

    @Test
    fun `a chat 0_9_1 began while the relay hid the prekeys is read, and goes on from prekeys`() = runTest {
        repeat(4) {
            val old = Peer("old", 91)
            val new = Peer("new", 92)
            new.hidden = true
            val first = old.send(new, "1")
            val second = old.send(new, "2")
            assertEquals(true, header(first).init!!.noPrekeys)
            assertEquals("1", new.receive(old, first))
            old.hidden = true
            try {
                new.send(old, "refused")
                fail("Answered in it")
            } catch (_: PrekeysMissingException) {
            }
            old.hidden = false
            val answer = new.send(old, "answer")
            assertEquals(ID, header(answer).init!!.prekeyId)
            assertEquals("answer", old.receive(new, answer))
            assertEquals("2", new.receive(old, second))
            chat(old, new)
            // By its tie rule 0.9.1 may stay in its own session, which we never answer in: until it
            // looks our prekeys up again after a week, or is updated.
            new.hidden = false
            if (it % 2 == 0) old.update(92) else time += RatchetSessionManager.PREKEY_CHECK_MS + 1
            chat(old, new)
            assertHasRatchet(old, new)
        }
    }

    @Test
    fun `a session begun without our prekeys isn't answered in after its second message either`() = runTest {
        // A chat from before the ratchet, where it's the other's turn to offer a move.
        var old = Peer("old", 81)
        var new = Peer("new", 81)
        while (new.lower(old)) {
            old = Peer("old", 81)
            new = Peer("new", 81)
        }
        chat(old, new)
        old.update(91)
        new.update(92)
        new.hidden = true
        old.reset(new)
        for (n in 1..3) {
            val env = old.send(new, "$n")
            assertEquals(true, header(env).init!!.noPrekeys)
            assertNotNull(header(env).pq)
            assertEquals("$n", new.receive(old, env))
            if (n == 2) new.update(92) // stored as such too
            val answer = header(new.send(old, "x"))
            assertEquals("in one from their prekeys", ID, answer.init!!.prekeyId)
        }
    }

    /** Two on 0.8.1, the first with the lower identity key. */
    private fun two081(): Pair<Peer, Peer> {
        val a = Peer("a", 81)
        val b = Peer("b", 81)
        return if (a.lower(b)) a to b else b to a
    }

    @Test
    fun `someone on 0_8_1 who lost the chat gets no answers they can't open`() = runTest {
        for (newLower in listOf(true, false)) {
            val (lower, higher) = two081()
            val (new, old) = if (newLower) lower to higher else higher to lower
            chat(old, new)
            new.update(92)
            chat(old, new)
            old.lose()
            assertEquals("1", new.receive(old, old.send(new, "1")))
            try {
                new.send(old, "lost")
                fail("Sent in the chat they lost")
            } catch (_: PrekeysMissingException) {
            }
            assertEquals("2", new.receive(old, old.send(new, "2")))
            old.update(92)
            val answer = new.send(old, "answer")
            assertEquals(ID, header(answer).init!!.prekeyId)
            assertEquals("answer", old.receive(new, answer))
            chat(old, new)
            assertHasRatchet(old, new)
        }
    }

    @Test
    fun `an old first message that comes late doesn't end the chat with someone on 0_8_1`() = runTest {
        val (new, old) = two081()
        val late = old.send(new, "late")
        assertEquals("hi", old.receive(new, new.send(old, "hi")))
        chat(old, new)
        new.update(92)
        chat(old, new)
        assertEquals("late", new.receive(old, late))
        new.update(92) // what it left is stored
        assertEquals("next", new.receive(old, old.send(new, "next")))
        chat(new, old)
    }

    @Test
    fun `a move they offer in a chat we began without prekeys stays, though they write on in the old one`() = runTest {
        val (old, new) = two081()
        new.update(91)
        assertEquals("hi", old.receive(new, new.send(old, "hi")))
        new.update(92)
        assertEquals("answer", new.receive(old, old.send(new, "answer")))
        chat(new, old)
        old.update(92)
        val offers = (1..3).map { old.send(new, "$it") }
        assertNotNull(header(offers[0]).move)
        offers.forEachIndexed { i, env -> assertEquals("${i + 1}", new.receive(old, env)) }
        val next = header(new.send(old, "next"))
        assertNotNull(next.pq)
        assertEquals("in the session they offered", null, next.init)
        chat(new, old)
        assertHasRatchet(new, old)
    }

    @Test
    fun `a late answer in a chat we began without prekeys doesn't end the one they began since`() = runTest {
        var old = Peer("old", 91)
        var new = Peer("new", 91)
        while (new.lower(old)) {
            old = Peer("old", 91)
            new = Peer("new", 91)
        }
        old.hidden = true
        assertEquals("ours", old.receive(new, new.send(old, "ours")))
        old.hidden = false
        val late = old.send(new, "late")
        old.reset(new)
        new.update(92)
        assertEquals("theirs", new.receive(old, old.send(new, "theirs")))
        assertEquals("late", new.receive(old, late))
        assertEquals("answered in theirs", null, header(new.send(old, "x")).init)
        chat(old, new)
        assertHasRatchet(old, new)
    }

    @Test
    fun `a first message of ours without prekeys that arrives after our answer in theirs ends up in one session`() = runTest {
        for (newLower in listOf(true, false)) for (rounds in 0..2) {
            var old = Peer("old", 91)
            var new = Peer("new", 91)
            while (new.lower(old) != newLower) {
                old = Peer("old", 91)
                new = Peer("new", 91)
            }
            old.hidden = true
            val delayed = new.send(old, "delayed") // a group copy whose post failed
            old.hidden = false
            assertEquals("theirs", new.receive(old, old.send(new, "theirs")))
            new.update(92)
            assertEquals("ours", old.receive(new, new.send(old, "ours")))
            chat(old, new, rounds)
            assertEquals("delayed", old.receive(new, delayed))
            chat(old, new)
            assertHasRatchet(old, new)
            val key = header(new.send(old, "lost")).publicKey
            chat(new, old, rounds = 2)
            assertTrue("its keys go on changing", key != header(new.send(old, "lost")).publicKey)
        }
    }

    @Test
    fun `both starting at once, ours without prekeys before our update, end up in one session`() = runTest {
        for (newLower in listOf(true, false)) {
            var old = Peer("old", 91)
            var new = Peer("new", 91)
            while (new.lower(old) != newLower) {
                old = Peer("old", 91)
                new = Peer("new", 91)
            }
            old.hidden = true
            val ours = new.send(old, "ours")
            assertEquals(true, header(ours).init!!.noPrekeys)
            old.hidden = false
            new.update(92)
            val theirs = old.send(new, "theirs")
            assertEquals("ours", old.receive(new, ours))
            assertEquals("theirs", new.receive(old, theirs))
            chat(old, new)
            assertHasRatchet(old, new)
            for ((a, b) in listOf(old to new, new to old)) {
                val key = header(a.send(b, "lost")).publicKey
                chat(a, b, rounds = 2)
                assertTrue("its keys go on changing", key != header(a.send(b, "lost")).publicKey)
            }
        }
    }

    @Test
    fun `both starting at once while the relay hid only the new one's prekeys end up in the good session`() = runTest {
        repeat(6) {
            val old = Peer("old", 91)
            val new = Peer("new", 92)
            new.hidden = true
            val a = old.send(new, "a")
            val b = new.send(old, "b")
            assertEquals("b", old.receive(new, b))
            assertEquals("a", new.receive(old, a))
            new.hidden = false
            chat(old, new, rounds = 6)
            old.update(92)
            chat(old, new)
            assertHasRatchet(old, new)
        }
    }

    @Test
    fun `a chat from 0_8_1 moves with one phone on 0_9_1, whoever offers`() = runTest {
        for (newOffers in listOf(true, false)) {
            var old = Peer("old", 81)
            var new = Peer("new", 81)
            while (new.lower(old) != newOffers) {
                old = Peer("old", 81)
                new = Peer("new", 81)
            }
            chat(old, new)
            old.update(91)
            new.update(92)
            chat(old, new)
            assertHasRatchet(old, new)
        }
    }

    @Test
    fun `a chat waiting for its move on 0_9_1 goes on after either updates`() = runTest {
        for (moverUpdates in listOf(true, false)) {
            val a = Peer("a", 81)
            val b = Peer("b", 81)
            chat(a, b)
            a.update(91)
            b.update(91)
            val (mover, other) = if (a.lower(b)) a to b else b to a
            assertEquals("hi", mover.receive(other, other.send(mover, "hi")))
            val offer = mover.send(other, "offer")
            assertNotNull(header(offer).move)
            (if (moverUpdates) mover else other).update(92)
            assertEquals("offer", other.receive(mover, offer))
            chat(mover, other)
            assertHasRatchet(mover, other)
            assertTrue(mover.lower(other))
        }
    }

    private companion object {
        const val ID = "0123456789abcdef"
    }
}
