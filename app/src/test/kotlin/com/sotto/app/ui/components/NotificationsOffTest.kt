package com.sotto.app.ui.components

import android.app.NotificationManager.IMPORTANCE_HIGH
import android.app.NotificationManager.IMPORTANCE_NONE
import com.sotto.app.call.CallNotifier
import com.sotto.app.connection.NotificationsOff
import org.junit.Assert.assertEquals
import org.junit.Test

/** A single kind of notification turned off in Android's settings is noticed (#266). */
class NotificationsOffTest {
    private val on = mapOf(CallNotifier.CHANNEL_INCOMING to IMPORTANCE_HIGH, "messages_v2" to IMPORTANCE_HIGH, "groups_v1" to IMPORTANCE_HIGH)

    @Test
    fun `calls and messages turned off are each noticed`() {
        assertEquals(emptySet<NotificationsOff>(), notificationsOff(true, on))
        assertEquals(setOf(NotificationsOff.CALLS), notificationsOff(true, on + (CallNotifier.CHANNEL_INCOMING to IMPORTANCE_NONE)))
        assertEquals(setOf(NotificationsOff.MESSAGES), notificationsOff(true, on + ("messages_v2" to IMPORTANCE_NONE)))
    }

    @Test
    fun `messages with a sound of their own have another channel, and that one counts`() {
        assertEquals(setOf(NotificationsOff.MESSAGES), notificationsOff(true, on + ("messages_v3" to IMPORTANCE_NONE)))
        assertEquals(emptySet<NotificationsOff>(), notificationsOff(true, on + ("messages_v2" to IMPORTANCE_NONE) + ("messages_v3" to IMPORTANCE_HIGH)))
    }

    @Test
    fun `groups turned off, or no channels yet, is nothing to warn about`() {
        assertEquals(emptySet<NotificationsOff>(), notificationsOff(true, on + ("groups_v1" to IMPORTANCE_NONE)))
        assertEquals(emptySet<NotificationsOff>(), notificationsOff(true, emptyMap()))
    }

    @Test
    fun `with all of them off, only that is said`() {
        assertEquals(setOf(NotificationsOff.ALL), notificationsOff(false, on + ("messages_v2" to IMPORTANCE_NONE)))
    }
}
