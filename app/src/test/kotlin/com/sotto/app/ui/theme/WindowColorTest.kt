package com.sotto.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The launch windows (colors.xml) are the colours the screens draw, so a screen opens without a
 * step from one shade to another: in light mode and in dark mode, which is pure black.
 */
class CallWindowColorTest {
    private fun color(folder: String, name: String): String {
        val xml = File("src/main/res/$folder/colors.xml").readText()
        return Regex("""<color name="$name">#([0-9A-Fa-f]{8})</color>""").find(xml)
            ?.groupValues?.get(1)?.uppercase() ?: error("$name not found in $folder/colors.xml")
    }

    private fun hex(color: Color) = "%08X".format(color.toArgb())

    @Test
    fun callWindowMatchesCallScreen() {
        assertEquals(hex(CallScreenColor), color("values", "call_window_background"))
    }

    @Test
    fun lightWindowMatchesLightBackground() {
        assertEquals(hex(LightColors.background), color("values", "window_background"))
    }

    @Test
    fun darkWindowsArePureBlackLikeTheDarkTheme() {
        assertEquals(hex(Color.Black), hex(DarkColors.background))
        assertEquals(hex(DarkColors.background), color("values-night", "window_background"))
        assertEquals(hex(DarkColors.background), color("values-night", "call_window_background"))
    }
}
