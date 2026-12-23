package com.sotto.app.crypto

import com.sotto.app.data.remote.dto.PrekeysDto
import java.util.Base64

/**
 * A peer's prekeys: temporary public keys a new chat starts from (docs/prekeys.md). Only
 * [verify] makes one from what the relay sent, so an instance is always signed by the
 * account's own long-term keys.
 */
class PublicPrekeys internal constructor(
    /** 16 lowercase hex characters. */
    val id: String,
    /** When the peer made the set (its own clock, epoch ms). */
    val createdMs: Long,
    val x25519Key: ByteArray,
    val mlkemKey: ByteArray,
) {
    companion object {
        /**
         * The set in [dto] if both signing keys of [owner] signed it for exactly that key set,
         * else null: the relay handed out something its owner didn't make.
         */
        fun verify(
            dto: PrekeysDto,
            owner: VerifiedKeys,
            classicalKeyAgreement: ClassicalKeyAgreement,
            pqcProvider: PqcProvider,
        ): PublicPrekeys? = try {
            val dec = Base64.getDecoder()
            val x25519 = dec.decode(dto.x25519Key)
            val mlkem = dec.decode(dto.mlkemKey)
            val payload = prekeyPayload(owner.userId, owner.fingerprint, dto.prekeyId, dto.createdMs, x25519, mlkem)
            PublicPrekeys(dto.prekeyId, dto.createdMs, x25519, mlkem).takeIf {
                PREKEY_ID.matches(dto.prekeyId) && dto.createdMs > 0 &&
                    classicalKeyAgreement.verify(payload, dec.decode(dto.signature), owner.publicSigningKey) &&
                    pqcProvider.verify(payload, dec.decode(dto.pqcSignature), owner.pqcSigningKey)
            }
        } catch (_: Exception) {
            null
        }
    }
}

/** The private halves of one of our prekey sets. The caller wipes them. */
class PrekeySecrets(
    val x25519Public: ByteArray,
    val x25519Private: ByteArray,
    val mlkemPublic: ByteArray,
    val mlkemPrivate: ByteArray,
) {
    fun wipe() {
        x25519Private.fill(0)
        mlkemPrivate.fill(0)
    }
}

internal val PREKEY_ID = Regex("[0-9a-f]{16}")

private val PREKEY_DOMAIN = "Sotto-prekey-v1".toByteArray(Charsets.UTF_8)

/**
 * What both long-term signing keys sign. The relay builds the same bytes
 * (server/app/services/prekeys.py); server/tests/fixtures/prekey_payload.json ties the two.
 */
internal fun prekeyPayload(
    userId: String,
    fingerprint: ByteArray,
    prekeyId: String,
    createdMs: Long,
    x25519Key: ByteArray,
    mlkemKey: ByteArray,
): ByteArray = lengthPrefixed(PREKEY_DOMAIN) +
    lengthPrefixed(userId.toByteArray(Charsets.UTF_8)) +
    lengthPrefixed(fingerprint) +
    lengthPrefixed(prekeyId.toByteArray(Charsets.UTF_8)) +
    lengthPrefixed(java.nio.ByteBuffer.allocate(8).putLong(createdMs).array()) +
    lengthPrefixed(x25519Key) +
    lengthPrefixed(mlkemKey)
