package com.sotto.app.ui.groups

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * New group. Each step keeps something in place around its text field: the people picked so far
 * above the search field, the Create group button under the name field. Where the keyboard
 * leaves no room for both, they give way to the field. The numbers are a Galaxy Note 9's
 * (1440 x 2960 px, 3.5 px to the dp, a navigation bar of 84 px for gestures).
 */
class StepRoomTest {
    private val density = 3.5f

    @Test
    fun `on its side with the keyboard up, a step has room for its field only`() {
        // 1037 px from the top bar to the navigation bar; the keyboard is 910 px from the
        // screen's lower edge, the navigation bar's 84 among them: 211 px are left, 60 dp.
        val height = stepHeightDp(stepsPx = 1037, keyboardPx = 910, navigationBarPx = 84, density = density)
        assertEquals(211 / 3.5f, height, 0.01f)
        assertFalse(roomAroundTheField(height))
    }

    @Test
    fun `upright with the keyboard up, there is room for the rest`() {
        val height = stepHeightDp(stepsPx = 2544, keyboardPx = 1197, navigationBarPx = 84, density = density)
        assertEquals(1431 / 3.5f, height, 0.01f)
        assertTrue(roomAroundTheField(height))
    }

    @Test
    fun `without the keyboard a step has all its height`() {
        // The keyboard's height is then nothing, or the navigation bar's alone.
        assertEquals(1037 / 3.5f, stepHeightDp(stepsPx = 1037, keyboardPx = 0, navigationBarPx = 84, density = density), 0.01f)
        assertEquals(1037 / 3.5f, stepHeightDp(stepsPx = 1037, keyboardPx = 84, navigationBarPx = 84, density = density), 0.01f)
        assertTrue(roomAroundTheField(1037 / 3.5f))
    }

    @Test
    fun `a navigation bar at the side takes nothing off the keyboard's height`() {
        // Three buttons, on its side: the steps reach the screen's lower edge, and so does the keyboard.
        assertEquals((1121 - 826) / 3.5f, stepHeightDp(stepsPx = 1121, keyboardPx = 826, navigationBarPx = 0, density = density), 0.01f)
    }

    @Test
    fun `a small phone upright with the keyboard up still has room for both`() {
        // 320 x 569 dp with a keyboard of 290: 191 dp under the top bar.
        assertTrue(roomAroundTheField(191f))
    }

    @Test
    fun `room for the field and what is kept in place counts an error's line too`() {
        // The name field (52 dp) and the button with its margins (88) alone are 140: with an
        // error's line between them, or the picked people over the search field, it takes more.
        assertFalse(roomAroundTheField(52f + 88f))
        assertFalse(roomAroundTheField(161f))
        assertTrue(roomAroundTheField(162f))
    }

    @Test
    fun `with larger text it takes more`() {
        assertFalse(roomAroundTheField(191f, fontScale = 1.3f))
        assertTrue(roomAroundTheField(211f, fontScale = 1.3f))
        // Smaller text doesn't make the margins smaller.
        assertFalse(roomAroundTheField(150f, fontScale = 0.85f))
    }
}
