package com.sotto.app.call.group

import com.sotto.app.call.CallKeyDerivation
import com.sotto.app.call.callMediaKey
import com.sotto.app.call.callSignalKey
import com.sotto.app.call.openCallSignal
import com.sotto.app.call.sealCallSignal
import com.sotto.app.crypto.VerifiedKeys
import com.sotto.app.domain.repository.SessionKeys
import java.util.Base64

/**
 * Encrypts what one phone tells another in a group call, and opens it (docs/group-calls.md). Every
 * signal has its own ML-KEM ciphertext, so each opens by itself: a phone that comes in late, or
 * whose app started again, needs none of the ones before it.
 */
internal class GroupSignalBox(private val keys: CallKeyDerivation) {

    class Sealed(val payload: String, val kemCiphertext: String, val link: LinkKeys)
    class Opened(val payload: GroupCallPayload, val link: LinkKeys)

    /**
     * What the audio between the two is bound to when this signal is an offer: both sides have the
     * same [mediaKey] for it, which the one-time keys are mixed into (FreshCallKeys). [wipe] it.
     */
    class LinkKeys(val mediaKey: ByteArray, val myFingerprint: ByteArray, val peerFingerprint: ByteArray) {
        fun wipe() = mediaKey.fill(0)
    }

    fun seal(to: VerifiedKeys, callId: String, payload: GroupCallPayload): Sealed {
        val derived = keys.derive(to.userId, to, inboundKem = null, incoming = false)
        try {
            val kem = checkNotNull(derived.outboundKemCiphertext) { "No ML-KEM ciphertext" }
            // The signal's key is wiped by the sealing.
            val (nonce, sealed) = sealCallSignal(callSignalKey(derived.keys.sendKey, callId, SIGNAL), GroupCallCodec.encode(payload))
            return Sealed("${nonce.b64()}.${sealed.b64()}", kem.b64(), derived.link(callId))
        } finally {
            derived.keys.wipe()
        }
    }

    /** Throws when it can't be opened or isn't well formed. */
    fun open(from: VerifiedKeys, callId: String, sealed: String, kemCiphertext: String): Opened {
        val derived = keys.derive(from.userId, from, inboundKem = Base64.getDecoder().decode(kemCiphertext), incoming = true)
        try {
            val (nonce, text) = sealed.split('.', limit = 2).also { require(it.size == 2) { "Invalid group call signal" } }
            val key = callSignalKey(derived.keys.receiveKey, callId, SIGNAL)
            val opened = try {
                openCallSignal(key, Base64.getDecoder().decode(nonce), Base64.getDecoder().decode(text))
            } finally {
                key.fill(0)
            }
            val payload = requireNotNull(GroupCallCodec.decode(opened)) { "Not a group call signal this app knows" }
            return Opened(payload, derived.link(callId))
        } finally {
            derived.keys.wipe()
        }
    }

    private fun CallKeyDerivation.Result.link(callId: String) = LinkKeys(callMediaKey(keys, callId, MEDIA), myFingerprint, peerFingerprint)

    private fun SessionKeys.wipe() {
        sendKey.fill(0)
        receiveKey.fill(0)
    }

    private fun ByteArray.b64(): String = Base64.getEncoder().encodeToString(this)

    private companion object {
        const val SIGNAL = "Sotto-group-call-signal-v1"
        const val MEDIA = "Sotto-group-call-media-v1"
    }
}
