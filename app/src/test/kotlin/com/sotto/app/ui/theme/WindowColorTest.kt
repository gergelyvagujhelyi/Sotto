package com.sotto.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * The launch windows (colors.xml) are the colours the screens draw, so a screen opens without a
 * step from one shade to another: black by default (the dark theme), and on Android 12+, which
 * knows the Theme setting, the light theme's colours while the app is light.
 */
class WindowColorTest {
    private fun color(folder: String, name: String): String {
        val xml = File("src/main/res/$folder/colors.xml").readText()
        return Regex("""<color name="$name">#([0-9A-Fa-f]{8})</color>""").find(xml)
            ?.groupValues?.get(1)?.uppercase() ?: error("$name not found in $folder/colors.xml")
    }

    private fun hex(color: Color) = "%08X".format(color.toArgb())

    @Test
    fun darkWindowsArePureBlackLikeTheDarkTheme() {
        assertEquals(hex(Color.Black), hex(DarkColors.background))
        assertEquals(hex(DarkColors.background), color("values", "window_background"))
        assertEquals(hex(DarkColors.background), color("values", "call_window_background"))
    }

    @Test
    fun lightWindowsMatchTheLightTheme() {
        assertEquals(hex(LightColors.background), color("values-notnight-v31", "window_background"))
        // The call stays dark grey while the app is light.
        assertEquals(hex(CallScreenColor), color("values-notnight-v31", "call_window_background"))
    }

    @Test
    fun noPlainNightResourcesFollowThePhoneInsteadOfTheSetting() {
        // Before Android 12 the -night qualifier is the phone's mode, not the app's setting.
        assertFalse(File("src/main/res/values-night").exists())
    }
}
