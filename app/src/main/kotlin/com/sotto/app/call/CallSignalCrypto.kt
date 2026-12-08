package com.sotto.app.call

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * A call's signals (the offer, the answer, connection details) under the key made for that
 * call: AES-256-GCM with a fresh 12-byte nonce and a 128-bit tag, nothing bound besides the
 * text. CallManager sends the nonce and the sealed bytes as base64, with a dot between.
 *
 * As CallManager has done it so far, through javax.crypto (CallKeyHygieneTest says what is wanted).
 */

/** Seals [plaintext] under [callKey]. Returns the nonce and the sealed bytes. */
internal fun sealCallSignal(callKey: ByteArray, plaintext: String, random: SecureRandom = SecureRandom()): Pair<ByteArray, ByteArray> {
    val nonce = ByteArray(CALL_SIGNAL_NONCE_BYTES).also { random.nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(callKey, "AES"), GCMParameterSpec(128, nonce))
    val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
    callKey.fill(0)
    return nonce to ciphertext
}

/** Opens a signal sealed by [sealCallSignal] under [callKey]. Throws if it doesn't authenticate. */
internal fun openCallSignal(callKey: ByteArray, nonce: ByteArray, sealed: ByteArray): String {
    try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(callKey, "AES"), GCMParameterSpec(128, nonce))
        val plaintext = cipher.doFinal(sealed)
        try {
            return String(plaintext, Charsets.UTF_8)
        } finally {
            plaintext.fill(0)
        }
    } finally {
        callKey.fill(0)
    }
}

internal const val CALL_SIGNAL_NONCE_BYTES = 12
