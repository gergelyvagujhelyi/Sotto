package com.sotto.app.ui.call

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlideToAnswerTest {
    private fun answers(farthest: Float, end: Float, onDecline: Boolean = false) =
        slideAnswers(farthest, end, onDecline, committed = 48f, takenBack = 24f)

    @Test
    fun `a finger that slips a little still answers`() {
        assertTrue(answers(farthest = 1f, end = 1f))
        assertTrue(answers(farthest = 40f, end = 5f))
    }

    @Test
    fun `a long slide answers where it ends`() {
        assertTrue(answers(farthest = 200f, end = 200f))
        assertTrue(answers(farthest = 200f, end = 30f))
    }

    @Test
    fun `a slide brought back doesn't answer`() {
        assertFalse(answers(farthest = 48f, end = 24f))
        assertFalse(answers(farthest = 200f, end = 0f))
    }

    @Test
    fun `letting go on Decline doesn't answer`() {
        assertFalse(answers(farthest = 200f, end = 200f, onDecline = true))
    }
}
