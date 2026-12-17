package com.sotto.app.ui.chat

import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.Painter
import com.sotto.app.media.AnimatedPicture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/**
 * The GIF or animated WebP that [load] gives, playing while it's on the screen, as often as the
 * file says. Null until it's ready, while not [wanted], and when it can't play: the bytes aren't
 * a moving picture after all, or the phone has Android 8, which can't play them. The caller
 * shows a still then. [key] names the picture.
 */
@Composable
internal fun rememberMovingPainter(key: Any, wanted: Boolean, load: suspend () -> ByteArray?): Painter? {
    val latestLoad by rememberUpdatedState(load)
    val drawable by produceState<Drawable?>(null, key, wanted) {
        value = null
        if (!wanted || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@produceState
        value = withContext(Dispatchers.Default) { latestLoad()?.let(::decodeMoving) }
    }
    val painter = remember(drawable) { drawable?.let(::MovingPainter) }
    DisposableEffect(painter) {
        painter?.start()
        onDispose { painter?.stop() }
    }
    return painter
}

/** Whether this phone can play one at all: not Android 8. */
@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.P)
internal val playsMovingPictures = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

/** Checked first ([AnimatedPicture]): a small file can claim a size that would fill the memory. */
@RequiresApi(Build.VERSION_CODES.P)
private fun decodeMoving(bytes: ByteArray): Drawable? {
    if (!AnimatedPicture.isPlayable(bytes)) return null
    // Any failure, running out of memory too, leaves the still.
    return runCatching {
        // In memory of its own, not the array: Android 9 reads later frames from an array on a
        // thread that mustn't touch it, which ends the whole app.
        val buffer = ByteBuffer.allocateDirect(bytes.size).put(bytes)
        buffer.flip()
        ImageDecoder.decodeDrawable(ImageDecoder.createSource(buffer))
    }.getOrNull() as? AnimatedImageDrawable
}

/** Draws [drawable], and again each time it has a new frame. */
private class MovingPainter(private val drawable: Drawable) : Painter(), Drawable.Callback {
    private val handler = Handler(Looper.getMainLooper())
    private var frame by mutableIntStateOf(0)

    override val intrinsicSize = Size(drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())

    fun start() {
        drawable.callback = this
        (drawable as Animatable).start()
    }

    fun stop() {
        (drawable as Animatable).stop()
        drawable.callback = null
    }

    override fun DrawScope.onDraw() {
        frame // read here, so a new frame draws this again
        drawIntoCanvas { canvas ->
            // Scaled here: before Android 12 the drawable ignores its bounds and draws at its own size.
            canvas.save()
            canvas.scale(size.width / intrinsicSize.width, size.height / intrinsicSize.height)
            drawable.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
            drawable.draw(canvas.nativeCanvas)
            canvas.restore()
        }
    }

    override fun invalidateDrawable(who: Drawable) {
        frame++
    }

    override fun scheduleDrawable(who: Drawable, what: Runnable, time: Long) {
        handler.postAtTime(what, time)
    }

    override fun unscheduleDrawable(who: Drawable, what: Runnable) {
        handler.removeCallbacks(what)
    }
}
