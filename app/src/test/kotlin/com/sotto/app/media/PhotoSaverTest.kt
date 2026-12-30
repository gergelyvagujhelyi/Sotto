package com.sotto.app.media

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.ZoneId

class PhotoSaverTest {
    private fun bytes(text: String) = text.toByteArray(Charsets.ISO_8859_1)

    @Test
    fun `a picture's type comes from its bytes`() {
        assertEquals("image/jpeg", PhotoSaver.pictureMime(bytes("\u00FF\u00D8\u00FF\u00E0rest")))
        assertEquals("image/gif", PhotoSaver.pictureMime(bytes("GIF89a....")))
        assertEquals("image/webp", PhotoSaver.pictureMime(bytes("RIFF1234WEBPVP8 ")))
        assertEquals("image/png", PhotoSaver.pictureMime(bytes("\u0089PNG\r\n\u001A\n")))
    }

    @Test
    fun `anything else is not saved as a picture`() {
        assertNull(PhotoSaver.pictureMime(ByteArray(0)))
        assertNull(PhotoSaver.pictureMime(bytes("RIFF1234WAVE")))
        assertNull(PhotoSaver.pictureMime(bytes("RIFF")))
        assertNull(PhotoSaver.pictureMime(bytes("<html>")))
    }

    @Test
    fun `the name says when the photo was sent, in the phone's time`() {
        val sent = 1_798_550_103_000L // 2026-12-29 13:15:03 UTC
        assertEquals("Sotto_20261229_141503.jpg", PhotoSaver.fileName("image/jpeg", sent, ZoneId.of("Europe/Stockholm")))
        assertEquals("Sotto_20261229_131503.gif", PhotoSaver.fileName("image/gif", sent, ZoneId.of("UTC")))
    }

    /** Saves to a picked file that holds [size] bytes already; what was written, and whether the file was deleted. */
    private fun pick(bytes: ByteArray?, size: Long): Triple<Boolean, ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val target = mockk<Uri>()
        val cursor = mockk<Cursor>(relaxed = true) {
            every { moveToFirst() } returns true
            every { isNull(0) } returns false
            every { getLong(0) } returns size
        }
        val resolver = mockk<ContentResolver> {
            every { query(target, any(), null, null, null) } returns cursor
            every { openOutputStream(target) } returns out
        }
        val context = mockk<Context> { every { contentResolver } returns resolver }
        var deleted = false
        mockkStatic(DocumentsContract::class)
        try {
            every { DocumentsContract.deleteDocument(resolver, target) } answers { deleted = true; true }
            val saved = runBlocking { PhotoSaver.toPicked(context, bytes, target) }
            return Triple(saved, out.toByteArray(), deleted)
        } finally {
            unmockkStatic(DocumentsContract::class)
        }
    }

    @Test
    fun `a picture goes to the picked file`() {
        val (saved, written, deleted) = pick(bytes("GIF89a...."), size = 0)
        assertTrue(saved)
        assertArrayEquals(bytes("GIF89a...."), written)
        assertFalse(deleted)
    }

    @Test
    fun `a photo that is gone leaves no empty file`() {
        val (saved, _, deleted) = pick(null, size = 0)
        assertFalse(saved)
        assertTrue(deleted)
    }

    @Test
    fun `a failed save keeps the file it was to replace`() {
        val (saved, written, deleted) = pick(bytes("<html>"), size = 5_000)
        assertFalse(saved)
        assertEquals(0, written.size)
        assertFalse(deleted)
    }
}
