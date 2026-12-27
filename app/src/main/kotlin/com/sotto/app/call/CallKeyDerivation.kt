package com.sotto.app.call

import com.sotto.app.crypto.ClassicalKeyAgreement
import com.sotto.app.crypto.KeyFingerprint
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.domain.repository.SessionKeys
import org.bouncycastle.crypto.digests.CSHAKEDigest
import org.bouncycastle.crypto.digests.XofUtils

/**
 * The media keys of a call with one peer: X25519 between the identity keys, plus ML-KEM
 * when both sides publish it (the caller encapsulates, the callee decapsulates the
 * ciphertext from the offer), combined with KMAC256 into a send and a receive chain.
 * Apart from [CallManager] so it can be tested without a call.
 */
internal class CallKeyDerivation(
    private val keyManager: KeyManager,
    private val classicalKeyAgreement: ClassicalKeyAgreement,
    private val pqcProvider: PqcProvider,
) {
    /**
     * The keys; for a caller encapsulating, the KEM ciphertext to send with the offer; and
     * whether we're the initiator (the side with the smaller identity key). The fingerprints are
     * of the two accounts' keys the call uses, for its fresh keys ([FreshCallKeys]).
     */
    class Result(
        val keys: SessionKeys,
        val outboundKemCiphertext: ByteArray?,
        val initiator: Boolean,
        val myFingerprint: ByteArray,
        val peerFingerprint: ByteArray,
    )

    /**
     * Keys for a call with [peerId], whose keys are [verified]. [inboundKem]: the KEM
     * ciphertext of the offer we got, if any. [incoming]: we are the callee.
     */
    fun derive(peerId: String, verified: VerifiedKeys, inboundKem: ByteArray?, incoming: Boolean): Result {
        val remotePubIdKey = verified.publicIdentityKey

        // Private keys are only needed for the X25519 agreement (wiped right after,
        // also if it throws).
        var myFingerprint = ByteArray(0)
        val (classicalSecret, isInitiator) = keyManager.withIdentityKeyPair { local ->
            myFingerprint = KeyFingerprint.compute(
                local.publicIdentityKey,
                local.publicSigningKey,
                keyManager.getPqcEncapsulationKey() ?: ByteArray(0),
                keyManager.getMlDsaPublicKey() ?: ByteArray(0),
            )
            classicalKeyAgreement.agree(
                privateKey = local.privateIdentityKey,
                remotePublicKey = remotePubIdKey,
            ) to
                // Deterministic initiator role: same comparison as RatchetSessionManager
                (local.publicIdentityKey.toCallHex() < remotePubIdKey.toCallHex())
        } ?: throw IllegalStateException("No local identity key pair")

        // PQC KEM handshake (initiator encapsulates, responder decapsulates). Whatever
        // happens from here on (a refused downgrade, a broken KEM key or ciphertext), the
        // secrets are wiped at the end: only the chain keys may outlive this.
        var pqcSecret = ByteArray(0)
        try {
            var outboundKemCiphertext: ByteArray? = null

            if (inboundKem != null) {
                // Responder: decapsulate the KEM ciphertext from the call_offer
                val decapsulationKey = keyManager.getPqcDecapsulationKey()
                    ?: throw IllegalStateException("Received KEM ciphertext but no local decapsulation key")
                try {
                    pqcSecret = pqcProvider.decapsulate(inboundKem, decapsulationKey)
                } finally {
                    decapsulationKey.fill(0)
                }
            } else if (incoming) {
                // Callee and the offer carried no KEM ciphertext: every call has ML-KEM, so
                // it's refused (there's no classical-only call, whoever started it).
                throw SecurityException("Call without ML-KEM refused: offer without KEM ciphertext")
            } else {
                // Caller: encapsulate against the peer's ML-KEM public key, which every account has.
                if (verified.pqcEncapsulationKey.isEmpty()) {
                    throw SecurityException("No ML-KEM key for the callee: a call needs one")
                }
                val encapsulation = pqcProvider.encapsulate(verified.pqcEncapsulationKey)
                pqcSecret = encapsulation.sharedSecret
                outboundKemCiphertext = encapsulation.ciphertext
            }

            val isPqcEstablished = pqcSecret.isNotEmpty()

            // Combine classical + PQC secrets with KMAC256 (the inputs are wiped below)
            val ikm = if (isPqcEstablished) classicalSecret + pqcSecret else classicalSecret.copyOf()

            val sharedSecret = shake256Kdf(
                ikm = ikm,
                salt = "ChatControll-v1-call-init".toByteArray(Charsets.UTF_8),
                info = "hybrid-key-establishment".toByteArray(Charsets.UTF_8),
                length = 32,
            )
            ikm.fill(0)

            // Derive bidirectional chain keys
            val chainMaterial = shake256Kdf(
                ikm = sharedSecret,
                salt = "ChatControll-v1-call-chains".toByteArray(Charsets.UTF_8),
                info = "bidirectional-chains".toByteArray(Charsets.UTF_8),
                length = 64,
            )
            sharedSecret.fill(0)

            val chainA = chainMaterial.copyOfRange(0, 32)
            val chainB = chainMaterial.copyOfRange(32, 64)
            chainMaterial.fill(0)

            return Result(
                keys = SessionKeys(
                    sendKey = if (isInitiator) chainA else chainB,
                    receiveKey = if (isInitiator) chainB else chainA,
                    sessionId = "call-$peerId",
                    pqcEstablished = isPqcEstablished,
                ),
                outboundKemCiphertext = outboundKemCiphertext,
                initiator = isInitiator,
                myFingerprint = myFingerprint,
                peerFingerprint = verified.fingerprint,
            )
        } finally {
            classicalSecret.fill(0)
            pqcSecret.fill(0)
        }
    }
}

/** A call's own key for its signals, from one direction's [sessionKey]. [info] keeps kinds of calls apart. */
internal fun callSignalKey(sessionKey: ByteArray, callId: String, info: String): ByteArray = shake256Kdf(
    ikm = sessionKey,
    salt = callId.toByteArray(Charsets.UTF_8),
    info = info.toByteArray(Charsets.UTF_8),
    length = 32,
)

/** The audio's key, the same on both sides: from both directions' keys, whichever is whose. */
internal fun callMediaKey(keys: SessionKeys, callId: String, info: String): ByteArray {
    val size = minOf(keys.sendKey.size, keys.receiveKey.size)
    require(size > 0) { "Session keys are empty — cannot derive media key" }
    val xored = ByteArray(size) { i -> (keys.sendKey[i].toInt() xor keys.receiveKey[i].toInt()).toByte() }
    try {
        return callSignalKey(xored, callId, info)
    } finally {
        xored.fill(0)
    }
}

/**
 * Key derivation with KMAC256 (NIST SP 800-185).
 *
 * KMAC256 provides built-in domain separation and input encoding,
 * eliminating the need for manual length-prefixing.
 *
 * Mapping: KMAC256(K=ikm, X=salt, S=info, L=length*8)
 *
 * Written out on Bouncy Castle's cSHAKE256 instead of its KMAC class: that one keeps copies of
 * the key that can't be wiped. Here the key goes straight into the hash's state, which the reset
 * clears. The results are the KMAC class's (CallKeyHygieneTest); older apps depend on them.
 */
internal fun shake256Kdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
    val hash = CSHAKEDigest(256, "KMAC".toByteArray(Charsets.US_ASCII), info)
    try {
        // bytepad(encode_string(K), 136) || X || right_encode(L)
        val prefix = XofUtils.leftEncode(CSHAKE256_RATE.toLong()) + XofUtils.leftEncode(ikm.size * 8L)
        hash.update(prefix, 0, prefix.size)
        hash.update(ikm, 0, ikm.size)
        val padding = ByteArray(Math.floorMod(-(prefix.size + ikm.size), CSHAKE256_RATE))
        hash.update(padding, 0, padding.size)
        hash.update(salt, 0, salt.size)
        val end = XofUtils.rightEncode(length * 8L)
        hash.update(end, 0, end.size)
        val output = ByteArray(length)
        hash.doFinal(output, 0, length)
        return output
    } finally {
        hash.reset()
    }
}

/** Bytes cSHAKE256 takes in at a time. */
private const val CSHAKE256_RATE = 136

internal fun ByteArray.toCallHex(): String = joinToString("") { "%02x".format(it) }
