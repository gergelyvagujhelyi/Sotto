package com.sotto.app.crypto.ratchet

import com.sotto.app.crypto.AndroidClassicalKeyAgreement
import com.sotto.app.crypto.BouncyCastlePqcProvider
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PrekeySecrets
import com.sotto.app.crypto.PublicPrekeys
import com.sotto.app.domain.repository.DuplicateMessageException
import com.sotto.app.domain.repository.EncryptedEnvelope
import com.sotto.app.domain.repository.KeyPair
import com.sotto.app.domain.repository.LostMessageException
import com.sotto.app.domain.repository.PeerKeys
import com.sotto.app.domain.repository.PrekeysMissingException
import com.sotto.spqr.Spqr
import io.mockk.every
import io.mockk.excludeRecords
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.Random

/**
 * The post-quantum ratchet beside the Double Ratchet (docs/post-quantum-ratchet.md), with the real
 * library and real keys, and against 0.8.1's own session code (ratchet081).
 */
class PostQuantumRatchetTest {
    private val classical = AndroidClassicalKeyAgreement()
    private lateinit var pqc: BouncyCastlePqcProvider
    private val json = Json { ignoreUnknownKeys = true }
    /** 0.8.1 goes by the real time. */
    private var time = System.currentTimeMillis()

    /** What the tests call, on the app's engine or 0.8.1's. */
    private inner class Peer(val userId: String, private var old: Boolean = false) {
        private var identity: KeyPair = newIdentity()
        private val kem = pqc.generateKemKeyPair()
        private val prekeySecrets = mutableMapOf<String, Pair<Pair<ByteArray, ByteArray>, com.sotto.app.crypto.KemKeyPair>>()
        /** What the relay hands out; null: none, or it hides them. */
        var prekeys: PublicPrekeys? = null

        fun newPrekeys() {
            val id = "%016x".format(prekeySecrets.size + 1)
            val x = classical.generateKeyAgreementKeyPair()
            val k = pqc.generateKemKeyPair()
            prekeySecrets[id] = x to k
            prekeys = PublicPrekeys(id, time, x.first, k.encapsulationKey)
        }

        fun dropPrekeys() = prekeySecrets.clear()

        val storage = mutableMapOf<String, ByteArray>()
        /** Nothing can be saved. */
        var full = false
        private val keyManager: KeyManager = mockk(relaxed = true) {
            every { loadIdentityKeyPair() } answers {
                KeyPair(
                    identity.publicSigningKey.copyOf(), identity.privateSigningKey.copyOf(),
                    identity.publicIdentityKey.copyOf(), identity.privateIdentityKey.copyOf(),
                )
            }
            every { getPqcDecapsulationKey() } answers { kem.decapsulationKey.copyOf() }
            every { saveSessionState(any(), any()) } answers { !full && true.also { storage[firstArg()] = secondArg<ByteArray>().copyOf() } }
            every { loadSessionState(any()) } answers { storage[firstArg()]?.copyOf() }
            every { loadLegacySessionState(any()) } returns null
            every { loadPrekeySecrets(any()) } answers {
                prekeySecrets[firstArg()]?.let { (x, k) ->
                    PrekeySecrets(x.first.copyOf(), x.second.copyOf(), k.encapsulationKey.copyOf(), k.decapsulationKey.copyOf())
                }
            }
            every { sessionStateIds() } answers { storage.keys.toList() }
            every { removeSessionStatesExcept(any()) } answers { storage.keys.retainAll(firstArg<Set<String>>()); Unit }
            // Thousands of states, up to 1 MB each: MockK would keep them all.
            excludeRecords { saveSessionState(any(), any()) }
        }
        lateinit var engine: RatchetSessionManager
        private lateinit var engine081: com.sotto.app.crypto.ratchet081.RatchetSessionManager

        init {
            restart()
            if (!old) newPrekeys()
        }

        private fun newIdentity(): KeyPair {
            val sign = classical.generateSigningKeyPair()
            val ka = classical.generateKeyAgreementKeyPair()
            return KeyPair(sign.first, sign.second, ka.first, ka.second)
        }

        /** A new process: only what was stored is left. */
        fun restart() {
            engine = RatchetSessionManager(classical, pqc, keyManager).also { it.now = { time } }
            engine081 = com.sotto.app.crypto.ratchet081.RatchetSessionManager(classical, pqc, keyManager)
        }

        fun update() {
            old = false
            restart()
            newPrekeys()
        }

        /** A reset in 0.8.1. */
        suspend fun forget(peer: Peer) = engine081.resetSession(peer.userId)

        fun changeKeys() {
            identity = newIdentity()
        }

        fun keys() = PeerKeys(userId, identity.publicIdentityKey, kem.encapsulationKey, prekeys)

        /** As the app has them without asking the relay. */
        fun known() = PeerKeys(userId, identity.publicIdentityKey)

        /** As the app does it, keys for a move looked up at once. */
        suspend fun send(to: Peer, text: String): EncryptedEnvelope {
            if (old) return engine081.encrypt(to.keys(), text.toByteArray())
            if (!engine.hasSendableSession(to.known())) return engine.encrypt(to.keys(), text.toByteArray())
            if (engine.moveNeedsKeys(to.known())) engine.offerMove(to.keys())
            return engine.encrypt(to.known(), text.toByteArray())
        }

        suspend fun receive(from: Peer, env: EncryptedEnvelope): String =
            String(if (old) engine081.decrypt(from.keys(), env) else engine.decrypt(from.keys(), env))

        suspend fun state(with: Peer): RatchetState = engine.sessionsOf(with.userId).first()
    }

    @Before
    fun setup() {
        com.sotto.app.crypto.installBouncyCastle()
        pqc = BouncyCastlePqcProvider()
    }

    private fun header(env: EncryptedEnvelope): RatchetHeader = json.decodeFromString(String(env.nonce, Charsets.UTF_8))

    private fun withHeader(env: EncryptedEnvelope, change: RatchetHeader.() -> RatchetHeader) = EncryptedEnvelope(
        env.ciphertext, json.encodeToString(RatchetHeader.serializer(), header(env).change()).toByteArray(),
    )

    private suspend inline fun <reified E : Exception> assertRefused(block: () -> Unit): E {
        try {
            block()
        } catch (e: Exception) {
            if (e is E) return e
            throw AssertionError("Refused, but with $e", e)
        }
        throw AssertionError("Should have been refused")
    }

    /**
     * Whether [env], the next message for the session [state], opens with the Double Ratchet's keys
     * alone: with everything a quantum computer could get from recordings and a copy of those keys.
     */
    private fun opensWithoutPostQuantum(state: RatchetState, env: EncryptedEnvelope): Boolean = try {
        DoubleRatchet(classical).decrypt(state.deepCopy().also { it.pq = null }, header(env), env.ciphertext, env.nonce)
        true
    } catch (e: SecurityException) {
        assertEquals("AES-GCM authentication failed", e.message)
        false
    }

    private suspend fun chat(a: Peer, b: Peer, rounds: Int = 3) {
        repeat(rounds) {
            assertEquals("a$it", b.receive(a, a.send(b, "a$it")))
            assertEquals("b$it", a.receive(b, b.send(a, "b$it")))
        }
    }

    /** Whoever has the ratchet publishes prekeys, so the relay can't push a new session onto the long-term keys. */
    @Test
    fun `a contact known to have the ratchet gets no new session without prekeys`() = runTest {
        val a = Peer("a").apply { newPrekeys() }
        val b = Peer("b").apply { newPrekeys() }
        chat(a, b)
        a.engine.resetSession("b")
        val real = b.prekeys
        b.prekeys = null
        assertRefused<IllegalStateException> { a.engine.encrypt(b.keys(), "x".toByteArray()) }
        b.prekeys = real
        assertEquals("y", b.receive(a, a.send(b, "y")))
    }

    // ── New chats ────────────────────────────────────────────────────────

    @Test
    fun `from the first answer on, messages need the post-quantum keys too`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        val first = alice.send(bob, "1")
        assertEquals(PQ_PIECES, decodePieces(header(first).pq!!).size)
        assertEquals("1", bob.receive(alice, first))

        val answer = bob.send(alice, "2")
        assertFalse(opensWithoutPostQuantum(alice.state(bob), answer))
        assertEquals("2", alice.receive(bob, answer))
        repeat(20) {
            val a = alice.send(bob, "a$it")
            assertFalse(opensWithoutPostQuantum(bob.state(alice), a))
            assertEquals("a$it", bob.receive(alice, a))
            bob.restart()
            val b = bob.send(alice, "b$it")
            assertFalse(opensWithoutPostQuantum(alice.state(bob), b))
            assertEquals("b$it", alice.receive(bob, b))
            alice.restart()
        }
    }

    @Test
    fun `the relay takes the longest header`() = runTest {
        val alice = Peer("alice")
        val first = alice.send(Peer("bob"), "1")
        // A session from prekeys names them too.
        val longest = withHeader(first) {
            copy(
                messageNumber = Int.MAX_VALUE, previousChainLength = Int.MAX_VALUE,
                init = init!!.copy(prekeyId = "0123456789abcdef", ephemeralKey = publicKey, noPrekeys = null),
            )
        }
        val sent = Base64.getEncoder().encodeToString(longest.nonce).length
        assertTrue("$sent characters", sent <= 4096)
    }

    @Test
    fun `new sessions have the post-quantum keys from the first message`() = runTest {
        val alice = Peer("alice").apply { newPrekeys() }
        val bob = Peer("bob").apply { newPrekeys() }
        chat(alice, bob)
        for ((from, to) in listOf(alice to bob, bob to alice)) {
            from.engine.resetSession(to.userId)
            val first = from.send(to, "new")
            assertNotNull(header(first).init)
            assertTrue(from.state(to).pqRequired)
            assertEquals("new", to.receive(from, first))
            assertTrue("and the other side requires them too", to.state(from).pqRequired)
            chat(from, to)
        }
    }

    @Test
    fun `both starting at once end up in one chat with the ratchet`() = runTest {
        repeat(4) {
            val alice = Peer("alice")
            val bob = Peer("bob")
            val a = alice.send(bob, "a")
            val b = bob.send(alice, "b")
            assertEquals("b", alice.receive(bob, b))
            assertEquals("a", bob.receive(alice, a))
            chat(alice, bob)
            assertFalse(opensWithoutPostQuantum(bob.state(alice), alice.send(bob, "x")))
        }
    }

    // ── Refusing to go without ───────────────────────────────────────────

    @Test
    fun `a session without the ratchet is read but never answered in`() = runTest {
        for (haveSession in listOf(true, false)) {
            val alice = Peer("alice", old = true)
            val bob = Peer("bob").apply { newPrekeys() }
            // Before Alice updated; it comes last.
            val late = alice.send(bob, "late")
            val late2 = alice.send(bob, "late 2")
            alice.update()
            alice.newPrekeys()
            alice.engine.resetSession("bob")
            chat(alice, bob)
            if (!haveSession) bob.engine.deleteSession("alice")
            assertNull(header(late).pq)
            assertEquals("late", bob.receive(alice, late))
            bob.restart()
            assertEquals("late 2", bob.receive(alice, late2))
            val answer = bob.send(alice, "x")
            assertNotNull(header(answer).pq)
            assertTrue(bob.state(alice).pqRequired || haveSession)
            assertEquals("x", alice.receive(bob, answer))
            chat(alice, bob)
        }
    }

    @Test
    fun `sessions after either side's key change have the ratchet's keys from the first message`() = runTest {
        val alice = Peer("alice").apply { newPrekeys() }
        val bob = Peer("bob").apply { newPrekeys() }
        chat(alice, bob)
        val before = bob.keys().publicIdentityKey
        bob.changeKeys()
        bob.engine.clearAllSessions()
        bob.restart()
        assertTrue(bob.engine.sessionsOf("alice").isEmpty())
        // The second time: stopped before the contact had the new keys.
        repeat(2) {
            alice.engine.moveToEndorsedKeys("bob", before, bob.keys().publicIdentityKey)
            alice.restart()
        }
        assertTrue(alice.engine.sessionsOf("bob").isEmpty())
        for ((from, to) in listOf(alice to bob, bob to alice)) {
            from.engine.resetSession(to.userId)
            from.send(to, "x")
            assertTrue(from.state(to).pqRequired)
        }

        // Also after new keys that nobody endorsed (a share code).
        bob.changeKeys()
        alice.send(bob, "x")
        assertTrue(alice.state(bob).pqRequired)
    }

    @Test
    fun `a key change that fails or is cut off halfway still ends in a session with the new keys`() = runTest {
        val alice = Peer("alice").apply { newPrekeys() }
        val bob = Peer("bob").apply { newPrekeys() }
        chat(alice, bob)
        val old = bob.keys()
        val inFlight = bob.send(alice, "with the old keys")
        bob.changeKeys()
        val new = bob.keys()
        alice.full = true
        assertRefused<IllegalStateException> { alice.engine.moveToEndorsedKeys("bob", old.publicIdentityKey, new.publicIdentityKey) }
        alice.full = false
        alice.engine.moveToEndorsedKeys("bob", old.publicIdentityKey, new.publicIdentityKey)
        alice.restart()
        assertTrue("saved this time", alice.engine.sessionsOf("bob").isEmpty())
        // Stopped before the contact had the new keys: a message is still tried with the old ones.
        assertRefused<SecurityException> { alice.engine.decrypt(old, inFlight) }
        alice.engine.encrypt(old, "x".toByteArray())
        alice.restart()
        alice.engine.moveToEndorsedKeys("bob", old.publicIdentityKey, new.publicIdentityKey)
        alice.send(bob, "x")
        assertTrue(alice.state(bob).pqRequired)
        // Something that had read the contact before still goes by the old keys, once.
        assertRefused<SecurityException> { alice.engine.decrypt(old, inFlight) }
        alice.engine.clearAllSessions()
        alice.restart()
        alice.send(bob, "x")
        assertTrue(alice.state(bob).pqRequired)
    }

    @Test
    fun `changed, removed or malformed pieces are refused, and the message still opens after`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        chat(alice, bob)
        val env = alice.send(bob, "x")
        val pieces = decodePieces(header(env).pq!!)
        val stored = bob.storage["v2_alice"]!!.copyOf()
        val changed = pieces.map { it.copyOf() }.toTypedArray().also { it[3][it[3].size - 1] = (it[3].last().toInt() xor 1).toByte() }
        val swapped = pieces.copyOf().also { it[0] = pieces[1]; it[1] = pieces[0] }
        val bytes = Base64.getDecoder().decode(header(env).pq!!)
        fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
        for (pq in listOf(
            null, "", "?", encodePieces(changed), encodePieces(swapped),
            b64(bytes + 0), b64(bytes.copyOf(bytes.size - 1)), b64(bytes + bytes.copyOf(1 + bytes[0])), b64(ByteArray(8)),
        )) {
            assertRefused<Exception> { bob.receive(alice, withHeader(env) { copy(pq = pq) }) }
        }
        assertArrayEquals("nothing changed", stored, bob.storage["v2_alice"])
        assertEquals("x", bob.receive(alice, env))
        assertRefused<DuplicateMessageException> { bob.receive(alice, env) }
    }

    // ── With 0.8.1 ───────────────────────────────────────────────────────

    @Test
    fun `a running chat with an older app goes on, a new one is only read`() = runTest {
        val old = Peer("old", old = true)
        val new = Peer("new", old = true)
        chat(new, old)
        new.update()
        val late = old.send(new, "late")
        chat(old, new, rounds = 20)
        assertEquals("late", new.receive(old, late))
        assertNull(new.state(old).pq)

        for (haveChat in listOf(true, false)) {
            if (!haveChat) new.engine.deleteSession("old")
            old.forget(new)
            assertEquals("new chat", new.receive(old, old.send(new, "new chat")))
            assertEquals("and more", new.receive(old, old.send(new, "and more")))
            if (!haveChat) assertRefused<PrekeysMissingException> { new.send(old, "answer") }
            new.restart()
        }
        // Once they've updated, the answer goes out.
        old.update()
        assertEquals("answer", old.receive(new, new.send(old, "answer")))
        chat(old, new)
        assertMoved(old, new)
    }

    @Test
    fun `a chat begun by an older version and not answered starts again from prekeys`() = runTest {
        val alice = Peer("alice", old = true)
        val bob = Peer("bob")
        val first = alice.send(bob, "1")
        assertNull(header(first).init!!.prekeyId)
        alice.update()
        val real = bob.prekeys
        bob.prekeys = null
        assertFalse(alice.engine.hasSendableSession(bob.known()))
        assertRefused<PrekeysMissingException> { alice.send(bob, "hidden") }
        bob.prekeys = real
        val second = alice.send(bob, "2")
        assertNotNull(header(second).init!!.prekeyId)
        assertEquals("2", bob.receive(alice, second))
        assertEquals("1", bob.receive(alice, first))
        assertMoved(alice, bob)
    }

    @Test
    fun `a chat goes on through the updates of both phones, in either order`() = runTest {
        for (first in 0..1) {
            val peers = listOf(Peer("alice", old = true), Peer("bob", old = true))
            val (alice, bob) = peers
            chat(alice, bob)
            val late = alice.send(bob, "late")
            peers[first].update()
            chat(alice, bob)
            assertNull("only one has it", peers[first].state(peers[1 - first]).pq)
            peers[1 - first].update()
            peers.forEach { it.newPrekeys() }
            // The one who updated first has asked for the other's prekeys in vain; it asks again after this.
            time += RatchetSessionManager.MOVE_RETRY_MS
            chat(alice, bob)
            assertEquals("late", bob.receive(alice, late))
            // It has moved to a session with the ratchet, once.
            val tag = alice.state(bob).sessionTag
            chat(alice, bob, rounds = 10)
            for ((a, b) in listOf(alice to bob, bob to alice)) {
                assertTrue(a.state(b).pqRequired)
                assertEquals(tag, a.state(b).sessionTag)
                assertEquals("the old one and this", 2, a.engine.sessionsOf(b.userId).size)
            }
        }
    }

    /**
     * Two whose chat began on 0.8.1 and who both updated since. The first is the one to offer the
     * move, and has heard from the other.
     */
    private suspend fun updatedPair(): Pair<Peer, Peer> {
        val alice = Peer("alice", old = true)
        val bob = Peer("bob", old = true)
        chat(alice, bob)
        for (p in listOf(alice, bob)) {
            p.update()
            p.newPrekeys()
        }
        fun hex(p: Peer) = p.keys().publicIdentityKey.joinToString("") { "%02x".format(it) }
        val (mover, other) = if (hex(alice) < hex(bob)) alice to bob else bob to alice
        val hi = other.send(mover, "hi")
        assertEquals(PQ_VERSION, header(hi).pqv)
        assertEquals("hi", mover.receive(other, hi))
        return mover to other
    }

    private suspend fun assertMoved(a: Peer, b: Peer) {
        chat(a, b)
        assertEquals("one session", a.state(b).sessionTag, b.state(a).sessionTag)
        assertFalse(opensWithoutPostQuantum(b.state(a), a.send(b, "x")))
    }

    @Test
    fun `a chat moves when the other answers in the session offered, and nothing on its way is lost`() = runTest {
        val (mover, other) = updatedPair()
        // Messages don't wait for the keys.
        assertTrue(mover.engine.moveNeedsKeys(other.known()))
        assertFalse("not with every message", mover.engine.moveNeedsKeys(other.known()))
        assertNull(header(mover.engine.encrypt(other.known(), "lost".toByteArray())).move)
        time += RatchetSessionManager.MOVE_RETRY_MS

        val offers = (1..3).map { mover.send(other, "offer $it") }
        mover.restart()
        val again = mover.send(other, "offer 4")
        for (env in offers + again) {
            assertNull("the running session", header(env).init)
            assertEquals(header(offers[0]).move, header(env).move)
            val size = Base64.getEncoder().encodeToString(env.nonce).length
            assertTrue("$size characters", size < 4_096)
        }
        val crossing = other.send(mover, "crossing")
        assertNull(header(crossing).pq)
        assertEquals("offer 2", other.receive(mover, offers[1]))
        val answer = other.send(mover, "answer")
        assertNotNull(header(answer).pq)
        assertEquals("offer 1", other.receive(mover, offers[0]))
        val before = mover.send(other, "before the answer")
        assertEquals("answer", mover.receive(other, answer))
        assertEquals("crossing", mover.receive(other, crossing))
        val after = mover.send(other, "after")
        assertNotNull(header(after).pq)
        assertNull(header(after).move)
        assertEquals("after", other.receive(mover, after))
        assertEquals("before the answer", other.receive(mover, before))
        assertEquals("offer 3", other.receive(mover, offers[2]))
        assertEquals("offer 4", other.receive(mover, again))
        assertMoved(mover, other)
    }

    @Test
    fun `without the other's prekeys, or once they've deleted them, the chat just goes on`() = runTest {
        val (mover, other) = updatedPair()
        val prekeys = other.prekeys
        other.prekeys = null
        assertNull(header(mover.send(other, "hidden")).move)
        chat(mover, other)
        // A set whose private half is gone: the offer is of no use, the messages with it open.
        other.prekeys = prekeys
        time += RatchetSessionManager.MOVE_RETRY_MS
        other.dropPrekeys()
        val useless = mover.send(other, "1")
        assertNotNull(header(useless).move)
        assertEquals("1", other.receive(mover, useless))
        chat(mover, other, rounds = 5)
        assertNull(mover.state(other).pq)
        // Two weeks later another offer, from the current prekeys.
        time += RatchetSessionManager.OFFER_RENEW_MS + 1
        other.newPrekeys()
        assertMoved(mover, other)
    }

    @Test
    fun `a new offer and answers to the earlier one bring both into one session, whatever crossed`() = runTest {
        for (order in 0..3) {
            val (mover, other) = updatedPair()
            val word = other.send(mover, "word")
            val first = mover.send(other, "1")
            assertEquals("word", mover.receive(other, word))
            time += RatchetSessionManager.OFFER_RENEW_MS + 1
            other.newPrekeys()
            if (order == 0) assertEquals("1", other.receive(mover, first))
            val answer = if (order == 0) other.send(mover, "a") else null
            val second = mover.send(other, "2")
            assertTrue(header(second).move!!.number > header(first).move!!.number)
            // An answer to the first, when the second is already on offer.
            if (answer != null) assertEquals("a", mover.receive(other, answer))
            if (order == 1) assertEquals("1", other.receive(mover, first))
            if (order == 2) mover.restart()
            assertEquals("2", other.receive(mover, second))
            other.restart()
            assertEquals("b", mover.receive(other, other.send(mover, "b")))
            // Late, even once the chat has moved.
            if (order >= 2) assertEquals("1", other.receive(mover, first))
            assertMoved(mover, other)
        }
    }

    @Test
    fun `many offers whose answers never arrive don't cost the running session`() = runTest {
        val (mover, other) = updatedPair()
        val words = (0 until 8).map { other.send(mover, "word $it") }
        repeat(8) {
            assertEquals("m$it", other.receive(mover, mover.send(other, "m$it")))
            assertEquals("word $it", mover.receive(other, words[it]))
            other.send(mover, "never arrives")
            time += RatchetSessionManager.OFFER_RENEW_MS + 1
            other.newPrekeys()
            mover.restart()
            other.restart()
        }
        assertEquals("last", other.receive(mover, mover.send(other, "last")))
        assertEquals("b", mover.receive(other, other.send(mover, "b")))
        assertMoved(mover, other)
    }

    @Test
    fun `a reset on either side while a move is on offer ends in one session`() = runTest {
        for (moverResets in listOf(true, false)) for (offerFirst in listOf(true, false)) {
            val (mover, other) = updatedPair()
            val offer = mover.send(other, "offer")
            if (offerFirst) assertEquals("offer", other.receive(mover, offer))
            val answer = other.send(mover, "answer")
            val (resetter, peer) = if (moverResets) mover to other else other to mover
            resetter.engine.resetSession(peer.userId)
            assertEquals("new", peer.receive(resetter, resetter.send(peer, "new")))
            assertEquals("answer", mover.receive(other, answer))
            if (!offerFirst) assertEquals("offer", other.receive(mover, offer))
            assertMoved(mover, other)
        }
    }

    @Test
    fun `phones that 0_8_1 left in different sessions come together`() = runTest {
        for (lowerIsSplit in listOf(true, false)) {
            var a = Peer("alice", old = true)
            var b = Peer("bob", old = true)
            fun hex(p: Peer) = p.keys().publicIdentityKey.joinToString("") { "%02x".format(it) }
            if ((hex(a) < hex(b)) != lowerIsSplit) a = b.also { b = a }
            // Held back by the relay until after a reset and an answer in the next session.
            val held = a.send(b, "held")
            a.forget(b)
            chat(a, b)
            assertEquals("held", b.receive(a, held))
            chat(a, b)
            for (p in listOf(a, b)) {
                p.update()
                p.newPrekeys()
            }
            chat(a, b)
            assertMoved(a, b)
        }
    }

    @Test
    fun `a move costs neither phone the session the other still writes in, however many there are`() = runTest {
        for (lowerIsSplit in listOf(true, false)) {
            var a = Peer("alice", old = true)
            var b = Peer("bob", old = true)
            fun hex(p: Peer) = p.keys().publicIdentityKey.joinToString("") { "%02x".format(it) }
            if ((hex(a) < hex(b)) != lowerIsSplit) a = b.also { b = a }
            // a goes on in its newest session, b in the oldest that a still has.
            val held = a.send(b, "held")
            repeat(4) {
                a.forget(b)
                chat(a, b)
            }
            assertEquals("held", b.receive(a, held))
            val (mover, other) = if (lowerIsSplit) a to b else b to a
            for (p in listOf(a, b)) {
                p.update()
                p.newPrekeys()
            }
            assertEquals("1", mover.receive(other, other.send(mover, "1")))
            val onWay = (2..4).map { other.send(mover, "$it") }
            val offers = (1..3).map { mover.send(other, "offer $it") }
            assertNotNull(header(offers[0]).move)
            onWay.forEachIndexed { i, env -> assertEquals("${i + 2}", mover.receive(other, env)) }
            offers.forEachIndexed { i, env -> assertEquals("offer ${i + 1}", other.receive(mover, env)) }
            assertMoved(mover, other)
        }
    }

    @Test
    fun `an offered session is kept for the answers, whatever else comes in late`() = runTest {
        var a = Peer("alice", old = true)
        var b = Peer("bob", old = true)
        fun hex(p: Peer) = p.keys().publicIdentityKey.joinToString("") { "%02x".format(it) }
        if (hex(a) > hex(b)) a = b.also { b = a }
        val held = (1..4).map {
            chat(a, b)
            b.send(a, "held $it").also { a.forget(b) }
        }
        chat(a, b)
        for (p in listOf(a, b)) {
            p.update()
            p.newPrekeys()
        }
        assertEquals("1", a.receive(b, b.send(a, "1")))
        assertEquals("2", b.receive(a, a.send(b, "2")))
        val answer = b.send(a, "answer")
        assertNotNull(header(answer).pq)
        held.takeLast(3).forEachIndexed { i, env -> assertEquals("held ${i + 2}", a.receive(b, env)) }
        time += RatchetSessionManager.OFFER_RENEW_MS + 1
        b.newPrekeys()
        a.send(b, "with another offer")
        a.restart()
        assertEquals("answer", a.receive(b, answer))
        assertMoved(a, b)
    }

    @Test
    fun `offers nobody takes up don't push out the session the other writes in, nor stay once the chat moved`() = runTest {
        var a = Peer("alice", old = true)
        var b = Peer("bob", old = true)
        fun hex(p: Peer) = p.keys().publicIdentityKey.joinToString("") { "%02x".format(it) }
        if (hex(a) > hex(b)) a = b.also { b = a }
        // a goes on in its newer session, b in the one before.
        val held = a.send(b, "held")
        a.forget(b)
        chat(a, b)
        assertEquals("held", b.receive(a, held))
        for (p in listOf(a, b)) {
            p.update()
            p.newPrekeys()
        }
        repeat(6) {
            assertEquals("1", a.receive(b, b.send(a, "1")))
            assertNotNull(header(a.send(b, "never arrives")).move)
            time += RatchetSessionManager.OFFER_RENEW_MS + 1
            b.newPrekeys()
            a.restart()
        }
        assertEquals("2", a.receive(b, b.send(a, "2")))
        assertMoved(a, b)

        // Resets after the move: as many earlier sessions are kept as in any chat.
        val late = (1..4).map {
            b.send(a, "late $it").also {
                a.engine.resetSession(b.userId)
                chat(a, b)
            }
        }
        late.forEachIndexed { i, env -> assertEquals("late ${i + 1}", a.receive(b, env)) }
    }

    @Test
    fun `an offer taken up in silence is there when the answer comes, months later`() = runTest {
        val (mover, other) = updatedPair()
        val first = mover.send(other, "1")
        assertEquals("1", other.receive(mover, first))
        repeat(10) {
            time += RatchetSessionManager.OFFER_RENEW_MS + 1
            other.newPrekeys()
            mover.restart()
            assertEquals(header(first).move, header(mover.send(other, "lost")).move)
        }
        assertEquals("answer", mover.receive(other, other.send(mover, "answer")))
        assertMoved(mover, other)
    }

    @Test
    fun `both come together although the second offer can't be used any more`() = runTest {
        val (mover, other) = updatedPair()
        val word = other.send(mover, "word")
        assertEquals("1", other.receive(mover, mover.send(other, "1")))
        assertEquals("word", mover.receive(other, word))
        time += RatchetSessionManager.OFFER_RENEW_MS + 1
        other.newPrekeys()
        val second = mover.send(other, "2")
        // The other writes in the first session offered, and deletes the second one's prekeys.
        assertEquals("a", mover.receive(other, other.send(mover, "a")))
        other.dropPrekeys()
        assertEquals("2", other.receive(mover, second))
        assertEquals("b", mover.receive(other, other.send(mover, "b")))
        assertNull("still in the old one", mover.state(other).pq)
        time += RatchetSessionManager.OFFER_RENEW_MS + 1
        other.newPrekeys()
        assertMoved(mover, other)
    }

    @Test
    fun `a clock that was ahead when a move was offered doesn't bring an offer every hour`() = runTest {
        val (mover, other) = updatedPair()
        time += 30 * DAY
        val number = header(mover.send(other, "1")).move!!.number
        assertEquals("a", mover.receive(other, other.send(mover, "a")))
        time -= 30 * DAY
        time += RatchetSessionManager.MOVE_RETRY_MS
        val right = mover.send(other, "2")
        assertTrue(header(right).move!!.number > number)
        assertEquals("b", mover.receive(other, other.send(mover, "b")))
        repeat(3) {
            time += RatchetSessionManager.MOVE_RETRY_MS
            assertEquals(header(right).move, header(mover.send(other, "x")).move)
        }
        assertEquals("2", other.receive(mover, right))
        assertMoved(mover, other)
    }

    @Test
    fun `an offer counts only as its sender made it, and only from the one whose turn it is`() = runTest {
        val old = Peer("old", old = true)
        val new = Peer("new", old = true)
        chat(new, old)
        new.update()
        val plain = old.send(new, "x")
        assertRefused<SecurityException> { new.receive(old, withHeader(plain) { copy(pqv = 1) }) }
        assertEquals("x", new.receive(old, plain))
        chat(new, old)

        val (mover, other) = updatedPair()
        other.engine.offerMove(mover.keys())
        assertNull("not its turn", header(other.send(mover, "y")).move)
        val env = mover.send(other, "x")
        val move = header(env).move!!
        for (changed in listOf(null, move.copy(number = 1), move.copy(body = "AAAA"), move.copy(header = "{}"))) {
            assertRefused<SecurityException> { other.receive(mover, withHeader(env) { copy(move = changed) }) }
        }
        assertEquals("x", other.receive(mover, env))
        assertMoved(mover, other)
    }

    @Test
    fun `any mix of losses, delays and restarts while a chat moves ends in one session, each message opened`() = runTest {
        repeat(40) { seed ->
            val random = kotlin.random.Random(seed)
            val (mover, other) = updatedPair()
            // What's on its way: receiver to sender, message, text.
            val onWay = mutableListOf<Triple<Peer, Peer, Pair<EncryptedEnvelope, String>>>()
            suspend fun deliver(i: Int) {
                val (to, from, m) = onWay.removeAt(i)
                assertEquals("seed $seed", m.second, to.receive(from, m.first))
            }
            repeat(40) { n ->
                val (from, to) = if (random.nextBoolean()) mover to other else other to mover
                when (random.nextInt(10)) {
                    in 0..3 -> onWay += Triple(to, from, from.send(to, "$n") to "$n")
                    in 4..7 -> if (onWay.isNotEmpty()) deliver(random.nextInt(onWay.size))
                    8 -> from.restart()
                    9 -> {
                        time += random.nextLong(RatchetSessionManager.OFFER_RENEW_MS / 8)
                        if (random.nextInt(3) == 0) to.newPrekeys()
                        if (random.nextInt(4) == 0 && onWay.isNotEmpty()) onWay.removeAt(random.nextInt(onWay.size))
                    }
                }
            }
            // Nothing older than the week that keys of missing messages are kept would open.
            while (onWay.isNotEmpty()) {
                val i = random.nextInt(onWay.size)
                val (to, from, m) = onWay.removeAt(i)
                try {
                    assertEquals("seed $seed", m.second, to.receive(from, m.first))
                } catch (e: LostMessageException) {
                    // missing for more than a week
                }
            }
            time += RatchetSessionManager.OFFER_RENEW_MS + 1
            mover.newPrekeys()
            other.newPrekeys()
            assertMoved(mover, other)
        }
    }

    // ── Late, lost and repeated messages ─────────────────────────────────

    @Test
    fun `missing messages open after a thousand others, in any order, once each`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        val veryFirst = alice.send(bob, "very first")
        chat(alice, bob)
        val late = (0 until 6).map { alice.send(bob, "late $it") }
        assertEquals("next", bob.receive(alice, alice.send(bob, "next")))
        chat(alice, bob, rounds = 250)
        bob.restart()
        chat(alice, bob, rounds = 250)
        assertEquals("very first", bob.receive(alice, veryFirst))
        for (i in listOf(4, 0, 5, 2, 1, 3)) {
            assertEquals("late $i", bob.receive(alice, late[i]))
            assertRefused<SecurityException> { bob.receive(alice, late[i]) }
        }
        assertTrue(bob.state(alice).setAside.isEmpty())
        chat(alice, bob)
    }

    @Test
    fun `any mix of late, lost and repeated messages and restarts opens each message once`() = runTest {
        repeat(12) { seed ->
            val random = Random(seed.toLong())
            val peers = listOf(Peer("alice"), Peer("bob"))
            val onTheWay = List(2) { mutableListOf<Pair<String, EncryptedEnvelope>>() }
            val opened = mutableListOf<Triple<Int, String, EncryptedEnvelope>>()
            repeat(250) { n ->
                val who = random.nextInt(2)
                val other = 1 - who
                when (random.nextInt(10)) {
                    in 0..4 -> repeat(1 + random.nextInt(3)) { k ->
                        val text = "$who $n $k"
                        val env = peers[who].send(peers[other], text)
                        if (random.nextInt(12) > 0) onTheWay[other] += text to env
                    }
                    in 5..8 -> repeat(3) {
                        if (onTheWay[who].isEmpty()) return@repeat
                        // Mostly in order, sometimes from anywhere.
                        val at = if (random.nextInt(4) > 0) 0 else random.nextInt(onTheWay[who].size)
                        val (text, env) = onTheWay[who].removeAt(at)
                        assertEquals("seed $seed", text, peers[who].receive(peers[other], env))
                        opened += Triple(who, text, env)
                    }
                    else -> {
                        peers[who].restart()
                        opened.randomOrNull(kotlin.random.Random(random.nextInt()))?.let { (whose, _, env) ->
                            assertRefused<DuplicateMessageException> { peers[whose].receive(peers[1 - whose], env) }
                        }
                    }
                }
            }
            for (who in 0..1) for ((text, env) in onTheWay[who].shuffled(random)) {
                assertEquals("seed $seed", text, peers[who].receive(peers[1 - who], env))
            }
        }
    }

    @Test
    fun `states are set aside up to 1 MB, and a message whose state went is lost, not a duplicate`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        chat(alice, bob)
        val late = (0 until 160).map { n ->
            alice.send(bob, "late $n").also { chat(alice, bob, rounds = 1) }
        }
        val kept = bob.state(alice).setAside.size
        assertTrue("$kept kept", kept in 120 until late.size)
        bob.restart()
        for ((n, env) in late.withIndex()) {
            if (n < late.size - kept) assertRefused<LostMessageException> { bob.receive(alice, env) }
            else assertEquals("late $n", bob.receive(alice, env))
        }
        // Still, should the app have been stopped before it stored that.
        assertRefused<LostMessageException> { bob.receive(alice, late[0]) }
        chat(alice, bob)
    }

    @Test
    fun `large states set aside are limited by their size`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        chat(alice, bob)
        repeat(20) {
            repeat(200) { alice.send(bob, "lost") }
            bob.receive(alice, alice.send(bob, "x"))
        }
        val size = bob.state(alice).setAside.sumOf { it.state.size }
        assertTrue("$size bytes", size in 1..RatchetSessionManager.MAX_SET_ASIDE_BYTES)
        chat(alice, bob)
    }

    @Test
    fun `after a week what was kept for missing messages goes, also in silent chats and old sessions`() = runTest {
        val alice = Peer("alice").apply { newPrekeys() }
        val bob = Peer("bob").apply { newPrekeys() }
        chat(alice, bob)
        val inOldSession = alice.send(bob, "1")
        bob.receive(alice, alice.send(bob, "2"))
        alice.engine.resetSession("bob")
        chat(alice, bob)
        time += 3 * DAY
        val inNew = alice.send(bob, "3")
        bob.receive(alice, alice.send(bob, "4"))
        fun kept(states: List<RatchetState>) = states.map { it.setAside.size to it.skippedMessageKeys.size }
        assertEquals(listOf(1 to 1, 1 to 1), kept(bob.engine.sessionsOf("alice")))

        bob.restart()
        bob.engine.deleteExpiredKeys()
        assertEquals("nothing is due", listOf(1 to 1, 1 to 1), kept(bob.engine.sessionsOf("alice")))
        time += 5 * DAY
        bob.restart()
        bob.engine.deleteExpiredKeys()
        bob.restart()
        assertEquals(listOf(1 to 1, 0 to 0), kept(bob.engine.sessionsOf("alice")))
        assertRefused<LostMessageException> { bob.receive(alice, inOldSession) }
        assertEquals("3", bob.receive(alice, inNew))
    }

    @Test
    fun `a clock that is wrong for a moment, or a full disk, loses nothing`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        chat(alice, bob)
        val late = alice.send(bob, "late")
        bob.receive(alice, alice.send(bob, "x"))
        val right = time
        time = 0
        bob.restart()
        bob.engine.deleteExpiredKeys()
        time = right
        assertEquals("late", bob.receive(alice, late))

        // Not saved the first time: still deleted, and from the disk, the next.
        val later = alice.send(bob, "later")
        bob.receive(alice, alice.send(bob, "x"))
        time += 8 * DAY
        bob.full = true
        bob.engine.deleteExpiredKeys()
        bob.full = false
        time += DAY
        bob.engine.deleteExpiredKeys()
        bob.restart()
        assertTrue(bob.state(alice).skippedMessageKeys.isEmpty() && bob.state(alice).setAside.isEmpty())
        assertRefused<LostMessageException> { bob.receive(alice, later) }
    }

    // ── What it's for ────────────────────────────────────────────────────

    /**
     * A copy of Alice's phone, and every X25519 key and Double Ratchet key from then on: what a
     * thief with a quantum computer has. It follows the chat and must be shut out.
     */
    @Test
    fun `a copied phone is shut out, even by someone who can break X25519`() = runTest {
        for (copiedAfter in listOf(1, 7, 20)) {
            val alice = Peer("alice")
            val bob = Peer("bob")
            chat(alice, bob, rounds = copiedAfter)
            var thief = alice.state(bob).pq!!
            var shutOutAt = -1
            for (n in 0 until 60) {
                // Alice's messages: the thief's copy makes its own instead, as it doesn't have her randomness.
                assertEquals("a", bob.receive(alice, alice.send(bob, "a")))
                thief = Spqr.send(thief, false, PQ_PIECES).state
                // Bob's: with Alice's own Double Ratchet, but the post-quantum state of the copy.
                val env = bob.send(alice, "b")
                val state = alice.state(bob).also { it.pq = thief.copyOf() }
                val opened = try {
                    DoubleRatchet(classical).decrypt(state, header(env), env.ciphertext, env.nonce)
                    true
                } catch (_: Exception) {
                    false
                }
                if (opened) {
                    assertEquals("shut out, and in again", -1, shutOutAt)
                    thief = state.pq!!
                } else if (shutOutAt < 0) {
                    shutOutAt = n
                }
                assertEquals("b", alice.receive(bob, env))
            }
            assertTrue("copied after $copiedAfter: shut out after $shutOutAt", shutOutAt in 1..30)
        }
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
    }
}
