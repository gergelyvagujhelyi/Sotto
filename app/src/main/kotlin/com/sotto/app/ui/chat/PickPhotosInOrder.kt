package com.sotto.app.ui.chat

import android.content.Context
import android.content.Intent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts

/**
 * The system photo picker, asked to give the photos back in the order they were tapped, so an
 * album goes out in that order. Without the ask it returns them in its own order (seen on the
 * Android 13 test phone). Pickers that know the extra (newer ones) honour it; older pickers and the
 * file chooser used where there is no picker ignore it.
 */
internal class PickPhotosInOrder(maxItems: Int) : ActivityResultContracts.PickMultipleVisualMedia(maxItems) {
    override fun createIntent(context: Context, input: PickVisualMediaRequest): Intent =
        super.createIntent(context, input).apply { putExtra(EXTRA_PICK_IMAGES_IN_ORDER, true) }

    private companion object {
        // MediaStore.EXTRA_PICK_IMAGES_IN_ORDER, by its value: the constant is newer than minSdk.
        const val EXTRA_PICK_IMAGES_IN_ORDER = "android.provider.extra.PICK_IMAGES_IN_ORDER"
    }
}
