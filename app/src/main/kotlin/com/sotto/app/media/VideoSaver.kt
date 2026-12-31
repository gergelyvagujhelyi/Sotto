package com.sotto.app.media

import android.content.ContentResolver
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import com.sotto.app.data.media.EncryptedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Saves a chat's video outside Sotto when the user asks, as [PhotoSaver] does a photo. */
object VideoSaver {
    private val FOLDER = Environment.DIRECTORY_MOVIES + "/Sotto"

    /** The type to save it under and its name's ending. The type is whatever the sender wrote: one Android doesn't know is taken as MP4. */
    fun typeOf(mime: String): Pair<String, String> {
        val extension = if (mime.startsWith("video/")) MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) else null
        return if (extension != null) mime to extension else "video/mp4" to "mp4"
    }

    fun fileName(mime: String, sentAtMillis: Long): String = PhotoSaver.name(typeOf(mime).second, sentAtMillis)

    /** Puts it in the phone's gallery; false when it couldn't. */
    @RequiresApi(29)
    suspend fun toGallery(resolver: ContentResolver, video: EncryptedMedia, mime: String, sentAtMillis: Long): Boolean = withContext(Dispatchers.IO) {
        val videos = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        PhotoSaver.addToGallery(resolver, videos, FOLDER, fileName(mime, sentAtMillis), typeOf(mime).first, video::writeTo)
    }
}
