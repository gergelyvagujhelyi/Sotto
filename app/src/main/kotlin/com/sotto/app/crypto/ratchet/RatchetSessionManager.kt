package com.sotto.app.crypto.ratchet

import android.util.Log
import com.sotto.app.BuildConfig
import com.sotto.app.crypto.ClassicalKeyAgreement
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.crypto.hkdfSha256
import com.sotto.app.crypto.lengthPrefixed
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.DuplicateMessageException
import com.sotto.app.domain.repository.EncryptedEnvelope
import com.sotto.app.domain.repository.KeyPair
import com.sotto.app.domain.repository.LostMessageException
import com.sotto.app.domain.repository.PeerKeys
import com.sotto.app.domain.repository.SessionInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * CryptoEngine implementation backed by the Double Ratchet protocol.
 *
 * Session establishment (initiator = whoever sends first, "Alice"):
 * 1. From Bob's prekeys (SPK, PQSPK) and a one-time key EK, docs/prekeys.md:
 *    SK = HKDF( X25519(IK_A, SPK_B) || X25519(EK_A, IK_B) || X25519(EK_A, SPK_B) || ML-KEM
 *    secret to PQSPK_B ). Without his prekeys no session is started. One begun without them, from
 *    the long-term keys, SK = HKDF( X25519(IK_A, IK_B) || ML-KEM secret ), is still read: an older
 *    app did, or the relay hid them. It's never answered in.
 * 2. Alice runs [DoubleRatchet.initAlice] with a FRESH ephemeral ratchet key against SPK_B;
 *    Bob runs [DoubleRatchet.initBob] with that key pair.
 * 3. Every Alice message carries [SessionInit] (session tag + KEM ciphertext) until
 *    Bob replies, so a lost first message does not break the session.
 * 4. From the first reply on, every turn of the conversation performs a DH ratchet
 *    step with new ephemeral keys (forward secrecy + break-in recovery).
 *
 * Beside the Double Ratchet runs a post-quantum one (docs/post-quantum-ratchet.md), whose keys our
 * sessions need from the first message. A chat from before Sotto had it goes on, and moves to a session
 * with it once the peer has prekeys: the one with the lower identity key offers it in its messages
 * ([SessionOffer]), and the other accepts by answering in it.
 *
 * Per peer we keep one *current* session (used for sending) plus a few *previous*
 * sessions that are only used to decrypt in-flight messages. If both peers start a
 * session at the same time, the one created by the peer with the lower identity key
 * wins; both sides converge on it and can still read messages from the other one.
 *
 * Decryption is transactional: it runs on a copy of the session state and the copy
 * is committed only if the message authenticates. Garbage, replays and duplicates
 * never destroy a session.
 */
@Singleton
class RatchetSessionManager @Inject constructor(
    private val classicalKeyAgreement: ClassicalKeyAgreement,
    private val pqcProvider: PqcProvider,
    private val keyManager: KeyManager,
) : CryptoEngine {

    private val records = mutableMapOf<String, SessionRecord>()
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val secureRandom = SecureRandom()

    /** The time (epoch ms); tests set their own. */
    @androidx.annotation.VisibleForTesting
    internal var now: () -> Long = System::currentTimeMillis

    private val ratchet = DoubleRatchet(classicalKeyAgreement) { now() }

    /** When [deleteExpiredKeys] last looked (epoch ms). */
    private var expiredKeysCheckedAt = 0L

    /** When [moveNeedsKeys] last said yes, by peer (epoch ms). */
    private val moveKeysAskedAt = mutableMapOf<String, Long>()

    override suspend fun generateIdentity(): KeyPair {
        val signing = classicalKeyAgreement.generateSigningKeyPair()
        val identity = classicalKeyAgreement.generateKeyAgreementKeyPair()
        return KeyPair(
            publicSigningKey = signing.first,
            privateSigningKey = signing.second,
            publicIdentityKey = identity.first,
            privateIdentityKey = identity.second,
        )
    }

    override suspend fun ensureSession(peer: PeerKeys): SessionInfo = mutex.withLock {
        val record = recordFor(peer)
        val state = sendableSession(peer, record)
        SessionInfo(state.pqcEstablished)
    }

    override suspend fun encrypt(peer: PeerKeys, plaintext: ByteArray): EncryptedEnvelope = mutex.withLock {
        val record = recordFor(peer)
        val state = sendableSession(peer, record)

        val (header, ciphertext) = ratchet.encrypt(state, plaintext, initFor(state), record.offer?.takeIf { canMove(state) })

        try {
            persist(peer.userId, record)
        } catch (e: Exception) {
            // The chain advanced in memory but could not be saved. Never fall back
            // to an older persisted state (that would reuse message keys): drop all
            // sessions so the next send starts a fresh one, but keep the seen
            // session tags, or replayed old session inits would be accepted again.
            record.all().forEach { it.wipe() }
            record.current = null
            record.previous.clear()
            try {
                persist(peer.userId, record)
            } catch (_: Exception) {
                keyManager.removeSessionState(storageKey(peer.userId))
            }
            throw e
        }

        EncryptedEnvelope(
            ciphertext = ciphertext,
            nonce = ratchet.headerBytes(header),
        )
    }

    /** What our messages in [state] carry until the peer answers, for them to build the session. */
    private fun initFor(state: RatchetState): SessionInit? = if (state.isInitiator && !state.confirmed) {
        SessionInit(
            sessionTag = state.sessionTag,
            kemCiphertext = state.pendingKemCiphertext?.let { Base64.getEncoder().encodeToString(it) },
            prekeyId = state.prekeyId,
            ephemeralKey = state.pendingEphemeralKey?.let { Base64.getEncoder().encodeToString(it) },
        )
    } else null

    override suspend fun decrypt(
        peer: PeerKeys,
        envelope: EncryptedEnvelope,
    ): ByteArray = mutex.withLock {
        val headerBytes = envelope.nonce
        val header = try {
            json.decodeFromString<RatchetHeader>(String(headerBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw SecurityException("Malformed ratchet header", e)
        }
        validateHeader(header)

        val record = recordFor(peer)
        val init = header.init

        if (init != null) {
            val known = record.findByTag(init.sessionTag)
            if (known != null) {
                if (!known.pqcEstablished) throw SecurityException("A session without ML-KEM is no longer accepted")
                return@withLock decryptInto(peer, record, known, header, envelope.ciphertext, headerBytes)
            }
            if (init.sessionTag in record.seenTags) {
                throw DuplicateMessageException("Replayed init for an expired session")
            }
            if (init.kemCiphertext == null) {
                // Every session has ML-KEM: one started without it is refused, whoever sent it.
                throw SecurityException("A session without ML-KEM is refused")
            }

            // Begun without our prekeys or the post-quantum ratchet: by an older app, before they
            // updated, or because the relay hid our prekeys. Only read: refusing it would lose the
            // message and protect nothing, but an answer in it would keep the chat on weaker keys.
            val readOnly = init.prekeyId == null || header.pq == null

            val candidate = createResponderSession(peer, init, withPq = header.pq != null)
            val plaintext = try {
                ratchet.decrypt(candidate, header, envelope.ciphertext, headerBytes)
            } catch (e: Exception) {
                candidate.wipe()
                throw e
            }

            candidate.readOnly = readOnly

            // Authenticated: adopt the new session.
            record.rememberTag(init.sessionTag)
            val current = record.current
            val weWinTie = current != null && current.isInitiator && !current.confirmed &&
                !startedWithoutPrekeys(current) && localWinsTie(peer)
            if (weWinTie || readOnly) {
                // Simultaneous initiation and our session wins: keep sending on ours,
                // keep theirs only to read what they already sent.
                record.addPrevious(candidate)
                if (readOnly) leaveForStartOver(record)
            } else {
                record.archiveCurrent()
                record.current = candidate
            }
            record.limitSetAside()
            persist(peer.userId, record)
            return@withLock plaintext
        }

        // Regular message: try current session, then previous ones.
        var duplicate: DuplicateMessageException? = null
        // Why each session failed (they can differ: wrong chain in one, a bad tag in another).
        val errors = mutableListOf<Exception>()
        // Only sessions with ML-KEM: one from before it was required no longer counts.
        for (state in record.all().filter { it.pqcEstablished }) {
            try {
                return@withLock decryptInto(peer, record, state, header, envelope.ciphertext, headerBytes)
            } catch (e: DuplicateMessageException) {
                duplicate = e
            } catch (e: LostMessageException) {
                // This session's, for sure: it knew the message was missing.
                throw e
            } catch (e: Exception) {
                errors += e
            }
        }
        if (duplicate == null) {
            val senderKeyHex = Base64.getDecoder().decode(header.publicKey).toHex()
            if (senderKeyHex in record.retiredRemoteKeys) {
                // A chain of a session we dropped after newer ones replaced it: a late
                // duplicate or a relay replaying old traffic, not a peer out of sync.
                // Must not end up as a tombstone + session reset.
                throw DuplicateMessageException("Message from a retired session")
            }
        }
        throw duplicate ?: SecurityException("No session could decrypt the message", errors.lastOrNull())
            .apply { errors.dropLast(1).forEach(::addSuppressed) }
    }

    override suspend fun resetSession(peerUserId: String) = mutex.withLock {
        val record = loadRecord(peerUserId) ?: return@withLock
        record.archiveCurrent()
        persist(peerUserId, record)
    }

    override suspend fun deleteSession(peerUserId: String) = mutex.withLock {
        val record = loadRecord(peerUserId) ?: return@withLock
        // Drop all key material but keep the seen session tags: otherwise an old
        // session-init message replayed later would be accepted as a new session.
        record.all().forEach { it.wipe() }
        record.current = null
        record.previous.clear()
        persist(peerUserId, record)
    }

    override suspend fun moveToEndorsedKeys(peerUserId: String, oldIdentityKey: ByteArray, newIdentityKey: ByteArray) = mutex.withLock {
        val record = loadRecord(peerUserId) ?: return@withLock
        // Done before, but the app was stopped before the contact had the new keys.
        if (record.remoteIdentityKey.contentEquals(newIdentityKey)) return@withLock
        val moved = SessionRecord(newIdentityKey.copyOf(), seenTags = record.seenTags)
        // In memory only once it's stored: if that fails, the next try must do it all again.
        persist(peerUserId, moved)
        records[peerUserId] = moved
        record.all().forEach { it.wipe() }
    }

    override suspend fun clearAllSessions() = mutex.withLock {
        records.values.forEach { record -> record.all().forEach { it.wipe() } }
        records.clear()
        keyManager.removeSessionStatesExcept(emptySet())
    }

    override suspend fun deleteExpiredKeys() {
        val peers = mutex.withLock {
            if (kotlin.math.abs(now() - expiredKeysCheckedAt) < EXPIRED_KEYS_CHECK_MS) return
            expiredKeysCheckedAt = now()
            storedPeers() + keyManager.legacySessionStateIds().map { it.removePrefix(STORAGE_PREFIX) }
        }
        // One at a time: messages go on in between.
        for (peerUserId in peers) mutex.withLock {
            val open = records[peerUserId]
            // Read just for this: one that nobody uses isn't kept in memory.
            // Still stored as up to 0.7.3: loading it moves it over.
            val legacy = open == null && storageKey(peerUserId) in keyManager.legacySessionStateIds()
            val record = open ?: (if (legacy) loadRecord(peerUserId) else readRecord(peerUserId)) ?: return@withLock
            val saved = runCatching {
                val lost = record.all().map { it.loseExpired(now()) }
                if (true in lost) persist(peerUserId, record)
            }.isSuccess
            if (open == null || !saved) {
                // Not saved: read again next time, with the expired keys that are still stored.
                records.remove(peerUserId)
                record.all().forEach { it.wipe() }
            }
        }
    }

    private fun storedPeers(): Set<String> =
        keyManager.sessionStateIds().filter { it.startsWith(STORAGE_PREFIX) }.mapTo(mutableSetOf()) { it.removePrefix(STORAGE_PREFIX) }

    /** The stored record of a peer, not kept in memory; null if there's none that can be read. */
    private fun readRecord(peerUserId: String): SessionRecord? = try {
        keyManager.loadSessionState(storageKey(peerUserId))?.let { stored ->
            try {
                decodeRecord(stored)
            } finally {
                stored.fill(0)
            }
        }
    } catch (_: Exception) {
        null
    }

    override suspend fun sessionInfo(peerUserId: String): SessionInfo? = mutex.withLock {
        loadRecord(peerUserId)?.current?.let { SessionInfo(it.pqcEstablished) }
    }

    override suspend fun hasSendableSession(peer: PeerKeys): Boolean = mutex.withLock {
        val record = loadRecord(peer.userId) ?: return@withLock false
        record.remoteIdentityKey.contentEquals(peer.publicIdentityKey) &&
            record.current?.let { it.sendingChainKey != null && it.pqcEstablished && !startedWithoutPrekeys(it) && !needsPrekeyCheck(it) } == true
    }

    override suspend fun moveNeedsKeys(peer: PeerKeys): Boolean = mutex.withLock {
        val record = loadRecord(peer.userId) ?: return@withLock false
        if (!offerDue(peer, record)) return@withLock false
        val last = moveKeysAskedAt[peer.userId]
        // Either way: a clock moved back must not put it off.
        if (last != null && kotlin.math.abs(now() - last) < MOVE_RETRY_MS) return@withLock false
        moveKeysAskedAt[peer.userId] = now()
        true
    }

    override suspend fun offerMove(peer: PeerKeys) = mutex.withLock {
        val record = loadRecord(peer.userId) ?: return@withLock
        // Prekeys only, which every app with the ratchet publishes.
        if (peer.prekeys == null || !offerDue(peer, record)) return@withLock
        val state = createInitiatorSession(peer)
        val (header, body) = ratchet.encrypt(state, ByteArray(0), initFor(state))
        record.rememberTag(state.sessionTag)
        record.lastMove = maxOf(now(), record.lastMove + 1)
        record.offer = SessionOffer(
            record.lastMove, String(ratchet.headerBytes(header), Charsets.UTF_8), Base64.getEncoder().encodeToString(body),
        )
        record.offerTag = state.sessionTag
        record.offeredAt = now()
        record.heardSinceOffer = false
        record.offeredTags.add(state.sessionTag)
        while (record.offeredTags.size > MAX_OFFERS_KEPT) {
            // Never answered, and they've written elsewhere since: it mustn't push out sessions they write in.
            val tag = record.offeredTags.removeAt(0)
            record.previous.firstOrNull { it.sessionTag == tag && !it.confirmed }?.let {
                record.previous.remove(it)
                it.wipe()
            }
        }
        // Kept like a replaced session: nothing is sent in it until the peer answers there. The one
        // offered before it stays too, as they may be answering in that.
        record.addPrevious(state)
        persist(peer.userId, record)
    }

    /** A session that a chat can move on from, to one with the post-quantum ratchet. */
    private fun canMove(state: RatchetState): Boolean =
        state.pq == null && state.pqcEstablished && (!state.isInitiator || state.confirmed)

    /** [peer]'s chat is to move and it's ours to offer it: they have nothing from us yet, or not lately. */
    private fun offerDue(peer: PeerKeys, record: SessionRecord): Boolean =
        record.remoteIdentityKey.contentEquals(peer.publicIdentityKey) &&
            record.current?.let(::canMove) == true &&
            // They delete an offer's prekeys at some point, and it's no use to them any more. Until they
            // write outside it, though, they may have taken it up and just not written yet.
            (record.offer == null || record.heardSinceOffer && kotlin.math.abs(now() - record.offeredAt) > OFFER_RENEW_MS) &&
            localWinsTie(peer)

    /**
     * The peer's [offer], which came in a message that opened in [from], a session without the
     * post-quantum ratchet: the chat goes on in the new one. If it can't be used (its prekeys are gone)
     * nothing changes; they offer another one later.
     */
    private fun acceptOffer(peer: PeerKeys, record: SessionRecord, from: RatchetState, offer: SessionOffer) {
        if (from.pq != null || offer.number <= record.lastMove) return
        // Not if something with the ratchet replaced that session, other than an earlier offer in it, or
        // if we began a new one ourselves. One without the ratchet may differ: up to 0.8.1 the two
        // phones could end up sending in different ones, and this brings them together.
        if (record.movedFrom != from.sessionTag && record.current?.let(::canMove) != true) return
        if (localWinsTie(peer)) return
        var state: RatchetState? = null
        try {
            val headerBytes = offer.header.toByteArray(Charsets.UTF_8)
            val header = json.decodeFromString<RatchetHeader>(offer.header)
            validateHeader(header)
            val init = header.init
            if (init?.prekeyId == null || header.pq == null || init.sessionTag in record.seenTags) return
            state = createResponderSession(peer, init, withPq = true)
            ratchet.decrypt(state, header, Base64.getDecoder().decode(offer.body), headerBytes).fill(0)
            record.rememberTag(init.sessionTag)
        } catch (e: Exception) {
            state?.wipe()
            com.sotto.app.util.Diag.i("RatchetSession", "A chat's move to a new session could not be taken up")
            return
        }
        record.lastMove = offer.number
        record.makeCurrent(state)
        record.movedFrom = from.sessionTag
        // The peer writes in that one until they hear from us.
        record.keepLongest(from)
    }

    override suspend fun sign(data: ByteArray): ByteArray = keyManager.sign(data)

    override suspend fun verify(
        data: ByteArray,
        signature: ByteArray,
        publicSigningKey: ByteArray,
    ): Boolean = classicalKeyAgreement.verify(data, signature, publicSigningKey)

    // ── Session construction ─────────────────────────────────────────

    /**
     * Current session if it can send and has ML-KEM, otherwise a newly created initiator session
     * (always with ML-KEM). One the peer hasn't answered for [PREKEY_CHECK_MS] is replaced if
     * [peer], just looked up, has other prekeys than it began with.
     */
    private fun sendableSession(peer: PeerKeys, record: SessionRecord): RatchetState {
        record.current?.takeIf { it.sendingChainKey != null && it.pqcEstablished && !startedWithoutPrekeys(it) }?.let { state ->
            // Without the ML-KEM key [peer] wasn't looked up (hasSendableSession said it needn't be).
            if (!needsPrekeyCheck(state) || peer.pqcEncapsulationKey.isEmpty()) return state
            if (peer.prekeys == null || peer.prekeys.id == state.prekeyId) {
                state.prekeysCheckedAt = now()
                return state
            }
        }
        val state = createInitiatorSession(peer)
        record.archiveCurrent()
        record.current = state
        record.rememberTag(state.sessionTag)
        persist(peer.userId, record)
        return state
    }

    /** One of ours from the long-term keys only, by an earlier version, and not answered: replaced before the next message. */
    private fun startedWithoutPrekeys(state: RatchetState): Boolean =
        state.isInitiator && !state.confirmed && state.prekeyId == null

    private fun needsPrekeyCheck(state: RatchetState): Boolean =
        // Either way: a clock moved back must not put the check off.
        state.isInitiator && !state.confirmed && kotlin.math.abs(now() - state.prekeysCheckedAt) > PREKEY_CHECK_MS

    private fun createInitiatorSession(peer: PeerKeys): RatchetState = keyManager.withIdentityKeyPair { local ->
        // Every session has ML-KEM: no peer key, no session (there is no classical-only one).
        if (peer.pqcEncapsulationKey.isEmpty()) {
            throw SecurityException("No ML-KEM key for ${peer.userId.take(8)}: a session needs one")
        }
        // None: their app is older than 0.9.0, or the relay hides them. Never from the long-term keys instead.
        val prekeys = peer.prekeys ?: throw com.sotto.app.domain.repository.PrekeysMissingException(peer.userId)
        val enc = pqcProvider.encapsulate(prekeys.mlkemKey)
        val kemSecret = enc.sharedSecret
        val kemCiphertext: ByteArray? = enc.ciphertext
        val pqc = kemSecret.isNotEmpty()

        val (ephemeralPublic, ephemeralPrivate) = classicalKeyAgreement.generateKeyAgreementKeyPair()
        val sk = try {
            derivePrekeySecret(
                agreements = listOf(
                    classicalKeyAgreement.agree(local.privateIdentityKey, prekeys.x25519Key),
                    classicalKeyAgreement.agree(ephemeralPrivate, peer.publicIdentityKey),
                    classicalKeyAgreement.agree(ephemeralPrivate, prekeys.x25519Key),
                ),
                kemSecret = kemSecret,
                publicParts = listOf(
                    local.publicIdentityKey, peer.publicIdentityKey, ephemeralPublic,
                    prekeys.x25519Key, prekeys.mlkemKey, prekeys.id.toByteArray(Charsets.UTF_8), enc.ciphertext,
                ),
            )
        } finally {
            ephemeralPrivate.fill(0)
        }

        val pq: ByteArray
        val state = try {
            pq = startPostQuantum(sk, initiator = true, known = true)
            ratchet.initAlice(sk, prekeys.x25519Key.copyOf())
        } finally {
            sk.fill(0)
        }
        state.pq = pq
        state.pqRequired = true
        state.prekeyId = prekeys.id
        state.pendingEphemeralKey = ephemeralPublic
        state.prekeysCheckedAt = now()
        state.sessionTag = newSessionTag()
        state.isInitiator = true
        state.confirmed = false
        state.pendingKemCiphertext = kemCiphertext
        state.pqcEstablished = pqc
        state
    } ?: throw IllegalStateException("No local identity")

    private fun createResponderSession(peer: PeerKeys, init: SessionInit, withPq: Boolean): RatchetState = keyManager.withIdentityKeyPair { local ->
        val kemCt = init.kemCiphertext ?: throw SecurityException("A session without ML-KEM is refused")
        val ct = try {
            Base64.getDecoder().decode(kemCt)
        } catch (e: IllegalArgumentException) {
            throw SecurityException("Invalid KEM ciphertext encoding", e)
        }
        if (init.noPrekeys == true && keyManager.getPrekeySets().any { it.published }) {
            com.sotto.app.util.Diag.i("RatchetSession", "A chat started without our prekeys: made before we had any, or the relay hid them")
        }
        if (init.prekeyId != null) return@withIdentityKeyPair responderFromPrekeys(peer, init, init.prekeyId, ct, local, withPq)
        val dk = keyManager.getPqcDecapsulationKey()
            ?: throw IllegalStateException("Received KEM ciphertext but no local decapsulation key")
        val kemSecret = try {
            pqcProvider.decapsulate(ct, dk)
        } finally {
            dk.fill(0)
        }
        val pqc = kemSecret.isNotEmpty()

        val sk = deriveSessionSecret(
            localPrivateIdentityKey = local.privateIdentityKey,
            remotePublicIdentityKey = peer.publicIdentityKey,
            kemSecret = kemSecret,
            initiatorIdentityKey = peer.publicIdentityKey,
            responderIdentityKey = local.publicIdentityKey,
        )

        // Bob's initial ratchet key pair is his identity key pair (like a signed
        // prekey in X3DH). It is replaced by a fresh ephemeral on the first DH step.
        // initBob keeps the array as its root key, so hand it a copy before wiping sk.
        val state = startAsResponder(sk, DhKeyPair(local.publicIdentityKey.copyOf(), local.privateIdentityKey.copyOf()), withPq)
        state.sessionTag = init.sessionTag
        state.isInitiator = false
        state.confirmed = true
        state.pqcEstablished = pqc
        state
    } ?: throw IllegalStateException("No local identity")

    /** Both ratchets of a session the peer began. Wipes [sk]; the session keeps [ownKeys]. */
    private fun startAsResponder(sk: ByteArray, ownKeys: DhKeyPair, withPq: Boolean): RatchetState = try {
        val pq = startPostQuantum(sk, initiator = false, known = withPq)
        ratchet.initBob(sk.copyOf(), ownKeys).also { it.pq = pq }
    } finally {
        sk.fill(0)
    }

    /** The responder's side of a session started from our prekeys [prekeyId]. */
    private fun responderFromPrekeys(
        peer: PeerKeys,
        init: SessionInit,
        prekeyId: String,
        kemCiphertext: ByteArray,
        local: KeyPair,
        withPq: Boolean,
    ): RatchetState {
        val ephemeral = try {
            Base64.getDecoder().decode(init.ephemeralKey ?: throw SecurityException("Prekey session without its one-time key"))
        } catch (e: IllegalArgumentException) {
            throw SecurityException("Invalid one-time key encoding", e)
        }
        val own = keyManager.loadPrekeySecrets(prekeyId)
            ?: throw SecurityException("Session started from prekeys we no longer have")
        try {
            val sk = derivePrekeySecret(
                agreements = listOf(
                    classicalKeyAgreement.agree(own.x25519Private, peer.publicIdentityKey),
                    classicalKeyAgreement.agree(local.privateIdentityKey, ephemeral),
                    classicalKeyAgreement.agree(own.x25519Private, ephemeral),
                ),
                kemSecret = pqcProvider.decapsulate(kemCiphertext, own.mlkemPrivate),
                publicParts = listOf(
                    peer.publicIdentityKey, local.publicIdentityKey, ephemeral,
                    own.x25519Public, own.mlkemPublic, prekeyId.toByteArray(Charsets.UTF_8), kemCiphertext,
                ),
            )
            // initBob keeps the arrays it's given: copies, as everything here is wiped.
            val state = startAsResponder(sk, DhKeyPair(own.x25519Public.copyOf(), own.x25519Private.copyOf()), withPq)
            state.sessionTag = init.sessionTag
            state.isInitiator = false
            state.confirmed = true
            state.pqcEstablished = true
            return state
        } finally {
            own.wipe()
        }
    }

    /** SK of a session started from prekeys (docs/prekeys.md). Wipes [agreements] and [kemSecret]. */
    private fun derivePrekeySecret(
        agreements: List<ByteArray>,
        kemSecret: ByteArray,
        publicParts: List<ByteArray>,
    ): ByteArray {
        val secrets = agreements + kemSecret
        val ikm = ByteArray(secrets.sumOf { it.size })
        try {
            check(kemSecret.isNotEmpty()) { "No ML-KEM secret" }
            var at = 0
            for (secret in secrets) {
                secret.copyInto(ikm, at)
                at += secret.size
            }
            return hkdfSha256(
                ikm = ikm,
                salt = "Sotto-v3-session".toByteArray(Charsets.UTF_8),
                info = publicParts.fold("prekey-establishment".toByteArray(Charsets.UTF_8)) { all, part ->
                    all + lengthPrefixed(part)
                },
                length = 32,
            )
        } finally {
            ikm.fill(0)
            secrets.forEach { it.fill(0) }
        }
    }

    private fun deriveSessionSecret(
        localPrivateIdentityKey: ByteArray,
        remotePublicIdentityKey: ByteArray,
        kemSecret: ByteArray,
        initiatorIdentityKey: ByteArray,
        responderIdentityKey: ByteArray,
    ): ByteArray {
        val classical = classicalKeyAgreement.agree(localPrivateIdentityKey, remotePublicIdentityKey)
        val ikm = classical + kemSecret
        classical.fill(0)
        kemSecret.fill(0)
        val sk = hkdfSha256(
            ikm = ikm,
            salt = "ChatControll-v2-session".toByteArray(Charsets.UTF_8),
            info = "hybrid-key-establishment".toByteArray(Charsets.UTF_8) +
                lengthPrefixed(initiatorIdentityKey) + lengthPrefixed(responderIdentityKey),
            length = 32,
        )
        ikm.fill(0)
        return sk
    }

    /**
     * The peer writes in a session they began that we only read. They may have lost the older one we
     * send in, so we stop sending there: the next message starts one from their prekeys, or says that
     * they need to update. If theirs was only late, they write in the older one again, and it goes on.
     */
    private fun leaveForStartOver(record: SessionRecord) {
        val left = record.current?.takeIf(::canMove) ?: return
        record.archiveCurrent()
        record.leftTag = left.sessionTag
    }

    /** Our last chain with messages is this one or, if they answered since, the one before. */
    private fun hasSentIn(state: RatchetState): Boolean =
        (state.sendingChainKey?.index ?: 0) > 0 || state.previousSendingChainLength > 0

    /** Decrypt within [target] transactionally; commit the updated copy on success. */
    private fun decryptInto(
        peer: PeerKeys,
        record: SessionRecord,
        target: RatchetState,
        header: RatchetHeader,
        ciphertext: ByteArray,
        headerBytes: ByteArray,
    ): ByteArray {
        // Sent before others we have: says nothing about where they write now.
        val late = (Base64.getDecoder().decode(header.publicKey).toHex() to header.messageNumber) in target.skippedMessageKeys
        val working = target.deepCopy()
        val plaintext = try {
            ratchet.decrypt(working, header, ciphertext, headerBytes)
        } catch (e: Exception) {
            working.wipe()
            throw e
        }
        // Their first answer in one we began without their prekeys (up to 0.9.1).
        var answeredWithoutPrekeys = false
        if (working.isInitiator && !working.confirmed && header.init == null) {
            // Only the responder sends non-init messages in a session we created:
            // the peer has the session, stop attaching the init data.
            answeredWithoutPrekeys = startedWithoutPrekeys(working)
            working.confirmed = true
            working.pendingKemCiphertext = null
            working.prekeyId = null
            working.pendingEphemeralKey = null
        }
        record.replace(target, working)
        target.wipe()
        record.keepLongest(working)
        if (working.sessionTag != record.offerTag) record.heardSinceOffer = true
        // The peer took up our offer: we go on there too. With none on offer (a reset since), any
        // session they write in that has the ratchet is better than ours without it.
        val offered = record.offerTag
        if (working.sessionTag == offered ||
            offered == null && !working.readOnly && working.pq != null && working.sendingChainKey != null && record.current?.let(::canMove) == true
        ) record.makeCurrent(working)
        if (!late) {
            if (working.readOnly && header.init != null) leaveForStartOver(record)
            if (record.current == null && working.sessionTag == record.leftTag) record.makeCurrent(working)
        }
        // We send in another one, but they go on in this one: on 0.9.1 by its tie rule if we have the lower
        // key, or because it reached them after what we sent in the other. No key would ever be answered.
        // The next message starts one for both. A chat without the ratchet moves by offers instead.
        val current = record.current
        if (answeredWithoutPrekeys && current != null && current !== working && !canMove(current) &&
            (current.isInitiator || localWinsTie(peer) || hasSentIn(current))
        ) record.archiveCurrent()
        header.move?.let { acceptOffer(peer, record, working, it) }
        record.limitSetAside()
        persist(peer.userId, record)
        return plaintext
    }

    private fun validateHeader(header: RatchetHeader) {
        if (header.messageNumber < 0 || header.previousChainLength < 0) {
            throw SecurityException("Negative counter in ratchet header")
        }
        val pk = try {
            Base64.getDecoder().decode(header.publicKey)
        } catch (e: IllegalArgumentException) {
            throw SecurityException("Invalid base64 in ratchet header publicKey", e)
        }
        // X25519 public keys are X.509 SubjectPublicKeyInfo encoded (44 bytes) because
        // Bouncy Castle's KeyPairGenerator returns the JCA encoded form.
        if (pk.size != 44) throw SecurityException("Ratchet header publicKey must be 44 bytes, got ${pk.size}")
        header.init?.let {
            val tag = try {
                Base64.getDecoder().decode(it.sessionTag)
            } catch (e: IllegalArgumentException) {
                throw SecurityException("Invalid session tag", e)
            }
            if (tag.size != SESSION_TAG_BYTES) throw SecurityException("Invalid session tag length")
        }
    }

    private fun localWinsTie(peer: PeerKeys): Boolean =
        keyManager.withIdentityKeyPair { it.publicIdentityKey.toHex() < peer.publicIdentityKey.toHex() } ?: false

    private fun newSessionTag(): String {
        val tag = ByteArray(SESSION_TAG_BYTES).also { secureRandom.nextBytes(it) }
        return Base64.getEncoder().encodeToString(tag)
    }

    // ── Session records & persistence ────────────────────────────────

    /** Load (or create) the record for a peer; discard it if the peer's identity key changed. */
    private fun recordFor(peer: PeerKeys): SessionRecord {
        val existing = loadRecord(peer.userId)
        if (existing != null && existing.remoteIdentityKey.contentEquals(peer.publicIdentityKey)) {
            return existing
        }
        existing?.all()?.forEach { it.wipe() }
        val fresh = SessionRecord(
            remoteIdentityKey = peer.publicIdentityKey.copyOf(),
            seenTags = existing?.seenTags ?: mutableListOf(),
        )
        records[peer.userId] = fresh
        return fresh
    }

    private fun loadRecord(peerUserId: String): SessionRecord? {
        records[peerUserId]?.let { return it }
        val key = storageKey(peerUserId)
        val record = try {
            val stored = keyManager.loadSessionState(key)
            if (stored != null) {
                try {
                    decodeRecord(stored)
                } finally {
                    stored.fill(0)
                }.also {
                    // Left over if a move from the old storage stopped before removing it.
                    keyManager.removeLegacySessionState(key)
                }
            } else {
                // Up to 0.7.3 states were JSON text: decode it once, store it the new way, and
                // only then remove the text (a stop in between just repeats this next time).
                val legacy = keyManager.loadLegacySessionState(key) ?: return null
                json.decodeFromString<SerializableRecord>(legacy).toRecord().also {
                    // Not saved (a full disk): the text stays, for the next time.
                    if (runCatching { persist(peerUserId, it) }.isSuccess) keyManager.removeLegacySessionState(key)
                }
            }
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w("RatchetSession", "Failed to load persisted session record")
            keyManager.removeSessionState(key)
            return null
        }
        records[peerUserId] = record
        return record
    }

    private fun persist(peerUserId: String, record: SessionRecord) {
        val encoded = encodeRecord(record)
        val ok = try {
            keyManager.saveSessionState(storageKey(peerUserId), encoded)
        } finally {
            encoded.fill(0)
        }
        if (!ok) throw IllegalStateException("Failed to persist session state")
    }

    /** Copies of a peer's sessions, the current one first, for tests. */
    @androidx.annotation.VisibleForTesting
    internal suspend fun sessionsOf(peerUserId: String): List<RatchetState> = mutex.withLock {
        loadRecord(peerUserId)?.all().orEmpty().map { it.deepCopy() }
    }

    // ── Binary encoding (format 5) ───────────────────────────────────
    // Still read: format 1 (up to 0.8.1), format 4 (0.9.0 and 0.9.1), and 2 and 3, only in test builds.
    // Written into a SecretBytesWriter, which leaves no copies of the keys; read back into
    // fresh arrays the RatchetStates own. Every key is in here: never in a String.

    private fun encodeRecord(record: SessionRecord): ByteArray {
        val w = SecretBytesWriter()
        w.byte(RECORD_FORMAT.toInt())
        w.bytes(record.remoteIdentityKey)
        w.strings(record.seenTags)
        w.strings(record.retiredRemoteKeys)
        w.long(record.lastMove)
        w.string(record.movedFrom)
        w.string(record.offerTag)
        w.long(record.offeredAt)
        w.bool(record.heardSinceOffer)
        w.strings(record.offeredTags)
        w.string(record.offer?.header)
        w.string(record.offer?.body)
        w.string(record.leftTag)
        w.bool(record.current != null)
        record.current?.let { encodeState(w, it) }
        w.int(record.previous.size)
        record.previous.forEach { encodeState(w, it) }
        return w.toByteArray()
    }

    private fun encodeState(w: SecretBytesWriter, state: RatchetState) {
        w.bytes(state.dhKeyPair.publicKey)
        w.bytes(state.dhKeyPair.privateKey)
        w.bytes(state.remoteDhPublicKey)
        w.bytes(state.rootKey)
        w.bytes(state.sendingChainKey?.key)
        w.int(state.sendingChainKey?.index ?: 0)
        w.bytes(state.receivingChainKey?.key)
        w.int(state.receivingChainKey?.index ?: 0)
        w.int(state.previousSendingChainLength)
        w.int(state.skippedMessageKeys.size)
        for ((k, v) in state.skippedMessageKeys) {
            w.string(k.first)
            w.int(k.second)
            w.bytes(v)
            w.long(state.skippedKeyTimestamps[k] ?: now())
        }
        w.strings(state.previousRemoteKeys)
        w.bytes(state.pendingKemCiphertext)
        w.bool(state.pqcEstablished)
        w.string(state.sessionTag)
        w.bool(state.isInitiator)
        w.bool(state.confirmed)
        w.string(state.prekeyId)
        w.bytes(state.pendingEphemeralKey)
        w.long(state.prekeysCheckedAt)
        w.bytes(state.pq)
        w.bool(state.pqRequired)
        w.bool(state.readOnly)
        w.int(state.setAside.size)
        for (aside in state.setAside) {
            w.bytes(aside.state)
            encodeMessages(w, aside.missing)
        }
        encodeMessages(w, state.lost)
    }

    private fun encodeMessages(w: SecretBytesWriter, messages: Collection<Pair<String, Int>>) {
        w.int(messages.size)
        for ((chain, number) in messages) {
            w.string(chain)
            w.int(number)
        }
    }

    private fun decodeMessages(r: SecretBytesReader): List<Pair<String, Int>> =
        List(r.int().also { require(it in 0..MAX_SKIPPED_KEYS) { "Bad message count" } }) { r.string() to r.int() }

    private fun decodeRecord(bytes: ByteArray): SessionRecord {
        val r = SecretBytesReader(bytes)
        val format = r.byte()
        require(format in 1..RECORD_FORMAT) { "Unknown session state format" }
        val record = SessionRecord(
            remoteIdentityKey = r.bytes(),
            seenTags = r.strings(),
            retiredRemoteKeys = r.strings(),
        )
        // The peer's keys known to have the post-quantum ratchet, while it wasn't required (0.9.0 and 0.9.1).
        if (format in 3..4) r.strings()
        if (format >= 4) {
            fun text() = r.bytesOrNull()?.toString(Charsets.UTF_8)
            record.lastMove = r.long()
            record.movedFrom = text()
            record.offerTag = text()
            record.offeredAt = r.long()
            record.heardSinceOffer = r.bool()
            record.offeredTags.addAll(r.strings())
            val header = text()
            val body = text()
            if (header != null && body != null) record.offer = SessionOffer(record.lastMove, header, body)
            if (format >= 5) record.leftTag = text()
        }
        try {
            if (r.bool()) record.current = decodeState(r, format)
            repeat(r.int().also { require(it in 0..MAX_PREVIOUS_SESSIONS) { "Bad session count" } }) {
                record.previous.add(decodeState(r, format))
            }
            r.end()
        } catch (e: Exception) {
            record.all().forEach { it.wipe() }
            throw e
        }
        return record
    }

    private fun decodeState(r: SecretBytesReader, format: Int): RatchetState {
        val dhPublic = r.bytes()
        val dhPrivate = r.bytes()
        val remote = r.bytesOrNull()
        val root = r.bytes()
        val sending = r.bytesOrNull()?.let { ChainKey(it, r.int()) } ?: run { r.int(); null }
        val receiving = r.bytesOrNull()?.let { ChainKey(it, r.int()) } ?: run { r.int(); null }
        val previousSendingChainLength = r.int()
        val skipped = mutableMapOf<Pair<String, Int>, ByteArray>()
        val timestamps = mutableMapOf<Pair<String, Int>, Long>()
        repeat(r.int().also { require(it in 0..MAX_SKIPPED_KEYS) { "Bad skipped key count" } }) {
            val k = r.string() to r.int()
            skipped[k] = r.bytes()
            timestamps[k] = r.long()
        }
        return RatchetState(
            dhKeyPair = DhKeyPair(dhPublic, dhPrivate),
            remoteDhPublicKey = remote,
            rootKey = root,
            sendingChainKey = sending,
            receivingChainKey = receiving,
            previousSendingChainLength = previousSendingChainLength,
            skippedMessageKeys = skipped,
            skippedKeyTimestamps = timestamps,
            previousRemoteKeys = r.strings(),
            pendingKemCiphertext = r.bytesOrNull(),
            pqcEstablished = r.bool(),
            sessionTag = r.string(),
            isInitiator = r.bool(),
            confirmed = r.bool(),
            prekeyId = if (format >= 2) r.stringOrNull() else null,
            pendingEphemeralKey = if (format >= 2) r.bytesOrNull() else null,
            // Format 1 didn't say: an unanswered session gets checked before the next message.
            prekeysCheckedAt = if (format >= 2) r.long() else 0,
            pq = if (format >= 3) r.bytesOrNull() else null,
            pqRequired = format >= 3 && r.bool(),
            readOnly = format >= 5 && r.bool(),
            setAside = if (format < 3) mutableListOf() else {
                MutableList(r.int().also { require(it in 0..MAX_SET_ASIDE) { "Bad count of states set aside" } }) {
                    SetAside(r.bytes(), decodeMessages(r).toMutableSet())
                }
            },
            lost = if (format < 3) mutableListOf() else decodeMessages(r).toMutableList(),
        )
    }

    private fun storageKey(peerUserId: String) = STORAGE_PREFIX + peerUserId

    private class SessionRecord(
        val remoteIdentityKey: ByteArray,
        var current: RatchetState? = null,
        /** Receive-only sessions, newest first. */
        val previous: MutableList<RatchetState> = mutableListOf(),
        /** Session tags ever seen from/for this peer, oldest first (replay protection). */
        val seenTags: MutableList<String> = mutableListOf(),
        /** Peer ratchet keys (hex) of sessions that fell out of [previous], oldest first. */
        val retiredRemoteKeys: MutableList<String> = mutableListOf(),
        /** Number of the last session offered to the peer, or by them, for the chat to move to. */
        var lastMove: Long = 0,
        /** What our messages in [current] offer, and the tag of that session, which is in [previous]. */
        var offer: SessionOffer? = null,
        var offerTag: String? = null,
        /** Tags of our last two offers from [current]: the peer may be answering in either, so those sessions go last. */
        val offeredTags: MutableList<String> = mutableListOf(),
        /** When (epoch ms). Not [lastMove], which stays ahead if the clock was once. */
        var offeredAt: Long = 0,
        /** The peer has written since, in another session than the one on offer (an earlier offer counts too). */
        var heardSinceOffer: Boolean = false,
        /** If [current] came from an offer of the peer's: tag of the session that brought it. */
        var movedFrom: String? = null,
        /** While there's no [current]: tag of the one left as the peer seemed to have started over ([leaveForStartOver]). */
        var leftTag: String? = null,
    ) {
        fun all(): List<RatchetState> = listOfNotNull(current) + previous

        fun findByTag(tag: String): RatchetState? = all().firstOrNull { it.sessionTag == tag }

        fun archiveCurrent() {
            current?.let { addPrevious(it) }
            current = null
            offer = null
            offerTag = null
            offeredTags.clear()
            movedFrom = null
            leftTag = null
        }

        /** The peer wrote in [state]: if it's a previous session, all others go before it. */
        fun keepLongest(state: RatchetState) {
            if (previous.remove(state)) previous.add(0, state)
        }

        fun makeCurrent(state: RatchetState) {
            previous.remove(state)
            archiveCurrent()
            current = state
        }

        fun addPrevious(state: RatchetState) {
            previous.add(0, state)
            while (previous.size > MAX_PREVIOUS_SESSIONS) {
                val last = previous.indexOfLast { it.sessionTag !in offeredTags }.takeIf { it >= 0 } ?: previous.lastIndex
                retire(previous.removeAt(last))
            }
        }

        /** Wipe a session that newer ones replaced, remembering its peer ratchet keys. */
        private fun retire(state: RatchetState) {
            // An unconfirmed initiator session's remote key is the peer's identity
            // key or prekey, not one the peer ratchets with: don't record it.
            val remote = state.remoteDhPublicKey?.takeIf { !state.isInitiator || state.confirmed }
            for (key in listOfNotNull(remote?.toHex()) + state.previousRemoteKeys) {
                if (key !in retiredRemoteKeys) retiredRemoteKeys.add(key)
            }
            while (retiredRemoteKeys.size > MAX_RETIRED_REMOTE_KEYS) retiredRemoteKeys.removeAt(0)
            state.wipe()
        }

        fun replace(old: RatchetState, new: RatchetState) {
            if (current === old) {
                current = new
            } else {
                val i = previous.indexOfFirst { it === old }
                if (i >= 0) previous[i] = new
            }
        }

        /** Gives up on messages missing longest when too much is set aside for them, in the oldest session first. */
        fun limitSetAside() {
            val sessions = previous.reversed() + listOfNotNull(current)
            var count = sessions.sumOf { it.setAside.size }
            var bytes = sessions.sumOf { s -> s.setAside.sumOf { it.state.size } }
            for (session in sessions) {
                while (session.setAside.isNotEmpty() && (count > MAX_SET_ASIDE || bytes > MAX_SET_ASIDE_BYTES)) {
                    val oldest = session.setAside.first()
                    count--
                    bytes -= oldest.state.size
                    session.lose(oldest.missing)
                }
            }
        }

        fun rememberTag(tag: String) {
            if (tag in seenTags) return
            seenTags.add(tag)
            while (seenTags.size > MAX_SEEN_TAGS) seenTags.removeAt(0)
        }
    }

    private fun SerializableRecord.toRecord() = SessionRecord(
        remoteIdentityKey = remoteIdentityKey.fromB64(),
        current = current?.toState(),
        previous = previous.map { it.toState() }.toMutableList(),
        seenTags = seenTags.toMutableList(),
        retiredRemoteKeys = retiredRemoteKeys.toMutableList(),
    )

    private fun SerializableRatchetState.toState() = RatchetState(
        dhKeyPair = DhKeyPair(dhPublicKey.fromB64(), dhPrivateKey.fromB64()),
        remoteDhPublicKey = remoteDhPublicKey?.fromB64(),
        rootKey = rootKey.fromB64(),
        sendingChainKey = sendingChainKey?.let { ChainKey(it.fromB64(), sendingChainIndex) },
        receivingChainKey = receivingChainKey?.let { ChainKey(it.fromB64(), receivingChainIndex) },
        previousSendingChainLength = previousSendingChainLength,
        skippedMessageKeys = skippedKeys.associate { (it.publicKeyHex to it.messageNumber) to it.key.fromB64() }
            .toMutableMap(),
        skippedKeyTimestamps = skippedKeys.associate { (it.publicKeyHex to it.messageNumber) to it.timestamp }
            .toMutableMap(),
        previousRemoteKeys = previousRemoteKeys.toMutableList(),
        pendingKemCiphertext = pendingKemCiphertext?.fromB64(),
        pqcEstablished = pqcEstablished,
        sessionTag = sessionTag,
        isInitiator = isInitiator,
        confirmed = confirmed,
    )

    companion object {
        private const val RECORD_FORMAT: Byte = 5
        private const val STORAGE_PREFIX = "v2_"
        /**
         * An unanswered session's prekeys are looked up again after this. The peer keeps replaced
         * ones for 40 days: these 7, 30 on the relay, and 3 to spare.
         */
        internal const val PREKEY_CHECK_MS = 7L * 24 * 60 * 60 * 1000
        /** Sanity bound when decoding: a chain holds at most MAX_SKIP, kept for a week. */
        private const val MAX_SKIPPED_KEYS = 100_000
        /** States set aside per peer, and their size: about 7 KB each, so some 140 fit, and fewer with many messages missing. */
        internal const val MAX_SET_ASIDE = 256
        internal const val MAX_SET_ASIDE_BYTES = 1_000_000
        /** Less than the hour between sweeps (ExpirySweeper), or some would come just too soon. */
        private const val EXPIRED_KEYS_CHECK_MS = 50L * 60 * 1000
        /** How often a chat's move to a new session asks for the peer's keys, while that fails. */
        internal const val MOVE_RETRY_MS = 60L * 60 * 1000
        /** An offer nobody took up is replaced after this, by one from the peer's current prekeys. */
        internal const val OFFER_RENEW_MS = 14L * 24 * 60 * 60 * 1000
        private const val SESSION_TAG_BYTES = 16
        private const val MAX_PREVIOUS_SESSIONS = 4
        private const val MAX_OFFERS_KEPT = 2
        private const val MAX_SEEN_TAGS = 128
        private const val MAX_RETIRED_REMOTE_KEYS = 256
    }
}

@Serializable
private data class SerializableRecord(
    val remoteIdentityKey: String,
    val current: SerializableRatchetState? = null,
    val previous: List<SerializableRatchetState> = emptyList(),
    val seenTags: List<String> = emptyList(),
    val retiredRemoteKeys: List<String> = emptyList(),
)

@Serializable
private data class SerializableRatchetState(
    val dhPublicKey: String,
    val dhPrivateKey: String,
    val remoteDhPublicKey: String?,
    val rootKey: String,
    val sendingChainKey: String?,
    val sendingChainIndex: Int,
    val receivingChainKey: String?,
    val receivingChainIndex: Int,
    val previousSendingChainLength: Int,
    val skippedKeys: List<SkippedKeyEntry>,
    val previousRemoteKeys: List<String> = emptyList(),
    val pendingKemCiphertext: String?,
    val pqcEstablished: Boolean,
    val sessionTag: String,
    val isInitiator: Boolean,
    val confirmed: Boolean,
)

@Serializable
private data class SkippedKeyEntry(
    val publicKeyHex: String,
    val messageNumber: Int,
    val key: String,
    val timestamp: Long = System.currentTimeMillis(),
)

private fun String.fromB64(): ByteArray = Base64.getDecoder().decode(this)
private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
