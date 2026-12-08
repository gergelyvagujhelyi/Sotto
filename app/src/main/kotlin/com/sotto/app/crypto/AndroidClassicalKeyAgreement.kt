package com.sotto.app.crypto

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Classical cryptography using Bouncy Castle for Ed25519 and X25519.
 *
 * Using the BC provider ensures these algorithms work on all API levels
 * (the platform JCA only added Ed25519/X25519 in API 33).
 */
@Singleton
class AndroidClassicalKeyAgreement @Inject constructor() : ClassicalKeyAgreement {

    private val provider = BouncyCastleProvider.PROVIDER_NAME

    override fun generateSigningKeyPair(): Pair<ByteArray, ByteArray> {
        val kpg = KeyPairGenerator.getInstance("Ed25519", provider)
        val kp = kpg.generateKeyPair()
        return kp.public.encoded to kp.private.encoded
    }

    private val random = java.security.SecureRandom()

    /** Straight into our arrays: the JCA path leaves a key object holding the private key (RawKeyCrypto.kt). */
    override fun generateKeyAgreementKeyPair(): Pair<ByteArray, ByteArray> = rawX25519KeyPair(random)

    override fun agree(privateKey: ByteArray, remotePublicKey: ByteArray): ByteArray {
        // Straight on the key bytes, leaving no copies of the private key (RawKeyCrypto.kt).
        rawX25519Agree(privateKey, remotePublicKey)?.let { return it }
        val kf = KeyFactory.getInstance("X25519", provider)
        val privKey = kf.generatePrivate(PKCS8EncodedKeySpec(privateKey))
        val pubKey = kf.generatePublic(X509EncodedKeySpec(remotePublicKey))
        val ka = KeyAgreement.getInstance("X25519", provider)
        ka.init(privKey)
        ka.doPhase(pubKey, true)
        return ka.generateSecret()
    }

    override fun sign(data: ByteArray): ByteArray {
        throw UnsupportedOperationException(
            "Direct signing requires KeyManager to supply the private key. Use KeyManager.sign() instead."
        )
    }

    override fun verify(data: ByteArray, signature: ByteArray, publicSigningKey: ByteArray): Boolean {
        // Straight on the key bytes: the JCA path's lookups cost a newly started app most of
        // a second before the first check (RawKeyCrypto.kt). A key in another form goes on below.
        rawEd25519Verify(publicSigningKey, data, signature)?.let { return it }
        val kf = KeyFactory.getInstance("Ed25519", provider)
        val pubKey = kf.generatePublic(X509EncodedKeySpec(publicSigningKey))
        val sig = Signature.getInstance("Ed25519", provider)
        sig.initVerify(pubKey)
        sig.update(data)
        return sig.verify(signature)
    }
}
