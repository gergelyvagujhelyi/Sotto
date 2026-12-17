package com.sotto.app.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import com.sotto.app.domain.model.MediaPayload
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** A picture ready to send: its bytes, what they are (a JPEG, mostly), and its size in pixels. */
class ShrunkPhoto(val bytes: ByteArray, val width: Int, val height: Int, val mime: String = "image/jpeg")

/**
 * A picked photo made ready to send: the [normal] copy that travels in the message, and with
 * HD its [full]-size copy (null when it's no bigger than the normal one). [hdFailed]: HD was
 * asked for but couldn't be made (out of memory, say).
 *
 * A moving picture ([durationMs] over 0) goes as it is: as [normal] when it's small enough for
 * the message, otherwise as [full], with a still of it as [normal]. [tooBigToMove]: it was one,
 * but too large, so only the still goes.
 */
class PreparedPhoto(
    val normal: ShrunkPhoto,
    val full: ShrunkPhoto?,
    val hdFailed: Boolean,
    val durationMs: Long = 0,
    val tooBigToMove: Boolean = false,
)

/**
 * Shrinks a picked photo to travel inline (ADR-29): at most [MAX_SIDE] px on the long
 * side, turned upright, and re-encoded as JPEG at the best quality that fits in
 * [MediaPayload.MAX_BYTES]. Re-encoding keeps no metadata, so the photo's location,
 * camera and time stay on the phone. A picture with see-through parts (a sticker) becomes a
 * WebP instead, as a JPEG would turn them black. A moving one isn't re-encoded, only cleaned
 * ([AnimatedPicture]).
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
     * fails to open later, and the user hears it). A copy made before is kept as it is.
     * [releasePicked] deletes the copies, and [clearPicked] any left behind when the process ended.
     */
    suspend fun holdPicked(context: Context, uris: List<Uri>): List<Uri> =
        uris.zip(copyPicked(context, uris)) { uri, copy -> copy ?: uri }

    /** As [holdPicked], with null for a photo that can't be copied. */
    suspend fun copyPicked(context: Context, uris: List<Uri>): List<Uri?> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val dir = pickedDir(context).apply { mkdirs() }
            uris.map { uri ->
                if (isHeld(uri)) return@map uri
                runCatching {
                    val file = java.io.File.createTempFile("photo", ".img", dir)
                    held.add(file.path)
                    try {
                        val input = context.contentResolver.openInputStream(uri) ?: error("unreadable")
                        input.use { i -> file.outputStream().use { i.copyTo(it) } }
                    } catch (e: Exception) {
                        file.delete()
                        held.remove(file.path)
                        throw e
                    }
                    Uri.fromFile(file)
                }.getOrNull()
            }
        }

    /** The copies [holdPicked] made since the app started and [releasePicked] hasn't deleted. */
    private val held: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun isHeld(uri: Uri) = uri.scheme == "file" && uri.path in held

    /** Whether [uri] can still be read: not a copy from before the app was restarted ([clearPicked]). */
    fun isStillHere(uri: Uri): Boolean = uri.scheme != "file" || isHeld(uri)

    /** Deletes the copies [holdPicked] made: only those, never a photo it was given. */
    fun releasePicked(uris: List<Uri>) {
        uris.filter(::isHeld).mapNotNull { it.path }.forEach {
            java.io.File(it).delete()
            held.remove(it)
        }
    }

    /** Copies whose chat ended with them still waiting ([leavePicked]). */
    private val left: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The chat these wait in ended, for good or to be put back by Android. */
    fun leavePicked(uris: List<Uri>) {
        uris.filter(::isHeld).mapNotNullTo(left) { it.path }
    }

    /** A chat opens with [uris] waiting in it: they are its own again, and any others left go. */
    fun claimPicked(uris: List<Uri>) {
        left.removeAll(uris.mapNotNull { it.path }.toSet())
        releasePicked(left.map { Uri.fromFile(java.io.File(it)) })
        left.clear()
    }

    /** At start: the copies the process before didn't live to send. Not those made since. */
    fun clearPicked(context: Context) {
        pickedDir(context).listFiles()?.filter { it.path !in held }?.forEach { it.delete() }
    }

    /** Every copy, those still waiting too, for wiping the app. */
    fun deletePicked(context: Context) {
        pickedDir(context).deleteRecursively()
        held.clear()
    }

    private fun pickedDir(context: Context) = java.io.File(context.cacheDir, "picked")

    /**
     * The photo at [uri] shrunk to send, off the main thread, and with [hd] its full-size copy
     * too. Null when it isn't a picture this phone can decode.
     */
    suspend fun prepare(context: Context, uri: Uri, hd: Boolean): PreparedPhoto? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val moving = movingAt(context, uri)
            if (moving is Moving.Yes) {
                val picture = moving.picture
                val whole = ShrunkPhoto(picture.bytes, picture.width, picture.height, picture.mime)
                if (picture.bytes.size <= MediaPayload.MAX_BYTES) {
                    return@withContext PreparedPhoto(whole, null, hdFailed = false, durationMs = picture.durationMs)
                }
                val still = runCatching { shrink(context, uri) }.getOrNull() ?: return@withContext null
                return@withContext PreparedPhoto(still, whole, hdFailed = false, durationMs = picture.durationMs)
            }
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
            PreparedPhoto(normal, full, hdFailed = hd && made == null, tooBigToMove = moving is Moving.TooBig)
        }

    private sealed interface Moving {
        class Yes(val picture: AnimatedPicture) : Moving
        data object TooBig : Moving
    }

    private fun movingAt(context: Context, uri: Uri): Moving? = try {
        readMoving(context, uri)
    } catch (_: Exception) {
        null // unreadable: the still says so
    } catch (_: OutOfMemoryError) {
        Moving.TooBig
    }

    /** The moving picture at [uri], cleaned, or that it's too large to move; null when it isn't one. Reads all of it only if it's a GIF or WebP. */
    private fun readMoving(context: Context, uri: Uri): Moving? {
        val input = context.contentResolver.openInputStream(uri) ?: return null
        return input.use {
            val data = java.io.DataInputStream(it)
            val head = ByteArray(AnimatedPicture.HEAD_BYTES).also(data::readFully)
            if (!AnimatedPicture.looksLikeOne(head)) return null
            val out = ByteArrayOutputStream().apply { write(head) }
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                if (out.size() + n > MediaPayload.HD_MAX_BYTES) return Moving.TooBig
                out.write(buffer, 0, n)
            }
            val file = out.toByteArray()
            AnimatedPicture.read(file)?.let(Moving::Yes)
                ?: Moving.TooBig.takeIf { AnimatedPicture.read(file, maxPixels = Long.MAX_VALUE) != null }
        }
    }

    /** The moving picture at [uri], for a preview of it; null when it isn't one, or is too large to move. */
    suspend fun movingPicture(context: Context, uri: Uri): AnimatedPicture? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            (movingAt(context, uri) as? Moving.Yes)?.picture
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
        if (isSeeThrough(bitmap)) {
            fit(bitmap, webp(), "image/webp", maxBytes, maxSide, qualities)?.let {
                bitmap.recycle()
                return it
            }
            // Quality only shrinks the colours of a WebP: very grainy transparency never fits. On
            // white then, as a JPEG.
            val flat = createBitmap(bitmap.width, bitmap.height)
            android.graphics.Canvas(flat).apply {
                drawColor(android.graphics.Color.WHITE)
                drawBitmap(bitmap, 0f, 0f, null)
            }
            bitmap.recycle()
            return fit(flat, Bitmap.CompressFormat.JPEG, "image/jpeg", maxBytes, maxSide, qualities).also { flat.recycle() }
        }
        return fit(bitmap, Bitmap.CompressFormat.JPEG, "image/jpeg", maxBytes, maxSide, qualities).also { bitmap.recycle() }
    }

    /** [bitmap] as [format] in at most [maxBytes], at the best size and quality that fits; null when none does. */
    private fun fit(bitmap: Bitmap, format: Bitmap.CompressFormat, mime: String, maxBytes: Int, maxSide: Int, qualities: IntArray): ShrunkPhoto? {
        var side = maxSide
        while (side >= MIN_SIDE) {
            val scaled = scaleDown(bitmap, side)
            for (quality in qualities) {
                val bytes = ByteArrayOutputStream().use { out ->
                    scaled.compress(format, quality, out)
                    out.toByteArray()
                }
                if (bytes.size <= maxBytes) {
                    val photo = ShrunkPhoto(bytes, scaled.width, scaled.height, mime)
                    if (scaled !== bitmap) scaled.recycle()
                    return photo
                }
            }
            if (scaled !== bitmap) scaled.recycle()
            side = (side * 0.8f).roundToInt()
        }
        return null
    }

    @Suppress("DEPRECATION") // WEBP_LOSSY is Android 11's; below a quality of 100 the old one is lossy too.
    private fun webp(): Bitmap.CompressFormat =
        if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP

    /** Whether any of [bitmap] can be seen through. Many opaque pictures (screenshots) only say they could be. */
    private fun isSeeThrough(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (row.any { it ushr 24 != 0xff }) return true
        }
        return false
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
