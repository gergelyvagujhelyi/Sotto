package com.sotto.app.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.core.graphics.scale
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.sotto.app.data.media.FileNames
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What a picked video is. [size] is -1, and the others 0, when this phone can't tell. */
class VideoInfo(
    val name: String,
    val size: Long,
    val durationMs: Long,
    /** The shorter of its width and height, in pixels. */
    val shortSide: Int,
    val frame: Bitmap? = null,
)

/** How a video is compressed. [shortSide] null: its picture keeps its size. */
data class VideoPlan(val shortSide: Int?, val videoBitrate: Int, val estimatedBytes: Long) {
    /** For another try, after this one made [madeBytes] where only [maxBytes] may be. */
    fun smaller(madeBytes: Long, maxBytes: Long) = copy(videoBitrate = (videoBitrate * 0.9 * maxBytes / madeBytes).toInt())
}

/** What can be done with a picked video. */
sealed interface VideoChoice {
    /** Compressed, or as it is if [originalFits]. */
    data class Compress(val plan: VideoPlan, val originalFits: Boolean) : VideoChoice
    /** Only as it is: compressing would gain little, or this phone can't read it. */
    data object AsItIs : VideoChoice
    /** Too large, even compressed. */
    data object TooLarge : VideoChoice

    companion object {
        private const val HIGH_SIDE = 720
        private const val LOW_SIDE = 480
        private const val BEST_BITRATE = 2_000_000L
        /** Below this, 720p looks worse than 480p. */
        private const val HIGH_SIDE_BITRATE = 1_200_000L
        private const val LEAST_BITRATE = 500_000L
        const val AUDIO_BITRATE = 128_000
        /** A phone's encoder only roughly keeps to its bit rate, so a long video aims below the limit. */
        private const val FILL = 0.9
        /** Not worth the wait and the loss unless it saves a fifth. */
        private const val WORTH = 0.8

        /** For [video], when a file may have [maxBytes]: a long one is compressed more, so it fits. */
        fun of(video: VideoInfo, maxBytes: Long): VideoChoice {
            val fits = video.size <= maxBytes
            val asItIs = if (fits) AsItIs else TooLarge
            if (video.durationMs <= 0 || video.shortSide <= 0) return asItIs
            val seconds = video.durationMs / 1000.0
            val room = (maxBytes * FILL * 8 / seconds).toLong() - AUDIO_BITRATE
            if (room < LEAST_BITRATE) return asItIs
            val bitrate = minOf(BEST_BITRATE, room)
            val estimate = ((bitrate + AUDIO_BITRATE) / 8 * seconds).toLong()
            if (fits && video.size > 0 && estimate > video.size * WORTH) return AsItIs
            val side = if (bitrate >= HIGH_SIDE_BITRATE) HIGH_SIDE else LOW_SIDE
            return Compress(VideoPlan(side.takeIf { it < video.shortSide }, bitrate.toInt(), estimate), fits)
        }
    }
}

/**
 * Compresses a picked video on the phone before it's encrypted (ADR-29): H.264 and AAC in an MP4,
 * which every phone plays, at most 30 frames a second, HDR turned into ordinary colours. Only
 * which way is up is kept of its metadata: the place and time stay on the phone, as with photos.
 */
@OptIn(UnstableApi::class)
object VideoShrinker {
    private const val FRAME_RATE = 30f
    private const val PROGRESS_MS = 200L
    private const val FRAME_SIDE = 1280

    /** The folders of compressed videos not handed over yet. */
    private val held: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What the compressed copy of the video [name] is called. */
    fun mp4Name(name: String): String = FileNames.clean(name.substringBeforeLast('.') + ".mp4")

    private fun dir(context: Context) = File(context.cacheDir, "video")

    /** Reads what [uri] is, with a frame of it to show. */
    suspend fun read(context: Context, uri: Uri): VideoInfo = withContext(Dispatchers.IO) {
        var name = "video.mp4"
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        var durationMs = 0L
        var shortSide = 0
        var frame: Bitmap? = null
        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0L
                durationMs = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
                shortSide = minOf(
                    number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                    number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT),
                ).toInt()
                val longSide = maxOf(
                    number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                    number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT),
                ).toInt()
                frame = retriever.frame(minOf(1_000_000L, durationMs * 500), minOf(longSide, FRAME_SIDE))
            } finally {
                runCatching { retriever.release() }
            }
        }
        VideoInfo(name, size, durationMs, shortSide, frame)
    }

    /** The frame at [timeUs], at most [side] pixels long: a whole 8K one is too large to draw. */
    private fun MediaMetadataRetriever.frame(timeUs: Long, side: Int): Bitmap? {
        val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        if (side <= 0) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) return getScaledFrameAtTime(timeUs, option, side, side)
        val whole = getFrameAtTime(timeUs, option) ?: return null
        val scale = side.toFloat() / maxOf(whole.width, whole.height)
        if (scale >= 1f) return whole
        return whole.scale((whole.width * scale).toInt().coerceAtLeast(1), (whole.height * scale).toInt().coerceAtLeast(1))
    }

    /**
     * The video at [uri] compressed by [plan] into a file of its own, which the caller deletes with
     * [release]. Cancelling stops it. Throws if this phone can't do it.
     */
    suspend fun compress(context: Context, uri: Uri, plan: VideoPlan, onProgress: (Float) -> Unit): File {
        val folder = File(dir(context), UUID.randomUUID().toString())
        held.add(folder.path)
        val out = File(folder, "out.mp4") // not its own name, which may be too long for a file
        try {
            withContext(Dispatchers.IO) { if (!folder.mkdirs()) throw java.io.IOException("No room for the video") }
            // Transformer is used from one thread with a looper: the main one. The work is on its own threads.
            withContext(Dispatchers.Main) { export(context, uri, out, plan, onProgress) }
            return out
        } catch (e: Throwable) {
            release(out)
            throw e
        }
    }

    /** Frames a second at [uri], on average; endless when this phone can't tell. */
    private suspend fun frameRate(context: Context, uri: Uri): Float = withContext(Dispatchers.IO) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    fun number(key: Int) = retriever.extractMetadata(key)?.toFloatOrNull()?.takeIf { it > 0 }
                    val frames = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                    val ms = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    if (frames != null && ms != null) return@runCatching frames * 1000 / ms
                } finally {
                    runCatching { retriever.release() }
                }
            }
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                (0 until extractor.trackCount).map(extractor::getTrackFormat)
                    .firstOrNull { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") && it.containsKey(MediaFormat.KEY_FRAME_RATE) }
                    ?.getInteger(MediaFormat.KEY_FRAME_RATE)?.toFloat()
            } finally {
                extractor.release()
            }
        }.getOrNull() ?: Float.POSITIVE_INFINITY
    }

    private suspend fun export(context: Context, uri: Uri, out: File, plan: VideoPlan, onProgress: (Float) -> Unit) = coroutineScope {
        val done = CompletableDeferred<Unit>()
        val encoders = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(plan.videoBitrate).build())
            .setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(VideoChoice.AUDIO_BITRATE).build())
            .build()
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoders)
            .setMuxerFactory(InAppMp4Muxer.Factory { entries -> entries.retainAll { it is Mp4OrientationData } })
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    done.complete(Unit)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    done.completeExceptionally(exportException)
                }
            })
            .build()
        val effects = listOfNotNull(
            // Only where there are too many: it leaves out the very last one, which may be on for seconds in a recorded screen.
            FrameDropEffect.createDefaultFrameDropEffect(FRAME_RATE).takeIf { frameRate(context, uri) > FRAME_RATE + 1 },
            plan.shortSide?.let(Presentation::createForShortSide),
        )
        val item = EditedMediaItem.Builder(MediaItem.fromUri(uri)).setEffects(Effects(emptyList(), effects)).build()
        val composition = Composition.Builder(EditedMediaItemSequence.Builder(item).build())
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
        val progress = launch {
            val holder = ProgressHolder()
            while (true) {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress / 100f)
                delay(PROGRESS_MS)
            }
        }
        try {
            transformer.start(composition, out.path)
            done.await()
        } catch (e: Throwable) {
            transformer.cancel()
            throw e
        } finally {
            progress.cancel()
        }
    }

    /** Deletes a file [compress] made. */
    fun release(file: File) {
        val folder = file.parentFile ?: return
        folder.deleteRecursively()
        held.remove(folder.path)
    }

    /** At start: what the process before didn't live to send. Not what was made since. */
    fun clear(context: Context) {
        dir(context).listFiles()?.filter { it.path !in held }?.forEach { it.deleteRecursively() }
    }

    /** Everything, for wiping the app. */
    fun deleteAll(context: Context) {
        dir(context).deleteRecursively()
        held.clear()
    }
}
