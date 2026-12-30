package com.sotto.app.ui.call

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sotto.app.call.CallManager
import com.sotto.app.domain.model.CallState
import com.sotto.app.ui.text.UiText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class CallViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val callManager: CallManager,
    private val conversations: com.sotto.app.domain.repository.ConversationRepository,
    private val sendMyName: com.sotto.app.domain.usecase.SendMyNameUseCase,
) : ViewModel() {

    val callState: StateFlow<CallState?> = callManager.callState
    /** Who is speaking in a group call. */
    val speaking: kotlinx.coroutines.flow.Flow<Set<String>> = callManager.speaking
    val callError: StateFlow<UiText?> = callManager.callError

    private val pendingContactId: String = savedStateHandle["contactId"] ?: ""
    private val pendingDisplayName: String = savedStateHandle.get<String>("displayName")
        ?.let { Uri.decode(it) } ?: pendingContactId.take(8)

    /**
     * Opened to call [pendingContactId] (the call button, Verify by phone): only then does this
     * screen dial. Opened to show a call (the call bar, an incoming call), it never does: that
     * call may end while the screen opens, or before Android rebuilds it (the user ended it from
     * the notification while Sotto was in the background), and the screen called the person
     * again when the user came back.
     */
    private val dial: Boolean = savedStateHandle.get<Boolean>("dial") == true
    val dials: Boolean get() = dial

    /** This screen still has its call to place. */
    val toPlace: Boolean get() = dial && !outgoingStarted

    /** [pendingContactId] is a group: everyone in it is called. */
    private val group: Boolean = savedStateHandle.get<Boolean>("group") == true

    /**
     * Whether this screen already did its start-up (dialing, or showing an incoming
     * call). Kept in SavedStateHandle: after process death Navigation restores the
     * call route with a new ViewModel and no call state, and a plain field would
     * make it dial the contact again — even the peer of an incoming call.
     */
    private var outgoingStarted: Boolean
        get() = savedStateHandle.get<Boolean>(KEY_STARTED) == true
        set(value) { savedStateHandle[KEY_STARTED] = value }

    init {
        // Opened for an incoming call: this screen must never dial. (One that is over may still show
        // for a moment: the user calls, or comes back into a group's call they just left.)
        if (callManager.callState.value?.let { it.direction == com.sotto.app.domain.model.CallDirection.INCOMING && !it.status.isOver } == true) {
            outgoingStarted = true
        }
    }

    /**
     * Called by the UI once microphone permission is confirmed.
     * Initiates an outgoing call if no call is active, or accepts an incoming one.
     */
    fun onMicPermissionGranted() {
        if (!dial || outgoingStarted || pendingContactId.isEmpty()) return
        // The call button's one call: placed now or never. If a call is going on (the button was
        // tapped during one), this screen shows it, and must not dial once that call ends.
        outgoingStarted = true
        val current = callManager.callState.value
        // A finished call may still show its end screen: the call button calls again anyway.
        if (current != null && !current.status.isOver) return
        if (group) callManager.startGroupCall(pendingContactId, pendingDisplayName)
        else callManager.initiateCall(pendingContactId, pendingDisplayName, onOffering = ::acceptByCalling)
    }

    /**
     * The user calls them, which accepts a message request, or someone known only from a group:
     * otherwise their call back wouldn't ring (#255). Done whole, also when the screen goes.
     */
    private fun acceptByCalling() {
        viewModelScope.launch {
            withContext(NonCancellable) {
                try {
                    if (conversations.isChosen(pendingContactId) || conversations.observeBlocked(pendingContactId).first()) return@withContext
                    conversations.getOrCreateConversation(pendingContactId)
                    sendMyName(pendingContactId)
                } catch (e: Exception) {
                    // The call goes on; they stay a request.
                    com.sotto.app.util.Diag.i("CallViewModel", "Couldn't accept who is called: ${e::class.simpleName}")
                }
            }
        }
    }

    private companion object {
        const val KEY_STARTED = "call_screen_started"
    }

    val autoAcceptRequest: StateFlow<String?> = callManager.autoAcceptRequest
    fun consumeAutoAccept(): Boolean = callManager.consumeAutoAccept()

    fun acceptCall() {
        callManager.acceptCall()
    }
    fun rejectCall() = callManager.rejectCall()
    fun hangup() = callManager.hangup()
    fun toggleMute() = callManager.toggleMute()
    fun toggleSpeaker() = callManager.toggleSpeaker()
    fun toggleLouder() = callManager.toggleLouder()
    fun startVerification() = callManager.startVerification()
    fun answerVerification(matches: Boolean) = callManager.answerVerification(matches)
    fun dismissVerification() = callManager.dismissVerification()
    fun selectAudioRoute(route: com.sotto.app.domain.model.AudioRoute) = callManager.selectAudioRoute(route)
    fun clearCallError() = callManager.clearCallError()
}
