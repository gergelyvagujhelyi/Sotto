package com.sotto.app.media

import java.io.ByteArrayOutputStream

/**
 * A moving picture, an animated GIF or WebP, as it is sent: its own [bytes] rather than a JPEG of
 * its first frame, but without what else such a file can carry (comments, EXIF, XMP), so it gives
 * away no more than a photo does. [durationMs] is one round of it.
 */
class AnimatedPicture private constructor(
    val bytes: ByteArray,
    val mime: String,
    val width: Int,
    val height: Int,
    val durationMs: Long,
) {
    companion object {
        /**
         * The largest one shown or sent moving. The phone keeps a few whole frames in memory while
         * one plays (16 MB each at this size), and a tiny file can claim an enormous one.
         */
        const val MAX_PIXELS = 4_000_000L

        /** How much of a file [looksLikeOne] needs. */
        const val HEAD_BYTES = 12

        /** Whether a file that starts with [head] is a GIF or WebP, moving or not. */
        fun looksLikeOne(head: ByteArray): Boolean = isGif(head) || isWebp(head)

        /**
         * The moving picture in [file]. Null when it isn't one (another format, or a single
         * frame), is damaged or cut off, or is larger than [maxPixels].
         */
        fun read(file: ByteArray, maxPixels: Long = MAX_PIXELS): AnimatedPicture? = try {
            when {
                isGif(file) -> readGif(file, maxPixels)
                isWebp(file) -> readWebp(file, maxPixels)
                else -> null
            }?.takeIf { it.width > 0 && it.height > 0 }
        } catch (_: IndexOutOfBoundsException) {
            null // ends in the middle of something
        }

        private fun isGif(b: ByteArray) = b.startsWith("GIF87a", 0) || b.startsWith("GIF89a", 0)
        private fun isWebp(b: ByteArray) = b.startsWith("RIFF", 0) && b.startsWith("WEBP", 8)

        private fun ByteArray.startsWith(text: String, at: Int): Boolean =
            size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }

        private fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xff
        private fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
        private fun ByteArray.u24(at: Int): Int = u16(at) or (u8(at + 2) shl 16)
        private fun ByteArray.u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)

        // ── GIF ──────────────────────────────────────────────────────────

        /** The application extensions that say how often it repeats; any other is dropped. */
        private val LOOPS = setOf("NETSCAPE2.0", "ANIMEXTS1.0")

        private fun readGif(b: ByteArray, maxPixels: Long): AnimatedPicture? {
            fun colours(packed: Int) = if (packed and 0x80 != 0) 3 * (2 shl (packed and 7)) else 0

            /** Where the sub-blocks starting at [from] end, their closing 0 included. */
            fun afterSubBlocks(from: Int): Int {
                var at = from
                while (b.u8(at) != 0) at += 1 + b.u8(at)
                return at + 1
            }

            val out = ByteArrayOutputStream(b.size)
            fun keep(from: Int, to: Int) {
                if (to > b.size) throw IndexOutOfBoundsException()
                out.write(b, from, to - from)
            }

            val width = b.u16(6)
            val height = b.u16(8)
            // A frame may reach past the size the file gives; a decoder may then make room for it.
            var right = width
            var bottom = height
            var at = 13 + colours(b.u8(10))
            keep(0, at)
            var frames = 0
            var durationMs = 0L
            // The timing and transparency of the next frame, kept only together with it.
            var control: IntRange? = null
            var delayMs = 0L
            while (b.u8(at) != 0x3B) {
                val start = at
                when (b.u8(at)) {
                    0x21 -> {
                        val label = b.u8(at + 1)
                        at = afterSubBlocks(at + 2)
                        when (label) {
                            0xF9 -> {
                                control = start until at
                                delayMs = b.u16(start + 4) * 10L
                            }
                            0xFF -> {
                                val name = if (b.u8(start + 2) == 11) String(b, start + 3, 11, Charsets.ISO_8859_1) else ""
                                if (name in LOOPS) keep(start, at)
                            }
                            // Text drawn over the picture, which no decoder draws: its timing goes with it.
                            0x01 -> control = null
                        }
                    }
                    0x2C -> {
                        right = maxOf(right, b.u16(at + 1) + b.u16(at + 5))
                        bottom = maxOf(bottom, b.u16(at + 3) + b.u16(at + 7))
                        // The frame's place and colours, a byte of the compression's, then its pixels.
                        at = afterSubBlocks(at + 10 + colours(b.u8(at + 9)) + 1)
                        control?.let { keep(it.first, it.last + 1) }
                        keep(start, at)
                        frames++
                        // No time given: shown for a tenth of a second, as browsers do.
                        durationMs += if (control == null || delayMs == 0L) 100 else delayMs
                        control = null
                    }
                    else -> return null
                }
            }
            out.write(0x3B)
            if (frames < 2 || right.toLong() * bottom > maxPixels) return null
            return AnimatedPicture(out.toByteArray(), "image/gif", width, height, durationMs)
        }

        // ── WebP ─────────────────────────────────────────────────────────

        private const val WEBP_ANIMATED = 0x02
        private const val WEBP_XMP = 0x04
        private const val WEBP_EXIF = 0x08

        private fun readWebp(b: ByteArray, maxPixels: Long): AnimatedPicture? {
            // Only the extended format moves; its header comes first.
            if (!b.startsWith("VP8X", 12)) return null
            val flags = b.u8(20)
            if (flags and WEBP_ANIMATED == 0) return null
            val width = b.u24(24) + 1
            val height = b.u24(27) + 1
            if (width.toLong() * height > maxPixels) return null
            val end = 8 + b.u32(4)
            if (end > b.size) return null

            val out = ByteArrayOutputStream(b.size)
            out.write(b, 0, 12)
            var at = 12
            var frames = 0
            var durationMs = 0L
            while (at + 8 <= end) {
                val size = b.u32(at + 4)
                // Each chunk takes an even number of bytes.
                val next = at + 8 + size + (size and 1)
                if (next > end) return null
                val name = String(b, at, 4, Charsets.ISO_8859_1)
                if (name == "ANMF") {
                    if (size < 16) return null
                    frames++
                    durationMs += b.u24(at + 8 + 12)
                }
                // The header, the colour profile, the loop and the frames. Not EXIF, XMP or anything unknown.
                if (name == "VP8X" || name == "ICCP" || name == "ANIM" || name == "ANMF") {
                    out.write(b, at, (next - at).toInt())
                }
                at = next.toInt()
            }
            if (frames < 2) return null
            val clean = out.toByteArray()
            val riffSize = clean.size - 8
            for (i in 0..3) clean[4 + i] = (riffSize ushr (8 * i)).toByte()
            clean[20] = (flags and (WEBP_XMP or WEBP_EXIF).inv()).toByte()
            return AnimatedPicture(clean, "image/webp", width, height, durationMs.coerceAtLeast(1))
        }
    }
}
