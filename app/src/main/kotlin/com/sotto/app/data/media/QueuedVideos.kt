package com.sotto.app.data.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.sotto.app.media.VideoPlan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File

/**
 * Videos in a chat already, whose compressing the background job still has to do or finish: where
 * each is and how to compress it, by message id. On disk, so it goes on after the app was ended.
 */
internal class QueuedVideos(private val context: Context) {
    /**
     * Since the last tap on send or retry: how often compressing it [failed], and how often it was
     * [started] without coming to an end (Android stopped it, or the app ended, perhaps because of it).
     */
    data class Video(val uri: Uri, val plan: VideoPlan, val failed: Int = 0, val started: Int = 0)

    private val dir get() = folder(context)
    private val _ids by lazy { MutableStateFlow(dir.list().orEmpty().toSet()) }
    val ids: StateFlow<Set<String>> get() = _ids.asStateFlow()

    @Synchronized // with remove, which may give up the permission taken here
    fun add(id: String, video: Video) {
        // The picker's permission ends with the app; this one stays until the video is compressed.
        runCatching { context.contentResolver.takePersistableUriPermission(video.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        write(id, video)
        _ids.update { it + id }
    }

    @Synchronized
    fun setTries(id: String, failed: Int, started: Int) {
        val video = get(id) ?: return
        // Not counted, on a full phone, is better than not going on.
        runCatching { write(id, video.copy(failed = failed, started = started)) }
    }

    private fun write(id: String, video: Video) {
        dir.mkdirs()
        val json = JSONObject().put("uri", video.uri.toString()).put("bitrate", video.plan.videoBitrate).put("bytes", video.plan.estimatedBytes).put("failed", video.failed).put("started", video.started)
        video.plan.shortSide?.let { json.put("side", it) }
        // Whole or not at all: cut short, the video couldn't be found any more.
        val whole = File(context.filesDir, "queued-video-$id.tmp")
        try {
            whole.writeText(json.toString())
            if (!whole.renameTo(File(dir, id))) throw java.io.IOException("Couldn't keep it")
        } finally {
            whole.delete()
        }
    }

    fun get(id: String): Video? = runCatching {
        val json = JSONObject(File(dir, id).readText())
        Video(
            Uri.parse(json.getString("uri")),
            VideoPlan(json.optInt("side").takeIf { it > 0 }, json.getInt("bitrate"), json.getLong("bytes")),
            json.optInt("failed"),
            json.optInt("started"),
        )
    }.getOrNull()

    @Synchronized
    fun remove(id: String) {
        val uri = get(id)?.uri
        File(dir, id).delete()
        _ids.update { it - id }
        // Another message may still need the same video.
        if (uri != null && uri !in inUse()) release(uri)
    }

    /** Given up, a permission can't be taken again without picking the video again: a preview counts too. */
    private fun inUse(): Set<Uri> = ids.value.mapNotNullTo(HashSet()) { get(it)?.uri } + previews.values

    private fun release(uri: Uri) {
        runCatching { context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /** Forgets those whose message is gone. One just added may have no message yet. */
    @Synchronized
    fun sweep(keep: Set<String>) {
        val fresh = System.currentTimeMillis() - 10 * 60 * 1000L
        dir.listFiles()?.filter { it.name !in keep && it.lastModified() < fresh }?.forEach { remove(it.name) }
        // Kept for a preview that was closed without sending.
        runCatching {
            val used = inUse()
            context.contentResolver.persistedUriPermissions.map { it.uri }.filter { it !in used }.forEach(::release)
        }
    }

    companion object {
        /** The videos open in a preview now, by the preview. */
        val previews = java.util.concurrent.ConcurrentHashMap<Any, Uri>()

        fun folder(context: Context) = File(context.filesDir, "queued-videos")

        /** Everything, for wiping the app: the lasting permissions to read videos too. */
        fun deleteAll(context: Context) {
            runCatching {
                val resolver = context.contentResolver
                resolver.persistedUriPermissions.filter { it.isReadPermission }.forEach {
                    runCatching { resolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                }
            }
            folder(context).deleteRecursively()
        }
    }
}
