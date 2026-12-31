package com.sotto.app.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.sotto.app.data.media.EncryptedMedia
import java.io.IOException
import java.security.GeneralSecurityException

/** Lets the player read [media], decrypting in memory as it plays. */
@OptIn(UnstableApi::class)
class EncryptedDataSource(private val media: EncryptedMedia) : BaseDataSource(/* isNetwork = */ false) {
    private var uri: Uri? = null
    private var reader: EncryptedMedia.Reader? = null
    private var position = 0L
    private var left = 0L

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val opened = readable { media.open() }
        reader = opened
        if (dataSpec.position > opened.length) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        position = dataSpec.position
        left = opened.length - position
        if (dataSpec.length != C.LENGTH_UNSET.toLong()) left = minOf(left, dataSpec.length)
        transferStarted(dataSpec)
        return left
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0L) return C.RESULT_END_OF_INPUT
        val n = readable { reader!!.read(position, buffer, offset, minOf(length.toLong(), left).toInt()) }
        if (n < 0) return C.RESULT_END_OF_INPUT
        position += n
        left -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        val open = reader ?: return
        reader = null
        try {
            open.close()
        } finally {
            transferEnded()
        }
    }

    /** The player understands only an [IOException]; a damaged file fails to decrypt. */
    private inline fun <T> readable(block: () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw IOException(e)
    }
}
