package com.sotto.app.crypto

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

/**
 * Sotto's own Bouncy Castle among the security providers, in place of the cut-down one Android
 * ships under the same name (it has no Ed25519, X25519, ML-KEM or ML-DSA). Whoever needs it asks
 * for it by name ("BC"), as all of Sotto's code does.
 *
 * It takes the system's place in the line, exactly: behind Android's own providers
 * (AndroidOpenSSL answers for what both have) and ahead of the ones Android puts after its
 * Bouncy Castle. Where there is no Bouncy Castle of the system's, it goes last.
 *
 * It used to go first. Then everything that asks Java for an algorithm without naming a
 * provider asked Bouncy Castle first: a random generator, AES for the encrypted preferences, a
 * certificate reader, in Sotto's code and in the libraries'. Each first question of a kind makes
 * Java parse this provider's several thousand entries again (Provider.ensureLegacyParsed:
 * Bouncy Castle rewrites an entry each time one is found). On a Galaxy Note 9 that was 0.7 s of
 * the main thread at every start of the app, for things Android's own providers answer anyway.
 * In the system's place one parse is left (0.3 s: a request for the Android Keystore passes
 * Bouncy Castle on its way), and the app is up 0.4 s sooner.
 *
 * What Sotto asks for without a name now comes from AndroidOpenSSL: SHA-256 and AES-GCM (the
 * stored secrets' SecretStore), with the same results, and every `SecureRandom()`, so the random bytes for
 * new keys and for nonces are Android's own generator's instead of Bouncy Castle's. The
 * arithmetic of Sotto's keys, signatures and messages is Bouncy Castle's as before: asked for
 * by name, or called directly.
 *
 * SottoApp asks for this as its class loads, before any library has run, so nothing else
 * changes the list of providers meanwhile.
 */
internal fun installBouncyCastle() = synchronized(installing) {
    val providers = Security.getProviders()
    val at = providers.indexOfFirst { it.name == BouncyCastleProvider.PROVIDER_NAME }
    if (at >= 0 && providers[at].javaClass == BouncyCastleProvider::class.java) return@synchronized
    val ours = BouncyCastleProvider()
    if (at >= 0) {
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.insertProviderAt(ours, at + 1)
    } else {
        Security.addProvider(ours)
    }
}

/** One at a time: SottoApp and every BouncyCastlePqcProvider ask for it, on any thread. */
private val installing = Any()
