package com.sotto.app.ui.components

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType

/**
 * The keyboard for a field that takes a code or an address, not words: a share code, an invite
 * link, a relay's address. Compose asks the keyboard to auto-correct unless it is told not to,
 * and a keyboard that does changes what is typed: "teh_" in the share code field became "the_".
 * A changed code finds nobody, and nothing tells the user why.
 */
internal fun codeKeyboardOptions(keyboardType: KeyboardType, imeAction: ImeAction) = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    keyboardType = keyboardType,
    imeAction = imeAction,
)
