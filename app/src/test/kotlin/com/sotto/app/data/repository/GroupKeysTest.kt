package com.sotto.app.data.repository

import com.sotto.app.crypto.ContactKeyVerifier
import com.sotto.app.crypto.KeyFingerprint
import com.sotto.app.data.local.dao.ContactDao
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.KeyBundleDto
import com.sotto.app.domain.model.GroupKeyState
import com.sotto.app.domain.repository.CryptoEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

class GroupKeysTest {
    private val api = mockk<ApiService>()
    private val contacts = mockk<ContactDao>(relaxed = true)
    private val engine = mockk<CryptoEngine>(relaxed = true)
    private val groupKeys = GroupKeys(contacts, api, mockk<ContactKeyVerifier>(relaxed = true), engine)

    private val id = ByteArray(32) { 1 }
    private val sign = ByteArray(32) { 2 }
    private val kem = ByteArray(1206) { 3 }
    private val mlDsa = ByteArray(1974) { 4 }
    private val vouched = KeyFingerprint.toHex(KeyFingerprint.compute(id, sign, kem, mlDsa))

    private fun bundle() = Base64.getEncoder().let { b64 ->
        KeyBundleDto(
            userId = "a", publicSigningKey = b64.encodeToString(sign), publicIdentityKey = b64.encodeToString(id),
            pqcEncapsulationKey = b64.encodeToString(kem), pqcSigningKey = b64.encodeToString(mlDsa),
        )
    }

    private fun pinned(fingerprint: String) = ContactEntity(
        userId = "a", displayName = "Astrid", publicIdentityKey = id, publicSigningKey = sign, keyFingerprint = fingerprint, groupOnly = true,
    )

    @Test
    fun `a session their first message brought during the lookup stays`() = runTest {
        coEvery { contacts.getByUserId("a") } returnsMany listOf(null, null, pinned(vouched))
        coEvery { api.fetchKeyBundle("a", any()) } returns bundle()
        assertEquals(GroupKeyState.OK, groupKeys.ensure("a", vouched, "Astrid"))
        coVerify(exactly = 0) { engine.deleteSession(any()) }
    }

    @Test
    fun `a slow lookup doesn't bring old keys back over newer ones`() = runTest {
        val old = pinned("0".repeat(64))
        coEvery { contacts.getByUserId("a") } returnsMany listOf(old, old, pinned("1".repeat(64)))
        coEvery { api.fetchKeyBundle("a", any()) } returns bundle()
        assertEquals(GroupKeyState.PENDING, groupKeys.ensure("a", vouched, "Astrid"))
        coVerify(exactly = 0) { engine.deleteSession(any()) }
        coVerify(exactly = 0) { contacts.upsert(any()) }
    }

    @Test
    fun `a session with keys the admin has replaced goes`() = runTest {
        coEvery { contacts.getByUserId("a") } returns pinned("0".repeat(64))
        coEvery { api.fetchKeyBundle("a", any()) } returns bundle()
        assertEquals(GroupKeyState.OK, groupKeys.ensure("a", vouched, "Astrid"))
        coVerify(exactly = 1) { engine.deleteSession("a") }
    }
}
