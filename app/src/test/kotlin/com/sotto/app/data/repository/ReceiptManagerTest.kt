package com.sotto.app.data.repository

import com.sotto.app.crypto.KeyCheck
import com.sotto.app.data.local.entity.ContactEntity
import com.sotto.app.data.remote.dto.ReceiptDto
import com.sotto.app.domain.model.PrivacySettings
import com.sotto.app.domain.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiptManagerTest {
    @After
    fun tearDown() = unmockkStatic(android.util.Base64::class)

    @Test
    fun `a read receipt signed with new keys counts although another check has just taken them up`() = runTest {
        mockkStatic(android.util.Base64::class)
        every { android.util.Base64.decode(any<String>(), any()) } returns byteArrayOf(7)
        fun contact(key: Byte) = ContactEntity(userId = "astrid", displayName = "Astrid", publicIdentityKey = byteArrayOf(key), publicSigningKey = byteArrayOf(key))
        var stored = contact(1)
        val messageDao = mockk<com.sotto.app.data.local.dao.MessageDao>(relaxed = true) {
            coEvery { getUnreadOutgoingIds("astrid", any()) } returns listOf("m1")
        }
        val pending = ArrayDeque(listOf(1L, 2L))
        val receipts = ReceiptManager(
            messageDao, mockk(relaxed = true),
            mockk { coEvery { getByUserId("astrid") } answers { stored } },
            mockk { coEvery { isBlocked(any()) } returns false },
            mockk(relaxed = true) {
                coEvery { fetchPendingReceipts() } answers {
                    pending.map { ReceiptDto(id = it, senderId = "astrid", messageIds = listOf(ReceiptManager.relayMessageId("me", "m1")), signature = "s") }
                        .also { pending.clear() }
                }
            },
            mockk { every { getUserId() } returns "me" },
            // Signed with the new keys.
            mockk { coEvery { verify(any(), any(), any()) } answers { thirdArg<ByteArray>().contentEquals(byteArrayOf(2)) } },
            { mockk<SettingsRepository> { every { getPrivacySettings() } returns flowOf(PrivacySettings(readReceipts = true)) } },
            mockk {
                coEvery { check("astrid") } answers {
                    stored = contact(2)
                    KeyCheck.Known(mockk(relaxed = true), stored, rotated = false)
                }
            },
            { mockk(relaxed = true) },
        )
        receipts.fetchReceipts()
        coVerify { messageDao.markSeen(listOf("m1")) }
    }

    @Test
    fun `relay message id matches the server's derivation`() {
        // server/app/routers/messages.py:
        //   hashlib.sha256(f"{sender_id}:{client_message_id}".encode()).hexdigest()[:32]
        assertEquals(
            "a0eaf134b6ab810784b7bac3135b9940",
            ReceiptManager.relayMessageId("a1b2c3d4e5f60718", "6f1c0d1e-2b3a-4c5d-8e9f-001122334455"),
        )
    }
}
