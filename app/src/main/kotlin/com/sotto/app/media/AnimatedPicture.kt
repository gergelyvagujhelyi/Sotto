package com.sotto.app.media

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
         * frame), or is larger than [maxPixels]. A file that is cut off or damaged part of the
         * way through is taken up to there, as browsers do, if at least two frames came before.
         */
        fun read(file: ByteArray, maxPixels: Long = MAX_PIXELS): AnimatedPicture? {
            val out = Output(file.size)
            val info = parse(file, maxPixels, out) ?: return null
            return AnimatedPicture(out.bytes(), info.mime, info.width, info.height, info.durationMs.coerceAtLeast(1))
        }

        /**
         * Whether [file], from another phone, can be given to Android to play: a moving picture,
         * whole from its first byte to its last, as [read] makes them, and not too large.
         */
        fun isPlayable(file: ByteArray): Boolean = parse(file, MAX_PIXELS, null) != null

        private class Info(val mime: String, val width: Int, val height: Int, val durationMs: Long)

        /** Collects the cleaned file, mostly no longer than [size]; one exactly that long isn't copied again. */
        private class Output(size: Int) {
            private var array = ByteArray(size)
            var length = 0
                private set

            fun write(from: ByteArray, start: Int, end: Int) {
                room(end - start)
                from.copyInto(array, length, start, end)
                length += end - start
            }

            fun write(vararg values: Int) {
                room(values.size)
                values.forEach { array[length++] = it.toByte() }
            }

            /** Puts [value] at [at], lowest byte first, in the four bytes written there before. */
            fun patch32(at: Int, value: Int) {
                for (i in 0..3) array[at + i] = (value ushr (8 * i)).toByte()
            }

            fun bytes(): ByteArray = if (length == array.size) array else array.copyOf(length)

            private fun room(more: Int) {
                if (length + more > array.size) array = array.copyOf(length + more + 1024)
            }
        }

        /** With [out] null nothing is written, and the file must be whole: what Android reads is what was checked. */
        private fun parse(b: ByteArray, maxPixels: Long, out: Output?): Info? = try {
            when {
                isGif(b) -> parseGif(b, maxPixels, out)
                isWebp(b) -> parseWebp(b, maxPixels, out)
                else -> null
            }?.takeIf { it.width > 0 && it.height > 0 }
        } catch (_: IndexOutOfBoundsException) {
            null // not even a whole header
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

        private fun parseGif(b: ByteArray, maxPixels: Long, out: Output?): Info? {
            fun colours(packed: Int) = if (packed and 0x80 != 0) 3 * (2 shl (packed and 7)) else 0

            /** Where the sub-blocks starting at [from] end, their closing 0 included. */
            fun afterSubBlocks(from: Int): Int {
                var at = from
                while (b.u8(at) != 0) at += 1 + b.u8(at)
                return at + 1
            }

            val width = b.u16(6)
            val height = b.u16(8)
            // A frame may reach past the size the file gives; a decoder may then make room for it.
            var right = width
            var bottom = height
            var at = 13 + colours(b.u8(10))
            if (at > b.size) return null
            out?.write(b, 0, at)
            var frames = 0
            var durationMs = 0L
            // Where the timing and transparency of the next frame are, kept only together with it.
            var control = -1
            var whole = false
            try {
                while (true) {
                    val start = at
                    when (b.u8(at)) {
                        0x3B -> {
                            whole = at == b.size - 1
                            break
                        }
                        0x21 -> {
                            val label = b.u8(at + 1)
                            at = afterSubBlocks(at + 2)
                            when (label) {
                                0xF9 -> control = if (b.u8(start + 2) == 4) start else -1
                                0xFF -> if (b.u8(start + 2) == 11 && String(b, start + 3, 11, Charsets.ISO_8859_1) in LOOPS) {
                                    // How often it repeats, and nothing else that stands there.
                                    if (b.u8(start + 14) == 3 && b.u8(start + 15) == 1) {
                                        out?.write(b, start, start + 18)
                                        out?.write(0)
                                    }
                                }
                                // Text drawn over the picture, which no decoder draws: its timing goes with it.
                                0x01 -> control = -1
                            }
                        }
                        0x2C -> {
                            // The frame's place and colours, a byte of the compression's, then its pixels.
                            at = afterSubBlocks(at + 10 + colours(b.u8(at + 9)) + 1)
                            right = maxOf(right, b.u16(start + 1) + b.u16(start + 5))
                            bottom = maxOf(bottom, b.u16(start + 3) + b.u16(start + 7))
                            val delayMs = if (control >= 0) b.u16(control + 4) * 10L else 0L
                            if (control >= 0) {
                                out?.write(b, control, control + 7)
                                out?.write(0)
                            }
                            out?.write(b, start, at)
                            frames++
                            // No time given: shown for a tenth of a second, as browsers do.
                            durationMs += if (delayMs == 0L) 100 else delayMs
                            control = -1
                        }
                        // Some encoders leave a stray 0 between blocks.
                        0 -> {
                            if (out == null) return null
                            at++
                        }
                        else -> break
                    }
                }
            } catch (_: IndexOutOfBoundsException) {
                // Cut off: the frames before that are whole.
            }
            if (out == null && !whole) return null
            out?.write(0x3B)
            if (frames < 2 || right.toLong() * bottom > maxPixels) return null
            return Info("image/gif", width, height, durationMs)
        }

        // ── WebP ─────────────────────────────────────────────────────────

        private const val WEBP_ANIMATED = 0x02
        private const val WEBP_XMP = 0x04
        private const val WEBP_EXIF = 0x08

        private fun parseWebp(b: ByteArray, maxPixels: Long, out: Output?): Info? {
            // Only the extended format moves; its header comes first.
            if (!b.startsWith("VP8X", 12) || b.u32(16) != 10L) return null
            val flags = b.u8(20)
            if (flags and WEBP_ANIMATED == 0) return null
            val width = b.u24(24) + 1
            val height = b.u24(27) + 1
            if (width.toLong() * height > maxPixels) return null
            val whole = 8 + b.u32(4) == b.size.toLong()
            val end = minOf(8 + b.u32(4), b.size.toLong()).toInt()

            /**
             * Calls [each] with the name, start and end (its padding not included) of every chunk
             * between [from] and [to]; false when the last one is cut off.
             */
            fun chunks(from: Int, to: Int, each: (String, Int, Int) -> Unit): Boolean {
                var at = from
                while (at + 8 <= to) {
                    val stop = at + 8 + b.u32(at + 4)
                    if (stop > to) return false
                    each(String(b, at, 4, Charsets.ISO_8859_1), at, stop.toInt())
                    // Each takes an even number of bytes; the last one's padding may be missing.
                    at = minOf(stop + (stop and 1), to.toLong()).toInt()
                }
                return at == to
            }
            fun copy(start: Int, stop: Int) {
                out?.write(b, start, stop)
                if ((stop - start) % 2 != 0) out?.write(0)
            }

            out?.write(b, 0, 12)
            var frames = 0
            var durationMs = 0L
            val complete = chunks(12, end) { name, start, stop ->
                when (name) {
                    // The header, the colour profile and the loop. Not EXIF, XMP or anything unknown.
                    "VP8X", "ICCP", "ANIM" -> copy(start, stop)
                    "ANMF" -> if (stop - start >= 24) {
                        frames++
                        durationMs += b.u24(start + 8 + 12)
                        // Its place and timing, then its transparency and pixels, nothing else in there.
                        val begin = out?.length ?: 0
                        out?.write(b, start, start + 24)
                        chunks(start + 24, stop) { part, from, to -> if (part == "ALPH" || part == "VP8 " || part == "VP8L") copy(from, to) }
                        out?.patch32(begin + 4, out.length - begin - 8)
                    }
                }
            }
            if (out == null && !(whole && complete)) return null
            if (frames < 2) return null
            out?.patch32(4, out.length - 8)
            out?.patch32(20, flags and (WEBP_XMP or WEBP_EXIF).inv())
            return Info("image/webp", width, height, durationMs)
        }
    }
}
