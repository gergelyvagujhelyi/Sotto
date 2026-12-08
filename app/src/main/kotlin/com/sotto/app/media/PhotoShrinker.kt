package com.sotto.app.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import com.sotto.app.domain.model.MediaPayload
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** A photo ready to send: JPEG bytes and its size in pixels. */
class ShrunkPhoto(val bytes: ByteArray, val width: Int, val height: Int)

/**
 * A picked photo made ready to send: the [normal] copy that travels in the message, and with
 * HD its [full]-size copy (null when it's no bigger than the normal one). [hdFailed]: HD was
 * asked for but couldn't be made (out of memory, say).
 */
class PreparedPhoto(val normal: ShrunkPhoto, val full: ShrunkPhoto?, val hdFailed: Boolean)

/**
 * Shrinks a picked photo to travel inline (ADR-29): at most [MAX_SIDE] px on the long
 * side, turned upright, and re-encoded as JPEG at the best quality that fits in
 * [MediaPayload.MAX_BYTES]. Re-encoding keeps no metadata, so the photo's location,
 * camera and time stay on the phone.
 */
object PhotoShrinker {
    const val MAX_SIDE = 1280
    /** An HD photo's full-size copy: up to 4096 px, at a quality close to the camera's. */
    const val HD_SIDE = 4096
    val HD_QUALITIES = intArrayOf(90, 85, 80)
    private val QUALITIES = intArrayOf(82, 72, 62, 52, 42)

    /**
     * Copies picked photos into this app's cache at once: an album is read one photo at a time
     * over many seconds, and the picker's permission to read them may end with the screen
     * that asked (on older phones). A photo that can't be copied keeps its own address (it
     * fails to open later, and the user hears it). [releasePicked] deletes the copies, and
     * [clearPicked] any a send left behind when the process ended.
     */
    suspend fun holdPicked(context: Context, uris: List<Uri>): List<Uri> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val dir = pickedDir(context).apply { mkdirs() }
            uris.map { uri ->
                runCatching {
                    val file = java.io.File.createTempFile("photo", ".img", dir)
                    try {
                        val input = context.contentResolver.openInputStream(uri) ?: error("unreadable")
                        input.use { i -> file.outputStream().use { i.copyTo(it) } }
                    } catch (e: Exception) {
                        file.delete()
                        throw e
                    }
                    Uri.fromFile(file)
                }.getOrDefault(uri)
            }
        }

    /** Deletes the copies [holdPicked] made: only files in its own folder, never a photo it was given. */
    fun releasePicked(context: Context, uris: List<Uri>) {
        val dir = pickedDir(context).canonicalFile
        uris.filter { it.scheme == "file" }.mapNotNull { uri -> uri.path?.let { java.io.File(it).canonicalFile } }
            .filter { it.parentFile == dir }
            .forEach { it.delete() }
    }

    /** At start, before any send: the copies of a send the process didn't live to finish. */
    fun clearPicked(context: Context) {
        pickedDir(context).listFiles()?.forEach { it.delete() }
    }

    private fun pickedDir(context: Context) = java.io.File(context.cacheDir, "picked")

    /**
     * The photo at [uri] shrunk to send, off the main thread, and with [hd] its full-size copy
     * too. Null when it isn't a picture this phone can decode.
     */
    suspend fun prepare(context: Context, uri: Uri, hd: Boolean): PreparedPhoto? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val normal = runCatching { shrink(context, uri) }.getOrNull() ?: return@withContext null
            val made = if (hd) {
                runCatching {
                    shrink(context, uri, maxBytes = MediaPayload.HD_MAX_BYTES.toInt(), maxSide = HD_SIDE, qualities = HD_QUALITIES)
                }.getOrNull()
            } else {
                null
            }
            // Not for a picture that's no bigger than the normal one anyway.
            val full = made?.takeIf { max(it.width, it.height) > max(normal.width, normal.height) }
            PreparedPhoto(normal, full, hdFailed = hd && made == null)
        }

    /** Null when the file isn't a picture this phone can decode. */
    fun shrink(
        context: Context,
        uri: Uri,
        maxBytes: Int = MediaPayload.MAX_BYTES,
        maxSide: Int = MAX_SIDE,
        qualities: IntArray = QUALITIES,
    ): ShrunkPhoto? {
        val bitmap = decodeUpright(context, uri, maxSide) ?: return null
        var side = maxSide
        while (side >= MIN_SIDE) {
            val scaled = scaleDown(bitmap, side)
            for (quality in qualities) {
                val bytes = ByteArrayOutputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    out.toByteArray()
                }
                if (bytes.size <= maxBytes) {
                    val photo = ShrunkPhoto(bytes, scaled.width, scaled.height)
                    if (scaled !== bitmap) scaled.recycle()
                    bitmap.recycle()
                    return photo
                }
            }
            if (scaled !== bitmap) scaled.recycle()
            side = (side * 0.8f).roundToInt()
        }
        bitmap.recycle()
        return null
    }

    /**
     * The picture at [uri], decoded at least [maxSide] px on its long side where it has
     * that many (a power-of-two step down), and turned upright. Null when it isn't one.
     */
    fun decodeUpright(context: Context, uri: Uri, maxSide: Int): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // A bounds-only decode returns no bitmap, just fills in [bounds].
        val stream = resolver.openInputStream(uri) ?: return null
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            var sample = sampleSize(bounds.outWidth, bounds.outHeight, maxSide)
            // A very large camera picture is decoded smaller, so it (and its upright copy) fit in memory.
            while (bounds.outWidth.toLong() / sample * (bounds.outHeight / sample) > MAX_DECODE_PIXELS) sample *= 2
            inSampleSize = sample
        }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val orientation = runCatching {
            resolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        return upright(bitmap, orientation)
    }

    /** The largest power of two that keeps the long side at or above [target]. */
    internal fun sampleSize(width: Int, height: Int, target: Int): Int {
        var sample = 1
        val long = max(width, height)
        while (long / (sample * 2) >= target) sample *= 2
        return sample
    }

    private fun scaleDown(bitmap: Bitmap, side: Int): Bitmap {
        val long = max(bitmap.width, bitmap.height)
        if (long <= side) return bitmap
        val f = side.toFloat() / long
        return bitmap.scale((bitmap.width * f).roundToInt().coerceAtLeast(1), (bitmap.height * f).roundToInt().coerceAtLeast(1))
    }

    private fun upright(bitmap: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return bitmap
        }
        val turned = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
        if (turned !== bitmap) bitmap.recycle()
        return turned
    }

    private const val MIN_SIDE = 480
    /** About 64 MB as ARGB: a 50 MP photo decodes at half size (still over 4000 px). */
    private const val MAX_DECODE_PIXELS = 16_000_000L
}
