package com.sotto.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * The launch windows (colors.xml) are the colour the screens draw, so a screen opens without a
 * step from one shade to another. The app is black only: no light mode, no night resources.
 */
class WindowColorTest {
    private fun color(name: String): String {
        val xml = File("src/main/res/values/colors.xml").readText()
        return Regex("""<color name="$name">#([0-9A-Fa-f]{8})</color>""").find(xml)
            ?.groupValues?.get(1)?.uppercase() ?: error("$name not found in values/colors.xml")
    }

    private fun hex(color: Color) = "%08X".format(color.toArgb())

    @Test
    fun windowsArePureBlackLikeTheTheme() {
        assertEquals(hex(Color.Black), hex(DarkColors.background))
        assertEquals(hex(DarkColors.background), color("window_background"))
        assertEquals(hex(DarkColors.background), color("call_window_background"))
    }

    @Test
    fun noNightResourcesBringLightModeBack() {
        assertFalse(File("src/main/res/values-night").exists())
    }
}
