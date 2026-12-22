package com.sotto.app.data.media

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** A file all of which came, but whose check was stopped before it was put in its place. */
class FinishArrivedTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val key = ByteArray(32) { 7 }
    private val sealed = ByteArrayOutputStream().also {
        SegmentedCrypto.encrypt(ByteArrayInputStream(ByteArray(200_000) { 1 }), it, key)
    }.toByteArray()
    private val media by lazy { File(folder.root, "media").apply { mkdirs() } }

    private fun finish(): Boolean = runBlocking {
        val context = mockk<Context> { every { filesDir } returns folder.root }
        FileDrop(context).finishArrived("r1", key, sealed.size.toLong())
    }

    @Test
    fun `a whole one is checked and put in its place`() {
        File(media, "r1.tmp").writeBytes(sealed)
        assertTrue(finish())
        assertTrue(sealed.contentEquals(File(media, "r1").readBytes()))
        assertFalse(File(media, "r1.tmp").exists())
    }

    @Test
    fun `a damaged one is removed, to be fetched again`() {
        File(media, "r1.tmp").writeBytes(sealed.copyOf().also { it[100_000] = (it[100_000] + 1).toByte() })
        assertFalse(finish())
        assertEquals(emptyList<String>(), media.list().orEmpty().toList())
    }

    @Test
    fun `part of one stays, for the download to go on from it`() {
        File(media, "r1.tmp").writeBytes(sealed.copyOf(100_000))
        assertFalse(finish())
        assertEquals(100_000L, File(media, "r1.tmp").length())
    }
}
