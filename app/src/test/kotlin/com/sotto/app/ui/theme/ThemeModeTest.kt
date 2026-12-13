package com.sotto.app.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeModeTest {
    @Test
    fun darkAndLightIgnoreThePhone() {
        assertTrue(ThemeMode.DARK.isDark(phoneDark = false))
        assertTrue(ThemeMode.DARK.isDark(phoneDark = true))
        assertFalse(ThemeMode.LIGHT.isDark(phoneDark = true))
        assertFalse(ThemeMode.LIGHT.isDark(phoneDark = false))
    }

    @Test
    fun phoneFollowsThePhone() {
        assertTrue(ThemeMode.PHONE.isDark(phoneDark = true))
        assertFalse(ThemeMode.PHONE.isDark(phoneDark = false))
    }

    @Test
    fun darkIsTheDefault() {
        assertEquals(ThemeMode.DARK, ThemeSetting.DEFAULT)
    }
}
