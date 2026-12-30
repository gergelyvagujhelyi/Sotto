package com.sotto.app.ui.call

import androidx.lifecycle.SavedStateHandle
import com.sotto.app.call.CallManager
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The call screen dials only when it was opened to start a call, and only once. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CallViewModelTest {

    private val callState = MutableStateFlow<CallState?>(null)
    /** Whether a call gets as far as its offer. */
    private var offering = true
    private val callManager = mockk<CallManager>(relaxed = true) {
        every { callState } returns this@CallViewModelTest.callState
        every { initiateCall(any(), any(), any()) } answers { if (offering) thirdArg<() -> Unit>()() }
    }

    private val conversations = mockk<com.sotto.app.domain.repository.ConversationRepository>(relaxed = true) {
        coEvery { isChosen(any()) } returns true
        every { observeBlocked(any()) } returns MutableStateFlow(false)
    }
    private val sendMyName = mockk<com.sotto.app.domain.usecase.SendMyNameUseCase>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(android.net.Uri::class)
        every { android.net.Uri.decode(any()) } answers { firstArg() }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(android.net.Uri::class)
    }

    private fun screen(dial: Boolean?, saved: Map<String, Any?> = emptyMap()): CallViewModel {
        val args = mutableMapOf<String, Any?>("contactId" to "peer", "displayName" to "Astrid")
        if (dial != null) args["dial"] = dial
        return CallViewModel(SavedStateHandle(args + saved), callManager, conversations, sendMyName)
    }

    private fun call(status: CallStatus, direction: CallDirection = CallDirection.OUTGOING) =
        CallState(callId = "c1", peerId = "peer", peerDisplayName = "Astrid", direction = direction, status = status)

    @Test
    fun `the call button dials`() {
        screen(dial = true).onMicPermissionGranted()
        verify(exactly = 1) { callManager.initiateCall("peer", "Astrid", any()) }
    }

    @Test
    fun `calling someone not accepted accepts them and sends the user's name`() {
        coEvery { conversations.isChosen("peer") } returns false
        screen(dial = true).onMicPermissionGranted()
        coVerify(exactly = 1) { conversations.getOrCreateConversation("peer") }
        verify(exactly = 1) { sendMyName("peer") }
    }

    @Test
    fun `calling someone blocked, or without getting as far as an offer, accepts nobody`() {
        coEvery { conversations.isChosen("peer") } returns false
        offering = false
        screen(dial = true).onMicPermissionGranted()
        offering = true
        every { conversations.observeBlocked("peer") } returns MutableStateFlow(true)
        screen(dial = true).onMicPermissionGranted()
        coVerify(exactly = 0) { conversations.getOrCreateConversation(any()) }
        verify(exactly = 0) { sendMyName(any()) }
    }

    @Test
    fun `calling a contact, or tapping Call during another call, accepts nobody`() {
        screen(dial = true).onMicPermissionGranted()
        coEvery { conversations.isChosen("peer") } returns false
        callState.value = call(CallStatus.CONNECTED)
        screen(dial = true).onMicPermissionGranted()
        coVerify(exactly = 0) { conversations.getOrCreateConversation(any()) }
        verify(exactly = 0) { sendMyName(any()) }
    }

    @Test
    fun `the call button dials once, however often the screen starts`() {
        val vm = screen(dial = true)
        vm.onMicPermissionGranted()
        callState.value = null // that call ended
        vm.onMicPermissionGranted() // the screen was rebuilt (a rotation, a return to the app)
        verify(exactly = 1) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `the call button calls back from a call's end screen`() {
        callState.value = call(CallStatus.ENDED)
        screen(dial = true).onMicPermissionGranted()
        verify(exactly = 1) { callManager.initiateCall("peer", "Astrid", any()) }
    }

    @Test
    fun `also from the end of a call that came in, but never while one still rings`() {
        callState.value = call(CallStatus.ENDED, CallDirection.INCOMING)
        screen(dial = true).onMicPermissionGranted()
        verify(exactly = 1) { callManager.initiateCall("peer", "Astrid", any()) }

        callState.value = call(CallStatus.RINGING, CallDirection.INCOMING)
        val vm = screen(dial = true)
        callState.value = null
        vm.onMicPermissionGranted()
        verify(exactly = 1) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `the call button tapped during another call never dials once that call ends`() {
        callState.value = call(CallStatus.CONNECTED)
        val vm = screen(dial = true)
        vm.onMicPermissionGranted() // shows the call that's going on
        callState.value = null // ended from the notification; the screen is rebuilt on return
        vm.onMicPermissionGranted()
        verify(exactly = 0) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `a screen opened from the call bar never dials when that call ends`() {
        // The bar returns to our outgoing call; it ends (hung up from the notification) and the
        // screen is rebuilt when the user comes back to the app.
        callState.value = call(CallStatus.CONNECTED)
        val vm = screen(dial = false)
        vm.onMicPermissionGranted()
        callState.value = null
        vm.onMicPermissionGranted()
        verify(exactly = 0) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `a screen opened from the call bar just as the call ends never dials`() {
        callState.value = call(CallStatus.PEER_GONE)
        screen(dial = false).onMicPermissionGranted()
        verify(exactly = 0) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `a screen for an incoming call never dials, even after it ends`() {
        callState.value = call(CallStatus.RINGING, CallDirection.INCOMING)
        val vm = screen(dial = false)
        callState.value = null
        vm.onMicPermissionGranted()
        verify(exactly = 0) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `a dialling screen that meets an incoming call never dials its caller`() {
        // The incoming call's guard, not the dial flag, is what stops this one.
        callState.value = call(CallStatus.RINGING, CallDirection.INCOMING)
        val vm = screen(dial = true)
        callState.value = null
        vm.onMicPermissionGranted()
        verify(exactly = 0) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `a call screen restored after Android stopped Sotto never dials again`() {
        // Process death: Navigation restores the route and what the screen saved.
        screen(dial = true, saved = mapOf("call_screen_started" to true)).onMicPermissionGranted()
        verify(exactly = 0) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `a screen opened without saying it may dial never dials`() {
        screen(dial = null).onMicPermissionGranted()
        verify(exactly = 0) { callManager.initiateCall(any(), any(), any()) }
    }

    @Test
    fun `the microphone is asked for only while the call is still to be placed`() {
        assertFalse(screen(dial = false).toPlace)
        val vm = screen(dial = true)
        assertTrue(vm.toPlace)
        vm.onMicPermissionGranted()
        assertFalse(vm.toPlace)
        assertFalse(screen(dial = true, saved = mapOf("call_screen_started" to true)).toPlace)
    }
}
