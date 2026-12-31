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
    class Video(val uri: Uri, val plan: VideoPlan)

    private val dir get() = folder(context)
    private val _ids by lazy { MutableStateFlow(dir.list().orEmpty().toSet()) }
    val ids: StateFlow<Set<String>> get() = _ids.asStateFlow()

    fun add(id: String, video: Video) {
        // The picker's permission ends with the app; this one stays until the video is compressed.
        runCatching { context.contentResolver.takePersistableUriPermission(video.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        dir.mkdirs()
        val json = JSONObject().put("uri", video.uri.toString()).put("bitrate", video.plan.videoBitrate).put("bytes", video.plan.estimatedBytes)
        video.plan.shortSide?.let { json.put("side", it) }
        File(dir, id).writeText(json.toString())
        _ids.update { it + id }
    }

    fun get(id: String): Video? = runCatching {
        val json = JSONObject(File(dir, id).readText())
        Video(
            Uri.parse(json.getString("uri")),
            VideoPlan(json.optInt("side").takeIf { it > 0 }, json.getInt("bitrate"), json.getLong("bytes")),
        )
    }.getOrNull()

    fun remove(id: String) {
        val uri = get(id)?.uri
        File(dir, id).delete()
        _ids.update { it - id }
        // Another message may still need the same video.
        if (uri != null && ids.value.none { get(it)?.uri == uri }) {
            runCatching { context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    /** Forgets those whose message is gone. One just added may have no message yet. */
    fun sweep(keep: Set<String>) {
        val fresh = System.currentTimeMillis() - 10 * 60 * 1000L
        dir.listFiles()?.filter { it.name !in keep && it.lastModified() < fresh }?.forEach { remove(it.name) }
    }

    companion object {
        fun folder(context: Context) = File(context.filesDir, "queued-videos")
    }
}
