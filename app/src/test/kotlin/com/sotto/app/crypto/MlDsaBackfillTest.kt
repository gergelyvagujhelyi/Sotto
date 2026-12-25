package com.sotto.app.crypto

import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.KeyBundleDto
import com.sotto.app.domain.repository.CryptoEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

/** Contacts saved without their ML-DSA key get it at start-up, from a bundle that matches. */
class MlDsaBackfillTest {
    private val api = mockk<ApiService>()
    private val contacts = mockk<ContactDao>(relaxed = true)
    private val verifier = ContactKeyVerifier(api, contacts, mockk(relaxed = true), mockk(relaxed = true), mockk<CryptoEngine>(relaxed = true), { mockk(relaxed = true) }, mockk(relaxed = true))

    private val id = ByteArray(32) { 1 }
    private val sign = ByteArray(32) { 2 }
    private val kem = ByteArray(1206) { 3 }
    private val mlDsa = ByteArray(1974) { 4 }
    private val fingerprint = KeyFingerprint.toHex(KeyFingerprint.compute(id, sign, kem, mlDsa))

    private fun bundle(userId: String) = Base64.getEncoder().let { b64 ->
        KeyBundleDto(
            userId = userId, publicSigningKey = b64.encodeToString(sign), publicIdentityKey = b64.encodeToString(id),
            pqcEncapsulationKey = b64.encodeToString(kem), pqcSigningKey = b64.encodeToString(mlDsa),
        )
    }

    @Test
    fun `a contact without its ML-DSA key gets it from a matching bundle, others aren't asked for`() = runTest {
        val legacy = ContactEntity(
            userId = "old", displayName = "Ingrid", publicIdentityKey = id, publicSigningKey = sign,
            keyFingerprint = fingerprint,
        )
        val complete = legacy.copy(userId = "new", pqcSigningKey = mlDsa)
        coEvery { contacts.getAllWithKeys() } returns listOf(legacy, complete)
        coEvery { contacts.getByUserId("old") } returns legacy
        coEvery { api.fetchKeyBundle("old", any()) } returns bundle("old")
        val saved = slot<ByteArray>()
        coEvery { contacts.backfillKeys("old", fingerprint, capture(saved)) } returns Unit

        assertEquals(0, verifier.backfillMissingMlDsaKeys())

        assertArrayEquals(mlDsa, saved.captured)
        coVerify(exactly = 0) { contacts.upsert(any()) } // only the two columns, never the whole row
        coVerify(exactly = 0) { api.fetchKeyBundle("new", any()) }
    }

    @Test
    fun `one whose bundle no longer matches stays missing, and is counted`() = runTest {
        val legacy = ContactEntity(
            userId = "old", displayName = "Ingrid", publicIdentityKey = id, publicSigningKey = sign,
            keyFingerprint = "0".repeat(64),
        )
        coEvery { contacts.getAllWithKeys() } returns listOf(legacy)
        coEvery { contacts.getByUserId("old") } returns legacy
        coEvery { api.fetchKeyBundle("old", any()) } returns bundle("old")

        assertEquals(1, verifier.backfillMissingMlDsaKeys())
        coVerify(exactly = 0) { contacts.upsert(any()) }
        coVerify(exactly = 0) { contacts.backfillKeys(any(), any(), any()) }
    }
}
