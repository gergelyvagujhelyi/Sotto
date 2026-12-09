package com.sotto.app.connection

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Diagnostics keeps about sends and pushes. */
class DeliveryLogTest {

    private val log = DeliveryLog(context(InMemoryPrefs()))

    @Test
    fun `a quick send isn't kept, a slow one is`() {
        log.sent(createdAt = 1_000, now = 1_000 + DeliveryLog.SLOW_SEND_MS - 1)
        assertEquals(0L, log.state().slowSendAt)
        log.sent(createdAt = 50_000, now = 95_000)
        assertEquals(95_000L, log.state().slowSendAt)
        assertEquals(45_000L, log.state().slowSendMs)
    }

    @Test
    fun `a quick send after a slow one leaves the slow one shown`() {
        log.sent(createdAt = 50_000, now = 95_000)
        log.sent(createdAt = 100_000, now = 100_500)
        assertEquals(95_000L, log.state().slowSendAt)
    }

    @Test
    fun `past an hour it wasn't the line - the phone was offline or an old message was tapped`() {
        log.sent(createdAt = 1_000, now = 1_000 + DeliveryLog.MAX_SLOW_SEND_MS + 1)
        assertEquals(0L, log.state().slowSendAt)
        log.sent(createdAt = 1_000, now = 1_000 + DeliveryLog.MAX_SLOW_SEND_MS)
        assertEquals(DeliveryLog.MAX_SLOW_SEND_MS, log.state().slowSendMs)
    }

    @Test
    fun `a send without a time is ignored`() {
        log.sent(createdAt = 0, now = 95_000)
        assertEquals(0L, log.state().slowSendAt)
    }

    @Test
    fun `a send moved to a new connection is kept`() {
        log.secondTryAnswered(now = 7_000)
        assertEquals(7_000L, log.state().secondTryAt)
    }

    @Test
    fun `every push is the last push, only a late or lowered one the last late push`() {
        log.push(sentAt = 10_000, lowered = false, now = 11_500)
        assertEquals(DeliveryLogState(pushAt = 11_500, pushDelayMs = 1_500), log.state())

        log.push(sentAt = 20_000, lowered = false, now = 20_000 + DeliveryLog.LATE_PUSH_MS)
        log.push(sentAt = 90_000, lowered = true, now = 90_400)
        log.push(sentAt = 100_000, lowered = false, now = 100_200)
        val s = log.state()
        assertEquals(100_200L, s.pushAt)
        assertEquals(200L, s.pushDelayMs)
        assertFalse(s.pushLowered)
        assertEquals("the lowered one, not the quick one after it", 90_400L, s.latePushAt)
        assertEquals(400L, s.latePushDelayMs)
        assertTrue(s.latePushLowered)
    }

    @Test
    fun `where a late push's time went is read and kept only for a late push`() {
        val late = PushConditions(processStartedAt = 40_000, serviceStartedAt = 41_000, standbyBucket = 40, network = PushNetwork.WIFI)
        var reads = 0
        log.push(sentAt = 10_000, lowered = false, now = 10_000 + DeliveryLog.LATE_PUSH_MS + 5_000, conditions = { reads++; late })
        log.push(sentAt = 99_800, lowered = false, now = 100_000, conditions = { reads++; PushConditions(standbyBucket = 10) })
        assertEquals("not read for the quick push", 1, reads)
        assertEquals(late, log.state().latePushConditions)

        // A late push whose conditions can't be read doesn't keep the previous one's.
        log.push(sentAt = 200_000, lowered = true, now = 200_100, conditions = { error("Android said no") })
        assertEquals(null, log.state().latePushConditions)
        assertEquals(200_100L, log.state().latePushAt)
    }

    @Test
    fun `a push's delay is unknown without Google's time and never below zero`() {
        assertEquals(-1L, pushDelay(sentAt = 0, now = 5_000))
        assertEquals(0L, pushDelay(sentAt = 5_200, now = 5_000)) // the phone's clock a little behind
        assertEquals(3_000L, pushDelay(sentAt = 2_000, now = 5_000))
        assertFalse(isLatePush(-1, lowered = false))
        assertTrue(isLatePush(-1, lowered = true))
    }

    @Test
    fun `the last call that didn't ring is kept with its reason`() {
        assertEquals(null, log.state().callNotRung)
        log.callNotRung(CallNotRung.CLOCK, skewMs = 14 * 60_000, now = 5_000)
        log.callNotRung(CallNotRung.SIGNATURE, now = 6_000)
        val state = log.state()
        assertEquals(6_000L, state.callNotRungAt)
        assertEquals(CallNotRung.SIGNATURE, state.callNotRung)
        assertEquals(0L, state.callNotRungSkewMs)
    }

    @Test
    fun `a log that can't be written never gets in the way of a send or a push`() {
        val broken = DeliveryLog(mockk { every { getSharedPreferences(any(), any()) } throws IllegalStateException("no storage") })
        broken.sent(createdAt = 1_000, now = 60_000)
        broken.secondTryAnswered(now = 60_000)
        broken.push(sentAt = 1_000, lowered = true, now = 60_000)
        broken.callNotRung(CallNotRung.ERROR, now = 60_000)
        assertEquals("Diagnostics still opens", DeliveryLogState(), broken.state())
    }

    private fun context(prefs: SharedPreferences) = mockk<Context> {
        every { getSharedPreferences("delivery_log", Context.MODE_PRIVATE) } returns prefs
    }
}

/** SharedPreferences in memory, enough for DeliveryLog. */
private class InMemoryPrefs : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()
    override fun getAll(): Map<String, *> = values.toMap()
    override fun getString(key: String, defValue: String?) = values[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?) = defValues
    override fun getInt(key: String, defValue: Int) = values[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as? Boolean ?: defValue
    override fun contains(key: String) = key in values
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        val pending = mutableMapOf<String, Any?>()
        override fun putString(key: String, value: String?) = apply { pending[key] = value }
        override fun putStringSet(key: String, values: Set<String>?) = apply { pending[key] = values }
        override fun putInt(key: String, value: Int) = apply { pending[key] = value }
        override fun putLong(key: String, value: Long) = apply { pending[key] = value }
        override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
        override fun remove(key: String) = apply { pending[key] = null }
        override fun clear() = apply { values.clear() }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() { values.putAll(pending) }
    }
}
