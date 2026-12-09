package com.sotto.app.ui.chat

import com.sotto.app.R
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.namedText
import org.junit.Assert.assertEquals
import org.junit.Test

/** The chat's notices name the person ("Bjorn deleted their account"), and say "They" without a name. */
class NamedNoticeTest {
    @Test
    fun `a name goes into the named text`() {
        assertEquals(
            UiText.res(R.string.chat_error_peer_deleted_named, "Bjorn"),
            namedText("Bjorn", R.string.chat_error_peer_deleted_named, R.string.chat_error_peer_deleted),
        )
    }

    @Test
    fun `no name or a blank one keeps the text without a name`() {
        for (name in listOf(null, "", "  ")) {
            assertEquals(
                UiText.res(R.string.chat_error_keys_rotated),
                namedText(name, R.string.chat_error_keys_rotated_named, R.string.chat_error_keys_rotated),
            )
        }
    }
}
