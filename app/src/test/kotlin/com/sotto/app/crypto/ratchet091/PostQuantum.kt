package com.sotto.app.crypto.ratchet091

import com.sotto.app.crypto.hkdfSha256
import com.sotto.spqr.Spqr
import java.util.Base64

// The post-quantum ratchet beside the Double Ratchet (docs/post-quantum-ratchet.md). Signal's code
// does it (native/spqr); here is how a session starts it and how its keys go into a message's.

/** What [RatchetHeader.pqv] says: this app has the ratchet. */
internal const val PQ_VERSION = 1

/** How many of the ratchet's own messages go with each of ours. */
internal const val PQ_PIECES = 8

/** A new session's post-quantum ratchet. [sk] is the session's secret, which the caller still wipes. */
internal fun startPostQuantum(sk: ByteArray, initiator: Boolean, known: Boolean): ByteArray {
    val secret = hkdfSha256(
        ikm = sk,
        salt = "Sotto-spqr-v1".toByteArray(Charsets.UTF_8),
        info = "post-quantum-ratchet".toByteArray(Charsets.UTF_8),
        length = 32,
    )
    try {
        return Spqr.start(initiator, known, secret)
    } finally {
        secret.fill(0)
    }
}

/**
 * The key a message is encrypted with: the Double Ratchet's [ecKey] with all of [pqKeys] mixed in, or
 * a copy of it if there are none. Wipes both.
 */
internal fun mixMessageKey(ecKey: ByteArray, pqKeys: Array<ByteArray>): ByteArray {
    val salt = ByteArray(pqKeys.sumOf { it.size })
    try {
        if (pqKeys.isEmpty()) return ecKey.copyOf()
        var at = 0
        for (key in pqKeys) {
            key.copyInto(salt, at)
            at += key.size
        }
        return hkdfSha256(ecKey, salt, "Sotto-triple-ratchet-v1".toByteArray(Charsets.UTF_8), 32)
    } finally {
        salt.fill(0)
        ecKey.fill(0)
        pqKeys.forEach { it.fill(0) }
    }
}

/** [RatchetHeader.pq]: each piece after one byte with its length, all in base64. */
internal fun encodePieces(pieces: Array<ByteArray>): String {
    check(pieces.size == PQ_PIECES && pieces.all { it.size in 1..255 }) { "Unexpected post-quantum pieces" }
    val all = pieces.fold(ByteArray(0)) { bytes, piece -> bytes + piece.size.toByte() + piece }
    return Base64.getEncoder().encodeToString(all)
}

/** The pieces [encodePieces] wrote; refuses anything else. */
internal fun decodePieces(field: String): Array<ByteArray> {
    val all = try {
        Base64.getDecoder().decode(field)
    } catch (e: IllegalArgumentException) {
        throw SecurityException("Invalid base64 in the post-quantum pieces", e)
    }
    var at = 0
    val pieces = Array(PQ_PIECES) {
        val size = if (at < all.size) all[at].toInt() and 0xff else 0
        if (size == 0 || at + 1 + size > all.size) throw SecurityException("Malformed post-quantum pieces")
        all.copyOfRange(at + 1, at + 1 + size).also { at += 1 + size }
    }
    if (at != all.size) throw SecurityException("Trailing bytes after the post-quantum pieces")
    return pieces
}

/** What a header brings for the ratchet: its pieces, or the single empty one that says it has none. */
internal fun RatchetHeader.pieces(): Array<ByteArray> = pq?.let(::decodePieces) ?: arrayOf(ByteArray(0))
