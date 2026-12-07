package com.sotto.app.ui.settings

import android.content.Context
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.resolve

/**
 * One line of Settings > Diagnostics: what Sotto knows about how this phone reaches the relay.
 * It stays on the phone; the user shares it (a screenshot or Share) when asking for help.
 */
data class DiagnosticsLine(val label: UiText, val value: UiText)

/** Settings > Diagnostics > Test the connection: not run yet, running, or its result lines. */
sealed interface ConnectionTestState {
    data object Idle : ConnectionTestState
    data class Running(val done: Int, val total: Int) : ConnectionTestState
    data class Done(val lines: List<DiagnosticsLine>) : ConnectionTestState
}

/** The result of one kind of try as a line: "18 of 20 · median 180 ms, slowest 2100 ms". */
fun testLine(label: Int, outcome: com.sotto.app.connection.ConnectionTest.Outcome): DiagnosticsLine =
    DiagnosticsLine(
        UiText.res(label),
        if (outcome.ok == 0) {
            UiText.res(com.sotto.app.R.string.diag_test_none, outcome.total)
        } else {
            UiText.res(com.sotto.app.R.string.diag_test_value, outcome.ok, outcome.total, outcome.median ?: 0L, outcome.slowest ?: 0L)
        },
    )

/** Plain text for Share: a title, then "label: value" per line. */
fun List<DiagnosticsLine>.shareText(context: Context, title: String): String =
    buildString {
        appendLine(title)
        for (line in this@shareText) appendLine("${line.label.resolve(context)}: ${line.value.resolve(context)}")
    }.trimEnd()

/** "45 s", "12 min", "3 h": how long something took, in the unit that reads best. */
fun durationText(ms: Long): UiText {
    val seconds = (ms / 1000).coerceAtLeast(0)
    val minutes = seconds / 60
    return when {
        seconds < 120 -> UiText.res(com.sotto.app.R.string.diag_seconds, seconds.toInt())
        minutes < 120 -> UiText.res(com.sotto.app.R.string.diag_minutes, minutes.toInt())
        else -> UiText.res(com.sotto.app.R.string.diag_hours, (minutes / 60).toInt())
    }
}

/**
 * The delivery lines of Diagnostics, from [log] at [now], with times written by [date]: was a
 * late message held on the sending phone (a slow send, a send moved to a new connection) or on
 * the way to this one (a late or lowered push)? What's older than a week isn't news.
 */
fun deliveryLines(
    log: com.sotto.app.connection.DeliveryLogState,
    now: Long,
    date: (Long) -> String,
): List<DiagnosticsLine> {
    val none = UiText.res(com.sotto.app.R.string.diag_none)
    fun recent(at: Long) = at > 0 && now - at <= com.sotto.app.connection.DeliveryLog.RECENT_MS
    fun push(at: Long, delayMs: Long, lowered: Boolean): UiText = when {
        delayMs < 0 && lowered -> UiText.res(com.sotto.app.R.string.diag_push_lowered_value, date(at))
        delayMs < 0 -> UiText.Plain(date(at))
        lowered -> UiText.res(com.sotto.app.R.string.diag_push_value_lowered, durationText(delayMs), date(at))
        else -> UiText.res(com.sotto.app.R.string.diag_push_value, durationText(delayMs), date(at))
    }
    return listOf(
        DiagnosticsLine(
            UiText.res(com.sotto.app.R.string.diag_slow_send),
            if (recent(log.slowSendAt)) UiText.res(com.sotto.app.R.string.diag_slow_send_value, durationText(log.slowSendMs), date(log.slowSendAt)) else none,
        ),
        DiagnosticsLine(
            UiText.res(com.sotto.app.R.string.diag_second_try),
            if (recent(log.secondTryAt)) UiText.Plain(date(log.secondTryAt)) else none,
        ),
        DiagnosticsLine(
            UiText.res(com.sotto.app.R.string.diag_last_push),
            if (log.pushAt > 0) push(log.pushAt, log.pushDelayMs, log.pushLowered) else none,
        ),
        DiagnosticsLine(
            UiText.res(com.sotto.app.R.string.diag_late_push),
            if (recent(log.latePushAt)) push(log.latePushAt, log.latePushDelayMs, log.latePushLowered) else none,
        ),
    ) + (log.latePushConditions?.takeIf { recent(log.latePushAt) }?.let { pushDetailLines(log.latePushAt, log.latePushDelayMs, it) }.orEmpty())
}

/**
 * Where a late push's time went and what the phone was like as it came ([c]), for a push
 * handled at [at] [delayMs] after Google sent it (-1 unknown).
 */
fun pushDetailLines(at: Long, delayMs: Long, c: com.sotto.app.connection.PushConditions): List<DiagnosticsLine> =
    listOfNotNull(
        pushSteps(at, delayMs, c)?.let { DiagnosticsLine(UiText.res(com.sotto.app.R.string.diag_late_push_steps), it) },
        DiagnosticsLine(UiText.res(com.sotto.app.R.string.diag_late_push_phone), phoneState(c)),
    )

/** A process started this little before the push was sent still counts as started for it (clocks differ). */
private const val STARTED_FOR_IT_MARGIN_MS = 2_000L

/**
 * Where the push's time went: Sotto wasn't running and Android started it for the push (so the
 * time before the start was Google's and Android's, the rest Sotto's start and handling), or
 * Sotto was running and Android passed the push on to its push service (the time before that
 * Google's and Android's, the rest Sotto's). Null without Google's sending time.
 */
internal fun pushSteps(at: Long, delayMs: Long, c: com.sotto.app.connection.PushConditions): UiText? {
    if (delayMs < 0) return null
    val sentAt = at - delayMs
    val started = c.processStartedAt
    val service = c.serviceStartedAt
    return when {
        started > 0 && started >= sentAt - STARTED_FOR_IT_MARGIN_MS && started <= at ->
            UiText.res(com.sotto.app.R.string.diag_push_steps_started, durationText(started - sentAt), durationText(at - started))
        service > 0 && service >= sentAt - STARTED_FOR_IT_MARGIN_MS && service <= at ->
            UiText.res(com.sotto.app.R.string.diag_push_steps_running, durationText(service - sentAt), durationText(at - service))
        else -> UiText.res(com.sotto.app.R.string.diag_push_steps_running_only, durationText(delayMs))
    }
}

/** "Standby: rare · Doze: on · Battery saver: off · Battery: optimised · Wi-Fi, VPN on". */
internal fun phoneState(c: com.sotto.app.connection.PushConditions): UiText {
    val standby = when (c.standbyBucket) {
        in 1..10 -> com.sotto.app.R.string.diag_standby_active
        20 -> com.sotto.app.R.string.diag_standby_working_set
        30 -> com.sotto.app.R.string.diag_standby_frequent
        40 -> com.sotto.app.R.string.diag_standby_rare
        45 -> com.sotto.app.R.string.diag_standby_restricted
        else -> com.sotto.app.R.string.diag_standby_unknown
    }
    val battery = when {
        c.backgroundRestricted -> com.sotto.app.R.string.diag_battery_state_restricted
        c.batteryOptimized -> com.sotto.app.R.string.diag_battery_state_optimized
        else -> com.sotto.app.R.string.diag_battery_state_unrestricted
    }
    val network = UiText.res(
        when (c.network) {
            com.sotto.app.connection.PushNetwork.WIFI -> com.sotto.app.R.string.diag_net_wifi
            com.sotto.app.connection.PushNetwork.MOBILE -> com.sotto.app.R.string.diag_net_mobile
            com.sotto.app.connection.PushNetwork.OTHER -> com.sotto.app.R.string.diag_net_other
            com.sotto.app.connection.PushNetwork.NONE -> com.sotto.app.R.string.diag_net_none
            com.sotto.app.connection.PushNetwork.UNKNOWN -> com.sotto.app.R.string.diag_net_unknown
        },
    )
    return UiText.res(
        com.sotto.app.R.string.diag_phone_state,
        UiText.res(standby),
        UiText.res(if (c.dozing) com.sotto.app.R.string.diag_doze_on else com.sotto.app.R.string.diag_doze_off),
        UiText.res(if (c.batterySaver) com.sotto.app.R.string.diag_saver_on else com.sotto.app.R.string.diag_saver_off),
        UiText.res(battery),
        if (c.vpn) UiText.res(com.sotto.app.R.string.diag_net_vpn, network) else network,
    )
}
