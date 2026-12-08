package com.sotto.app.ui.theme

import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The call's launch window (colors.xml) is the colour the call screen draws, so it opens without a step. */
class CallWindowColorTest {
    @Test
    fun callWindowMatchesCallScreen() {
        val xml = File("src/main/res/values/colors.xml").readText()
        val value = Regex("""<color name="call_window_background">#([0-9A-Fa-f]{8})</color>""").find(xml)
            ?.groupValues?.get(1) ?: error("call_window_background not found in colors.xml")
        assertEquals("%08X".format(CallScreenColor.toArgb()), value.uppercase())
    }
}
