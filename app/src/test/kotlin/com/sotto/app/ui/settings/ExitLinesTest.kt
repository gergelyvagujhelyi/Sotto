package com.sotto.app.ui.settings

import android.app.ApplicationExitInfo
import com.sotto.app.R
import com.sotto.app.ui.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Test

/** The "Sotto stopped" lines of Settings > Diagnostics. */
class ExitLinesTest {
    private val date: (Long) -> String = { "at $it" }

    @Test
    fun `a crash says when, with Android's words for it`() {
        val lines = exitLines(listOf(AppExit(at = 5, reason = ApplicationExitInfo.REASON_CRASH, description = "crash")), date)
        assertEquals(UiText.res(R.string.diag_app_stopped), lines.single().label)
        assertEquals(
            UiText.res(R.string.diag_app_stopped_detail, UiText.res(R.string.diag_exit_crash), "at 5", "crash"),
            lines.single().value,
        )
    }

    @Test
    fun `one without Android's words says only why and when, newest first as given`() {
        val lines = exitLines(
            listOf(
                AppExit(at = 9, reason = ApplicationExitInfo.REASON_USER_REQUESTED, description = null),
                AppExit(at = 3, reason = ApplicationExitInfo.REASON_FREEZER, description = " "),
            ),
            date,
        )
        assertEquals(
            listOf(
                UiText.res(R.string.diag_app_stopped_value, UiText.res(R.string.diag_exit_user), "at 9"),
                UiText.res(R.string.diag_app_stopped_value, UiText.res(R.string.diag_exit_freezer), "at 3"),
            ),
            lines.map { it.value },
        )
    }

    @Test
    fun `nothing recorded says none`() {
        assertEquals(UiText.res(R.string.diag_none), exitLines(emptyList(), date).single().value)
    }

    @Test
    fun `each of Android's reasons has its words, and one added later is other`() {
        assertEquals(R.string.diag_exit_user, exitReasonText(ApplicationExitInfo.REASON_USER_STOPPED))
        assertEquals(R.string.diag_exit_dependency, exitReasonText(ApplicationExitInfo.REASON_DEPENDENCY_DIED))
        assertEquals(R.string.diag_exit_other, exitReasonText(ApplicationExitInfo.REASON_OTHER))
        assertEquals(R.string.diag_exit_updated, exitReasonText(ApplicationExitInfo.REASON_PACKAGE_UPDATED))
        assertEquals(R.string.diag_exit_low_memory, exitReasonText(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals(R.string.diag_exit_other, exitReasonText(99))
    }

    @Test
    fun `android's words are cut to a line`() {
        val long = "x".repeat(500)
        val value = exitLines(listOf(AppExit(1, ApplicationExitInfo.REASON_ANR, long)), date).single().value
        assertEquals(UiText.res(R.string.diag_app_stopped_detail, UiText.res(R.string.diag_exit_anr), "at 1", "x".repeat(120)), value)
    }
}
