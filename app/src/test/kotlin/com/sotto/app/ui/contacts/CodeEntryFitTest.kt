package com.sotto.app.ui.contacts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * New chat > Enter a share code. The field and the Add contact button under it are kept above
 * the keyboard together where both fit; where they don't, the field being typed into wins.
 */
class CodeEntryFitTest {
    @Test
    fun `upright, the field and the button fit above the keyboard`() {
        // A Galaxy Note 9: the list above the keyboard is 1763 px tall, 360 of them under the
        // top bar; the field, the button and the room under them take 476.
        assertTrue(wholeEntryFits(entryHeight = 476, listHeight = 1763, listTop = 360))
        assertTrue(wholeEntryFits(entryHeight = 1403, listHeight = 1763, listTop = 360)) // exactly
    }

    @Test
    fun `on its side, only the field is kept in view`() {
        // The same phone on its side: 530 px above the keyboard, 360 under the top bar.
        assertFalse(wholeEntryFits(entryHeight = 476, listHeight = 530, listTop = 360))
        assertFalse(wholeEntryFits(entryHeight = 1404, listHeight = 1763, listTop = 360)) // one more
    }

    @Test
    fun `before anything is measured, nothing is taken to fit`() {
        assertFalse(wholeEntryFits(entryHeight = 0, listHeight = 0, listTop = 0))
        assertFalse(wholeEntryFits(entryHeight = 0, listHeight = 1763, listTop = 360))
    }
}
