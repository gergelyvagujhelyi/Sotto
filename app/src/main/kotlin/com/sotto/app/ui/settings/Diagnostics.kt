package com.sotto.app.ui.settings

import android.app.ApplicationExitInfo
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

/**
 * How the database opened at this start of Sotto: quickly with its known key, or in seconds
 * because SQLCipher had to derive the key from the passphrase (Sotto hasn't learnt the key yet:
 * that happens some seconds into a start, or in the hourly job; or the key it kept didn't fit).
 */
fun databaseLine(opening: com.sotto.app.data.local.DatabaseOpening?): DiagnosticsLine =
    DiagnosticsLine(
        UiText.res(com.sotto.app.R.string.diag_database),
        when {
            opening == null -> UiText.res(com.sotto.app.R.string.diag_none)
            opening.withKnownKey -> UiText.res(com.sotto.app.R.string.diag_test_ms, opening.millis)
            else -> UiText.res(com.sotto.app.R.string.diag_database_derived, opening.millis)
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
        else -> UiText.res(com.sotto.app.R.string.diag_hours, (minutes / 60).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
}

/**
 * The delivery lines of Diagnostics, from [log] at [now], with times written by [date]: was a
 * late message held on the sending phone (a slow send, a send moved to a new connection) or on
 * the way to this one (a late or lowered push)? And why the last call that reached this phone
 * didn't ring. What's older than a week isn't news.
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
    ) + (log.latePushConditions?.takeIf { recent(log.latePushAt) }?.let { pushDetailLines(log.latePushAt, log.latePushDelayMs, it) }.orEmpty()) +
        DiagnosticsLine(
            UiText.res(com.sotto.app.R.string.diag_call_not_rung),
            log.callNotRung?.takeIf { recent(log.callNotRungAt) }?.let { callNotRungValue(it, log.callNotRungSkewMs, date(log.callNotRungAt)) } ?: none,
        )
}

/** [ms] up to the unit [durationText] shows it in: a whole minute, or past 2 hours a whole hour. */
private fun roundUp(ms: Long): Long {
    val unit = if (ms > 120 * 60_000L) 60 * 60_000L else 60_000L
    return ms.coerceAtMost(Long.MAX_VALUE - unit).let { (it + unit - 1) / unit * unit }
}

/** Whether Android shows Sotto's notifications, and which kind it doesn't. */
internal fun notificationsValue(off: Set<com.sotto.app.connection.NotificationsOff>): UiText = UiText.res(
    when {
        off.isEmpty() -> com.sotto.app.R.string.diag_allowed
        com.sotto.app.connection.NotificationsOff.ALL in off -> com.sotto.app.R.string.diag_not_allowed
        off.size > 1 -> com.sotto.app.R.string.diag_allowed_not_calls_messages
        com.sotto.app.connection.NotificationsOff.CALLS in off -> com.sotto.app.R.string.diag_allowed_not_calls
        else -> com.sotto.app.R.string.diag_allowed_not_messages
    },
)

/** Why the last call that reached this phone didn't ring, and when ([at], written out). */
private fun callNotRungValue(reason: com.sotto.app.connection.CallNotRung, skewMs: Long, at: String): UiText = when (reason) {
    com.sotto.app.connection.CallNotRung.CLOCK -> UiText.res(
        if (skewMs < 0) com.sotto.app.R.string.diag_call_not_rung_ahead else com.sotto.app.R.string.diag_call_not_rung_behind,
        // Rounded up: one refused just past the 13 minutes says 14, not 13.
        durationText(roundUp(if (skewMs < 0) -skewMs else skewMs)),
        at,
    )
    com.sotto.app.connection.CallNotRung.SIGNATURE -> UiText.res(com.sotto.app.R.string.diag_call_not_rung_signature, at)
    com.sotto.app.connection.CallNotRung.NO_KEYS -> UiText.res(com.sotto.app.R.string.diag_call_not_rung_keys, at)
    com.sotto.app.connection.CallNotRung.ERROR -> UiText.res(com.sotto.app.R.string.diag_call_not_rung_error, at)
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

/**
 * Where the push's time went, measured on this phone's clock back from Sotto handling it: when
 * Sotto's process started and when Android created its push service. Both just before handling,
 * with a long total: Android started Sotto for the push late, the time was Google's and Android's.
 * The process long before and the service just before: Sotto was running and Android passed the
 * push on late. The process just before but the service long after it: Sotto's start was slow.
 * Nothing is judged here: Google's sending time is on Google's clock, the starts on the phone's.
 * Null without Google's sending time.
 */
internal fun pushSteps(at: Long, delayMs: Long, c: com.sotto.app.connection.PushConditions): UiText? {
    if (delayMs < 0) return null
    val total = durationText(delayMs)
    val started = c.processStartedAt
    val service = c.serviceStartedAt
    if (started <= 0 || service <= 0 || started > at || service > at) {
        return UiText.res(com.sotto.app.R.string.diag_push_steps_total, total)
    }
    return UiText.res(com.sotto.app.R.string.diag_push_steps, total, durationText(at - started), durationText(at - service))
}

/** "Standby: rare · Doze: on · Battery saver: off · Battery: optimised · Wi-Fi, VPN on", as Sotto handled the push. */
internal fun phoneState(c: com.sotto.app.connection.PushConditions): UiText {
    val standby = when (c.standbyBucket) {
        5 -> com.sotto.app.R.string.diag_standby_exempt
        10 -> com.sotto.app.R.string.diag_standby_active
        20 -> com.sotto.app.R.string.diag_standby_working_set
        30 -> com.sotto.app.R.string.diag_standby_frequent
        40 -> com.sotto.app.R.string.diag_standby_rare
        45 -> com.sotto.app.R.string.diag_standby_restricted
        50 -> com.sotto.app.R.string.diag_standby_never
        else -> com.sotto.app.R.string.diag_standby_unknown
    }
    val battery = when {
        c.backgroundRestricted == true -> com.sotto.app.R.string.diag_battery_state_restricted
        c.batteryOptimized == true -> com.sotto.app.R.string.diag_battery_state_optimized
        c.batteryOptimized == false && c.backgroundRestricted == false -> com.sotto.app.R.string.diag_battery_state_unrestricted
        // Android 8 can't say whether background use is restricted; only this much is known.
        c.batteryOptimized == false -> com.sotto.app.R.string.diag_battery_state_not_optimized
        else -> com.sotto.app.R.string.diag_battery_state_unknown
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
        UiText.res(
            when (c.dozing) {
                true -> com.sotto.app.R.string.diag_doze_on
                false -> com.sotto.app.R.string.diag_doze_off
                null -> com.sotto.app.R.string.diag_doze_unknown
            },
        ),
        UiText.res(
            when (c.batterySaver) {
                true -> com.sotto.app.R.string.diag_saver_on
                false -> com.sotto.app.R.string.diag_saver_off
                null -> com.sotto.app.R.string.diag_saver_unknown
            },
        ),
        UiText.res(battery),
        if (c.vpn) UiText.res(com.sotto.app.R.string.diag_net_vpn, network) else network,
    )
}

/**
 * One time Android ended Sotto's process, as Android keeps it (ApplicationExitInfo, Android 11
 * and later): when, why ([reason], one of its REASON_ values) and Android's own words for it.
 */
data class AppExit(val at: Long, val reason: Int, val description: String?)

/**
 * The last times Sotto's process ended, newest first, one line each: a call that ended without
 * the other phone being told (2026-12-12) left no trace of why the app had stopped. "Crashed,
 * 12/12/26 15:31 (…)". None on Android before 11, which keeps no such record.
 */
fun exitLines(exits: List<AppExit>, date: (Long) -> String): List<DiagnosticsLine> {
    val label = UiText.res(com.sotto.app.R.string.diag_app_stopped)
    if (exits.isEmpty()) return listOf(DiagnosticsLine(label, UiText.res(com.sotto.app.R.string.diag_none)))
    return exits.map { exit ->
        val why = UiText.res(exitReasonText(exit.reason))
        val value = if (exit.description.isNullOrBlank()) {
            UiText.res(com.sotto.app.R.string.diag_app_stopped_value, why, date(exit.at))
        } else {
            UiText.res(com.sotto.app.R.string.diag_app_stopped_detail, why, date(exit.at), exit.description.take(120))
        }
        DiagnosticsLine(label, value)
    }
}

/** Words for one of ApplicationExitInfo's REASON_ values (constants: they compile to numbers, so this runs on any Android). */
internal fun exitReasonText(reason: Int): Int = when (reason) {
    ApplicationExitInfo.REASON_EXIT_SELF -> com.sotto.app.R.string.diag_exit_self
    ApplicationExitInfo.REASON_SIGNALED -> com.sotto.app.R.string.diag_exit_signaled
    ApplicationExitInfo.REASON_LOW_MEMORY -> com.sotto.app.R.string.diag_exit_low_memory
    ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> com.sotto.app.R.string.diag_exit_crash
    ApplicationExitInfo.REASON_ANR -> com.sotto.app.R.string.diag_exit_anr
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> com.sotto.app.R.string.diag_exit_init_failure
    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> com.sotto.app.R.string.diag_exit_permission_change
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> com.sotto.app.R.string.diag_exit_excessive
    ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED -> com.sotto.app.R.string.diag_exit_user
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> com.sotto.app.R.string.diag_exit_dependency
    ApplicationExitInfo.REASON_FREEZER -> com.sotto.app.R.string.diag_exit_freezer
    ApplicationExitInfo.REASON_PACKAGE_UPDATED, ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> com.sotto.app.R.string.diag_exit_updated
    else -> com.sotto.app.R.string.diag_exit_other // UNKNOWN, OTHER, and reasons added later
}
