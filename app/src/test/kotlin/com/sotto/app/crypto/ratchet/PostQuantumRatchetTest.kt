package com.sotto.app.crypto.ratchet

import com.sotto.app.crypto.AndroidClassicalKeyAgreement
import com.sotto.app.crypto.BouncyCastlePqcProvider
import com.sotto.app.crypto.KeyManager
import com.sotto.app.domain.repository.DuplicateMessageException
import com.sotto.app.domain.repository.EncryptedEnvelope
import com.sotto.app.domain.repository.KeyPair
import com.sotto.app.domain.repository.LostMessageException
import com.sotto.app.domain.repository.PeerKeys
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
            every { sessionStateIds() } answers { storage.keys.toList() }
            every { removeSessionStatesExcept(any()) } answers { storage.keys.retainAll(firstArg<Set<String>>()); Unit }
            // Thousands of states, up to 1 MB each: MockK would keep them all.
            excludeRecords { saveSessionState(any(), any()) }
        }
        lateinit var engine: RatchetSessionManager
        private lateinit var engine081: com.sotto.app.crypto.ratchet081.RatchetSessionManager

        init {
            restart()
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
        }

        fun changeKeys() {
            identity = newIdentity()
        }

        fun keys() = PeerKeys(userId, identity.publicIdentityKey, kem.encapsulationKey)

        suspend fun send(to: Peer, text: String): EncryptedEnvelope =
            if (old) engine081.encrypt(to.keys(), text.toByteArray()) else engine.encrypt(to.keys(), text.toByteArray())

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
    fun `once a contact has shown it has the ratchet, new sessions have its keys from the first message`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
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
    fun `a session without the ratchet, from a contact known to have it, is read but never answered in`() = runTest {
        for (haveSession in listOf(true, false)) {
            val alice = Peer("alice", old = true)
            val bob = Peer("bob")
            // Before Alice updated; it comes last.
            val late = alice.send(bob, "late")
            val late2 = alice.send(bob, "late 2")
            alice.update()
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
    fun `it stays known when either side gets new keys, unless the old ones didn't endorse them`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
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

        // New keys by a share code: maybe an older app.
        bob.changeKeys()
        alice.send(bob, "x")
        assertFalse(alice.state(bob).pqRequired)
        val oldApp = Peer("bob", old = true)
        alice.engine.deleteSession("bob")
        chat(alice, oldApp)
    }

    @Test
    fun `it stays known through a key change that fails or is cut off halfway`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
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
    fun `what was known of older keys doesn't pass to new ones endorsed by others`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        chat(alice, bob)
        // An older app with keys of its own, taken from a share code; nothing was sent yet.
        alice.engine.deleteSession("bob")
        val oldApp = Peer("bob", old = true)
        val second = oldApp.keys().publicIdentityKey
        oldApp.changeKeys()
        alice.engine.moveToEndorsedKeys("bob", second, oldApp.keys().publicIdentityKey)
        chat(alice, oldApp)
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
    fun `chats between new and old apps go on as before, whoever starts`() = runTest {
        for (oldStarts in listOf(true, false)) {
            val old = Peer("old", old = true)
            val new = Peer("new")
            if (oldStarts) assertEquals("1", new.receive(old, old.send(new, "1"))) else assertEquals("1", old.receive(new, new.send(old, "1")))
            chat(new, old)
            val late = old.send(new, "late")
            chat(old, new, rounds = 20)
            assertEquals("late", new.receive(old, late))
            assertNull(header(new.send(old, "x")).pq)
            assertNull(new.state(old).pq)
        }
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
            peers[1 - first].update()
            chat(alice, bob)
            assertEquals("late", bob.receive(alice, late))
            // The running session can't gain it; the next one has it.
            assertNull(alice.state(bob).pq)
            alice.engine.resetSession("bob")
            chat(alice, bob)
            assertNotNull(alice.state(bob).pq)
        }
    }

    @Test
    fun `a phone that updates before it first answers goes on without the ratchet`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob", old = true)
        assertEquals("1", bob.receive(alice, alice.send(bob, "1")))
        bob.update()
        assertEquals("2", bob.receive(alice, alice.send(bob, "2")))
        chat(alice, bob)
        assertNull(alice.state(bob).pq)
        // Alice's pieces showed she has it.
        bob.engine.resetSession("alice")
        bob.send(alice, "x")
        assertTrue(bob.state(alice).pqRequired)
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
        val alice = Peer("alice")
        val bob = Peer("bob")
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
