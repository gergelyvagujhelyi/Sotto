package com.sotto.app.data.media

import android.content.Context
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.graphics.scale
import com.sotto.app.connection.PushConditions
import com.sotto.app.connection.PushNetwork
import com.sotto.app.media.VideoInfo
import com.sotto.app.media.VideoPlan
import com.sotto.app.media.VideoShrinker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/** A file encrypted for sending: its key, what it's called, and its sizes. */
data class EncryptedFile(
    val key: ByteArray,
    val name: String,
    val mime: String,
    val size: Long,
    val encryptedSize: Long,
    val thumbnail: ByteArray? = null,
    val durationMs: Long = 0,
)

/**
 * Files sent through the relay's object store (ADR-29). A file is encrypted on the phone
 * into `files/media/<message id>` ([SegmentedCrypto]); that ciphertext is what gets
 * uploaded, what the receiver downloads and keeps, and what both sides decrypt only
 * when the user opens it. The upload and download use the presigned URLs the relay
 * hands out; the relay itself never sees the bytes.
 */
@Singleton
class FileDrop @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val mediaDir: File get() = File(context.filesDir, "media").apply { mkdirs() }

    private val _openedCopies = MutableStateFlow(0L)
    /** Changes each time a copy for opening is made, so ExpirySweeper can time its removal. */
    val openedCopies: StateFlow<Long> = _openedCopies.asStateFlow()
    private val openDir: File get() = File(context.cacheDir, OPEN_DIR).apply { mkdirs() }

    private val _progress = MutableStateFlow<Map<String, Float>>(emptyMap())

    /** Transfers under way, by message id: 0..1. */
    val progress: StateFlow<Map<String, Float>> = _progress.asStateFlow()

    private fun report(messageId: String, value: Float?) {
        _progress.update { if (value == null) it - messageId else it + (messageId to value) }
    }

    /** An encoder may go over the bit rate it was given: then again, with less. */
    private suspend fun compressToFit(messageId: String, video: QueuedVideos.Video, maxBytes: Long): File {
        var plan = video.plan
        repeat(2) {
            val made = VideoShrinker.compress(context, video.uri, plan) { report(messageId, it) }
            if (made.length() <= maxBytes) return made
            plan = plan.smaller(made.length(), maxBytes)
            VideoShrinker.release(made)
        }
        return VideoShrinker.compress(context, video.uri, plan) { report(messageId, it) }
    }

    /** Runs [block]; closes the connection if it's cancelled, as a write or read on a dead network doesn't end by itself. */
    private suspend fun <T> HttpURLConnection.closedOnCancel(block: suspend () -> T): T = kotlinx.coroutines.coroutineScope {
        val watch = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                disconnect()
            }
        }
        try {
            block()
        } finally {
            watch.cancel()
        }
    }

    /** One video at a time: a phone has few encoders. */
    private val compressing = kotlinx.coroutines.sync.Mutex()
    private val queuedVideos by lazy { QueuedVideos(context) }

    /** The messages whose video isn't compressed yet. */
    val uncompressed: StateFlow<Set<String>> get() = queuedVideos.ids

    /**
     * Takes note of the picked video at [uri], which [compressQueued] compresses by [plan] in the
     * background, for the message [messageId]. Returns what that message says of its file until then:
     * the size is a guess.
     */
    suspend fun queueVideo(uri: Uri, video: VideoInfo, plan: VideoPlan, messageId: String): EncryptedFile = withContext(Dispatchers.IO) {
        fileFor(messageId) // a good id
        queuedVideos.add(messageId, QueuedVideos.Video(uri, plan))
        EncryptedFile(
            // Not its own name: a camera's tells when it was filmed.
            SegmentedCrypto.newKey(), "video.mp4", "video/mp4", plan.estimatedBytes, 0,
            video.frame?.let(::thumbJpeg), video.durationMs,
        )
    }

    fun isUncompressed(messageId: String): Boolean = messageId in queuedVideos.ids.value

    /** The message is gone, or its file is made: nothing is left to compress. */
    fun forgetVideo(messageId: String) = queuedVideos.remove(messageId)

    fun forgetTries(messageId: String) = queuedVideos.setTries(messageId, failed = 0, started = 0)

    fun sweepVideos(keep: Set<String>) = queuedVideos.sweep(keep)

    /**
     * Compresses the video [queueVideo] noted into this message's file, encrypted with [key], and
     * returns its size. Stopped or failed, it starts over the next time. [forgetVideo] comes after.
     */
    suspend fun compressQueued(messageId: String, key: ByteArray, maxBytes: Long): Long = compressing.withLock {
        val video = queuedVideos.get(messageId) ?: throw VideoNotCompressedException(IOException("Nothing is known of it"), again = false)
        // It never came to an end: not again and again, from the start each time.
        if (video.started >= MAX_STARTS) {
            queuedVideos.setTries(messageId, failed = 0, started = 0)
            throw VideoNotCompressedException(IOException("Stopped $MAX_STARTS times"), again = false)
        }
        queuedVideos.setTries(messageId, video.failed, video.started + 1)
        report(messageId, 0f)
        try {
            val made = compressToFit(messageId, video, maxBytes)
            try {
                withContext(Dispatchers.IO) {
                    made.inputStream().use { encryptInto(fileFor(messageId), it, key, maxBytes) }
                }
            } finally {
                VideoShrinker.release(made)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: FileTooLargeException) {
            throw e
        } catch (e: Exception) {
            // One more try by itself (another app may have had the encoder), and as many after each tap.
            val again = video.failed == 0
            queuedVideos.setTries(messageId, failed = if (again) 1 else 0, started = 0)
            throw VideoNotCompressedException(e, again)
        } finally {
            report(messageId, null)
        }
    }

    fun fileFor(messageId: String): File {
        require(ID.matches(messageId)) { "Bad message id" }
        return File(mediaDir, messageId)
    }

    /** Encrypts the picked file at [uri] into this message's file; throws if it's bigger than [maxBytes]. */
    suspend fun encrypt(uri: Uri, messageId: String, maxBytes: Long): EncryptedFile = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var name = "file"
        var declared = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) declared = c.getLong(1)
            }
        }
        if (declared > maxBytes) throw FileTooLargeException(maxBytes)
        val mime = resolver.getType(uri)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        val key = SegmentedCrypto.newKey()
        val out = fileFor(messageId)
        val size = (resolver.openInputStream(uri) ?: throw IOException("Can't open the file")).use { encryptInto(out, it, key, maxBytes) }
        val (thumb, ms) = preview(uri, mime)
        EncryptedFile(key, FileNames.clean(name), mime, size, out.length(), thumb, ms)
    }

    /** Encrypts [input] into [out]; returns its size, or throws if that's over [maxBytes]. */
    private fun encryptInto(out: File, input: InputStream, key: ByteArray, maxBytes: Long): Long {
        val tmp = File(out.parentFile, out.name + ".tmp")
        val size = try {
            tmp.outputStream().buffered().use { output ->
                val source = LimitedInput(input, maxBytes)
                SegmentedCrypto.encrypt(PadmeInput(source), output, key)
                source.count
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        if (!tmp.renameTo(out)) {
            tmp.delete()
            throw IOException("Could not store the file")
        }
        return size
    }

    /** A small JPEG preview of a video (a frame from its first second) or a picture, and a video's length. */
    private fun preview(uri: Uri, mime: String): Pair<ByteArray?, Long> = runCatching {
        when {
            mime.startsWith("video/") -> {
                val retriever = android.media.MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    val ms = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    val frame = retriever.getFrameAtTime(minOf(1_000_000L, ms * 500), android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    Pair(frame?.let { thumbJpeg(it) }, ms)
                } finally {
                    runCatching { retriever.release() }
                }
            }
            mime.startsWith("image/") ->
                Pair(com.sotto.app.media.PhotoShrinker.decodeUpright(context, uri, THUMB_SIDE)?.let { thumbJpeg(it) }, 0L)
            else -> Pair(null, 0L)
        }
    }.getOrDefault(Pair(null, 0L))

    /** [bitmap] at most [THUMB_SIDE] px, as JPEG small enough to travel in the message. */
    private fun thumbJpeg(bitmap: android.graphics.Bitmap): ByteArray? {
        val long = maxOf(bitmap.width, bitmap.height)
        val scaled = if (long > THUMB_SIDE) {
            val f = THUMB_SIDE.toFloat() / long
            bitmap.scale((bitmap.width * f).toInt().coerceAtLeast(1), (bitmap.height * f).toInt().coerceAtLeast(1))
        } else {
            bitmap
        }
        for (quality in intArrayOf(70, 55, 40)) {
            val bytes = java.io.ByteArrayOutputStream().use { out ->
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
                out.toByteArray()
            }
            if (bytes.size <= com.sotto.app.domain.model.FilePayload.THUMB_MAX_BYTES) return bytes
        }
        return null
    }

    /** Encrypts [bytes] (an HD photo, say) into the file [name]; returns its key. */
    suspend fun encryptBytes(bytes: ByteArray, name: String): ByteArray = withContext(Dispatchers.IO) {
        val key = SegmentedCrypto.newKey()
        val out = fileFor(name)
        val tmp = File(out.parentFile, out.name + ".tmp")
        try {
            tmp.outputStream().buffered().use { SegmentedCrypto.encrypt(PadmeInput(bytes.inputStream()), it, key) }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        if (!tmp.renameTo(out)) {
            tmp.delete()
            throw IOException("Could not store the file")
        }
        key
    }

    /** The file [name] decrypted into memory (an HD photo), its padding cut off at [size]; null when it isn't here or doesn't decrypt. */
    suspend fun decryptToMemory(name: String, key: ByteArray, size: Long): ByteArray? = withContext(Dispatchers.IO) {
        if (!hasFile(name)) return@withContext null
        runCatching {
            java.io.ByteArrayOutputStream().also { out ->
                fileFor(name).inputStream().buffered().use { SegmentedCrypto.decrypt(it, TruncatingOutput(out, size), key) }
            }.toByteArray()
        }.getOrNull()
    }

    fun newDirectLink(stunUrls: List<String>) = DirectLink(context, stunUrls, onMobileData())

    /** For a file that comes by itself ([mayFetchByItself]): not over mobile data. A VPN hides what it goes over, so there [awaitLeftWifi] ends it. */
    fun newAutomaticLink(stunUrls: List<String>) = DirectLink(context, stunUrls, onMobileData = false)

    /**
     * Mobile data is the network in use, also beneath a VPN; metered or not doesn't matter here.
     * It may be when Android can't tell (the network is just changing): it could be the only one.
     */
    private fun onMobileData(): Boolean = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        PushConditions.networkNow(cm).first !in setOf(PushNetwork.WIFI, PushNetwork.OTHER)
    }.getOrDefault(true)

    /** A file may come by itself, without a tap ([AutomaticFiles]). */
    fun mayFetchByItself(): Boolean = automaticFiles() == AutomaticFiles.COME

    /** Returns once something may come by itself ([mayFetchByItself]): at once, or when the phone is on Wi-Fi again. */
    suspend fun awaitMayFetchByItself() {
        while (!mayFetchByItself()) kotlinx.coroutines.delay(WIFI_BACK_CHECK_MS)
    }

    /** Returns once the phone is on another network, where files don't come by themselves. */
    suspend fun awaitLeftWifi() {
        while (automaticFiles() != AutomaticFiles.STOP) kotlinx.coroutines.delay(NETWORK_CHECK_MS)
    }

    private fun automaticFiles(): AutomaticFiles = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val (network, vpn) = PushConditions.networkNow(cm)
        @Suppress("DEPRECATION") // the only way to see the networks beneath a VPN
        val beneath = if (!vpn) emptyList() else cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }.filter {
            !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        AutomaticFiles.on(
            network = network,
            metered = cm.isActiveNetworkMetered,
            vpn = vpn,
            wifiWorks = beneath.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) },
            mobileWorks = beneath.any { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) },
        )
    }.getOrDefault(AutomaticFiles.WAIT)

    /** Sends this message's encrypted file over [link]. */
    suspend fun sendDirect(name: String, link: DirectLink) {
        val file = fileFor(name)
        val total = file.length()
        report(name, 0f)
        try {
            link.send(file) { done -> report(name, done.toFloat() / total) }
        } finally {
            report(name, null)
        }
    }

    /**
     * Takes the encrypted file over [link] into this message's file, checking every segment
     * first. If the connection breaks, what came is kept: it's the same encrypted file the
     * store gets, so a download from there goes on from that point ([download]). [onArrived]:
     * all of it is here, and the check that follows needs no network.
     */
    suspend fun receiveDirect(name: String, key: ByteArray, expectedSize: Long, link: DirectLink, onArrived: () -> Unit) {
        val out = fileFor(name)
        val tmp = File(out.parentFile, out.name + ".tmp")
        tmp.delete()
        report(name, 0f)
        try {
            tmp.outputStream().buffered().use { output ->
                link.receive(output, expectedSize) { done -> report(name, done.toFloat() / expectedSize) }
            }
            onArrived()
            try {
                withContext(Dispatchers.IO) {
                    tmp.inputStream().buffered().use { SegmentedCrypto.decrypt(it, NullOutput, key) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // stopped, not damaged: what came is kept
            } catch (e: Exception) {
                tmp.delete() // damaged: nothing of it is worth resuming
                throw e
            }
            if (!tmp.renameTo(out)) throw IOException("Could not store the file")
        } finally {
            report(name, null)
        }
    }

    /** Where an upload in parts keeps the ETags of the parts already up, to resume after a break. */
    private fun partsFile(name: String): File = File(File(context.filesDir, "transfers").apply { mkdirs() }, "$name.json")

    /**
     * Uploads the encrypted file [name] in parts of [partSize] bytes, one presigned URL
     * each (in order), skipping parts that went up before (as recorded for [uploadId]).
     * Returns every part's ETag, for the relay to join them.
     */
    suspend fun uploadParts(name: String, uploadId: String, partSize: Long, urls: List<String>): List<String> = withContext(Dispatchers.IO) {
        val file = fileFor(name)
        val total = file.length()
        require(urls.size.toLong() == (total + partSize - 1) / partSize) { "Wrong number of parts" }
        val state = partsFile(name)
        val etags = HashMap<Int, String>()
        runCatching {
            val saved = org.json.JSONObject(state.readText())
            if (saved.optString("upload") == uploadId) {
                val tags = saved.getJSONObject("etags")
                tags.keys().forEach { etags[it.toInt()] = tags.getString(it) }
            }
        }
        fun save() {
            val tags = org.json.JSONObject()
            etags.forEach { (k, v) -> tags.put(k.toString(), v) }
            state.writeText(org.json.JSONObject().put("upload", uploadId).put("etags", tags).toString())
        }
        report(name, 0f)
        try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val buffer = ByteArray(64 * 1024)
                urls.forEachIndexed { index, url ->
                    val number = index + 1
                    val offset = index * partSize
                    val length = minOf(partSize, total - offset)
                    if (etags.containsKey(number)) {
                        if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.d("FileDrop", "Part $number of ${urls.size} already up")
                        report(name, (offset + length).toFloat() / total)
                        return@forEachIndexed
                    }
                    val connection = URL(url).openConnection() as HttpURLConnection
                    try {
                        connection.requestMethod = "PUT"
                        connection.doOutput = true
                        connection.connectTimeout = 20_000
                        connection.readTimeout = 60_000
                        connection.setFixedLengthStreamingMode(length)
                        raf.seek(offset)
                        connection.closedOnCancel {
                            connection.outputStream.use { out ->
                                var left = length
                                while (left > 0) {
                                    ensureActive() // cancelled: not the rest of it first
                                    val n = raf.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                                    if (n < 0) throw IOException("File shorter than expected")
                                    out.write(buffer, 0, n)
                                    left -= n
                                    report(name, (offset + length - left).toFloat() / total)
                                }
                            }
                            val code = connection.responseCode
                            if (code !in 200..299) throw IOException("Part $number refused ($code)")
                            etags[number] = connection.getHeaderField("ETag") ?: throw IOException("No ETag for part $number")
                        }
                        save()
                    } finally {
                        connection.disconnect()
                    }
                }
            }
        } finally {
            report(name, null)
        }
        (1..urls.size).map { etags.getValue(it) }
    }

    /** The upload of [name] is done (or abandoned): its part record goes. */
    fun forgetParts(name: String) {
        partsFile(name).delete()
    }

    /** PUTs this message's encrypted file to [url] (presigned, with its size signed). */
    suspend fun upload(messageId: String, url: String) = withContext(Dispatchers.IO) {
        val file = fileFor(messageId)
        val total = file.length()
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "PUT"
            connection.doOutput = true
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            connection.setFixedLengthStreamingMode(total)
            report(messageId, 0f)
            connection.closedOnCancel {
                file.inputStream().use { input ->
                    connection.outputStream.use { output ->
                        copy(input, output) { done ->
                            ensureActive()
                            report(messageId, done.toFloat() / total)
                        }
                    }
                }
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("Upload refused ($code)")
            }
        } finally {
            connection.disconnect()
            report(messageId, null)
        }
    }

    /**
     * Downloads the encrypted file from [url] into this message's file, after checking
     * every segment decrypts under [key] (so a damaged or swapped file is never kept).
     */
    suspend fun download(messageId: String, url: String, key: ByteArray, expectedSize: Long) = withContext(Dispatchers.IO) {
        val out = fileFor(messageId)
        val tmp = File(out.parentFile, out.name + ".tmp")
        if (finishArrived(messageId, key, expectedSize)) return@withContext
        // What came down before a break is kept, and the download goes on from there.
        val have = tmp.length().takeIf { it in 1 until expectedSize } ?: 0L
        if (have == 0L) tmp.delete()
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            if (have > 0) {
                connection.setRequestProperty("Range", "bytes=$have-")
                if (com.sotto.app.BuildConfig.DEBUG) android.util.Log.d("FileDrop", "Resuming download at $have of $expectedSize")
            }
            report(messageId, have.toFloat() / expectedSize)
            val code = connection.responseCode
            if (code == 404) throw FileGoneException()
            if (code !in 200..299) throw IOException("Download refused ($code)")
            // 206: the rest, after what we have; 200: the whole file again.
            val start = if (code == 206) have else 0L
            connection.inputStream.use { input ->
                java.io.FileOutputStream(tmp, start > 0).buffered().use { output ->
                    copy(LimitedInput(input, expectedSize - start), output) { done ->
                        report(messageId, (start + done).toFloat() / expectedSize)
                    }
                }
            }
            if (tmp.length() != expectedSize) throw IOException("Incomplete download")
            try {
                tmp.inputStream().buffered().use { SegmentedCrypto.decrypt(it, NullOutput, key) }
            } catch (e: Exception) {
                // Damaged: start over next time rather than resume it.
                tmp.delete()
                throw e
            }
            if (!tmp.renameTo(out)) throw IOException("Could not store the file")
        } catch (e: FileGoneException) {
            tmp.delete()
            throw e
        } finally {
            connection.disconnect()
            report(messageId, null)
        }
    }

    /**
     * Decrypts this message's file into the cache under its own name, for another app to
     * open it; the copy is removed by [sweepOpened] after a while.
     */
    suspend fun decryptForOpening(messageId: String, key: ByteArray, name: String, size: Long): File = withContext(Dispatchers.IO) {
        val dir = File(openDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val out = File(dir, FileNames.clean(name))
        try {
            fileFor(messageId).inputStream().buffered().use { input ->
                out.outputStream().buffered().use { output -> SegmentedCrypto.decrypt(input, TruncatingOutput(output, size), key) }
            }
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
        _openedCopies.update { it + 1 }
        out
    }

    /**
     * Whether this message's file is here in full. One that came in full but whose check was
     * stopped is checked now, without the network; a damaged one is removed.
     */
    suspend fun finishArrived(messageId: String, key: ByteArray, expectedSize: Long): Boolean = withContext(Dispatchers.IO) {
        val out = fileFor(messageId)
        if (out.isFile) return@withContext true
        val tmp = File(out.parentFile, out.name + ".tmp")
        if (tmp.length() != expectedSize) return@withContext false
        val good = runCatching { tmp.inputStream().buffered().use { SegmentedCrypto.decrypt(it, NullOutput, key) } }.isSuccess
        if (good && tmp.renameTo(out)) return@withContext true
        tmp.delete()
        false
    }

    /** Part of this message's file came already (a download or direct transfer that broke off). */
    fun hasPartial(messageId: String): Boolean = runCatching {
        File(fileFor(messageId).parentFile, "$messageId.tmp").let { it.isFile && it.length() > 0 }
    }.getOrDefault(false)

    fun hasFile(messageId: String): Boolean = runCatching { fileFor(messageId).isFile }.getOrDefault(false)

    /** When the oldest decrypted copy made for opening is due to go (wall clock); null if there's none. */
    fun nextOpenedDue(maxAgeMs: Long = OPENED_MAX_AGE_MS): Long? =
        File(context.cacheDir, OPEN_DIR).listFiles()?.minOfOrNull { it.lastModified() }?.plus(maxAgeMs)

    /** Removes decrypted copies made for opening, once they're older than [maxAgeMs]. */
    fun sweepOpened(maxAgeMs: Long = OPENED_MAX_AGE_MS) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        File(context.cacheDir, OPEN_DIR).listFiles()?.forEach { if (it.lastModified() < cutoff) it.deleteRecursively() }
        // Records of uploads in parts that never finished; the relay dropped them by now.
        val week = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        File(context.filesDir, "transfers").listFiles()?.forEach { if (it.lastModified() < week) it.delete() }
    }

    private fun copy(input: InputStream, output: OutputStream, onProgress: (Long) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var done = 0L
        var lastReport = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            done += n
            if (done - lastReport >= 256 * 1024) {
                onProgress(done)
                lastReport = done
            }
        }
        onProgress(done)
    }

    companion object {
        /** How often compressing a video may be started without coming to an end. */
        private const val MAX_STARTS = 3
        /** How often a file coming by itself looks whether the phone is still on Wi-Fi. */
        private const val NETWORK_CHECK_MS = 1_000L
        /** How often a GIF on screen looks whether it may come by itself now. */
        private const val WIFI_BACK_CHECK_MS = 5_000L
        const val OPEN_DIR = "open"
        private const val THUMB_SIDE = 320
        const val OPENED_MAX_AGE_MS = 60 * 60 * 1000L
        private val ID = Regex("^[A-Za-z0-9-]{1,64}$")
    }
}

class FileTooLargeException(val maxBytes: Long) : IOException("File larger than $maxBytes bytes")
/** This phone couldn't compress a video, or can't read it any more. [again]: worth another try by itself. */
class VideoNotCompressedException(cause: Exception, val again: Boolean) : IOException("Not compressed: ${cause.message}", cause)
class FileGoneException : IOException("The file is no longer on the relay")

private object NullOutput : OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}

/** Fails once more than [max] bytes come through. */
private class LimitedInput(private val input: InputStream, private val max: Long) : InputStream() {
    /** How many bytes came through. */
    var count = 0L
        private set
    override fun read(): Int {
        val b = input.read()
        if (b >= 0 && ++count > max) throw FileTooLargeException(max)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = input.read(b, off, len)
        if (n > 0) {
            count += n
            if (count > max) throw FileTooLargeException(max)
        }
        return n
    }

    override fun close() = input.close()
}

/**
 * Padmé (from the PURB paper): the length a file is padded to so its size gives little
 * away. Sizes are rounded up to a number whose low bits are zero, keeping only about
 * log2(log2(length)) significant bits; the overhead is at most about 12%, and less for
 * larger files.
 */
object Padme {
    fun padded(length: Long): Long {
        if (length < 2) return length
        val e = 63 - java.lang.Long.numberOfLeadingZeros(length)
        val s = 64 - java.lang.Long.numberOfLeadingZeros(e.toLong())
        val lastBits = e - s
        if (lastBits <= 0) return length
        val mask = (1L shl lastBits) - 1
        return (length + mask) and mask.inv()
    }
}

/** [input], then zeros up to its Padmé length (counted once [input] ends). */
internal class PadmeInput(private val input: InputStream) : InputStream() {
    private var count = 0L
    private var padLeft = -1L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (padLeft < 0) {
            val n = input.read(b, off, len)
            if (n >= 0) {
                count += n
                return n
            }
            padLeft = Padme.padded(count) - count
        }
        if (padLeft == 0L) return -1
        val n = minOf(len.toLong(), padLeft).toInt()
        java.util.Arrays.fill(b, off, off + n, 0)
        padLeft -= n
        return n
    }

    override fun close() = input.close()
}

/** Passes the first [limit] bytes on to [out] and drops the rest (a file's padding). */
internal class TruncatingOutput(private val out: OutputStream, private val limit: Long) : OutputStream() {
    private var written = 0L
    override fun write(b: Int) {
        if (written < limit) out.write(b)
        written++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        val keep = (limit - written).coerceIn(0, len.toLong()).toInt()
        if (keep > 0) out.write(b, off, keep)
        written += len
    }

    override fun flush() = out.flush()
}

/** File names from other phones are shown and used to save files, so they're tidied first. */
object FileNames {
    private const val MAX = 120
    private val UNSAFE = Regex("[\\u0000-\\u001f\\u007f/\\\\:*?\"<>|\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]")

    fun clean(name: String): String {
        var n = UNSAFE.replace(name, "_").trim().trim('.')
        if (n.isEmpty()) n = "file"
        if (n.length > MAX) {
            val ext = n.substringAfterLast('.', "").take(10)
            n = n.take(MAX - ext.length - 1).trimEnd() + if (ext.isNotEmpty()) ".$ext" else ""
        }
        return n
    }
}

/**
 * Streaming AES-256-GCM, the construction Tink documents for its streaming AEAD: the
 * file is cut into 64 KiB segments, each sealed under a nonce of a random 7-byte prefix,
 * the segment's 4-byte number and a byte saying whether it's the last. Segments can't be
 * reordered, dropped or cut off without the decryption failing. Layout: a version byte,
 * the prefix, then the sealed segments (each 16 bytes longer than its plaintext).
 */
object SegmentedCrypto {
    const val SEGMENT = 64 * 1024
    private const val TAG = 16
    private const val VERSION: Byte = 1
    private const val PREFIX = 7
    const val HEADER = 1 + PREFIX
    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    /** The encrypted size of [plainSize] bytes. */
    fun encryptedSize(plainSize: Long): Long {
        val segments = maxOf(1L, (plainSize + SEGMENT - 1) / SEGMENT)
        return HEADER + plainSize + segments * TAG
    }

    /** Encrypts all of [input] into [output]; returns the plaintext size. */
    fun encrypt(input: InputStream, output: OutputStream, key: ByteArray): Long {
        val prefix = ByteArray(PREFIX).also { random.nextBytes(it) }
        output.write(VERSION.toInt())
        output.write(prefix)
        var current = ByteArray(SEGMENT)
        var next = ByteArray(SEGMENT)
        var currentLen = readFully(input, current)
        var index = 0
        var total = 0L
        while (true) {
            val nextLen = if (currentLen == SEGMENT) readFully(input, next) else 0
            val last = nextLen == 0
            output.write(cipher(Cipher.ENCRYPT_MODE, key, prefix, index, last).doFinal(current, 0, currentLen))
            total += currentLen
            if (last) break
            val swap = current
            current = next
            next = swap
            currentLen = nextLen
            index++
        }
        return total
    }

    /** Decrypts all of [input] into [output]; throws if anything was changed, reordered or cut off. */
    fun decrypt(input: InputStream, output: OutputStream, key: ByteArray): Long {
        val header = ByteArray(HEADER)
        if (readFully(input, header) != HEADER || header[0] != VERSION) throw GeneralSecurityException("Not a Sotto file")
        val prefix = header.copyOfRange(1, HEADER)
        val size = SEGMENT + TAG
        var current = ByteArray(size)
        var next = ByteArray(size)
        var currentLen = readFully(input, current)
        if (currentLen < TAG) throw GeneralSecurityException("Truncated")
        var index = 0
        var total = 0L
        while (true) {
            val nextLen = if (currentLen == size) readFully(input, next) else 0
            if (nextLen in 1 until TAG) throw GeneralSecurityException("Truncated")
            val last = nextLen == 0
            val plain = cipher(Cipher.DECRYPT_MODE, key, prefix, index, last).doFinal(current, 0, currentLen)
            output.write(plain)
            total += plain.size
            if (last) break
            val swap = current
            current = next
            next = swap
            currentLen = nextLen
            index++
        }
        return total
    }

    /** Where the segments of a file are, for reading them in any order. */
    internal class Layout private constructor(private val prefix: ByteArray, private val sealedSize: Long) {
        private val segments = (sealedSize + SEGMENT + TAG - 1) / (SEGMENT + TAG)
        val plainSize: Long = sealedSize - segments * TAG

        /** Decrypts segment [index]; throws if it was changed, or isn't the last one where the file ends. */
        fun read(source: RandomAccessFile, key: ByteArray, index: Long): ByteArray {
            val start = index * (SEGMENT + TAG)
            val sealed = ByteArray(minOf((SEGMENT + TAG).toLong(), sealedSize - start).toInt())
            source.seek(HEADER + start)
            source.readFully(sealed)
            return cipher(Cipher.DECRYPT_MODE, key, prefix, index.toInt(), last = index == segments - 1).doFinal(sealed)
        }

        companion object {
            fun of(source: RandomAccessFile): Layout {
                val header = ByteArray(HEADER)
                val sealedSize = source.length() - HEADER
                if (sealedSize < TAG) throw GeneralSecurityException("Truncated")
                source.seek(0)
                source.readFully(header)
                if (header[0] != VERSION) throw GeneralSecurityException("Not a Sotto file")
                if (sealedSize % (SEGMENT + TAG) in 1 until TAG) throw GeneralSecurityException("Truncated")
                return Layout(header.copyOfRange(1, HEADER), sealedSize)
            }
        }
    }

    private fun cipher(mode: Int, key: ByteArray, prefix: ByteArray, index: Int, last: Boolean): Cipher {
        val nonce = ByteArray(12)
        System.arraycopy(prefix, 0, nonce, 0, PREFIX)
        nonce[7] = (index ushr 24).toByte()
        nonce[8] = (index ushr 16).toByte()
        nonce[9] = (index ushr 8).toByte()
        nonce[10] = index.toByte()
        nonce[11] = if (last) 1 else 0
        return MediaCrypto.cipher().apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce)) }
    }

    /** Reads until [buffer] is full or the stream ends; returns how much was read. */
    private fun readFully(input: InputStream, buffer: ByteArray): Int {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }
}
