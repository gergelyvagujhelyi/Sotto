package com.sotto.app.ui.components

import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import org.junit.Assert.assertEquals
import org.junit.Test

class CodeKeyboardOptionsTest {
    /**
     * Left unset, Compose asks the keyboard to auto-correct: the share code field did, and "teh_"
     * typed into it became "the_". What the keyboard then does can only be seen on a phone; this
     * pins what the fields for codes ask of it.
     */
    @Test
    fun `a field for a code asks the keyboard not to correct or capitalise what is typed`() {
        val options = codeKeyboardOptions(KeyboardType.Ascii, ImeAction.Go)

        assertEquals(false, options.autoCorrectEnabled)
        assertEquals(KeyboardCapitalization.None, options.capitalization)
    }

    @Test
    fun `it keeps the kind of keyboard and the action key it is given`() {
        val options = codeKeyboardOptions(KeyboardType.Uri, ImeAction.Done)

        assertEquals(KeyboardType.Uri, options.keyboardType)
        assertEquals(ImeAction.Done, options.imeAction)
    }
}
