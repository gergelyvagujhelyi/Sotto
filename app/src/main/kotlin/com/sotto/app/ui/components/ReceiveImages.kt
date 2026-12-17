package com.sotto.app.ui.components

import android.content.ContentResolver
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

/**
 * Lets a text field take pictures: those the keyboard sends (GIFs, stickers), pasted ones, and
 * ones dropped on it from another app. [onImages] can read them only while it, or what it starts,
 * holds on to the second value: the keyboard's permission ends once nothing does. Text goes into
 * the field as ever.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.receiveImages(onImages: (List<Uri>, lender: Any) -> Unit): Modifier {
    val resolver = LocalContext.current.contentResolver
    val latestOnImages by rememberUpdatedState(onImages)
    val receiver = remember(resolver) {
        ReceiveContentListener { content ->
            val images = mutableListOf<Uri>()
            val rest = content.consume { item ->
                // Only what another app offers to share, never a path.
                val uri = item.uri?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT } ?: return@consume false
                val type = runCatching { resolver.getType(uri) }.getOrNull()
                val image = type?.startsWith("image/") ?: content.hasMediaType(MediaType.Image)
                if (image) images += uri
                image
            }
            if (images.isNotEmpty()) latestOnImages(images, content)
            rest
        }
    }
    return contentReceiver(receiver)
}
