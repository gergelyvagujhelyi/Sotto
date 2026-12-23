package com.sotto.app.crypto

import com.sotto.app.data.remote.ApiHttpException
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.PrekeysDto
import com.sotto.app.util.Diag
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/** One of our prekey sets, without its private keys (KeyManager.loadPrekeySecrets has those). */
@Serializable
data class OwnPrekeys(
    val signed: PrekeysDto,
    /** Hex fingerprint of the account keys that signed it: a set goes with its keys. */
    val fingerprint: String,
    /** The relay confirmed it holds this set. */
    val published: Boolean = false,
    /** It was sent at least once: without an answer, the relay may have it and hand it out. */
    val sent: Boolean = false,
    /** When it was replaced: the relay confirmed a later set (epoch ms). Its private keys go 40 days later. */
    val replacedAt: Long? = null,
)

/**
 * Makes, publishes, replaces and deletes our own prekeys (docs/prekeys.md).
 *
 * A set's private keys are stored before the relay hears of it, and what the relay confirmed is
 * written down after, so a stop anywhere is picked up by the next [refresh].
 */
@Singleton
class PrekeyManager @Inject constructor(
    private val keyManager: KeyManager,
    private val apiService: ApiService,
    private val pqcProvider: PqcProvider,
    private val classicalKeyAgreement: ClassicalKeyAgreement,
) {
    private val mutex = Mutex()
    private val random = SecureRandom()

    /** The time (epoch ms); tests set their own. */
    @androidx.annotation.VisibleForTesting
    internal var now: () -> Long = System::currentTimeMillis

    /** When the relay last held the right set, or got it from us (epoch ms), since the app started. */
    private var lookedAt: Long? = null

    /**
     * Publishes a new set if there is none, it's a week old or its private keys can't be read, and deletes what is past keeping.
     * Once a day, and at each app start, it also looks at the set the relay hands out for us: one
     * this phone didn't make means someone else can sign for this account. Costs nothing the rest
     * of the time. Throws if the relay can't be reached: the next run (app start, periodic sync)
     * goes on from there.
     */
    suspend fun refresh() = mutex.withLock {
        // During a key change the next set is already made ([makeForNewKeys]) and goes with it.
        if (!keyManager.hasIdentity() || keyManager.hasStagedKeys()) return@withLock
        val own = keyManager.getUserId()?.let(::ownKeys) ?: return@withLock
        dropUseless(own.fingerprintHex)

        val sets = keyManager.getPrekeySets()
        // One whose private keys can't be read now is passed over: another takes its place.
        val waiting = sets.lastOrNull { !it.published && it.replacedAt == null && hasSecrets(it.signed.prekeyId) }
        val current = sets.lastOrNull { it.published && it.replacedAt == null }
        // Chats started from a set whose private keys can't be read are lost, so that one is due too.
        val due = waiting != null || current == null || abs(now() - current.signed.createdMs) >= REPLACE_AFTER_MS ||
            !hasSecrets(current.signed.prekeyId)
        val expired = sets.any(::pastKeeping)
        val looked = lookedAt?.let { abs(now() - it) < LOOK_AFTER_MS } == true
        if (!due && !expired && looked) return@withLock

        // Only what our own keys signed counts: the relay can't raise the alarm, or choose our
        // next date, with a set it made up.
        val held = apiService.fetchKeyBundle(own.userId)?.prekeys
            ?.takeIf { PublicPrekeys.verify(it, own, classicalKeyAgreement, pqcProvider) != null }
        // The relay takes only newer sets, so another one's is later than our current one. An
        // earlier one we don't know is an old one of ours, already deleted, that it kept.
        val foreign = held != null && sets.none { it.signed.prekeyId == held.prekeyId } &&
            (current == null || held.createdMs > current.signed.createdMs)
        if (foreign) {
            Diag.i(TAG, "The relay holds prekeys this phone didn't make")
            keyManager.setForeignPrekeysSeen(true)
        }

        if (waiting != null) {
            if (publish(waiting) != Upload.REFUSED) return@withLock
        } else if (current != null && !due && !foreign) {
            // Nothing to replace. It goes again if the relay lost it, or if private keys are due
            // for deletion: that waits for the relay's word that our clock is right.
            if (held?.prekeyId == current.signed.prekeyId && !expired) {
                lookedAt = now()
                return@withLock
            }
            if (publish(current) != Upload.REFUSED) return@withLock
        }
        // Later than every set the relay took from us, and than another one's.
        val notBefore = (sets.filter { it.published }.map { it.signed.createdMs } + listOfNotNull(held?.createdMs))
            .maxOfOrNull { it + 1 } ?: 0
        val made = make(own.userId, own.fingerprint, notBefore, keyManager::sign, ::signMlDsa)
        // Refused all the same: something changed since we looked, and the next run looks again.
        publish(made)
    }

    /**
     * A set for the keys a rotation brings, signed by them, to send along with it. If the relay
     * takes the rotation, [refresh] finds it signed by our keys and marks it published; if not,
     * it belongs to no keys of ours and is deleted.
     */
    suspend fun makeForNewKeys(
        userId: String,
        newFingerprint: ByteArray,
        signEd25519: (ByteArray) -> ByteArray,
        signMlDsa: (ByteArray) -> ByteArray,
    ): PrekeysDto = mutex.withLock {
        // It goes out with the key change, not through [publish].
        make(userId, newFingerprint, 0, signEd25519, signMlDsa).also { set -> change(set) { it.copy(sent = true) } }.signed
    }

    private enum class Upload { DONE, REFUSED, UNSUPPORTED }

    private suspend fun publish(set: OwnPrekeys): Upload {
        if (!set.sent) change(set) { it.copy(sent = true) }
        try {
            apiService.publishPrekeys(set.signed)
        } catch (e: ApiHttpException) {
            when (e.status) {
                404, 405 -> return Upload.UNSUPPORTED // a relay from before prekeys: the set waits
                400, 409, 422 -> {
                    Diag.i(TAG, "The relay refused our prekeys (${e.status})")
                    lookedAt = null
                    // Nobody has seen a set the relay never took. One it took, or may have (sent
                    // before, without an answer, and now there's a later one), others may have used.
                    if (!set.published) {
                        if (set.sent && e.status == 409) change(set) { it.copy(replacedAt = now()) } else delete(listOf(set))
                    }
                    return Upload.REFUSED
                }
                else -> throw e
            }
        }
        val at = now()
        keyManager.storePrekeySets(
            keyManager.getPrekeySets().map {
                when {
                    it.signed.prekeyId == set.signed.prekeyId -> it.copy(published = true)
                    (it.published || it.sent) && it.replacedAt == null -> it.copy(replacedAt = at)
                    else -> it
                }
            },
        )
        lookedAt = at
        Diag.i(TAG, "Prekeys published")
        // The relay just accepted our sign-in, which it does only within minutes of its own clock:
        // with a wrong date here, keys that waiting messages still need could go for good.
        delete(keyManager.getPrekeySets().filter(::pastKeeping))
        return Upload.DONE
    }

    private fun change(set: OwnPrekeys, how: (OwnPrekeys) -> OwnPrekeys) = keyManager.storePrekeySets(
        keyManager.getPrekeySets().map { if (it.signed.prekeyId == set.signed.prekeyId) how(it) else it },
    )

    private fun make(
        userId: String,
        fingerprint: ByteArray,
        notBefore: Long,
        signEd25519: (ByteArray) -> ByteArray,
        signMlDsa: (ByteArray) -> ByteArray,
    ): OwnPrekeys {
        val id = KeyFingerprint.toHex(ByteArray(8).also { random.nextBytes(it) })
        val (xPublic, xPrivate) = classicalKeyAgreement.generateKeyAgreementKeyPair()
        val kem = pqcProvider.generateKemKeyPair()
        val secrets = PrekeySecrets(xPublic, xPrivate, kem.encapsulationKey, kem.decapsulationKey)
        val created = maxOf(now(), notBefore)
        try {
            val payload = prekeyPayload(userId, fingerprint, id, created, xPublic, kem.encapsulationKey)
            val b64 = Base64.getEncoder()
            val set = OwnPrekeys(
                signed = PrekeysDto(
                    prekeyId = id,
                    createdMs = created,
                    x25519Key = b64.encodeToString(xPublic),
                    mlkemKey = b64.encodeToString(kem.encapsulationKey),
                    signature = b64.encodeToString(signEd25519(payload)),
                    pqcSignature = b64.encodeToString(signMlDsa(payload)),
                ),
                fingerprint = KeyFingerprint.toHex(fingerprint),
            )
            // On the list first: a stop in between leaves a listed set without its keys, which is
            // refused or replaced, never files nobody knows to delete.
            keyManager.storePrekeySets(keyManager.getPrekeySets() + set)
            keyManager.savePrekeySecrets(id, secrets)
            return set
        } finally {
            secrets.wipe()
        }
    }

    /**
     * Deletes sets of keys we no longer have, and any never sent that lacks its private keys. One
     * the relay may be handing out stays: its keys may be readable again later.
     */
    private fun dropUseless(fingerprint: String) = delete(
        keyManager.getPrekeySets().filter { set ->
            set.fingerprint != fingerprint || (!set.published && !set.sent && !hasSecrets(set.signed.prekeyId))
        },
    )

    /** Replaced over 40 days ago, by this phone's clock. */
    private fun pastKeeping(set: OwnPrekeys): Boolean = set.replacedAt != null && now() - set.replacedAt > KEEP_REPLACED_MS

    /** Whether the private keys can be read now. */
    private fun hasSecrets(id: String): Boolean =
        runCatching { keyManager.loadPrekeySecrets(id)?.wipe() }.getOrNull() != null

    private fun delete(sets: List<OwnPrekeys>) {
        if (sets.isEmpty()) return
        val ids = sets.map { it.signed.prekeyId }.toSet()
        // The files first: until they're gone, the list still says they're there.
        ids.forEach(keyManager::deletePrekeySecrets)
        keyManager.storePrekeySets(keyManager.getPrekeySets().filter { it.signed.prekeyId !in ids })
    }

    private fun ownKeys(userId: String): VerifiedKeys? {
        val (signing, identity) = keyManager.publicIdentityKeys() ?: return null
        val kem = keyManager.getPqcEncapsulationKey()?.takeIf { it.isNotEmpty() } ?: return null
        val dsa = keyManager.getMlDsaPublicKey()?.takeIf { it.isNotEmpty() } ?: return null
        return VerifiedKeys(userId, identity, signing, kem, dsa)
    }

    private fun signMlDsa(data: ByteArray): ByteArray {
        val key = keyManager.getMlDsaPrivateKey() ?: throw IllegalStateException("No ML-DSA key")
        try {
            return pqcProvider.sign(data, key)
        } finally {
            key.fill(0)
        }
    }

    internal companion object {
        private const val TAG = "Prekeys"
        const val REPLACE_AFTER_MS = 7L * 24 * 60 * 60 * 1000
        const val LOOK_AFTER_MS = 24L * 60 * 60 * 1000
        const val KEEP_REPLACED_MS = 40L * 24 * 60 * 60 * 1000
    }
}
