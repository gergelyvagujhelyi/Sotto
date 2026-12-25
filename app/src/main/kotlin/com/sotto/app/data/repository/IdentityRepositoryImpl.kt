package com.sotto.app.data.repository

import android.util.Base64
import com.sotto.app.crypto.KeyFingerprint
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.crypto.SessionResetSender
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.dao.ConversationDao
import com.sotto.app.data.local.dao.MessageDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.local.entity.MessageEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.BootstrapRequest
import com.sotto.app.data.remote.dto.KeyRotationRequest
import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.model.DisplayNames
import com.sotto.app.domain.model.Identity
import com.sotto.app.domain.model.MessageState
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.domain.repository.CryptoEngine
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.domain.repository.KeyPair
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlin.time.Clock
import kotlin.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class IdentityRepositoryImpl @Inject constructor(
    private val cryptoEngine: CryptoEngine,
    private val pqcProvider: PqcProvider,
    private val keyManager: KeyManager,
    private val apiService: ApiService,
    private val contactDao: ContactDao,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val sessionResetSender: SessionResetSender,
    private val keyVerifier: com.sotto.app.crypto.ContactKeyVerifier,
    private val contactNames: ContactNameStore,
    private val prekeyManager: com.sotto.app.crypto.PrekeyManager,
    private val pushTokenRepository: com.sotto.app.domain.repository.PushTokenRepository,
    private val groups: javax.inject.Provider<GroupRepositoryImpl>,
) : IdentityRepository {

    override suspend fun hasIdentity(): Boolean = keyManager.hasIdentity()

    /**
     * Startup part of crash recovery (no network; runs before any identity access).
     *
     * Staged keys with the server-confirmed flag: the app died between the server
     * accepting the rotation and local promotion. Promote them now. Returns true
     * if keys were promoted, so the caller can notify contacts afterwards.
     *
     * Staged keys WITHOUT the flag are not discarded here: the server may have
     * accepted them even though we never saw its answer (timeout, process death).
     * Discarding them would leave the server on keys we no longer have, locking
     * the account out for good. [resolvePendingRotation] asks the server.
     */
    suspend fun recoverFromInterruptedKeyRotation(): Boolean {
        if (!keyManager.hasStagedKeys()) return false
        if (!keyManager.isRotationConfirmedByServer()) return false
        promoteConfirmedRotation()
        return true
    }

    /**
     * Settle an unconfirmed staged rotation by checking which signing key the
     * server holds for us. Returns true if nothing is pending any more.
     * Throws if the server can't be asked (the staged keys are kept).
     */
    suspend fun resolvePendingRotation(): Boolean = rotationMutex.withLock { resolvePendingRotationLocked() }

    private suspend fun resolvePendingRotationLocked(): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        if (!keyManager.hasStagedKeys()) return@withContext true
        if (keyManager.isRotationConfirmedByServer()) {
            promoteConfirmedRotation()
            finishRotation()
            return@withContext true
        }
        val staged = keyManager.getStagedPublicSigningKey()
        val userId = keyManager.getUserId()
        if (staged == null || userId == null) {
            keyManager.clearStagedKeys()
            return@withContext true
        }
        // Throws on a network error: keep the staged keys. Once the relay requires sign-in for
        // lookups, a relay that took the new keys refuses a token from the old ones (401): ask
        // again signed with the staged keys, which it then accepts.
        val bundle = try {
            apiService.fetchKeyBundle(userId)
        } catch (e: com.sotto.app.data.remote.ApiHttpException) {
            if (e.status != 401) throw e
            apiService.fetchKeyBundle(userId, signWithStagedKeys = true)
        }
        val serverSigningKey = bundle?.publicSigningKey?.let {
            try { Base64.decode(it, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { null }
        }
        if (serverSigningKey != null && serverSigningKey.contentEquals(staged)) {
            // The server took the rotation; we just never saw its answer.
            keyManager.markRotationConfirmedByServer()
            promoteConfirmedRotation()
            finishRotation()
        } else {
            // Server still has the old keys (or none): the rotation did not happen.
            keyManager.clearStagedKeys()
        }
        true
    }

    /** Promote confirmed staged keys and drop sessions bound to the old identity key. */
    private suspend fun promoteConfirmedRotation() {
        // Before too: stopped in here, the next start does all of this again; once the keys are
        // promoted it doesn't, and sessions with the old ones would stay. After it, only what a
        // message made in between is left to clear. Should this fail, the keys must be promoted all
        // the same: the relay takes only the new ones.
        try {
            cryptoEngine.clearAllSessions()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            android.util.Log.w("IdentityRepo", "Sessions not cleared before the key change: ${e.message}")
        }
        keyManager.promoteStagedKeys()
        keyManager.getUserId()?.let {
            keyManager.withIdentityKeyPair { kp ->
                keyManager.storeShareCode(localShareCode(kp.publicIdentityKey, kp.publicSigningKey))
            }
        }
        keyManager.clearAllPeerSessionFlags()
        keyManager.setForeignPrekeysSeen(false)
        cryptoEngine.clearAllSessions()
    }

    /**
     * What follows once the new keys are in use. Contacts aren't kept waiting for the rest: if the
     * app is closed meanwhile, the next start does that, but nothing tells contacts again.
     *
     * The key change took our push target along, but Firebase may have given a new one since, and
     * registering that with the old keys failed: it's registered once more. With no ID yet there
     * is nothing to register (FcmService does it when one comes).
     */
    private suspend fun finishRotation() = kotlinx.coroutines.coroutineScope {
        launch { kotlinx.coroutines.withTimeoutOrNull(RENEW_TIMEOUT_MS) { runCatching { prekeyManager.refresh() } } }
        launch {
            kotlinx.coroutines.withTimeoutOrNull(RENEW_TIMEOUT_MS) {
                runCatching { pushTokenRepository.registerAgain() }
            }
        }
        // Groups this account runs list its new keys, or their members take nothing from it.
        groups.get().ownKeysChanged()
        notifyContactsOfRotation()
    }

    private val rotationMutex = kotlinx.coroutines.sync.Mutex()

    private companion object {
        const val ROTATION_SETTLE_DELAY_MS = 3_000L
        const val RENEW_TIMEOUT_MS = 20_000L
    }

    override suspend fun getIdentity(): Identity? {
        // Public keys only: the pair comes back with its private keys wiped.
        val keyPair = keyManager.withIdentityKeyPair { it } ?: return null
        val userId = keyManager.getUserId() ?: return null
        // Always derived locally from our own keys: the share code is a fingerprint
        // of the full key bundle, and must never depend on what the server says.
        val shareCode = localShareCode(keyPair.publicIdentityKey, keyPair.publicSigningKey)
        if (keyManager.getShareCode() != shareCode) keyManager.storeShareCode(shareCode)
        val createdAtMs = keyManager.getCreatedAt()
        val createdAt = if (createdAtMs > 0) {
            Instant.fromEpochMilliseconds(createdAtMs)
        } else {
            // Legacy identity without stored timestamp — backfill with now
            val now = Clock.System.now()
            keyManager.storeCreatedAt(now.toEpochMilliseconds())
            now
        }
        return Identity(
            userId = userId,
            publicSigningKey = keyPair.publicSigningKey,
            publicIdentityKey = keyPair.publicIdentityKey,
            createdAt = createdAt,
            shareCode = shareCode,
        )
    }

    override suspend fun getOrCreateIdentity(inviteCode: String): Identity {
        getIdentity()?.let { return it }

        // Keys without a userId: an earlier sign-up failed, or its reply got lost after the
        // relay had made the account. Reuse them (the relay answers the same keys with the
        // same account), so a lost reply can't use up a one-time invite.
        reusableKeys()?.let { (keyPair, pqcEk, pqcSigningKey) ->
            return register(keyPair, pqcEk, pqcSigningKey, inviteCode)
        }

        val keyPair = run {
            val kp = cryptoEngine.generateIdentity()
            keyManager.storeIdentityKeyPair(kp)
            kp.wipePrivateKeys()
        }

        // Post-quantum keys always, made with the classical ones: there is no classical-only
        // account. Generation must succeed (an account without them would be a downgrade), and
        // keys an earlier attempt left behind are replaced, so the bundle is one consistent set.
        val kemKeyPair = pqcProvider.generateKemKeyPair()
        keyManager.storePqcKeys(kemKeyPair.encapsulationKey, kemKeyPair.decapsulationKey)
        val pqcEk = kemKeyPair.encapsulationKey
        kemKeyPair.decapsulationKey.fill(0)

        val dsaKeyPair = pqcProvider.generateSigningKeyPair()
        keyManager.storeMlDsaKeys(dsaKeyPair.publicKey, dsaKeyPair.privateKey)
        val pqcSigningKey = dsaKeyPair.publicKey
        dsaKeyPair.privateKey.fill(0)

        return register(keyPair, pqcEk, pqcSigningKey, inviteCode)
    }

    /**
     * The keys an earlier, unfinished sign-up stored, when it stored the post-quantum ones too;
     * null otherwise (a sign-up from before they were required makes new keys).
     */
    private fun reusableKeys(): Triple<KeyPair, ByteArray, ByteArray>? {
        // Registering needs the public keys only: the pair comes back with its private keys wiped.
        val keyPair = keyManager.withIdentityKeyPair { it } ?: return null
        val pqcEk = keyManager.getPqcEncapsulationKey()
        val pqcSigningKey = keyManager.getMlDsaPublicKey()
        if (pqcEk == null || pqcEk.isEmpty() || pqcSigningKey == null || pqcSigningKey.isEmpty()) return null
        return Triple(keyPair, pqcEk, pqcSigningKey)
    }

    /** Registers the keys with the relay and stores the account it gives them. */
    private suspend fun register(keyPair: KeyPair, pqcEk: ByteArray, pqcSigningKey: ByteArray, inviteCode: String): Identity {
        val response = apiService.bootstrapIdentity(
            BootstrapRequest(
                publicSigningKey = Base64.encodeToString(keyPair.publicSigningKey, Base64.NO_WRAP),
                publicIdentityKey = Base64.encodeToString(keyPair.publicIdentityKey, Base64.NO_WRAP),
                pqcEncapsulationKey = Base64.encodeToString(pqcEk, Base64.NO_WRAP),
                pqcSigningKey = Base64.encodeToString(pqcSigningKey, Base64.NO_WRAP),
                inviteCode = inviteCode,
            )
        )

        val now = Clock.System.now()
        val shareCode = KeyFingerprint.shareCode(
            KeyFingerprint.compute(keyPair.publicIdentityKey, keyPair.publicSigningKey, pqcEk, pqcSigningKey)
        )
        if (response.shareCode != shareCode) {
            // Peers verify the share code against our keys, so the server's value
            // must match. A mismatch means the server derives it differently.
            android.util.Log.e("IdentityRepo", "Server share code does not match local key fingerprint")
        }
        keyManager.storeUserId(response.userId)
        keyManager.storeShareCode(shareCode)
        keyManager.storeCreatedAt(now.toEpochMilliseconds())

        return Identity(
            userId = response.userId,
            publicSigningKey = keyPair.publicSigningKey,
            publicIdentityKey = keyPair.publicIdentityKey,
            createdAt = now,
            shareCode = shareCode,
        )
    }

    override suspend fun addContact(shareCode: String): Contact {
        val resolved = apiService.resolveShareCode(shareCode)
            ?: throw IllegalArgumentException("Unknown share code")

        if (resolved.userId == keyManager.getUserId()) {
            throw IllegalArgumentException("Cannot add yourself as a contact")
        }
        // Every account has post-quantum keys; one without them (made by an old version with
        // "Standard" keys) can't be talked to, so it can't be added either.
        if (resolved.pqcEncapsulationKey.isEmpty() || resolved.pqcSigningKey.isEmpty()) {
            throw com.sotto.app.domain.repository.NoPostQuantumKeysException(resolved.userId)
        }

        val keys = VerifiedKeys.parse(
            userId = resolved.userId,
            publicIdentityKey = resolved.publicIdentityKey,
            publicSigningKey = resolved.publicSigningKey,
            pqcEncapsulationKey = resolved.pqcEncapsulationKey,
            pqcSigningKey = resolved.pqcSigningKey,
        ) ?: throw IllegalStateException("Malformed key bundle for ${resolved.userId.take(8)}")

        // The share code is a fingerprint of the full key bundle. If the keys the
        // server returned don't hash to the code the user entered/scanned, the
        // server (or someone in between) substituted them.
        if (keys.shareCode != shareCode) {
            throw SecurityException("The keys returned for this share code do not match it — refusing to add contact")
        }

        val existing = contactDao.getByUserId(keys.userId)
        var keysReplacedByShareCode = false
        val contactEntity = if (existing != null) {
            val existingFp = existing.keyFingerprint
            var sameKeys = if (existingFp != null) {
                existingFp == keys.fingerprintHex
            } else {
                existing.publicIdentityKey.contentEquals(keys.publicIdentityKey) &&
                    existing.publicSigningKey.contentEquals(keys.publicSigningKey)
            }
            if (!sameKeys) {
                // The contact may have rotated keys with a valid endorsement that we
                // haven't picked up yet (the verifier then updates the contact).
                val check = keyVerifier.check(keys.userId)
                sameKeys = check is com.sotto.app.crypto.KeyCheck.Known &&
                    check.keys.fingerprintHex == keys.fingerprintHex
            }
            if (!sameKeys) {
                // Keys changed without an endorsement we can verify (e.g. they
                // rotated twice while we were offline: the server only keeps the
                // latest endorsement). The user just entered a share code that
                // commits to exactly these keys, which is an out-of-band
                // confirmation, so adopt them. Without this the contact could
                // never be recovered.
                keysReplacedByShareCode = true
            }
            // Out-of-band share code matches the keys: verified.
            val stored = contactDao.getByUserId(keys.userId) ?: existing
            stored.copy(
                verified = true,
                // Known only through a group until now: a contact from here on.
                groupOnly = false,
                // Keys their old ones never endorsed aren't the ones checked in person.
                verifiedInPerson = stored.verifiedInPerson && !keysReplacedByShareCode,
                verifiedByCall = stored.verifiedByCall && !keysReplacedByShareCode,
                publicIdentityKey = keys.publicIdentityKey,
                publicSigningKey = keys.publicSigningKey,
                pqcSigningKey = keys.pqcSigningKey,
                keyFingerprint = keys.fingerprintHex,
                endorsedBy = if (keysReplacedByShareCode) "" else stored.endorsedBy,
            )
        } else {
            keys.toNewContact(verified = true)
        }

        // Establish the crypto session BEFORE persisting a new contact, so a failure
        // doesn't leave an orphaned contact without a working session.
        if (existing == null) {
            saveAdded(startSession(keys, contactEntity))
        } else if (keysReplacedByShareCode) {
            // Sessions were bound to the old keys; start over with the confirmed ones.
            cryptoEngine.deleteSession(keys.userId)
            keyManager.clearPeerSessionFlags(keys.userId)
            // One the app was stopped in: the line below stands for it too.
            keyManager.endKeyChange(keys.userId)
            saveAdded(startSession(keys, contactEntity.copy(prekeysCreated = 0)))
            recordKeyChangeConfirmed(keys.userId)
        } else {
            contactDao.upsert(contactEntity)
        }
        // A group we run that still lists other keys for them takes these.
        groups.get().keysRotated(keys.userId)

        return contactEntity.toContact().copy(verified = true)
    }

    /**
     * Starts a session from the contact's prekeys, which the share code's answer doesn't have.
     * If they can't be had now, there's no session yet: the first message starts it, and asks
     * again. Returns [contact] with what was learned.
     */
    private suspend fun startSession(keys: VerifiedKeys, contact: ContactEntity): ContactEntity {
        if (!keyVerifier.fetchPrekeys(keys)) return contact.copy(pqcEstablished = false)
        val info = try {
            cryptoEngine.ensureSession(keys.toPeerKeys())
        } catch (_: com.sotto.app.domain.repository.PrekeysMissingException) {
            return contact.copy(pqcEstablished = false) // known from before they were removed
        }
        keyManager.setPeerPqcEstablished(keys.userId, info.pqcEstablished)
        return contact.copy(
            pqcEstablished = info.pqcEstablished,
            publishesPrekeys = contact.publishesPrekeys || keys.prekeys != null,
            prekeysCreated = maxOf(contact.prekeysCreated, keys.prekeys?.createdMs ?: 0),
        )
    }

    /**
     * Stores [added], whose session took a request to the relay: a message from them may have
     * come meanwhile and brought their name. Only what adding them says is written over that.
     */
    private suspend fun saveAdded(added: ContactEntity) {
        val now = contactDao.getByUserId(added.userId)
        val sameKeys = now?.keyFingerprint == added.keyFingerprint
        contactDao.upsert(
            now?.copy(
                verified = added.verified,
                verifiedInPerson = added.verifiedInPerson,
                verifiedByCall = added.verifiedByCall,
                publicIdentityKey = added.publicIdentityKey,
                publicSigningKey = added.publicSigningKey,
                pqcSigningKey = added.pqcSigningKey,
                keyFingerprint = added.keyFingerprint,
                endorsedBy = if (sameKeys) now.endorsedBy else added.endorsedBy,
                groupOnly = added.groupOnly,
                pqcEstablished = added.pqcEstablished || (sameKeys && now.pqcEstablished),
                publishesPrekeys = added.publishesPrekeys || now.publishesPrekeys,
                prekeysCreated = if (sameKeys) maxOf(added.prekeysCreated, now.prekeysCreated) else added.prekeysCreated,
            ) ?: added,
        )
    }

    override fun getContacts(): Flow<List<Contact>> {
        return contactDao.getAll().map { entities -> entities.map { it.toContact() } }
    }

    override suspend fun getContact(userId: String): Contact? {
        return contactDao.getByUserId(userId)?.toContact()
    }

    override suspend fun rotateIdentityKeys() = rotationMutex.withLock {
        // A previous rotation whose outcome we never learned must be settled first:
        // staging new keys would overwrite keys the server may already be using.
        resolvePendingRotationLocked()
        rotateIdentityKeysLocked()
    }

    private suspend fun rotateIdentityKeysLocked() {
        // Generate fresh identity keys
        val newKeyPair = cryptoEngine.generateIdentity()

        // Fresh post-quantum keys with the classical ones, always: regeneration MUST succeed, as a
        // partial rotation (new classical + stale PQC) would mix key epochs. Every account has them:
        // without them the rotation couldn't be endorsed with ML-DSA, which contacts require.
        val currentPqcEk = keyManager.getPqcEncapsulationKey()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("No ML-KEM key: this account can't rotate its keys")
        val currentMlDsa = keyManager.getMlDsaPublicKey()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("No ML-DSA key: this account can't rotate its keys")
        val newPqcEk = pqcProvider.generateKemKeyPair()
        val newMlDsa = pqcProvider.generateSigningKeyPair()

        // Base64-encode the new public keys
        val newSignB64 = Base64.encodeToString(newKeyPair.publicSigningKey, Base64.NO_WRAP)
        val newIdB64 = Base64.encodeToString(newKeyPair.publicIdentityKey, Base64.NO_WRAP)
        val newPqcB64 = Base64.encodeToString(newPqcEk.encapsulationKey, Base64.NO_WRAP)
        val newMlDsaB64 = Base64.encodeToString(newMlDsa.publicKey, Base64.NO_WRAP)

        // Proof of possession: sign the new public_signing_key B64 string
        // with the NEW private signing key (server verifies with new public key)
        val proofData = newSignB64.toByteArray(Charsets.UTF_8)
        val kf = java.security.KeyFactory.getInstance("Ed25519", "BC")
        val newPrivKey = kf.generatePrivate(
            java.security.spec.PKCS8EncodedKeySpec(newKeyPair.privateSigningKey)
        )
        val sig = java.security.Signature.getInstance("Ed25519", "BC")
        sig.initSign(newPrivKey)
        sig.update(proofData)
        val proofB64 = Base64.encodeToString(sig.sign(), Base64.NO_WRAP)

        // ML-DSA proof-of-possession: sign the new pqc_signing_key B64 with the new
        // ML-DSA private key. Done BEFORE staging: if it fails the whole rotation
        // aborts. Rotating without the ML-DSA key would leave the server and the
        // endorsement on the old key while the new one got promoted locally.
        val pqcProofB64 = Base64.encodeToString(
            pqcProvider.sign(newMlDsaB64.toByteArray(Charsets.UTF_8), newMlDsa.privateKey),
            Base64.NO_WRAP,
        )

        // From here on the outcome must be settled even if the screen is left: staged keys nobody
        // sent would hold up everything that waits for a key change, and a cancelled call may
        // still have reached the server.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            val (request, newFingerprint) = try {
                // Stage new keys locally BEFORE the server call so that if the server
                // accepts but the app crashes before local promotion, the next launch
                // can recover by promoting the staged keys.
                keyManager.stageIdentityKeyPair(newKeyPair)
                keyManager.stagePqcKeys(newPqcEk.encapsulationKey, newPqcEk.decapsulationKey)
                keyManager.stageMlDsaKeys(newMlDsa.publicKey, newMlDsa.privateKey)

                // Endorse the new key set with the CURRENT keys. Contacts only accept new
                // keys for us if this endorsement verifies against the keys they trust.
                val previousFingerprint = keyManager.withIdentityKeyPair { currentKeys ->
                    KeyFingerprint.compute(
                        currentKeys.publicIdentityKey,
                        currentKeys.publicSigningKey,
                        currentPqcEk,
                        currentMlDsa,
                    )
                } ?: throw IllegalStateException("No local identity")
                val newFingerprint = KeyFingerprint.compute(
                    newKeyPair.publicIdentityKey,
                    newKeyPair.publicSigningKey,
                    newPqcEk.encapsulationKey,
                    newMlDsa.publicKey,
                )
                val localUserId = keyManager.getUserId() ?: throw IllegalStateException("No identity")
                // Prekeys signed by the new keys go with them: the relay replaces both at once.
                val prekeys = prekeyManager.makeForNewKeys(
                    localUserId, newFingerprint,
                    signEd25519 = { data ->
                        java.security.Signature.getInstance("Ed25519", "BC").run {
                            initSign(newPrivKey)
                            update(data)
                            sign()
                        }
                    },
                    signMlDsa = { data -> pqcProvider.sign(data, newMlDsa.privateKey) },
                )
                val rotationPayload = KeyFingerprint.rotationPayload(localUserId, previousFingerprint, newFingerprint)
                val rotationSigB64 = Base64.encodeToString(keyManager.sign(rotationPayload), Base64.NO_WRAP)
                val rotationPqcSigB64 = run {
                    val mlDsaPriv = keyManager.getMlDsaPrivateKey()
                        ?: throw IllegalStateException("ML-DSA key missing — cannot endorse rotation")
                    try {
                        Base64.encodeToString(pqcProvider.sign(rotationPayload, mlDsaPriv), Base64.NO_WRAP)
                    } finally {
                        mlDsaPriv.fill(0)
                    }
                }
                KeyRotationRequest(
                    publicSigningKey = newSignB64,
                    publicIdentityKey = newIdB64,
                    pqcEncapsulationKey = newPqcB64,
                    pqcSigningKey = newMlDsaB64,
                    newKeyProof = proofB64,
                    pqcKeyProof = pqcProofB64,
                    rotationPrevFingerprint = KeyFingerprint.toHex(previousFingerprint),
                    rotationSignature = rotationSigB64,
                    rotationPqcSignature = rotationPqcSigB64,
                    prekeys = prekeys,
                    fid = runCatching { pushTokenRepository.installationId() }.getOrNull(),
                ) to newFingerprint
            } catch (e: Exception) {
                // Nothing was sent: the current keys stay.
                keyManager.clearStagedKeys()
                throw e
            } finally {
                // Staging and signing are done: the new private keys aren't needed here.
                newKeyPair.wipePrivateKeys()
                newPqcEk.decapsulationKey.fill(0)
                newMlDsa.privateKey.fill(0)
            }
            completeRotation(request, newFingerprint)
        }
    }

    private suspend fun completeRotation(request: KeyRotationRequest, newFingerprint: ByteArray) {
        // Call server (authenticated with the CURRENT signing key via authToken)
        val response = try {
            apiService.rotateKeys(request)
        } catch (e: Exception) {
            // The request may have reached the server even though we got no answer
            // (timeout, lost connection). Ask the server which keys it holds instead
            // of assuming it didn't. If it can't be asked, the staged keys stay and
            // are settled on the next start or rotation attempt.
            try {
                // A timed-out request may still be running on the server; give it
                // a moment to commit before checking which keys it holds.
                kotlinx.coroutines.delay(ROTATION_SETTLE_DELAY_MS)
                resolvePendingRotationLocked()
            } catch (_: Exception) {
            }
            val rotated = keyManager.withIdentityKeyPair { active ->
                Base64.encodeToString(active.publicSigningKey, Base64.NO_WRAP) == request.publicSigningKey
            } == true
            if (rotated) return // the server had taken it; already promoted and contacts notified
            throw e
        }

        // Server accepted — mark confirmed (persisted synchronously) so crash
        // recovery knows the server has the new keys, then promote.
        keyManager.markRotationConfirmedByServer()
        if (response.shareCode != KeyFingerprint.shareCode(newFingerprint)) {
            android.util.Log.e("IdentityRepo", "Server share code does not match local key fingerprint")
        }
        promoteConfirmedRotation()
        finishRotation()
    }

    /**
     * Record key-change events and send session_reset to every contact.
     * Best-effort — a contact we can't reach recovers via decrypt-failure handling.
     */
    suspend fun notifyContactsOfRotation() {
        val localUserId = keyManager.getUserId() ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        try {
            val contacts = contactDao.getAllWithKeys()
            for (contact in contacts) {
                // Insert a key-change event into each conversation
                val conversation = conversationDao.getByContactId(contact.userId)
                if (conversation != null) {
                    messageDao.insert(MessageEntity(
                        id = "keychange-local-${contact.userId}-$now",
                        conversationId = conversation.id,
                        senderId = localUserId,
                        recipientId = contact.userId,
                        encryptedBody = ByteArray(0),
                        nonce = ByteArray(0),
                        plaintext = "",
                        state = MessageState.KEY_ROTATED_LOCAL.name,
                        timestamp = now,
                        expiresAt = null,
                        isOutgoing = true,
                    ))
                }

                try {
                    sessionResetSender.send(contact.userId, waitForRateLimit = true)
                } catch (e: Exception) {
                    android.util.Log.w("IdentityRepo",
                        "Failed to send session_reset to ${contact.userId.take(8)}: ${e.message}")
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("IdentityRepo",
                "Failed to notify contacts of key rotation: ${e.message}")
        }
    }

    /** Show a "keys changed" event in the conversation after keys were replaced via share code. */
    private suspend fun recordKeyChangeConfirmed(peerId: String) {
        val conversation = conversationDao.getByContactId(peerId) ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        messageDao.insert(MessageEntity(
            id = "keychange-$peerId-$now",
            conversationId = conversation.id,
            senderId = peerId,
            recipientId = keyManager.getUserId() ?: "",
            encryptedBody = ByteArray(0),
            nonce = ByteArray(0),
            plaintext = "",
            state = MessageState.KEY_ROTATED_REMOTE.name,
            timestamp = now,
            expiresAt = null,
            isOutgoing = false,
        ))
    }

    /** Zeroes the private keys in place (for a new pair once it is stored); returns the pair. */
    private fun KeyPair.wipePrivateKeys(): KeyPair = apply {
        privateIdentityKey.fill(0)
        privateSigningKey.fill(0)
    }

    private fun localShareCode(publicIdentityKey: ByteArray, publicSigningKey: ByteArray): String {
        return KeyFingerprint.shareCode(
            KeyFingerprint.compute(
                publicIdentityKey,
                publicSigningKey,
                // Only shown and compared: an account without the keys fails where they're used.
                keyManager.getPqcEncapsulationKey() ?: ByteArray(0),
                keyManager.getMlDsaPublicKey() ?: ByteArray(0),
            )
        )
    }

    override fun isPqcSession(peerId: String): Boolean = keyManager.isPeerPqcEstablished(peerId)

    override fun observePqcSession(peerId: String): Flow<Boolean> {
        return contactDao.observeByUserId(peerId).map { it?.pqcEstablished == true }
    }

    override fun observeContact(userId: String): Flow<Contact?> =
        contactDao.observeByUserId(userId).map { it?.toContact() }

    override suspend fun renameContact(userId: String, nickname: String?) =
        contactNames.setNickname(userId, nickname)

    override suspend fun markInPersonWarned(userId: String) {
        contactDao.setInPersonWarned(userId)
    }

    override suspend fun applyProfileName(userId: String, name: String) =
        contactNames.setProfileName(userId, name)

    override suspend fun getMyName(): String? = keyManager.getDisplayName()

    override suspend fun setMyName(name: String?) {
        keyManager.storeDisplayName(DisplayNames.sanitize(name))
    }

    override fun observeKeysMisused(): Flow<Boolean> = keyManager.foreignPrekeysSeen()

    override fun dismissKeysMisused() = keyManager.setForeignPrekeysSeen(false)

    private fun ContactEntity.toContact() = Contact(
        userId = userId,
        displayName = displayName,
        publicIdentityKey = publicIdentityKey,
        publicSigningKey = publicSigningKey,
        pqcSigningKey = pqcSigningKey,
        verified = verified,
        nickname = nickname,
        profileName = profileName,
        verifiedInPerson = verifiedInPerson,
        inPersonWarned = inPersonWarned,
        verifiedByCall = verifiedByCall,
    )
}
