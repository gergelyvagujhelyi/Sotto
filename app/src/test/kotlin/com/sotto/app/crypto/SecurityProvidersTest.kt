package com.sotto.app.crypto

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Where Sotto's Bouncy Castle stands among the security providers.
 *
 * It used to be put first. Then everything that asks Java for an algorithm without naming a
 * provider (a random generator, the Android Keystore, AES for the encrypted preferences) asks
 * Bouncy Castle first, and the first question of each kind makes Java parse that provider's
 * several thousand entries again. On a Galaxy Note 9 that was 0.7 s of the main thread at
 * every start of the app, for things Android's own providers answer anyway.
 */
class SecurityProvidersTest {
    private var bouncyCastleBefore: Provider? = null
    private var positionBefore = 0

    @Before
    fun setUp() {
        val providers = Security.getProviders()
        positionBefore = providers.indexOfFirst { it.name == NAME } + 1
        bouncyCastleBefore = providers.getOrNull(positionBefore - 1)
        Security.removeProvider(NAME)
    }

    @After
    fun tearDown() {
        // As the other tests of this run left it, or found it.
        Security.removeProvider(NAME)
        bouncyCastleBefore?.let { Security.insertProviderAt(it, positionBefore) }
    }

    @Test
    fun `what Android has itself isn't asked of Bouncy Castle first`() {
        installBouncyCastle()
        val providers = Security.getProviders().map { it.name }
        // No Bouncy Castle of the system's to take the place of (as in this JVM): it goes last.
        assertEquals(NAME, providers.last())
        assertTrue(providers.size > 1)
        // The questions an app's start asks without naming a provider: answered before Bouncy Castle is reached.
        assertNotEquals(NAME, SecureRandom().provider.name)
        assertNotEquals(NAME, MessageDigest.getInstance("SHA-256").provider.name)
        assertNotEquals(NAME, Mac.getInstance("HmacSHA256").provider.name)
        assertNotEquals(NAME, Cipher.getInstance("AES/GCM/NoPadding").provider.name)
    }

    @Test
    fun `what only Bouncy Castle has is still found, by its name`() {
        installBouncyCastle()
        assertSame(BouncyCastleProvider::class.java, Security.getProvider(NAME).javaClass)
        for (algorithm in listOf("Ed25519", "X25519", "ML-DSA", "ML-KEM")) {
            assertEquals(NAME, KeyPairGenerator.getInstance(algorithm, NAME).provider.name)
        }
        // And everything Sotto does with it works: keys, signatures, key agreement.
        val pqc = BouncyCastlePqcProvider()
        val signing = pqc.generateSigningKeyPair()
        val message = "hej".toByteArray()
        assertTrue(pqc.verify(message, pqc.sign(message, signing.privateKey), signing.publicKey))
        val kem = pqc.generateKemKeyPair()
        val sent = pqc.encapsulate(kem.encapsulationKey)
        assertArrayEquals(sent.sharedSecret, pqc.decapsulate(sent.ciphertext, kem.decapsulationKey))
        val classical = AndroidClassicalKeyAgreement()
        val (public, private) = classical.generateSigningKeyPair()
        assertTrue(classical.verify(message, rawEd25519Sign(private, message)!!, public))
    }

    @Test
    fun `installing it again changes nothing`() {
        installBouncyCastle()
        val once = Security.getProviders().toList()
        installBouncyCastle()
        BouncyCastlePqcProvider()
        val twice = Security.getProviders().toList()
        // The very same providers in the same places: not an equal one registered anew.
        assertEquals(once.size, twice.size)
        for (i in once.indices) assertSame(once[i], twice[i])
    }

    @Test
    fun `Sotto's takes the place of the system's own, and nothing else moves`() {
        // As Android's cut-down Bouncy Castle: the same name, another class, in the middle of
        // the list, behind the provider that answers for AES (as it is behind AndroidOpenSSL
        // on a phone) and ahead of those that come last.
        @Suppress("DEPRECATION")
        val systems = object : Provider(NAME, 1.0, "stands in for the system's") {}
        val aes = Cipher.getInstance("AES/GCM/NoPadding").provider.name
        val place = Security.getProviders().indexOfFirst { it.name == aes } + 2
        assertTrue(place <= Security.getProviders().size)
        assertEquals(place, Security.insertProviderAt(systems, place))
        val before = Security.getProviders().map { it.name }
        installBouncyCastle()
        assertSame(BouncyCastleProvider::class.java, Security.getProvider(NAME).javaClass)
        assertEquals(before, Security.getProviders().map { it.name })
        assertEquals(NAME, Security.getProviders()[place - 1].name)
        // Still not the first to be asked.
        assertNotEquals(NAME, SecureRandom().provider.name)
        assertNotEquals(NAME, Cipher.getInstance("AES/GCM/NoPadding").provider.name)
    }

    @Test
    fun `a call's signals are encrypted the same way whichever provider does it`() {
        // CallManager asks for "AES/GCM/NoPadding" without naming a provider: the other phone
        // may get its answer from Bouncy Castle (an older Sotto) or from the system (this one).
        // Here "the system" is the JDK's provider; against Android's own (AndroidOpenSSL) the
        // same comparison was made on a phone, and it isn't part of this test.
        installBouncyCastle()
        val key = SecretKeySpec(ByteArray(32) { (it * 7).toByte() }, "AES")
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val offer = "v=0 o=- 4611731400430051336 2 IN IP4 127.0.0.1".toByteArray()
        fun cipher(provider: String?, mode: Int) =
            (if (provider == null) Cipher.getInstance("AES/GCM/NoPadding") else Cipher.getInstance("AES/GCM/NoPadding", provider))
                .apply { init(mode, key, GCMParameterSpec(128, nonce)) }
        val bySystem = cipher(null, Cipher.ENCRYPT_MODE).doFinal(offer)
        val byBouncyCastle = cipher(NAME, Cipher.ENCRYPT_MODE).doFinal(offer)
        assertArrayEquals(byBouncyCastle, bySystem)
        assertArrayEquals(offer, cipher(NAME, Cipher.DECRYPT_MODE).doFinal(bySystem))
        assertArrayEquals(offer, cipher(null, Cipher.DECRYPT_MODE).doFinal(byBouncyCastle))
        assertArrayEquals(
            MessageDigest.getInstance("SHA-256", NAME).digest(offer),
            MessageDigest.getInstance("SHA-256").digest(offer),
        )
    }

    private companion object {
        const val NAME = "BC"
    }
}
