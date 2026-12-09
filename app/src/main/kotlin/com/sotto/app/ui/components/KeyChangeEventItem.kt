package com.sotto.app.ui.components

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PersonOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.sotto.app.R
import com.sotto.app.domain.model.MessageState

/** [named] with the person's name when there is one, [unnamed] ("They …") when there isn't. */
@Composable
fun namedText(name: String?, @StringRes named: Int, @StringRes unnamed: Int): String =
    name?.takeIf { it.isNotBlank() }?.let { stringResource(named, it) } ?: stringResource(unnamed)

@Composable
fun KeyChangeEventItem(
    state: MessageState,
    timestamp: String,
    modifier: Modifier = Modifier,
    /** Who the event is about, "Bjorn changed their keys"; without one it says "They". */
    name: String? = null,
) {
    val isAccountDeleted = state == MessageState.ACCOUNT_DELETED
    val label = when (state) {
        MessageState.KEY_ROTATED_LOCAL -> stringResource(R.string.chat_event_keys_rotated_local)
        MessageState.KEY_ROTATED_REMOTE ->
            namedText(name, R.string.chat_event_keys_rotated_remote_named, R.string.chat_event_keys_rotated_remote)
        MessageState.ACCOUNT_DELETED ->
            namedText(name, R.string.chat_event_account_deleted_named, R.string.chat_event_account_deleted)
        else -> stringResource(R.string.chat_event_keys_changed)
    }
    val colors = MaterialTheme.colorScheme
    SystemEventPill(
        icon = if (isAccountDeleted) Icons.Rounded.PersonOff else Icons.Rounded.Key,
        iconTint = if (isAccountDeleted) colors.error else colors.tertiary,
        iconDescription = label,
        text = "$label · $timestamp",
        modifier = modifier,
    )
}
