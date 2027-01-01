package com.sotto.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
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
}
