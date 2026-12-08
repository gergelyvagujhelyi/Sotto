package com.sotto.app.call

import com.sotto.app.crypto.aesGcmOpen
import com.sotto.app.crypto.aesGcmSeal
import java.security.SecureRandom

/*
 * A call's signals (the offer, the answer, connection details) under the key made for that
 * call: AES-256-GCM with a fresh 12-byte nonce and a 128-bit tag, nothing bound besides the
 * text. CallManager sends the nonce and the sealed bytes as base64, with a dot between.
 *
 * Through WipingCrypto's own AES-GCM, as messages are, not javax.crypto: that takes the key
 * wrapped in a SecretKeySpec, a copy of the key nobody can wipe. The bytes are the same, so
 * any Sotto opens them (CallKeyHygieneTest). The call's key is used up here: both functions
 * wipe it, whatever happens. What stays of it is the cipher's own working form, until Android
 * clears that memory (WipingCrypto.kt).
 */

/** Seals [plaintext] under [callKey], which is wiped. Returns the nonce and the sealed bytes. */
internal fun sealCallSignal(callKey: ByteArray, plaintext: String, random: SecureRandom = SecureRandom()): Pair<ByteArray, ByteArray> {
    var text: ByteArray? = null
    try {
        val nonce = ByteArray(CALL_SIGNAL_NONCE_BYTES).also { random.nextBytes(it) }
        text = plaintext.toByteArray(Charsets.UTF_8)
        return nonce to aesGcmSeal(callKey, nonce, NOTHING_BOUND, text)
    } finally {
        callKey.fill(0)
        text?.fill(0)
    }
}

/**
 * Opens a signal sealed by [sealCallSignal] (or by an older Sotto, through the JCA) under
 * [callKey], which is wiped. Throws if it doesn't authenticate.
 */
internal fun openCallSignal(callKey: ByteArray, nonce: ByteArray, sealed: ByteArray): String {
    var text: ByteArray? = null
    try {
        text = aesGcmOpen(callKey, nonce, NOTHING_BOUND, sealed)
        return String(text, Charsets.UTF_8)
    } finally {
        callKey.fill(0)
        text?.fill(0)
    }
}

internal const val CALL_SIGNAL_NONCE_BYTES = 12
private val NOTHING_BOUND = ByteArray(0)
