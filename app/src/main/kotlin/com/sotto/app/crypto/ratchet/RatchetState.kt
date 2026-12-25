package com.sotto.app.crypto.ratchet

/**
 * The mutable state of a Double Ratchet session between two peers.
 *
 * This state evolves with each sent/received message:
 * - Sending a message advances the sending chain (symmetric ratchet).
 * - Receiving a message with a new DH ratchet key triggers a DH ratchet step,
 *   creating new sending and receiving chains (providing forward secrecy).
 *
 * Security note: This state contains sensitive key material.
 * It must be stored encrypted and cleared from memory when no longer needed.
 */
data class RatchetState(
    /** Our current DH ratchet keypair (public + private, X25519). */
    var dhKeyPair: DhKeyPair,
    /** The remote party's current DH ratchet public key. Null before first message received. */
    var remoteDhPublicKey: ByteArray?,
    /** Root key — used to derive new chain keys during DH ratchet steps. */
    var rootKey: ByteArray,
    /** Current sending chain key. */
    var sendingChainKey: ChainKey?,
    /** Current receiving chain key. */
    var receivingChainKey: ChainKey?,
    /** Number of messages sent in the previous sending chain (for header). */
    var previousSendingChainLength: Int = 0,
    /** Skipped message keys we haven't used yet (for out-of-order delivery).
     *  Key: (ratchetPublicKey hex, messageNumber) → message key bytes. */
    val skippedMessageKeys: MutableMap<Pair<String, Int>, ByteArray> = mutableMapOf(),
    /** Timestamps (epoch millis) for each skipped key, for expiration. */
    val skippedKeyTimestamps: MutableMap<Pair<String, Int>, Long> = mutableMapOf(),
    /** Remote ratchet keys (hex) of chains we have already moved past. A message
     *  on one of these chains without a skipped key is a replay / duplicate. */
    val previousRemoteKeys: MutableList<String> = mutableListOf(),
    /** KEM ciphertext the initiator keeps attaching until the session is confirmed. */
    var pendingKemCiphertext: ByteArray? = null,
    /** Whether PQC secret has been mixed into this session's root key. */
    var pqcEstablished: Boolean = false,
    /** Random identifier of this session (base64), chosen by the initiator. */
    var sessionTag: String = "",
    /** True if we created this session (we are "Alice"). */
    var isInitiator: Boolean = false,
    /** Initiator only: true once the responder has replied. Until then every
     *  outgoing message carries the [SessionInit] data. */
    var confirmed: Boolean = false,
    /** Initiator only, until confirmed: the peer's prekeys this session started from. */
    var prekeyId: String? = null,
    /** Initiator only, until confirmed: our one-time public key, sent with [prekeyId]. */
    var pendingEphemeralKey: ByteArray? = null,
    /** Initiator only: when the peer's prekeys were last looked up for this session (epoch ms). */
    var prekeysCheckedAt: Long = 0,
    /**
     * The post-quantum ratchet's state ([startPostQuantum]). Null: this session goes on without, as it
     * began before Sotto had it or the other phone doesn't.
     */
    var pq: ByteArray? = null,
    /** The session began with post-quantum keys: a message of it without them is refused, and never sent. */
    var pqRequired: Boolean = false,
    /** The peer began it without our prekeys or the post-quantum ratchet: read, but never answered in. */
    var readOnly: Boolean = false,
    /** We began it without the peer's prekeys (up to 0.9.1), and they answered in it. */
    var weakStart: Boolean = false,
    /** States of the post-quantum ratchet kept for messages that are missing, oldest first. */
    val setAside: MutableList<SetAside> = mutableListOf(),
    /** Missing messages (as in [skippedMessageKeys]) whose keys are gone, oldest first. */
    val lost: MutableList<Pair<String, Int>> = mutableListOf(),
) {
    /** The key of a missing message goes, and the state set aside for it with the last one. */
    fun forget(message: Pair<String, Int>) {
        skippedMessageKeys.remove(message)?.fill(0)
        skippedKeyTimestamps.remove(message)
        setAside.removeAll { aside ->
            aside.missing.remove(message)
            aside.missing.isEmpty().also { if (it) aside.state.fill(0) }
        }
    }

    /** Gives up on missing messages: should one still come, it can't be opened. */
    fun lose(messages: Collection<Pair<String, Int>>) {
        for (message in messages.toList()) {
            forget(message)
            lost.add(message)
        }
        while (lost.size > MAX_LOST) lost.removeAt(0)
    }

    /** Gives up on messages missing for longer than [SKIPPED_KEY_TTL_MS]. True if there were any. */
    fun loseExpired(now: Long): Boolean {
        // Not those from the future: a phone may start with its clock years back until it has the
        // time from the network, and must not lose them all to that.
        val expired = skippedKeyTimestamps.filter { now - it.value > SKIPPED_KEY_TTL_MS }.keys
        lose(expired)
        return expired.isNotEmpty()
    }

    /** Independent copy (all key material duplicated) for transactional decryption. */
    fun deepCopy(): RatchetState = RatchetState(
        dhKeyPair = DhKeyPair(dhKeyPair.publicKey.copyOf(), dhKeyPair.privateKey.copyOf()),
        remoteDhPublicKey = remoteDhPublicKey?.copyOf(),
        rootKey = rootKey.copyOf(),
        sendingChainKey = sendingChainKey?.let { ChainKey(it.key.copyOf(), it.index) },
        receivingChainKey = receivingChainKey?.let { ChainKey(it.key.copyOf(), it.index) },
        previousSendingChainLength = previousSendingChainLength,
        skippedMessageKeys = skippedMessageKeys.mapValuesTo(mutableMapOf()) { it.value.copyOf() },
        skippedKeyTimestamps = skippedKeyTimestamps.toMutableMap(),
        previousRemoteKeys = previousRemoteKeys.toMutableList(),
        pendingKemCiphertext = pendingKemCiphertext?.copyOf(),
        pqcEstablished = pqcEstablished,
        sessionTag = sessionTag,
        isInitiator = isInitiator,
        confirmed = confirmed,
        prekeyId = prekeyId,
        pendingEphemeralKey = pendingEphemeralKey?.copyOf(),
        prekeysCheckedAt = prekeysCheckedAt,
        pq = pq?.copyOf(),
        pqRequired = pqRequired,
        readOnly = readOnly,
        weakStart = weakStart,
        setAside = setAside.mapTo(mutableListOf()) { SetAside(it.state.copyOf(), it.missing.toMutableSet()) },
        lost = lost.toMutableList(),
    )

    /** Best-effort zeroization of all secret material in this state. */
    fun wipe() {
        dhKeyPair.privateKey.fill(0)
        rootKey.fill(0)
        sendingChainKey?.key?.fill(0)
        receivingChainKey?.key?.fill(0)
        skippedMessageKeys.values.forEach { it.fill(0) }
        pq?.fill(0)
        setAside.forEach { it.state.fill(0) }
    }

    companion object {
        /** Maximum number of skipped message keys to store per chain.
         *  Limits memory from a malicious peer claiming high message numbers,
         *  while tolerating legitimate reorder storms on flaky networks. */
        const val MAX_SKIP = 256
        /** Skipped message keys older than this are purged (7 days). */
        const val SKIPPED_KEY_TTL_MS = 7L * 24 * 60 * 60 * 1000
        /** How many past remote ratchet keys to remember for duplicate detection. */
        const val MAX_PREVIOUS_REMOTE_KEYS = 32
        /** How many messages whose keys are gone to remember, to tell them from repeated ones. */
        const val MAX_LOST = 512
    }
}

/**
 * The post-quantum ratchet as it was just before a message that showed others were [missing]. It
 * forgets old keys sooner than messages may come late, so those are opened with this. It stays as it
 * is while one of them is missing: each opens with it whether or not the others came.
 */
class SetAside(val state: ByteArray, val missing: MutableSet<Pair<String, Int>>)

data class DhKeyPair(
    val publicKey: ByteArray,
    val privateKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DhKeyPair) return false
        return publicKey.contentEquals(other.publicKey) &&
            privateKey.contentEquals(other.privateKey)
    }

    override fun hashCode(): Int = publicKey.contentHashCode() * 31 + privateKey.contentHashCode()
}
