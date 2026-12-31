package com.sotto.app.data.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.GeneralSecurityException
import kotlin.random.Random

class EncryptedMediaTest {
    @get:Rule
    val dir = TemporaryFolder()
    private val key = SegmentedCrypto.newKey()
    private val seg = SegmentedCrypto.SEGMENT

    private fun sealed(plain: ByteArray): File = dir.newFile().also { file ->
        file.outputStream().use { SegmentedCrypto.encrypt(plain.inputStream(), it, key) }
    }

    private fun EncryptedMedia.Reader.at(position: Long, count: Int): ByteArray {
        val out = ByteArray(count)
        var done = 0
        while (done < count) {
            val n = read(position + done, out, done, count - done)
            if (n < 0) break
            done += n
        }
        return out.copyOf(done)
    }

    @Test
    fun `any part reads the same as the whole`() {
        for (size in listOf(1, 100, seg - 1, seg, seg + 1, 2 * seg, 3 * seg + 100)) {
            val plain = Random.nextBytes(size)
            EncryptedMedia(sealed(plain), key, size.toLong()).open().use { reader ->
                assertEquals(size.toLong(), reader.length)
                assertArrayEquals("size $size", plain, reader.at(0, size + 10))
                // Backwards too, as a player does that finds the index at the end.
                for (from in listOf(size - 1, size / 2, 0)) {
                    assertArrayEquals(plain.copyOfRange(from, minOf(size, from + 70_000)), reader.at(from.toLong(), 70_000))
                }
                assertEquals(-1, reader.read(size.toLong(), ByteArray(4), 0, 4))
            }
        }
    }

    @Test
    fun `the padding is not read or written`() {
        val plain = Random.nextBytes(seg + 500)
        val media = EncryptedMedia(sealed(plain + ByteArray(300)), key, plain.size.toLong())
        media.open().use { assertArrayEquals(plain, it.at(0, plain.size + 300)) }
        assertArrayEquals(plain, ByteArrayOutputStream().also(media::writeTo).toByteArray())
    }

    @Test
    fun `a size larger than the file ends where the file does`() {
        val plain = Random.nextBytes(500)
        EncryptedMedia(sealed(plain), key, 9_000).open().use { assertArrayEquals(plain, it.at(0, 9_000)) }
    }

    @Test
    fun `a changed or shortened file isn't played`() {
        val plain = Random.nextBytes(3 * seg)
        val good = sealed(plain).readBytes()
        fun media(bytes: ByteArray) = EncryptedMedia(dir.newFile().apply { writeBytes(bytes) }, key, plain.size.toLong())

        val changed = good.copyOf().also { it[SegmentedCrypto.HEADER + seg + 16 + 5]++ }
        media(changed).open().use { reader ->
            assertArrayEquals(plain.copyOf(seg), reader.at(0, seg))
            assertThrows(GeneralSecurityException::class.java) { reader.at(seg.toLong(), 10) }
        }
        // Cut off between two segments: the new last one wasn't sealed as the last.
        media(good.copyOf(SegmentedCrypto.HEADER + 2 * (seg + 16))).open().use { reader ->
            assertThrows(GeneralSecurityException::class.java) { reader.at(seg.toLong(), 10) }
        }
        assertThrows(GeneralSecurityException::class.java) { media(ByteArray(10)).open() }
        assertThrows(GeneralSecurityException::class.java) { media(good.copyOf().also { it[0] = 9 }).open() }
    }
}
