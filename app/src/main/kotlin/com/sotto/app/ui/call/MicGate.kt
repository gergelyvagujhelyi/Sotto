package com.sotto.app.ui.call

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.sotto.app.R

/**
 * What a call waits for while the microphone isn't allowed: Android's question, then, if the answer is
 * no (Android gives it by itself after two refusals, without asking), a dialog that says why nothing happens.
 */
internal class MicGate(step: Step = Step.IDLE) {
    enum class Step { IDLE, UNLOCKING, ASKING, REFUSED }

    var step by mutableStateOf(step)
        private set

    /** Something still waits for the microphone. */
    val waiting: Boolean get() = step != Step.IDLE

    /** The user wants to call or answer. */
    fun start(allowed: Boolean): Next {
        // Tapped twice: Android refuses a second question while the first is open.
        if (step == Step.ASKING) return Next.WAIT
        step = if (allowed) Step.IDLE else Step.UNLOCKING
        return if (allowed) Next.GO else Next.UNLOCK
    }

    /** The phone is unlocked (it may have been all along). True: ask Android now. */
    fun unlocked(): Boolean {
        if (step != Step.UNLOCKING) return false
        step = Step.ASKING
        return true
    }

    /** Android's answer. True: go on now. */
    fun answered(granted: Boolean): Boolean {
        // Given up meanwhile (the call is over): an answer now starts nothing.
        if (step != Step.ASKING) return false
        step = if (granted) Step.IDLE else Step.REFUSED
        return granted
    }

    /**
     * The screen is in front again. Allowed in Android's settings: nothing is left to explain. The call
     * doesn't go on by itself: the user may be back for something else, or another call may ring by now.
     */
    fun resumed(allowed: Boolean) {
        if (step == Step.REFUSED && allowed) step = Step.IDLE
    }

    fun giveUp() {
        step = Step.IDLE
    }

    enum class Next { GO, UNLOCK, WAIT }

    companion object {
        /**
         * For [callId] only: brought back when that call is gone, there is nothing to ask for. Null, to
         * place a call: kept only while the phone is [turning]. An answer that comes once the user is
         * back on a screen they had left, after another call say, must not call anyone.
         */
        fun saver(callId: String?, turning: () -> Boolean) = listSaver<MicGate, String>(
            save = { listOf(callId.orEmpty(), (if (callId != null || turning()) it.step else Step.IDLE).name) },
            restore = { (id, step) -> if (id == callId.orEmpty()) MicGate(Step.valueOf(step)) else MicGate() },
        )
    }
}

/** [ask] runs the call's next step once the microphone is allowed. */
internal class MicAsk(private val gate: MicGate, val ask: () -> Unit) {
    val waiting: Boolean get() = gate.waiting
}

/**
 * Asks for the microphone before a call is placed or answered (or, [forVoiceMessage], recorded), and shows its own dialog when Android
 * refuses. [onAllowed] runs once it's allowed. [callId]: the call it is asked for; with another call it's given up.
 * Null: to place a call.
 */
@Composable
internal fun rememberMicAsk(callId: String? = null, forVoiceMessage: Boolean = false, onAllowed: () -> Unit): MicAsk {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val go by rememberUpdatedState(onAllowed)
    val gate = rememberSaveable(callId, saver = MicGate.saver(callId) { activity?.isChangingConfigurations == true }) { MicGate() }
    fun allowed() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (gate.answered(granted)) go()
    }
    val askAndroid = { if (gate.unlocked()) launcher.launch(Manifest.permission.RECORD_AUDIO) }
    val ask = {
        when (gate.start(allowed())) {
            MicGate.Next.GO -> go()
            MicGate.Next.UNLOCK -> activity.unlocked(gate::giveUp, askAndroid)
            MicGate.Next.WAIT -> Unit
        }
    }

    LifecycleResumeEffect(gate) {
        gate.resumed(allowed())
        // Turned while it was being unlocked: this screen is a new one, and hears nothing of the unlocking.
        if (gate.step == MicGate.Step.UNLOCKING && !activity.isLocked()) askAndroid()
        onPauseOrDispose { }
    }

    if (gate.step == MicGate.Step.REFUSED) {
        // Refused once, Android still asks again; after that only its settings help.
        val asksAgain = activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
        AlertDialog(
            onDismissRequest = gate::giveUp,
            icon = { Icon(Icons.Rounded.MicOff, contentDescription = null) },
            title = { Text(stringResource(R.string.call_mic_title)) },
            text = {
                Text(
                    stringResource(
                        when {
                            forVoiceMessage -> if (asksAgain) R.string.chat_mic_body else R.string.chat_mic_body_settings
                            else -> if (asksAgain) R.string.call_mic_body else R.string.call_mic_body_settings
                        },
                    ),
                )
            },
            confirmButton = {
                if (asksAgain) {
                    TextButton(onClick = ask) { Text(stringResource(R.string.call_mic_allow)) }
                } else {
                    TextButton(onClick = {
                        activity.unlocked({}) {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                            )
                        }
                    }) { Text(stringResource(R.string.contacts_open_settings)) }
                }
            },
            dismissButton = { TextButton(onClick = gate::giveUp) { Text(stringResource(R.string.call_not_now)) } },
        )
    }
    return MicAsk(gate, ask)
}

private fun Activity?.isLocked() = this?.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

/** Android's question and its settings stay behind the lock screen: has the phone unlocked first. */
private fun Activity?.unlocked(onCancelled: () -> Unit, then: () -> Unit) {
    if (this == null || !isLocked()) return then()
    getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
        override fun onDismissSucceeded() = then()
        override fun onDismissCancelled() = onCancelled()
        override fun onDismissError() = then()
    })
}
