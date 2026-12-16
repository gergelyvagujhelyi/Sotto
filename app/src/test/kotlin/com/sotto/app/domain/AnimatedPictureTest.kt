package com.sotto.app.domain

import com.sotto.app.media.AnimatedPicture
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/**
 * The pictures under resources/pictures: four frames of 48 x 32 shown for 100, 120, 80 and 200 ms,
 * with a comment and XMP (GIF) or EXIF and XMP (WebP) that say "SECRET".
 */
class AnimatedPictureTest {
    private fun file(name: String) = javaClass.getResourceAsStream("/pictures/$name")!!.readBytes()
    private fun ByteArray.text() = String(this, Charsets.ISO_8859_1)
    private fun ByteArray.with(vararg changes: Pair<Int, Int>) = copyOf().also { c -> changes.forEach { (at, value) -> c[at] = value.toByte() } }

    /** Every frame's pixels, as the JDK reads the GIF. */
    private fun frames(gif: ByteArray): List<List<Int>> {
        val reader = ImageIO.getImageReadersByFormatName("gif").next()
        reader.input = ImageIO.createImageInputStream(ByteArrayInputStream(gif))
        return (0 until reader.getNumImages(true)).map { i ->
            val image = reader.read(i)
            image.getRGB(0, 0, image.width, image.height, null, 0, image.width).toList()
        }
    }

    @Test
    fun `a GIF keeps its frames and loop but not its comment or XMP`() {
        val original = file("moving.gif")
        assertTrue(original.text().contains("SECRET-COMMENT") && original.text().contains("SECRET-XMP"))
        val picture = AnimatedPicture.read(original)!!
        assertEquals("image/gif", picture.mime)
        assertEquals(48 to 32, picture.width to picture.height)
        assertEquals(500, picture.durationMs)
        assertFalse(picture.bytes.text().contains("SECRET"))
        assertTrue(picture.bytes.text().contains("NETSCAPE2.0"))
        assertEquals(4, frames(picture.bytes).size)
        assertEquals(frames(original), frames(picture.bytes))
    }

    @Test
    fun `a WebP keeps its frames but not its EXIF or XMP`() {
        val original = file("moving.webp")
        assertTrue(original.text().contains("SECRET-EXIF") && original.text().contains("SECRET-XMP"))
        val picture = AnimatedPicture.read(original)!!
        assertEquals("image/webp", picture.mime)
        assertEquals(48 to 32, picture.width to picture.height)
        assertEquals(500, picture.durationMs)
        val clean = picture.bytes
        assertFalse(clean.text().contains("SECRET"))
        // Its header no longer promises them, and its size is the new one.
        assertEquals(0, clean[20].toInt() and 0x0c)
        assertEquals(0x02, clean[20].toInt() and 0x02)
        val riff = (0..3).sumOf { (clean[4 + it].toInt() and 0xff) shl (8 * it) }
        assertEquals(clean.size - 8, riff)
        assertEquals(4, Regex("ANMF").findAll(clean.text()).count())
    }

    @Test
    fun `cleaning a clean picture changes nothing`() {
        for (name in listOf("moving.gif", "moving.webp")) {
            val once = AnimatedPicture.read(file(name))!!.bytes
            assertArrayEquals(once, AnimatedPicture.read(once)!!.bytes)
        }
    }

    @Test
    fun `a still picture and other files aren't moving ones`() {
        assertNull(AnimatedPicture.read(file("still.gif")))
        assertNull(AnimatedPicture.read(file("still.webp")))
        assertNull(AnimatedPicture.read("\u00ff\u00d8\u00ff\u00e0 not one of them".toByteArray(Charsets.ISO_8859_1)))
        assertNull(AnimatedPicture.read(ByteArray(0)))
        assertFalse(AnimatedPicture.looksLikeOne(ByteArray(AnimatedPicture.HEAD_BYTES)))
        assertTrue(AnimatedPicture.looksLikeOne(file("still.webp").copyOf(AnimatedPicture.HEAD_BYTES)))
    }

    @Test
    fun `a picture cut off anywhere is refused, never a crash`() {
        for (name in listOf("moving.gif", "moving.webp")) {
            val clean = AnimatedPicture.read(file(name))!!.bytes
            for (length in clean.indices) assertNull("$name cut at $length", AnimatedPicture.read(clean.copyOf(length)))
        }
    }

    @Test
    fun `damaged bytes never crash it`() {
        val random = kotlin.random.Random(7)
        for (name in listOf("moving.gif", "moving.webp")) {
            val original = file(name)
            repeat(5_000) {
                val damaged = original.copyOf()
                repeat(3) { damaged[random.nextInt(damaged.size)] = random.nextInt().toByte() }
                AnimatedPicture.read(damaged)?.let { assertTrue(it.width.toLong() * it.height <= AnimatedPicture.MAX_PIXELS) }
            }
        }
    }

    @Test
    fun `one that claims an enormous size is refused`() {
        // 65535 x 65535 in a file of a few hundred bytes.
        val gif = file("moving.gif").with(6 to 0xff, 7 to 0xff, 8 to 0xff, 9 to 0xff)
        val webp = file("moving.webp").with(24 to 0xff, 25 to 0xff, 27 to 0xff, 28 to 0xff)
        for (picture in listOf(gif, webp)) {
            assertNull(AnimatedPicture.read(picture))
            // Still known for a moving one, so its sender hears why it goes as a still.
            assertNotNull(AnimatedPicture.read(picture, maxPixels = Long.MAX_VALUE))
        }
    }

    @Test
    fun `a GIF with a frame far outside its size is refused`() {
        val clean = AnimatedPicture.read(file("moving.gif"))!!.bytes
        // The first frame's descriptor: 0x2C, then left, top, width and height.
        val at = clean.indices.first { i -> clean[i] == 0x2C.toByte() && AnimatedPicture.read(clean.with(i to 0x2D)) == null && i > 13 }
        assertNotNull(AnimatedPicture.read(clean.with(at + 1 to 1)))
        assertNull(AnimatedPicture.read(clean.with(at + 2 to 0xff, at + 4 to 0xff)))
    }
}
