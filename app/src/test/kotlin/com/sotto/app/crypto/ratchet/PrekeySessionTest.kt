package com.sotto.app.crypto.ratchet

import com.sotto.app.crypto.AndroidClassicalKeyAgreement
import com.sotto.app.crypto.BouncyCastlePqcProvider
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PrekeySecrets
import com.sotto.app.crypto.PublicPrekeys
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.crypto.hkdfSha256
import com.sotto.app.crypto.lengthPrefixed
import com.sotto.app.crypto.prekeyPayload
import com.sotto.app.data.remote.dto.PrekeysDto
import com.sotto.app.domain.repository.EncryptedEnvelope
import com.sotto.app.domain.repository.KeyPair
import com.sotto.app.domain.repository.PeerKeys
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Base64

/** Sessions started from prekeys (docs/prekeys.md), with real keys on both sides. */
class PrekeySessionTest {

    private val classical = AndroidClassicalKeyAgreement()
    private lateinit var pqc: BouncyCastlePqcProvider
    private val json = Json { ignoreUnknownKeys = true }
    private var time = 1_800_000_000_000L

    private inner class Peer(val userId: String) {
        val identity: KeyPair
        val kem = pqc.generateKemKeyPair()
        val dsa = pqc.generateSigningKeyPair()
        val storage = mutableMapOf<String, ByteArray>()
        val secrets = mutableMapOf<String, PrekeySecrets>()
        val keyManager: KeyManager = mockk(relaxed = true)
        lateinit var engine: RatchetSessionManager

        /** The set the relay hands out for this peer. */
        var published: PrekeysDto? = null

        init {
            val sign = classical.generateSigningKeyPair()
            val ka = classical.generateKeyAgreementKeyPair()
            identity = KeyPair(sign.first, sign.second, ka.first, ka.second)
            every { keyManager.loadIdentityKeyPair() } answers {
                KeyPair(
                    identity.publicSigningKey.copyOf(), identity.privateSigningKey.copyOf(),
                    identity.publicIdentityKey.copyOf(), identity.privateIdentityKey.copyOf(),
                )
            }
            every { keyManager.getPqcDecapsulationKey() } answers { kem.decapsulationKey.copyOf() }
            every { keyManager.saveSessionState(any(), any()) } answers { storage[firstArg()] = secondArg<ByteArray>().copyOf(); true }
            every { keyManager.loadSessionState(any()) } answers { storage[firstArg()]?.copyOf() }
            every { keyManager.loadLegacySessionState(any()) } returns null
            every { keyManager.loadPrekeySecrets(any()) } answers {
                secrets[firstArg()]?.let {
                    PrekeySecrets(it.x25519Public.copyOf(), it.x25519Private.copyOf(), it.mlkemPublic.copyOf(), it.mlkemPrivate.copyOf())
                }
            }
            restart()
        }

        fun restart() {
            engine = RatchetSessionManager(classical, pqc, keyManager).also { it.now = { time } }
        }

        /** 0.8.1's engine, on the same storage. */
        fun old() = com.sotto.app.crypto.ratchet081.RatchetSessionManager(classical, pqc, keyManager)

        val verified = VerifiedKeys(
            userId, identity.publicIdentityKey, identity.publicSigningKey, kem.encapsulationKey, dsa.publicKey,
        )

        fun publish(id: String): PrekeysDto {
            val x = classical.generateKeyAgreementKeyPair()
            val k = pqc.generateKemKeyPair()
            secrets[id] = PrekeySecrets(x.first, x.second, k.encapsulationKey, k.decapsulationKey)
            return sign(id, time, x.first, k.encapsulationKey).also { published = it }
        }

        fun sign(id: String, created: Long, x25519: ByteArray, mlkem: ByteArray): PrekeysDto {
            val payload = prekeyPayload(userId, verified.fingerprint, id, created, x25519, mlkem)
            val signature = java.security.Signature.getInstance("Ed25519", "BC").run {
                initSign(
                    java.security.KeyFactory.getInstance("Ed25519", "BC")
                        .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(identity.privateSigningKey)),
                )
                update(payload)
                sign()
            }
            return PrekeysDto(id, created, b64(x25519), b64(mlkem), b64(signature), b64(pqc.sign(payload, dsa.privateKey)))
        }

        /** As a contact has them after looking them up. */
        fun keys() = PeerKeys(
            userId, identity.publicIdentityKey, kem.encapsulationKey,
            published?.let { PublicPrekeys.verify(it, verified, classical, pqc) ?: error("Own prekeys don't verify") },
        )

        /** As in a chat that's running: nothing was looked up. */
        fun stored() = PeerKeys(userId, identity.publicIdentityKey)
    }

    @Before
    fun setup() {
        com.sotto.app.crypto.installBouncyCastle()
        pqc = BouncyCastlePqcProvider()
    }

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private suspend fun Peer.send(to: Peer, text: String): EncryptedEnvelope = engine.encrypt(to.keys(), text.toByteArray())

    private suspend fun Peer.receive(from: Peer, env: EncryptedEnvelope): String = String(engine.decrypt(from.stored(), env))

    private fun header(env: EncryptedEnvelope): RatchetHeader = json.decodeFromString(String(env.nonce, Charsets.UTF_8))

    private suspend fun assertRefused(block: suspend () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            return
        }
        fail("Should have been refused")
    }

    /** The secret worked out here as docs/prekeys.md writes it, so that code and document can't drift apart. */
    @Test
    fun `the secret is the documented one and covers the ML-KEM ciphertext`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        bob.publish(ID1)
        val first = alice.send(bob, "hi")
        val init = header(first).init!!
        val ephemeral = Base64.getDecoder().decode(init.ephemeralKey)
        val ciphertext = Base64.getDecoder().decode(init.kemCiphertext)
        val own = bob.secrets.getValue(ID1)

        fun open(vararg last: ByteArray): String {
            val public = listOf(
                alice.identity.publicIdentityKey, bob.identity.publicIdentityKey, ephemeral,
                own.x25519Public, own.mlkemPublic, ID1.toByteArray(),
            ) + last
            val secret = hkdfSha256(
                ikm = classical.agree(own.x25519Private, alice.identity.publicIdentityKey) +
                    classical.agree(bob.identity.privateIdentityKey, ephemeral) +
                    classical.agree(own.x25519Private, ephemeral) +
                    pqc.decapsulate(ciphertext, own.mlkemPrivate),
                salt = "Sotto-v3-session".toByteArray(),
                info = public.fold("prekey-establishment".toByteArray()) { all, part -> all + lengthPrefixed(part) },
                length = 32,
            )
            val ratchet = DoubleRatchet(classical)
            val pq = startPostQuantum(secret, initiator = false, known = true)
            val state = ratchet.initBob(secret, DhKeyPair(own.x25519Public.copyOf(), own.x25519Private.copyOf())).also { it.pq = pq }
            return String(ratchet.decrypt(state, header(first), first.ciphertext, first.nonce))
        }

        assertEquals("hi", open(ciphertext))
        assertRefused { open() }
        assertRefused { open(ciphertext.copyOf().also { it[0] = (it[0] + 1).toByte() }) }
    }

    @Test
    fun `a chat starts from prekeys and goes on normally`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        bob.publish(ID1)

        val first = alice.send(bob, "hi")
        val init = header(first).init!!
        assertEquals(ID1, init.prekeyId)
        assertNotNull(init.ephemeralKey)
        assertNull(init.noPrekeys)
        assertEquals("hi", bob.receive(alice, first))
        assertEquals("again", bob.receive(alice, alice.send(bob, "again")))
        assertEquals("hello", alice.receive(bob, bob.send(alice, "hello")))
        val later = alice.send(bob, "how are you")
        assertNull("the reply ends the setup data", header(later).init)
        assertEquals("how are you", bob.receive(alice, later))
    }

    @Test
    fun `the setup survives a restart on both sides`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        bob.publish(ID1)
        val lost = alice.send(bob, "lost")
        alice.restart()
        val second = alice.send(bob, "second")
        assertEquals(header(lost).init, header(second).init)
        assertEquals("second", bob.receive(alice, second))
        bob.restart()
        assertEquals("ok", alice.receive(bob, bob.send(alice, "ok")))
    }

    @Test
    fun `the long-term keys alone don't open a recorded first message`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        bob.publish(ID1)
        val recorded = alice.send(bob, "secret")

        // Everything of Bob's but the prekeys, which he has deleted since.
        bob.secrets.clear()
        assertRefused { bob.receive(alice, recorded) }

        // Nor by treating it as a session from the long-term keys, as an older app would.
        val header = header(recorded)
        val stripped = header.copy(init = header.init!!.copy(prekeyId = null, ephemeralKey = null))
        assertRefused { bob.receive(alice, EncryptedEnvelope(recorded.ciphertext, json.encodeToString(RatchetHeader.serializer(), stripped).toByteArray())) }
        assertNull(bob.engine.sessionInfo("alice"))
    }

    @Test
    fun `changed setup data is refused and leaves no session`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        bob.publish(ID2)
        bob.publish(ID1)
        val sent = alice.send(bob, "x")
        val header = header(sent)
        val other = classical.generateKeyAgreementKeyPair().first
        for (init in listOf(
            header.init!!.copy(prekeyId = ID2),
            header.init!!.copy(prekeyId = "../../secret"),
            header.init!!.copy(ephemeralKey = b64(other)),
            header.init!!.copy(ephemeralKey = null),
            header.init!!.copy(ephemeralKey = "?"),
            header.init!!.copy(noPrekeys = true),
        )) {
            val changed = json.encodeToString(RatchetHeader.serializer(), header.copy(init = init)).toByteArray()
            assertRefused { bob.receive(alice, EncryptedEnvelope(sent.ciphertext, changed)) }
        }
        assertNull(bob.engine.sessionInfo("alice"))
        assertEquals("x", bob.receive(alice, sent))
    }

    @Test
    fun `without prekeys no chat starts, and one begun that way is read but answered only from prekeys`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        assertRefused { alice.send(bob, "hi") }
        assertNull(alice.engine.sessionInfo("bob"))

        // By 0.8.1, or by a phone the relay hid our prekeys from.
        bob.publish(ID1)
        assertEquals("old", bob.receive(alice, alice.old().encrypt(bob.keys(), "old".toByteArray())))
        assertFalse(bob.engine.hasSendableSession(alice.stored()))
        assertRefused { bob.send(alice, "ok") }
        alice.publish(ID2)
        val answer = bob.send(alice, "ok")
        assertEquals(ID2, header(answer).init!!.prekeyId)
        alice.restart()
        assertEquals("ok", alice.receive(bob, answer))
    }

    @Test
    fun `both starting at once end up in one chat`() = runTest {
        repeat(4) {
            val alice = Peer("alice")
            val bob = Peer("bob")
            bob.publish(ID1)
            alice.publish(ID2)
            val a = alice.send(bob, "from alice")
            val b = bob.send(alice, "from bob")
            assertEquals("from bob", alice.receive(bob, b))
            assertEquals("from alice", bob.receive(alice, a))
            repeat(3) {
                assertEquals("a$it", bob.receive(alice, alice.send(bob, "a$it")))
                assertEquals("b$it", alice.receive(bob, bob.send(alice, "b$it")))
            }
        }
    }

    @Test
    fun `an unanswered chat looks the prekeys up again after a week and moves to newer ones`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        bob.publish(ID1)
        val first = alice.send(bob, "1")
        time += 6 * DAY
        assertTrue(alice.engine.hasSendableSession(bob.stored()))
        time += 2 * DAY
        assertFalse(alice.engine.hasSendableSession(bob.stored()))

        // Same prekeys: the same session, and no more questions for a week.
        val same = alice.send(bob, "2")
        assertEquals(header(first).init!!.sessionTag, header(same).init!!.sessionTag)
        assertTrue(alice.engine.hasSendableSession(bob.stored()))

        time += 8 * DAY
        bob.publish(ID2)
        val moved = alice.send(bob, "3")
        assertNotEquals(header(first).init!!.sessionTag, header(moved).init!!.sessionTag)
        assertEquals(ID2, header(moved).init!!.prekeyId)
        // Bob comes back after all that and has deleted the first set.
        bob.secrets.remove(ID1)
        assertEquals("3", bob.receive(alice, moved))
    }

    @Test
    fun `a clock moved back doesn't put the check off`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        bob.publish(ID1)
        alice.send(bob, "1")
        time -= 30 * DAY
        assertFalse(alice.engine.hasSendableSession(bob.stored()))
    }

    @Test
    fun `an answered chat never asks for prekeys again`() = runTest {
        val alice = Peer("alice")
        val bob = Peer("bob")
        bob.publish(ID1)
        bob.receive(alice, alice.send(bob, "1"))
        alice.receive(bob, bob.send(alice, "2"))
        time += 400 * DAY
        assertTrue(alice.engine.hasSendableSession(bob.stored()))
        assertTrue(bob.engine.hasSendableSession(alice.stored()))
    }

    @Test
    fun `sessions stored by 0_8_1 still open, and an unanswered one is checked first`() = runTest {
        // Format 1 is 0.8.1's; format 2, with prekeys, was only in test builds.
        for (format in 1..2) {
            val alice = Peer("alice")
            val bob = Peer("bob")
            val carol = Peer("carol")
            bob.old().decrypt(alice.stored(), alice.old().encrypt(bob.keys(), "1".toByteArray()))
            alice.old().encrypt(carol.keys(), "hello?".toByteArray())
            for (peer in listOf(alice, bob)) {
                assertTrue(peer.storage.values.all { it[0].toInt() == 1 })
                if (format == 2) peer.storage.replaceAll { _, bytes -> asFormat2(bytes) }
                peer.restart()
            }
            assertEquals("2", alice.receive(bob, bob.send(alice, "2")))
            assertEquals("3", bob.receive(alice, alice.send(bob, "3")))
            assertFalse(alice.engine.hasSendableSession(carol.stored()))
        }
    }

    /** A record with one session as format 2 had it: format 1 and, at the end of the session, what prekeys need. */
    private fun asFormat2(bytes: ByteArray): ByteArray {
        val end = bytes.size - 4 // the count of previous sessions
        val none = ByteArray(8) { -1 } // no prekey id, no one-time key
        return byteArrayOf(2) + bytes.copyOfRange(1, end) + none + ByteArray(8) + bytes.copyOfRange(end, bytes.size)
    }

    @Test
    fun `prekeys count only if their owner signed them`() {
        val bob = Peer("bob")
        val mallory = Peer("mallory")
        val good = bob.publish(ID1)
        val theirs = mallory.publish(ID1)
        fun ok(dto: PrekeysDto, owner: VerifiedKeys = bob.verified) = PublicPrekeys.verify(dto, owner, classical, pqc) != null

        assertTrue(ok(good))
        assertFalse("another account's", ok(theirs))
        assertFalse(ok(good, mallory.verified))
        assertFalse(ok(good.copy(x25519Key = theirs.x25519Key)))
        assertFalse(ok(good.copy(mlkemKey = theirs.mlkemKey)))
        assertFalse(ok(good.copy(prekeyId = ID2)))
        assertFalse(ok(good.copy(createdMs = good.createdMs + 1)))
        assertFalse("Ed25519 alone", ok(good.copy(pqcSignature = theirs.pqcSignature)))
        assertFalse("ML-DSA alone", ok(good.copy(signature = theirs.signature)))
        assertFalse(ok(good.copy(signature = "")))
        assertFalse(ok(good.copy(pqcSignature = "?")))
        // Signed for the keys the account had before it changed them.
        val rotated = VerifiedKeys(
            "bob", mallory.identity.publicIdentityKey, bob.identity.publicSigningKey, bob.kem.encapsulationKey, bob.dsa.publicKey,
        )
        assertFalse(ok(good, rotated))
    }

    @Test
    fun `the signed bytes are the relay's`() {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "server/tests/fixtures/prekey_payload.json") }.first { it.exists() }
        val f = Json.parseToJsonElement(file.readText()).jsonObject
        fun text(name: String) = f.getValue(name).jsonPrimitive.content
        fun hex(name: String) = com.sotto.app.crypto.KeyFingerprint.fromHex(text(name))
        assertArrayEquals(
            hex("payload"),
            prekeyPayload(
                text("user_id"), hex("fingerprint"), text("prekey_id"), text("created_ms").toLong(),
                hex("x25519_key"), hex("mlkem_key"),
            ),
        )
    }

    private companion object {
        const val ID1 = "0123456789abcdef"
        const val ID2 = "fedcba9876543210"
        const val DAY = 24L * 60 * 60 * 1000
    }
}
