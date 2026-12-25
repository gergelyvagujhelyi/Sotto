package com.sotto.app.call

import com.sotto.app.crypto.ClassicalKeyAgreement
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.lengthPrefixed
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.Base64

/**
 * One side's one-time public keys for a call, inside the encrypted and signed offer or answer
 * ([SdpPayload.fresh]). In an offer [kem] is an ML-KEM-768 key; in an answer it's the ciphertext made
 * for it, and [mac] shows that the callee got the same key.
 */
@Serializable
internal data class FreshKeys(val v: Int, val x: String, val kem: String, val mac: String? = null)

/**
 * A key for one call's audio that nobody can work out later from the two accounts' long-term keys:
 * both sides add one-time X25519 and ML-KEM-768 keys to it and wipe them (docs/fresh-call-keys.md).
 * The key made from the long-term keys stays in the mix, so the result is never weaker than that one.
 *
 * Whatever is wrong with the other side's part throws [SecurityException]: the call ends, it never goes
 * on with the older key.
 */
internal class FreshCallKeys(
    private val agreement: ClassicalKeyAgreement,
    private val pqc: PqcProvider,
) {
    /** The caller's one-time keys, kept from the offer to the answer. [wipe] them however the call goes. */
    class Pending(
        internal val xPublic: ByteArray,
        internal val xPrivate: ByteArray,
        internal val kemPublic: ByteArray,
        internal val kemPrivate: ByteArray,
    ) {
        /** What goes into the offer. */
        val offer = FreshKeys(VERSION, xPublic.b64(), kemPublic.b64())

        fun wipe() {
            xPrivate.fill(0)
            kemPrivate.fill(0)
        }
    }

    /** What both sides know of the call. [mediaKey] is the one made from the long-term keys; the caller of these functions wipes it. */
    class Call(val callId: String, val callerFingerprint: ByteArray, val calleeFingerprint: ByteArray, val mediaKey: ByteArray)

    /** The callee's part: what goes into the answer, and the call's audio key. */
    class Answer(val answer: FreshKeys, val mediaKey: ByteArray)

    /** Caller, before the offer. */
    fun start(): Pending {
        val (xPublic, xPrivate) = agreement.generateKeyAgreementKeyPair()
        try {
            val kem = pqc.generateKemKeyPair()
            return Pending(xPublic, xPrivate, kem.encapsulationKey, kem.decapsulationKey)
        } catch (e: Throwable) {
            xPrivate.fill(0) // Nobody else has it to wipe.
            throw e
        }
    }

    /** Callee, once the user has accepted the call that came with [offer]. */
    fun answer(offer: FreshKeys, call: Call): Answer {
        val theirX = part(offer.v, offer.x, X25519_HEADER, X25519_BYTES, "X25519 key")
        val theirKem = part(offer.v, offer.kem, ML_KEM_768_HEADER, ML_KEM_768_KEY_BYTES, "ML-KEM key")
        val (xPublic, xPrivate) = agreement.generateKeyAgreementKeyPair()
        try {
            val encapsulation = refusing("ML-KEM key") { pqc.encapsulate(theirKem) }
            try {
                return derive(call, theirX, theirKem, xPublic, encapsulation.ciphertext, xPrivate, theirX, encapsulation.sharedSecret) { key, tag ->
                    Answer(FreshKeys(VERSION, xPublic.b64(), encapsulation.ciphertext.b64(), tag.b64()), key)
                }
            } finally {
                encapsulation.sharedSecret.fill(0)
            }
        } finally {
            xPrivate.fill(0)
        }
    }

    /** Caller, with the callee's [answer] to what [mine] offered: the call's audio key. Wipes [mine]. */
    fun finish(mine: Pending, answer: FreshKeys, call: Call): ByteArray {
        try {
            val theirX = part(answer.v, answer.x, X25519_HEADER, X25519_BYTES, "X25519 key")
            val ciphertext = part(answer.v, answer.kem, NO_HEADER, ML_KEM_768_CIPHERTEXT_BYTES, "ML-KEM ciphertext")
            val theirTag = part(answer.v, answer.mac.orEmpty(), NO_HEADER, TAG_BYTES, "confirmation")
            val kemSecret = refusing("ML-KEM ciphertext") { pqc.decapsulate(ciphertext, mine.kemPrivate) }
            try {
                return derive(call, mine.xPublic, mine.kemPublic, theirX, ciphertext, mine.xPrivate, theirX, kemSecret) { key, tag ->
                    // ML-KEM doesn't say when a ciphertext is wrong, it gives another secret: without
                    // this the call would connect and stay silent.
                    if (!MessageDigest.isEqual(tag, theirTag)) {
                        key.fill(0)
                        throw SecurityException("Fresh call keys refused: the other side has another key")
                    }
                    key
                }
            } finally {
                kemSecret.fill(0)
            }
        } finally {
            mine.wipe()
        }
    }

    private fun <T> derive(
        call: Call,
        callerX: ByteArray,
        callerKem: ByteArray,
        calleeX: ByteArray,
        ciphertext: ByteArray,
        myPrivate: ByteArray,
        theirX: ByteArray,
        kemSecret: ByteArray,
        done: (key: ByteArray, tag: ByteArray) -> T,
    ): T {
        val xSecret = refusing("X25519 key") { agreement.agree(myPrivate, theirX) }
        var ikm = ByteArray(0)
        var secret = ByteArray(0)
        var confirm = ByteArray(0)
        try {
            if (xSecret.all { it == 0.toByte() }) throw SecurityException("Fresh call keys refused: X25519 key without effect")
            val md = MessageDigest.getInstance("SHA-256")
            for (part in listOf(
                DOMAIN, call.callId.toByteArray(Charsets.UTF_8), call.callerFingerprint, call.calleeFingerprint,
                callerX, callerKem, calleeX, ciphertext,
            )) md.update(lengthPrefixed(part))
            val transcript = md.digest()
            ikm = joined(call.mediaKey, xSecret, kemSecret)
            secret = shake256Kdf(ikm, salt = transcript, info = DOMAIN, length = 64)
            confirm = secret.copyOfRange(32, 64)
            val tag = shake256Kdf(confirm, salt = transcript, info = CONFIRM, length = TAG_BYTES)
            return done(secret.copyOfRange(0, 32), tag)
        } finally {
            for (array in listOf(xSecret, ikm, secret, confirm)) array.fill(0)
        }
    }

    /** [parts], each after its length, in one array: no copy of a secret is left behind. */
    private fun joined(vararg parts: ByteArray): ByteArray {
        val out = java.nio.ByteBuffer.allocate(parts.sumOf { 4 + it.size })
        for (part in parts) out.putInt(part.size).put(part)
        return out.array()
    }

    private fun part(version: Int, text: String, header: ByteArray, size: Int, what: String): ByteArray {
        if (version != VERSION) throw SecurityException("Fresh call keys refused: unknown version $version")
        val bytes = try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            throw SecurityException("Fresh call keys refused: unreadable $what")
        }
        if (bytes.size != header.size + size || !header.indices.all { bytes[it] == header[it] }) {
            throw SecurityException("Fresh call keys refused: wrong $what")
        }
        return bytes
    }

    private inline fun <T> refusing(what: String, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw SecurityException("Fresh call keys refused: $what doesn't work", e)
    }

    companion object {
        const val VERSION = 1
        private val DOMAIN = "Sotto-call-fresh-v1".toByteArray(Charsets.UTF_8)
        private val CONFIRM = "callee-confirm".toByteArray(Charsets.UTF_8)
        private const val TAG_BYTES = 32
        private const val X25519_BYTES = 32
        private const val ML_KEM_768_KEY_BYTES = 1184
        private const val ML_KEM_768_CIPHERTEXT_BYTES = 1088
        private val NO_HEADER = ByteArray(0)

        /** X.509 of an X25519 and of an ML-KEM-768 public key: this, then the key itself. */
        private val X25519_HEADER = unhex("302a300506032b656e032100")
        private val ML_KEM_768_HEADER = unhex("308204b2300b0609608648016503040402038204a100")

        private fun unhex(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        private fun ByteArray.b64(): String = Base64.getEncoder().encodeToString(this)
    }
}
