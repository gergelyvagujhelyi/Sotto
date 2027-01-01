package com.sotto.app.media

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Saves a chat's photo outside Sotto, where the gallery and other apps can see it. Only when the
 * user asks: the copy is no longer encrypted by Sotto, and stays when the message goes.
 */
object PhotoSaver {
    /** Where [toGallery] puts photos. */
    private val FOLDER = Environment.DIRECTORY_PICTURES + "/Sotto"

    /** Puts [bytes] in the phone's gallery, which needs no permission; false when it couldn't. */
    suspend fun toGallery(resolver: ContentResolver, bytes: ByteArray, sentAtMillis: Long): Boolean = withContext(Dispatchers.IO) {
        val mime = pictureMime(bytes) ?: return@withContext false
        val pictures = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        addToGallery(resolver, pictures, FOLDER, fileName(mime, sentAtMillis), mime) { it.write(bytes) }
    }

    /** Puts what [write] writes in [collection] as [name]; false, and nothing there, when it couldn't. */
    internal fun addToGallery(
        resolver: ContentResolver, collection: Uri, folder: String, name: String, mime: String, write: (OutputStream) -> Unit,
    ): Boolean = runCatching {
        val row = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            // Hidden from other apps until it's whole.
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, row) ?: error("No gallery row")
        try {
            resolver.openOutputStream(uri)?.use(write) ?: error("No output")
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }.isSuccess

    /** "Sotto_20261229_141503.jpg": when the photo was sent, in the phone's time. */
    fun fileName(mime: String, sentAtMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        return name(if (mime == "image/jpeg") "jpg" else mime.substringAfter('/'), sentAtMillis, zone)
    }

    internal fun name(extension: String, sentAtMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val time = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT).format(Instant.ofEpochMilli(sentAtMillis).atZone(zone))
        return "Sotto_$time.$extension"
    }

    /**
     * What [bytes] really are, or null when not a picture Sotto sends. The message's own type
     * can't be used: a GIF's still is a JPEG, and the type is whatever the sender wrote.
     */
    fun pictureMime(bytes: ByteArray): String? {
        fun has(text: String, at: Int = 0) =
            bytes.size >= at + text.length && text.indices.all { bytes[at + it] == text[it].code.toByte() }
        return when {
            has("\u00FF\u00D8\u00FF") -> "image/jpeg"
            has("GIF87a") || has("GIF89a") -> "image/gif"
            has("RIFF") && has("WEBP", 8) -> "image/webp"
            has("\u0089PNG\r\n") -> "image/png"
            else -> null
        }
    }
}
