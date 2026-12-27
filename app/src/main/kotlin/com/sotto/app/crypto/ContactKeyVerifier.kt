package com.sotto.app.crypto

import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.KeyBundleDto
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.PeerKeys
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Public keys of a peer whose fingerprint has been computed locally. */
class VerifiedKeys(
    val userId: String,
    val publicIdentityKey: ByteArray,
    val publicSigningKey: ByteArray,
    val pqcEncapsulationKey: ByteArray,
    val pqcSigningKey: ByteArray,
) {
    val fingerprint: ByteArray =
        KeyFingerprint.compute(publicIdentityKey, publicSigningKey, pqcEncapsulationKey, pqcSigningKey)
    val fingerprintHex: String = KeyFingerprint.toHex(fingerprint)
    val shareCode: String = KeyFingerprint.shareCode(fingerprint)

    /** This peer's prekeys, once checked against these keys ([ContactKeyVerifier]). */
    var prekeys: PublicPrekeys? = null
        internal set

    /**
     * Why no new session may start from what the relay handed out, if so. The keys themselves are
     * fine (for calls, for checking signatures), and the next lookup may be too.
     */
    var prekeysRefused: String? = null
        internal set

    /** For starting or continuing a session. Throws if the relay withheld or changed the peer's prekeys. */
    fun toPeerKeys(): PeerKeys {
        prekeysRefused?.let { throw IllegalStateException("No session with ${userId.take(8)} for now: $it") }
        return PeerKeys(userId, publicIdentityKey, pqcEncapsulationKey, prekeys)
    }

    fun toNewContact(verified: Boolean) = ContactEntity(
        userId = userId,
        displayName = userId.take(8),
        publicIdentityKey = publicIdentityKey,
        publicSigningKey = publicSigningKey,
        pqcSigningKey = pqcSigningKey,
        verified = verified,
        keyFingerprint = fingerprintHex,
        publishesPrekeys = prekeys != null,
        prekeysCreated = prekeys?.createdMs ?: 0,
        pqcEncapsulationKey = pqcEncapsulationKey,
    )

    companion object {
        /**
         * Decode base64 key fields; returns null if any field is malformed or missing, the
         * post-quantum keys included: there are no classical-only accounts.
         */
        fun parse(
            userId: String,
            publicIdentityKey: String,
            publicSigningKey: String,
            pqcEncapsulationKey: String,
            pqcSigningKey: String,
        ): VerifiedKeys? = try {
            val dec = Base64.getDecoder()
            VerifiedKeys(
                userId = userId,
                publicIdentityKey = dec.decode(publicIdentityKey),
                publicSigningKey = dec.decode(publicSigningKey),
                pqcEncapsulationKey = dec.decode(pqcEncapsulationKey),
                pqcSigningKey = dec.decode(pqcSigningKey),
            ).takeIf {
                it.publicIdentityKey.isNotEmpty() && it.publicSigningKey.isNotEmpty() &&
                    it.pqcEncapsulationKey.isNotEmpty() && it.pqcSigningKey.isNotEmpty()
            }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** A contact's new keys being taken up, since [at] (epoch ms). */
@kotlinx.serialization.Serializable
data class KeyChange(val userId: String, val fingerprint: String, val at: Long)

sealed interface KeyCheck {
    /**
     * Stored contact; the server bundle matches it (or is a properly endorsed rotation). Check a
     * signature again also if not [rotated]: another lookup may have taken up the new keys just now.
     */
    data class Known(val keys: VerifiedKeys, val contact: ContactEntity, val rotated: Boolean) : KeyCheck
    /** No stored contact: keys come from the server unverified (trust on first use). */
    data class Unknown(val keys: VerifiedKeys) : KeyCheck
    /** The server returned keys that do not match what we trust for this user. */
    data class Mismatch(val reason: String) : KeyCheck
    /** The bundle could not be fetched right now (network/server error): retry later. */
    data object Unavailable : KeyCheck
    /** The server has no such user (404): permanent, e.g. the account was deleted. */
    data object NotFound : KeyCheck
}

/**
 * Decides whether keys handed out by the relay server can be trusted.
 *
 * The server is not trusted. Keys are accepted only if:
 * - they match the fingerprint stored for the contact (which originally came from
 *   a share code obtained out-of-band, or from first contact), or
 * - they are a rotation endorsed by signatures from the contact's stored keys
 *   (Ed25519, plus ML-DSA-65 when the contact has a PQC signing key).
 *
 * Anything else is a [KeyCheck.Mismatch]; callers must refuse to use the keys.
 *
 * New keys taken up here are noted in the contact's chat and passed on to the groups the user runs,
 * whoever asked.
 */
@Singleton
class ContactKeyVerifier @Inject constructor(
    private val apiService: ApiService,
    private val contactDao: ContactDao,
    private val classicalKeyAgreement: ClassicalKeyAgreement,
    private val pqcProvider: PqcProvider,
    private val cryptoEngine: CryptoEngine,
    private val messages: javax.inject.Provider<com.sotto.app.domain.repository.MessageRepository>,
    private val keyManager: KeyManager,
) {

    /**
     * Notes the new keys the app took up but was stopped before noting: no check sees that change
     * any more. Run at each start.
     */
    suspend fun finishKeyChanges() {
        for (userId in keyManager.getKeyChangesUnderWay().map { it.userId }) {
            storing.computeIfAbsent(userId) { Mutex() }.withLock { finishKeyChange(userId) }
        }
    }

    /** In the contact's turn ([storing]): what is under way then was left by a stop. */
    private suspend fun finishKeyChange(userId: String) {
        val change = keyManager.getKeyChangesUnderWay().find { it.userId == userId } ?: return
        // Without the new keys, it was stopped before that: the next check starts over.
        if (contactDao.getByUserId(userId)?.keyFingerprint == change.fingerprint) messages.get().keysChanged(userId, change.at)
        keyManager.endKeyChange(userId)
    }

    /**
     * Fill in the ML-DSA key of every contact saved without it (by versions that didn't store it),
     * while their bundle still matches the keys we trust ([check] backfills it). Every signature
     * check needs it now, and after such a contact changes keys, or deletes their account, it can't
     * be had any more. Run at each start; one the relay can't answer for is tried next time.
     * Returns how many contacts still lack it.
     */
    suspend fun backfillMissingMlDsaKeys(): Int {
        var missing = 0
        for (contact in contactDao.getAllWithKeys().filter { it.pqcSigningKey.isEmpty() }) {
            val result = try {
                check(contact.userId)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                KeyCheck.Unavailable
            }
            if (result !is KeyCheck.Known || result.contact.pqcSigningKey.isEmpty()) missing++
        }
        return missing
    }

    suspend fun check(userId: String): KeyCheck {
        val before = contactDao.getByUserId(userId)?.keyFingerprint
        val result = checkOnce(userId, takeUpNew = true)
        // Another check took up new keys while this one had the relay's answer from before: ask again.
        if (result !is KeyCheck.Mismatch) return result
        val now = contactDao.getByUserId(userId)?.keyFingerprint
        if (now == null || now == before) return result
        // Refused keys never become first-use ones, also if the contact is removed right now.
        return checkOnce(userId, takeUpNew = true).takeUnless { it is KeyCheck.Unknown } ?: result
    }

    /**
     * The contact's keys if they still have the ones we know, with their current prekeys; else null.
     * New ones are left alone: taking them up drops the sessions and the old signing keys, which
     * messages on their way may still need.
     */
    suspend fun unchangedKeys(userId: String): VerifiedKeys? = (checkOnce(userId, takeUpNew = false) as? KeyCheck.Known)?.keys

    private suspend fun checkOnce(userId: String, takeUpNew: Boolean): KeyCheck {
        val bundle = try {
            apiService.fetchKeyBundle(userId)
        } catch (_: Exception) {
            return KeyCheck.Unavailable
        } ?: return KeyCheck.NotFound
        if (bundle.userId != userId) return KeyCheck.Mismatch("Bundle is for a different user")

        if (bundle.pqcEncapsulationKey.isEmpty() || bundle.pqcSigningKey.isEmpty()) {
            return KeyCheck.Mismatch("No post-quantum keys")
        }
        val keys = VerifiedKeys.parse(
            userId, bundle.publicIdentityKey, bundle.publicSigningKey,
            bundle.pqcEncapsulationKey, bundle.pqcSigningKey,
        ) ?: return KeyCheck.Mismatch("Malformed key bundle")

        // A call's signals are checked side by side, and each can be the first to need the new keys.
        return storing.computeIfAbsent(userId) { Mutex() }.withLock { compare(userId, bundle, keys, takeUpNew) }
    }

    private val storing = ConcurrentHashMap<String, Mutex>()

    /** One at a time per contact: only the check that takes up new keys says [KeyCheck.Known.rotated]. */
    private suspend fun compare(userId: String, bundle: KeyBundleDto, keys: VerifiedKeys, takeUpNew: Boolean): KeyCheck {
        val contact = contactDao.getByUserId(userId) ?: run {
            checkPrekeys(bundle, keys, publishes = false, newest = 0)
            return KeyCheck.Unknown(keys)
        }

        if (matchesStored(contact, keys)) {
            val updated = if (contact.keyFingerprint == null || contact.pqcSigningKey.isEmpty()) {
                // Legacy contact (no fingerprint, or no ML-DSA key stored): backfill them now that
                // the keys we already trusted are confirmed to be part of this bundle. ML-DSA
                // signatures are required, so a contact without the key couldn't be verified.
                // Only those two columns: a whole-row upsert could undo a change made meanwhile
                // (a new name, a verification) by the sync or the UI.
                contactDao.backfillKeys(contact.userId, keys.fingerprintHex, keys.pqcSigningKey)
                contact.copy(keyFingerprint = keys.fingerprintHex, pqcSigningKey = keys.pqcSigningKey)
            } else contact
            checkPrekeys(bundle, keys, contact.publishesPrekeys, contact.prekeysCreated)
            return KeyCheck.Known(keys, rememberKeys(updated, keys), rotated = false)
        }

        if (!takeUpNew) return KeyCheck.Mismatch("Other keys")
        if (isEndorsedRotation(contact, bundle, keys)) {
            val endorsedBy = (contact.endorsedBy.split(' ') + (contact.keyFingerprint ?: bundle.rotationPrevFingerprint))
                .filter { it.isNotEmpty() }.takeLast(MAX_ENDORSERS).joinToString(" ")
            // All of it, also if whoever asked is gone meanwhile (a closed screen): no later check sees
            // the change any more. The sessions first: if that fails, the next check starts over.
            val updated = withContext(NonCancellable) {
                // Sessions were bound to the old identity key; never reuse them.
                cryptoEngine.moveToEndorsedKeys(userId, contact.publicIdentityKey, keys.publicIdentityKey)
                // One left by a stop first: this one takes its place.
                finishKeyChange(userId)
                // If the app is stopped from here on, [finishKeyChanges] notes the change at the next start.
                val change = KeyChange(userId, keys.fingerprintHex, System.currentTimeMillis())
                keyManager.beginKeyChange(change)
                val taken = try {
                    contactDao.takeUpKeys(
                        userId, contact.keyFingerprint, keys.publicIdentityKey, keys.publicSigningKey, keys.pqcSigningKey,
                        keys.fingerprintHex, endorsedBy,
                    )
                } catch (e: Exception) {
                    keyManager.endKeyChange(userId) // not stored: the next check starts over
                    throw e
                }
                if (taken != 0) messages.get().keysChanged(userId, change.at)
                keyManager.endKeyChange(userId)
                if (taken == 0) return@withContext null
                contactDao.getByUserId(userId)
            } ?: return KeyCheck.Unavailable // removed or replaced meanwhile: the next check sees what is there
            checkPrekeys(bundle, keys, contact.publishesPrekeys, newest = 0)
            return KeyCheck.Known(keys, rememberKeys(updated, keys), rotated = true)
        }

        return KeyCheck.Mismatch("Keys changed without an endorsement from the previous keys")
    }

    /**
     * Fetches the prekeys that go with [keys], which were confirmed another way (a share code).
     * False if the relay couldn't be asked or now has other keys for this user: no session can
     * be started from [keys] then.
     */
    suspend fun fetchPrekeys(keys: VerifiedKeys): Boolean {
        val bundle = try {
            apiService.fetchKeyBundle(keys.userId)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        } ?: return false
        val now = VerifiedKeys.parse(
            bundle.userId, bundle.publicIdentityKey, bundle.publicSigningKey, bundle.pqcEncapsulationKey, bundle.pqcSigningKey,
        )
        if (now == null || now.userId != keys.userId || now.fingerprintHex != keys.fingerprintHex) return false
        checkPrekeysOf(keys, bundle)
        return keys.prekeysRefused == null
    }

    /** Checks the prekeys in [bundle], the one [keys] are from, against what we know of this contact. */
    suspend fun checkPrekeysOf(keys: VerifiedKeys, bundle: KeyBundleDto) {
        val contact = contactDao.getByUserId(keys.userId)
        val sameKeys = contact?.keyFingerprint == keys.fingerprintHex
        checkPrekeys(bundle, keys, contact?.publishesPrekeys == true, if (sameKeys) contact.prekeysCreated else 0)
    }

    /** Puts the bundle's prekeys in [keys], or why they can't be used (docs/prekeys.md, "What the relay could try"). */
    private fun checkPrekeys(bundle: KeyBundleDto, keys: VerifiedKeys, publishes: Boolean, newest: Long) {
        val dto = bundle.prekeys
        val prekeys = dto?.let { PublicPrekeys.verify(it, keys, classicalKeyAgreement, pqcProvider) }
        keys.prekeysRefused = when {
            dto == null -> if (publishes) "the relay sent none of their prekeys" else null
            prekeys == null -> "their prekeys aren't signed by their keys"
            prekeys.createdMs < newest -> "the relay sent old prekeys"
            else -> null
        }
        keys.prekeysRefused?.let { com.sotto.app.util.Diag.i("ContactKeyVerifier", "Prekeys refused: $it") }
        keys.prekeys = prekeys.takeIf { keys.prekeysRefused == null }
    }

    /**
     * The contact's keys as stored on this phone, without asking the relay (and so without their
     * prekeys); null if one isn't stored yet. They are the pinned ones, or they don't count.
     */
    suspend fun storedKeys(userId: String): VerifiedKeys? {
        val contact = contactDao.getByUserId(userId) ?: return null
        val encapsulationKey = contact.pqcEncapsulationKey ?: return null
        return VerifiedKeys(userId, contact.publicIdentityKey, contact.publicSigningKey, encapsulationKey, contact.pqcSigningKey)
            .takeIf { it.fingerprintHex == contact.keyFingerprint }
    }

    private suspend fun rememberKeys(contact: ContactEntity, keys: VerifiedKeys): ContactEntity {
        if (contact.pqcEncapsulationKey?.contentEquals(keys.pqcEncapsulationKey) == true) return rememberPrekeys(contact, keys)
        contactDao.rememberEncapsulationKey(contact.userId, keys.fingerprintHex, keys.pqcEncapsulationKey)
        return rememberPrekeys(contact.copy(pqcEncapsulationKey = keys.pqcEncapsulationKey), keys)
    }

    private suspend fun rememberPrekeys(contact: ContactEntity, keys: VerifiedKeys): ContactEntity {
        val created = keys.prekeys?.createdMs ?: return contact
        if (contact.publishesPrekeys && contact.prekeysCreated >= created) return contact
        contactDao.prekeysSeen(contact.userId, keys.fingerprintHex, created)
        return contact.copy(publishesPrekeys = true, prekeysCreated = maxOf(contact.prekeysCreated, created))
    }

    private fun matchesStored(contact: ContactEntity, keys: VerifiedKeys): Boolean {
        contact.keyFingerprint?.let { return it == keys.fingerprintHex }
        // Legacy contact without a fingerprint: compare the keys we did store.
        // (The ML-KEM key was never stored, so it is trusted on first use here.)
        return contact.publicIdentityKey.contentEquals(keys.publicIdentityKey) &&
            contact.publicSigningKey.contentEquals(keys.publicSigningKey) &&
            (contact.pqcSigningKey.isEmpty() || contact.pqcSigningKey.contentEquals(keys.pqcSigningKey))
    }

    private fun isEndorsedRotation(contact: ContactEntity, bundle: KeyBundleDto, keys: VerifiedKeys): Boolean {
        if (bundle.rotationSignature.isEmpty() || bundle.rotationPrevFingerprint.isEmpty()) return false
        // The endorsement must come from the key set we currently trust.
        contact.keyFingerprint?.let { if (it != bundle.rotationPrevFingerprint) return false }
        // The endorsement is checked with ML-DSA too: a contact without its ML-DSA key can't be
        // rotated (the key is backfilled from a matching bundle first, see check). New keys
        // always have both post-quantum keys (VerifiedKeys.parse).
        if (contact.pqcSigningKey.isEmpty() || keys.pqcSigningKey.isEmpty() || keys.pqcEncapsulationKey.isEmpty()) return false

        return try {
            val prevFp = KeyFingerprint.fromHex(bundle.rotationPrevFingerprint)
            val payload = KeyFingerprint.rotationPayload(contact.userId, prevFp, keys.fingerprint)
            val sig = Base64.getDecoder().decode(bundle.rotationSignature)
            if (!classicalKeyAgreement.verify(payload, sig, contact.publicSigningKey)) return false
            if (bundle.rotationPqcSignature.isEmpty()) return false
            val pqcSig = Base64.getDecoder().decode(bundle.rotationPqcSignature)
            pqcProvider.verify(payload, pqcSig, contact.pqcSigningKey)
        } catch (_: Exception) {
            false
        }
    }

    private companion object {
        /** How many of a contact's earlier fingerprints are kept (ContactEntity.endorsedBy). */
        const val MAX_ENDORSERS = 8
    }
}
