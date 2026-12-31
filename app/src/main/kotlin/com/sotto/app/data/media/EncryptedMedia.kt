package com.sotto.app.data.media

import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * A message's file on this phone, still encrypted ([SegmentedCrypto]), and what reads it: played or
 * saved from here, no decrypted copy is made in Sotto's own storage. [size] is without the padding.
 */
class EncryptedMedia(private val file: File, private val key: ByteArray, private val size: Long) {
    fun open(): Reader = Reader(RandomAccessFile(file, "r"))

    /** Writes all of it to [out], decrypted; throws if the file was changed or cut off. */
    fun writeTo(out: OutputStream) {
        file.inputStream().buffered().use { SegmentedCrypto.decrypt(it, TruncatingOutput(out, size), key) }
    }

    /** Reads from anywhere in the file, decrypting only the segments asked for. For one thread at a time. */
    inner class Reader internal constructor(private val source: RandomAccessFile) : Closeable {
        private val layout = try {
            SegmentedCrypto.Layout.of(source)
        } catch (e: Exception) {
            source.close()
            throw e
        }

        /** The bytes there are to read. */
        val length: Long = minOf(size, layout.plainSize)

        // The segment read last: a player reads a little at a time.
        private var segment = -1L
        private var plain = ByteArray(0)

        /** Reads up to [count] bytes at [position] into [buffer]; -1 at the end. */
        fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (position >= length) return -1
            val wanted = position / SegmentedCrypto.SEGMENT
            if (wanted != segment) {
                plain = layout.read(source, key, wanted)
                segment = wanted
            }
            val from = (position % SegmentedCrypto.SEGMENT).toInt()
            val n = minOf(count.toLong(), (plain.size - from).toLong(), length - position).toInt()
            System.arraycopy(plain, from, buffer, offset, n)
            return n
        }

        override fun close() = source.close()
    }
}
