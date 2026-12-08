package com.sotto.app.ui.components

import androidx.compose.ui.unit.Constraints
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A text field over the keyboard with the phone on its side gets less height than its text and
 * its padding need. The text is served first and the padding has what is left. The numbers are
 * a Galaxy Note 9's (3.5 px to the dp): a line of text is 84 px, the field's padding 49 above
 * and below, and around the chat's field there are 28 px above and 35 below.
 */
class PaddingThatGivesWayTest {
    @Test
    fun `the content is offered all the height there is`() {
        // The chat's field on its side: 126 px for a line of 84 and padding of 98. Ordinary
        // padding offers the text 126 - 98 = 28.
        val forText = Constraints(minHeight = 126, maxHeight = 126).forContentBefore(padding = 98)
        assertEquals(126, forText.maxHeight)
        assertEquals(28, forText.minHeight)
        // With no limit there is none for the content either.
        assertEquals(Constraints.Infinity, Constraints().forContentBefore(padding = 98).maxHeight)
    }

    @Test
    fun `what the content is asked to fill at least is less by the padding`() {
        // A field asked to be 182 px at least: its text is asked for 84, and the padding makes up the rest.
        assertEquals(84, Constraints(minHeight = 182).forContentBefore(padding = 98).minHeight)
        assertEquals(0, Constraints(minHeight = 50).forContentBefore(padding = 98).minHeight)
        // Widths are left as they are.
        val wide = Constraints(minWidth = 300, maxWidth = 900, minHeight = 182, maxHeight = 400).forContentBefore(padding = 98)
        assertEquals(300, wide.minWidth)
        assertEquals(900, wide.maxWidth)
    }

    @Test
    fun `where both fit, the padding above is all there`() {
        // The message field at its usual 182 px, and with room to spare.
        assertEquals(49, paddingAbove(spare = 182 - 84, top = 49, bottom = 49))
        assertEquals(49, paddingAbove(spare = 300, top = 49, bottom = 49))
        assertEquals(28, paddingAbove(spare = 63, top = 28, bottom = 35))
    }

    @Test
    fun `squeezed, what is left is shared as the paddings are`() {
        // The chat's field on its side had 126 px: ordinary padding left the text 28 of its 84.
        // Served first, the text has its 84, and 42 are left around it.
        assertEquals(21, paddingAbove(spare = 126 - 84, top = 49, bottom = 49))
        // Around the field and the buttons (182 px) in a strip of 189: 7 px, 3 of them above.
        assertEquals(3, paddingAbove(spare = 189 - 182, top = 28, bottom = 35))
    }

    @Test
    fun `with nothing left there is no padding`() {
        assertEquals(0, paddingAbove(spare = 0, top = 49, bottom = 49))
        assertEquals(0, paddingAbove(spare = -5, top = 49, bottom = 49))
        assertEquals(0, paddingAbove(spare = 10, top = 0, bottom = 0))
    }
}
