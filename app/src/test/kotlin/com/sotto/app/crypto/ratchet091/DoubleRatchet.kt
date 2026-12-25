package com.sotto.app.crypto.ratchet091

import com.sotto.app.crypto.aesGcmOpen
import com.sotto.app.crypto.aesGcmSeal
import java.util.Base64
import com.sotto.app.crypto.ClassicalKeyAgreement
import com.sotto.app.crypto.hkdfSha256
import com.sotto.app.domain.repository.DuplicateMessageException
import com.sotto.app.domain.repository.LostMessageException
import com.sotto.spqr.Spqr
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom

/**
 * Double Ratchet implementation following the Signal specification.
 *
 * Provides:
 * - **Forward secrecy**: Compromising current keys does not reveal past messages.
 * - **Break-in recovery**: After a DH ratchet step, new messages are secure even
 *   if previous session state was compromised.
 * - **Out-of-order tolerance**: Skipped message keys are cached (up to [RatchetState.MAX_SKIP]).
 *
 * The ratchet combines:
 * 1. A **DH ratchet** (X25519): new ephemeral keys on each turn of the conversation.
 * 2. A **symmetric ratchet** (HMAC-SHA256 chain): per-message key derivation within a turn.
 *
 * Each message is encrypted with AES-256-GCM using a unique message key derived from the chain. In
 * a session that has the post-quantum ratchet ([RatchetState.pq]), its keys are mixed into that one
 * (docs/post-quantum-ratchet.md).
 *
 * Reference: https://signal.org/docs/specifications/doubleratchet/
 */
class DoubleRatchet(
    private val classicalKeyAgreement: ClassicalKeyAgreement,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val secureRandom = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Initialize a ratchet session as the initiator (Alice).
     *
     * Called after X3DH or initial key agreement. Alice knows Bob's ratchet public key
     * from his key bundle.
     */
    fun initAlice(
        sharedSecret: ByteArray,
        bobRatchetPublicKey: ByteArray,
    ): RatchetState {
        val aliceKeyPair = generateDhKeyPair()
        val dhOutput = classicalKeyAgreement.agree(aliceKeyPair.privateKey, bobRatchetPublicKey)

        val (rootKey, sendingChainKey) = kdfRootKey(sharedSecret, dhOutput)
        dhOutput.fill(0)

        return RatchetState(
            dhKeyPair = aliceKeyPair,
            remoteDhPublicKey = bobRatchetPublicKey,
            rootKey = rootKey,
            sendingChainKey = ChainKey(sendingChainKey, 0),
            receivingChainKey = null,
        )
    }

    /**
     * Initialize a ratchet session as the responder (Bob).
     *
     * Bob uses his pre-existing ratchet keypair. He won't have a sending chain
     * until he receives Alice's first message and performs a DH ratchet.
     */
    fun initBob(
        sharedSecret: ByteArray,
        bobKeyPair: DhKeyPair,
    ): RatchetState {
        return RatchetState(
            dhKeyPair = bobKeyPair,
            remoteDhPublicKey = null,
            rootKey = sharedSecret,
            sendingChainKey = null,
            receivingChainKey = null,
        )
    }

    /** Canonical header encoding; used both on the wire and as AEAD associated data. */
    fun headerBytes(header: RatchetHeader): ByteArray =
        json.encodeToString(header).toByteArray(Charsets.UTF_8)

    /**
     * Encrypt a plaintext message, advancing the sending chain.
     *
     * Returns the ratchet header (which must be sent alongside the ciphertext,
     * encoded with [headerBytes]) and the ciphertext. [init] is embedded in the
     * header and therefore authenticated, and so is [move].
     */
    fun encrypt(
        state: RatchetState,
        plaintext: ByteArray,
        init: SessionInit? = null,
        move: SessionOffer? = null,
    ): Pair<RatchetHeader, ByteArray> {
        val chainKey = state.sendingChainKey
            ?: throw IllegalStateException("No sending chain — session not fully initialized")

        // First, as it may refuse: nothing has changed then.
        val pq = state.pq?.let { Spqr.send(it, state.pqRequired, PQ_PIECES) }
        val messageKey = mixMessageKey(chainKey.messageKey(), pq?.keys ?: emptyArray())
        val nextChain = chainKey.next()

        val header = RatchetHeader(
            publicKey = Base64.getEncoder().encodeToString(state.dhKeyPair.publicKey),
            previousChainLength = state.previousSendingChainLength,
            messageNumber = chainKey.index,
            init = init,
            pq = pq?.let { encodePieces(it.pieces) },
            pqv = if (pq == null) PQ_VERSION else null,
            move = move,
        )

        // Include header as AAD to prevent tampering (per Signal spec)
        val ciphertext = aesGcmEncrypt(messageKey, plaintext, headerBytes(header))

        // Advance the sending chain; the old chain key and the message key go (forward secrecy)
        state.sendingChainKey = nextChain
        chainKey.key.fill(0)
        messageKey.fill(0)
        if (pq != null) {
            state.pq?.fill(0)
            state.pq = pq.state
        }

        return header to ciphertext
    }

    /**
     * Decrypt a received message, performing DH ratchet steps as needed.
     *
     * [aad] must be the exact header bytes received on the wire; when null the
     * header is re-encoded (only appropriate for in-process callers such as tests).
     *
     * This mutates [state] even when it throws (e.g. a DH step is performed before
     * the AEAD tag is checked). Callers that must survive bad input should operate
     * on a [RatchetState.deepCopy] and commit it only on success.
     *
     * @throws DuplicateMessageException if the message key was already consumed
     *   (replay or duplicate delivery).
     * @throws LostMessageException if the keys of this message are gone: it came too late.
     */
    fun decrypt(
        state: RatchetState,
        header: RatchetHeader,
        ciphertext: ByteArray,
        aad: ByteArray? = null,
    ): ByteArray {
        val headerAad = aad ?: headerBytes(header)
        val senderPublicKey = try {
            Base64.getDecoder().decode(header.publicKey)
        } catch (e: IllegalArgumentException) {
            throw SecurityException("Invalid Base64 in ratchet header public key", e)
        }
        val senderKeyHex = senderPublicKey.toHex()

        // Check if this message key was previously skipped
        val skippedMapKey = senderKeyHex to header.messageNumber
        val skippedKey = state.skippedMessageKeys[skippedMapKey]
        if (skippedKey != null) {
            val pqKeys = if (state.pq == null) emptyArray() else {
                // The ratchet as it was before the gap; as it is now it may have forgotten this message's keys.
                val aside = state.setAside.firstOrNull { skippedMapKey in it.missing }
                    ?: throw SecurityException("No post-quantum state for a missing message")
                val pq = Spqr.receive(aside.state, state.pqRequired, header.pieces())
                pq.state.fill(0)
                pq.keys
            }
            val messageKey = mixMessageKey(skippedKey.copyOf(), pqKeys)
            val plaintext = try {
                aesGcmDecrypt(messageKey, ciphertext, headerAad)
            } finally {
                messageKey.fill(0)
            }
            // Only consume the skipped key once the message authenticated
            state.forget(skippedMapKey)
            return plaintext
        }
        if (skippedMapKey in state.lost) throw LostMessageException("The message came after its keys were deleted")

        val remote = state.remoteDhPublicKey
        val isCurrentChain = remote != null && senderPublicKey.contentEquals(remote)

        // Duplicate / replay detection: a message on the current receiving chain
        // behind the chain index, or on a chain we already ratcheted past, whose
        // key is not in the skipped set, was already consumed.
        if (isCurrentChain) {
            val recv = state.receivingChainKey
            if (recv != null && header.messageNumber < recv.index) {
                throw DuplicateMessageException("Message key already consumed")
            }
        } else if (senderKeyHex in state.previousRemoteKeys) {
            throw DuplicateMessageException("Message from an already-consumed ratchet chain")
        }

        // The messages this one shows are missing
        val missing = mutableSetOf<Pair<String, Int>>()

        // If the sender's DH key is new, perform a DH ratchet step
        if (!isCurrentChain) {
            // Skip any remaining messages in the current receiving chain
            if (state.receivingChainKey != null) {
                missing += skipMessageKeys(state, header.previousChainLength)
            }

            // DH ratchet step
            dhRatchetStep(state, senderPublicKey)
        }

        // Skip messages in the new receiving chain up to this message number
        missing += skipMessageKeys(state, header.messageNumber)

        // Derive and consume the message key
        val chainKey = state.receivingChainKey
            ?: throw IllegalStateException("No receiving chain after ratchet step")

        val messageKey = mixMessageKey(chainKey.messageKey(), receivePostQuantum(state, header, missing))
        state.receivingChainKey = chainKey.next()
        chainKey.key.fill(0)

        // Include header as AAD to verify integrity (per Signal spec)
        val plaintext = aesGcmDecrypt(messageKey, ciphertext, headerAad)
        messageKey.fill(0)
        return plaintext
    }

    /**
     * Moves the post-quantum ratchet on with a message's pieces and returns its keys (none: nothing
     * is mixed in). Sets the state from before aside if messages are [missing].
     */
    private fun receivePostQuantum(
        state: RatchetState,
        header: RatchetHeader,
        missing: MutableSet<Pair<String, Int>>,
    ): Array<ByteArray> {
        // Without it, pieces mean nothing: they come if this phone got the ratchet with an update
        // while the other was still waiting for the first answer.
        val before = state.pq ?: return emptyArray()
        val received = Spqr.receive(before, state.pqRequired, header.pieces())
        if (Spqr.status(received.state) == Spqr.OFF) {
            // The other phone doesn't have it: this session goes on without.
            received.state.fill(0)
            before.fill(0)
            state.pq = null
            return received.keys
        }
        state.pq = received.state
        // Keys before the first answer: the other phone began the session with them.
        if (header.init != null && received.keys.isNotEmpty()) state.pqRequired = true
        if (missing.isEmpty()) before.fill(0) else state.setAside.add(SetAside(before, missing))
        return received.keys
    }

    private fun dhRatchetStep(state: RatchetState, newRemotePublicKey: ByteArray) {
        state.previousSendingChainLength = state.sendingChainKey?.index ?: 0
        state.remoteDhPublicKey?.let { old ->
            state.previousRemoteKeys.add(old.toHex())
            while (state.previousRemoteKeys.size > RatchetState.MAX_PREVIOUS_REMOTE_KEYS) {
                state.previousRemoteKeys.removeAt(0)
            }
        }
        state.remoteDhPublicKey = newRemotePublicKey

        // The chains of the turn that just ended are done with: their keys go (forward secrecy).
        // Messages still missing from the receiving one have their keys in skippedMessageKeys.
        state.receivingChainKey?.key?.fill(0)
        state.sendingChainKey?.key?.fill(0)

        // Derive new receiving chain
        val dhReceive = classicalKeyAgreement.agree(state.dhKeyPair.privateKey, newRemotePublicKey)
        val oldRootKey = state.rootKey
        val (rootKey1, receivingChainKey) = kdfRootKey(oldRootKey, dhReceive)
        oldRootKey.fill(0)
        dhReceive.fill(0)
        state.rootKey = rootKey1
        state.receivingChainKey = ChainKey(receivingChainKey, 0)

        // Zeroize old DH private key before replacing
        val oldPrivateKey = state.dhKeyPair.privateKey
        state.dhKeyPair = generateDhKeyPair()
        oldPrivateKey.fill(0)

        val dhSend = classicalKeyAgreement.agree(state.dhKeyPair.privateKey, newRemotePublicKey)
        val oldRootKey2 = state.rootKey
        val (rootKey2, sendingChainKey) = kdfRootKey(oldRootKey2, dhSend)
        oldRootKey2.fill(0)
        dhSend.fill(0)
        state.rootKey = rootKey2
        state.sendingChainKey = ChainKey(sendingChainKey, 0)
    }

    /** Keeps the keys of the messages before [until] that haven't come, and returns which those are. */
    private fun skipMessageKeys(state: RatchetState, until: Int): Set<Pair<String, Int>> {
        val chainKey = state.receivingChainKey ?: return emptySet()
        if (until < chainKey.index || until - chainKey.index > RatchetState.MAX_SKIP) {
            throw SecurityException("Too many skipped messages (possible attack)")
        }

        // Purge expired skipped keys before adding new ones
        val time = now()
        state.loseExpired(time)

        val missing = mutableSetOf<Pair<String, Int>>()
        var current = chainKey
        while (current.index < until) {
            val remoteKeyHex = state.remoteDhPublicKey?.toHex() ?: break
            val mapKey = remoteKeyHex to current.index
            state.skippedMessageKeys[mapKey] = current.messageKey()
            state.skippedKeyTimestamps[mapKey] = time
            missing += mapKey
            val next = current.next()
            current.key.fill(0)
            current = next
        }
        state.receivingChainKey = current
        return missing
    }

    /** KDF_RK: Derive new root key and chain key from root key + DH output. */
    private fun kdfRootKey(rootKey: ByteArray, dhOutput: ByteArray): Pair<ByteArray, ByteArray> {
        val derived = hkdfSha256(
            ikm = dhOutput,
            salt = rootKey,
            info = "ChatControll-ratchet".toByteArray(),
            length = 64,
        )
        return try {
            derived.copyOfRange(0, 32) to derived.copyOfRange(32, 64)
        } finally {
            derived.fill(0)
        }
    }

    private fun generateDhKeyPair(): DhKeyPair {
        val (pub, priv) = classicalKeyAgreement.generateKeyAgreementKeyPair()
        return DhKeyPair(publicKey = pub, privateKey = priv)
    }

    /** Random 12-byte nonce, then ciphertext and tag. [aesGcmSeal] leaves no copy of [key]. */
    private fun aesGcmEncrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
        return nonce + aesGcmSeal(key, nonce, aad, plaintext)
    }

    private fun aesGcmDecrypt(key: ByteArray, nonceAndCiphertext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        // 12-byte nonce + at least 16-byte GCM tag
        require(nonceAndCiphertext.size >= 28) { "Ciphertext too short" }
        val nonce = nonceAndCiphertext.copyOfRange(0, 12)
        val ct = nonceAndCiphertext.copyOfRange(12, nonceAndCiphertext.size)
        return aesGcmOpen(key, nonce, aad, ct)
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
