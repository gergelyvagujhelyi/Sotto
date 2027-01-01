package com.sotto.app.ui.settings

import com.sotto.app.R
import com.sotto.app.connection.CallNotRung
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
        assertEquals(List(5) { none }, lines(DeliveryLogState()))
    }

    @Test
    fun `each line says what happened and when`() {
        val log = DeliveryLogState(
            slowSendAt = now - 1, slowSendMs = 45_000,
            secondTryAt = now - 2,
            pushAt = now - 3, pushDelayMs = 1_500,
            latePushAt = now - 4, latePushDelayMs = 12 * 60_000, latePushLowered = true,
            callNotRungAt = now - 5, callNotRung = CallNotRung.CLOCK, callNotRungSkewMs = 14 * 60_000,
        )
        assertEquals(
            listOf(
                UiText.res(R.string.diag_slow_send_value, UiText.res(R.string.diag_seconds, 45), "t${now - 1}"),
                UiText.Plain("t${now - 2}"),
                UiText.res(R.string.diag_push_value, UiText.res(R.string.diag_seconds, 1), "t${now - 3}"),
                UiText.res(R.string.diag_push_value_lowered, UiText.res(R.string.diag_minutes, 12), "t${now - 4}"),
                UiText.res(R.string.diag_call_not_rung_behind, UiText.res(R.string.diag_minutes, 14), "t${now - 5}"),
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
            callNotRungAt = old, callNotRung = CallNotRung.SIGNATURE,
        )
        val shown = lines(log)
        assertEquals(listOf(none, none), shown.take(2))
        assertEquals(UiText.res(R.string.diag_push_value, UiText.res(R.string.diag_seconds, 0), "t$old"), shown[2])
        assertEquals(listOf(none, none), shown.drop(3))
    }

    @Test
    fun `a push without Google's time shows only when it came`() {
        val shown = lines(DeliveryLogState(pushAt = now - 5, pushDelayMs = -1, latePushAt = now - 5, latePushDelayMs = -1, latePushLowered = true))
        assertEquals(UiText.Plain("t${now - 5}"), shown[2])
        assertEquals(UiText.res(R.string.diag_push_lowered_value, "t${now - 5}"), shown[3])
    }

    @Test
    fun `a late push with its conditions adds where its time went and the phone's state`() {
        val at = now - 10
        val conditions = com.sotto.app.connection.PushConditions(
            processStartedAt = at - 2_000, serviceStartedAt = at - 1_500, standbyBucket = 40,
            dozing = true, batterySaver = false, batteryOptimized = true, backgroundRestricted = false,
            network = com.sotto.app.connection.PushNetwork.WIFI, vpn = true,
        )
        val shown = deliveryLines(DeliveryLogState(latePushAt = at, latePushDelayMs = 48_000, latePushConditions = conditions), now) { "t$it" }
        assertEquals(7, shown.size)
        assertEquals(UiText.res(R.string.diag_late_push_steps), shown[4].label)
        // 48 s in all; the process and its push service had started 2 s and 1 s before handling it.
        assertEquals(
            UiText.res(
                R.string.diag_push_steps,
                UiText.res(R.string.diag_seconds, 48), UiText.res(R.string.diag_seconds, 2), UiText.res(R.string.diag_seconds, 1),
            ),
            shown[4].value,
        )
        assertEquals(
            UiText.res(
                R.string.diag_phone_state,
                UiText.res(R.string.diag_standby_rare),
                UiText.res(R.string.diag_doze_on),
                UiText.res(R.string.diag_saver_off),
                UiText.res(R.string.diag_battery_state_optimized),
                UiText.res(R.string.diag_net_vpn, UiText.res(R.string.diag_net_wifi)),
            ),
            shown[5].value,
        )
    }

    @Test
    fun `the steps are measured, not judged - a long-running Sotto shows its age`() {
        val at = 1_800_000_000_000L
        val running = com.sotto.app.connection.PushConditions(processStartedAt = at - 3 * 3_600_000, serviceStartedAt = at - 1_000)
        assertEquals(
            UiText.res(
                R.string.diag_push_steps,
                UiText.res(R.string.diag_seconds, 48), UiText.res(R.string.diag_hours, 3), UiText.res(R.string.diag_seconds, 1),
            ),
            pushSteps(at, 48_000, running),
        )
        // Starts that weren't read (or make no sense) leave only the total.
        val total = UiText.res(R.string.diag_push_steps_total, UiText.res(R.string.diag_seconds, 48))
        assertEquals(total, pushSteps(at, 48_000, running.copy(processStartedAt = 0)))
        assertEquals(total, pushSteps(at, 48_000, running.copy(serviceStartedAt = at + 5)))
        // Without Google's sending time there's nothing to measure from.
        assertEquals(null, pushSteps(at, -1, running))
    }

    @Test
    fun `what couldn't be read says unknown, and every standby group has its name`() {
        val unknown = phoneState(com.sotto.app.connection.PushConditions())
        assertEquals(
            UiText.res(
                R.string.diag_phone_state,
                UiText.res(R.string.diag_standby_unknown),
                UiText.res(R.string.diag_doze_unknown),
                UiText.res(R.string.diag_saver_unknown),
                UiText.res(R.string.diag_battery_state_unknown),
                UiText.res(R.string.diag_net_unknown),
            ),
            unknown,
        )
        // Not optimised is known, a background restriction isn't (Android refused to say).
        val partly = phoneState(com.sotto.app.connection.PushConditions(batteryOptimized = false)) as UiText.Res
        assertEquals(UiText.res(R.string.diag_battery_state_not_optimized), partly.args[3])
        val names = mapOf(
            5 to R.string.diag_standby_exempt, 10 to R.string.diag_standby_active, 20 to R.string.diag_standby_working_set,
            30 to R.string.diag_standby_frequent, 40 to R.string.diag_standby_rare, 45 to R.string.diag_standby_restricted,
            50 to R.string.diag_standby_never, 0 to R.string.diag_standby_unknown,
        )
        for ((bucket, name) in names) {
            val state = phoneState(com.sotto.app.connection.PushConditions(standbyBucket = bucket)) as UiText.Res
            assertEquals("bucket $bucket", UiText.res(name), state.args[0])
        }
    }

    @Test
    fun `old or missing conditions add nothing`() {
        val old = now - DeliveryLog.RECENT_MS - 1
        val c = com.sotto.app.connection.PushConditions(standbyBucket = 10)
        assertEquals(5, deliveryLines(DeliveryLogState(latePushAt = old, latePushDelayMs = 60_000, latePushConditions = c), now) { "t$it" }.size)
        assertEquals(5, deliveryLines(DeliveryLogState(latePushAt = now - 1, latePushDelayMs = 60_000), now) { "t$it" }.size)
    }

    @Test
    fun `durations read in the unit that suits them`() {
        assertEquals(UiText.res(R.string.diag_seconds, 119), durationText(119_999))
        assertEquals(UiText.res(R.string.diag_minutes, 2), durationText(120_000))
        assertEquals(UiText.res(R.string.diag_hours, Int.MAX_VALUE), durationText(Long.MAX_VALUE))
        assertEquals(UiText.res(R.string.diag_minutes, 119), durationText(119 * 60_000L + 59_000))
        assertEquals(UiText.res(R.string.diag_hours, 2), durationText(120 * 60_000L))
        assertEquals(UiText.res(R.string.diag_seconds, 0), durationText(-5))
    }

    @Test
    fun `each reason a call didn't ring has its line`() {
        fun shown(reason: CallNotRung, skewMs: Long = 0) =
            lines(DeliveryLogState(callNotRungAt = now - 6, callNotRung = reason, callNotRungSkewMs = skewMs)).last()
        assertEquals(
            UiText.res(R.string.diag_call_not_rung_ahead, UiText.res(R.string.diag_minutes, 13), "t${now - 6}"),
            shown(CallNotRung.CLOCK, skewMs = -13 * 60_000),
        )
        // Just past the 13 minutes is said as 14: "13 min" would be inside what rings.
        assertEquals(
            UiText.res(R.string.diag_call_not_rung_behind, UiText.res(R.string.diag_minutes, 14), "t${now - 6}"),
            shown(CallNotRung.CLOCK, skewMs = 13 * 60_000 + 1),
        )
        assertEquals(
            UiText.res(R.string.diag_call_not_rung_behind, UiText.res(R.string.diag_hours, 3), "t${now - 6}"),
            shown(CallNotRung.CLOCK, skewMs = 179 * 60_000),
        )
        assertEquals(
            UiText.res(R.string.diag_call_not_rung_behind, UiText.res(R.string.diag_hours, Int.MAX_VALUE), "t${now - 6}"),
            shown(CallNotRung.CLOCK, skewMs = Long.MAX_VALUE),
        )
        assertEquals(UiText.res(R.string.diag_call_not_rung_signature, "t${now - 6}"), shown(CallNotRung.SIGNATURE))
        assertEquals(UiText.res(R.string.diag_call_not_rung_keys, "t${now - 6}"), shown(CallNotRung.NO_KEYS))
        assertEquals(UiText.res(R.string.diag_call_not_rung_error, "t${now - 6}"), shown(CallNotRung.ERROR))
    }
}
