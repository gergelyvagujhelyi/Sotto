package com.sotto.app.ui.settings

import com.sotto.app.R
import com.sotto.app.connection.DeliveryLog
import com.sotto.app.connection.DeliveryLogState
import com.sotto.app.ui.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Test

/** The delivery lines of Settings > Diagnostics. */
class DeliveryLinesTest {

    private val now = 1_000L * 24 * 60 * 60_000
    private fun lines(log: DeliveryLogState) = deliveryLines(log, now) { "t$it" }.map { it.value }
    private val none = UiText.res(R.string.diag_none)

    @Test
    fun `nothing yet says None on every line`() {
        assertEquals(List(4) { none }, lines(DeliveryLogState()))
    }

    @Test
    fun `each line says what happened and when`() {
        val log = DeliveryLogState(
            slowSendAt = now - 1, slowSendMs = 45_000,
            secondTryAt = now - 2,
            pushAt = now - 3, pushDelayMs = 1_500,
            latePushAt = now - 4, latePushDelayMs = 12 * 60_000, latePushLowered = true,
        )
        assertEquals(
            listOf(
                UiText.res(R.string.diag_slow_send_value, UiText.res(R.string.diag_seconds, 45), "t${now - 1}"),
                UiText.Plain("t${now - 2}"),
                UiText.res(R.string.diag_push_value, UiText.res(R.string.diag_seconds, 1), "t${now - 3}"),
                UiText.res(R.string.diag_push_value_lowered, UiText.res(R.string.diag_minutes, 12), "t${now - 4}"),
            ),
            lines(log),
        )
    }

    @Test
    fun `what's older than a week is no longer news, the last push always shows`() {
        val old = now - DeliveryLog.RECENT_MS - 1
        val log = DeliveryLogState(
            slowSendAt = old, slowSendMs = 45_000, secondTryAt = old,
            pushAt = old, pushDelayMs = 900, latePushAt = old, latePushDelayMs = 60_000,
        )
        val shown = lines(log)
        assertEquals(listOf(none, none), shown.take(2))
        assertEquals(UiText.res(R.string.diag_push_value, UiText.res(R.string.diag_seconds, 0), "t$old"), shown[2])
        assertEquals(none, shown[3])
    }

    @Test
    fun `a push without Google's time shows only when it came`() {
        val shown = lines(DeliveryLogState(pushAt = now - 5, pushDelayMs = -1, latePushAt = now - 5, latePushDelayMs = -1, latePushLowered = true))
        assertEquals(UiText.Plain("t${now - 5}"), shown[2])
        assertEquals(UiText.res(R.string.diag_push_lowered_value, "t${now - 5}"), shown[3])
    }

    @Test
    fun `durations read in the unit that suits them`() {
        assertEquals(UiText.res(R.string.diag_seconds, 119), durationText(119_999))
        assertEquals(UiText.res(R.string.diag_minutes, 2), durationText(120_000))
        assertEquals(UiText.res(R.string.diag_minutes, 119), durationText(119 * 60_000L + 59_000))
        assertEquals(UiText.res(R.string.diag_hours, 2), durationText(120 * 60_000L))
        assertEquals(UiText.res(R.string.diag_seconds, 0), durationText(-5))
    }
}
