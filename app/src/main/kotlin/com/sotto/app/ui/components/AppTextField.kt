package com.sotto.app.ui.components

import android.content.ContentResolver
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.sotto.app.ui.theme.SottoTheme
import kotlinx.coroutines.launch

/**
 * The app's text field: a filled capsule whose outline takes the accent colour while
 * focused. With an [errorMessage] it keeps a red outline (also while focused) and
 * reports the error to accessibility services.
 */
@Composable
fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    singleLine: Boolean = false,
    maxLines: Int = Int.MAX_VALUE,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    errorMessage: String? = null,
    shape: Shape = FieldShape,
    minHeight: Dp = FieldMinHeight,
    contentPadding: PaddingValues = FieldPadding,
    trailing: (@Composable () -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    FieldFrame(modifier, focused = focused && enabled, error = errorMessage != null, shape = shape) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = minHeight)
                .semantics { if (errorMessage != null) error(errorMessage) },
            enabled = enabled,
            textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            interactionSource = interaction,
            singleLine = singleLine,
            maxLines = if (singleLine) 1 else maxLines,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            decorationBox = { innerTextField ->
                FieldContent(placeholder.takeIf { value.isEmpty() }, enabled, contentPadding, innerTextField)
            },
        )
        trailing?.invoke()
    }
}

/**
 * The same field for writing a message: it takes pictures too. [onImages] gets those the keyboard
 * sends (GIFs, stickers), pasted ones, and ones dropped on it from another app. They can be read
 * only until it returns. Text goes into the field as ever.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppTextField(
    state: TextFieldState,
    placeholder: String,
    onImages: suspend (List<Uri>) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val latestOnImages by rememberUpdatedState(onImages)
    // Held while its pictures are read: the keyboard's permission to read them ends once nothing
    // holds what it sent.
    val reading = remember { mutableSetOf<TransferableContent>() }
    val receiver = remember(resolver, scope) {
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
            if (images.isNotEmpty()) {
                reading += content
                scope.launch {
                    try {
                        latestOnImages(images)
                    } finally {
                        reading -= content
                    }
                }
            }
            rest
        }
    }
    FieldFrame(modifier, focused = focused && enabled, error = false, shape = FieldShape) {
        BasicTextField(
            state = state,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = FieldMinHeight)
                .then(if (enabled) Modifier.contentReceiver(receiver) else Modifier),
            enabled = enabled,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            interactionSource = interaction,
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = maxLines),
            keyboardOptions = keyboardOptions,
            decorator = { innerTextField ->
                FieldContent(placeholder.takeIf { state.text.isEmpty() }, enabled, FieldPadding, innerTextField)
            },
        )
    }
}

private val FieldShape = RoundedCornerShape(26.dp)
private val FieldMinHeight = 52.dp
private val FieldPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp)

/** The filled capsule and its outline. */
@Composable
private fun FieldFrame(modifier: Modifier, focused: Boolean, error: Boolean, shape: Shape, content: @Composable RowScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val border = when {
        error -> BorderStroke(1.5.dp, colors.error)
        focused -> BorderStroke(1.5.dp, colors.primary)
        else -> BorderStroke(1.dp, colors.outlineVariant)
    }
    Box(
        modifier
            .clip(shape)
            .background(if (SottoTheme.colors.isDark) colors.surfaceContainerHigh else colors.surfaceContainerLowest)
            .border(border, shape),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/** The text with the padding around it, and the [placeholder] (null once something is typed). */
@Composable
private fun FieldContent(placeholder: String?, enabled: Boolean, contentPadding: PaddingValues, innerTextField: @Composable () -> Unit) {
    // Squeezed (over the keyboard with the phone on its side), the padding above
    // and below gives way to the text: with ordinary padding the line being
    // typed was cut instead.
    val direction = LocalLayoutDirection.current
    Box(
        Modifier
            .padding(
                start = contentPadding.calculateStartPadding(direction),
                end = contentPadding.calculateEndPadding(direction),
            )
            .paddingThatGivesWay(
                top = contentPadding.calculateTopPadding(),
                bottom = contentPadding.calculateBottomPadding(),
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (placeholder != null) {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 0.9f else 0.55f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        innerTextField()
    }
}
