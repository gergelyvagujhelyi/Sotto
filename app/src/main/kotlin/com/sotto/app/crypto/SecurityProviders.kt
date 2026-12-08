package com.sotto.app.crypto

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

/**
 * Sotto's own Bouncy Castle among the security providers, in place of the cut-down one Android
 * ships under the same name (it has no Ed25519, X25519, ML-KEM or ML-DSA). Whoever needs it asks
 * for it by name ("BC").
 */
internal fun installBouncyCastle() {
    if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)?.javaClass == BouncyCastleProvider::class.java) return
    Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
    // First among the providers, as it has been (SecurityProvidersTest says where it should be).
    Security.insertProviderAt(BouncyCastleProvider(), 1)
}
