package com.sotto.app.ui.call

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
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
internal class MicGate(step: Step = Step.IDLE, private var settingsAt: Long = 0) {
    enum class Step { IDLE, ASKING, REFUSED, IN_SETTINGS }

    var step by mutableStateOf(step)
        private set

    /** Something still waits for the microphone. */
    val waiting: Boolean get() = step != Step.IDLE

    /** True: go on now. False: Android is to be asked. */
    fun start(allowed: Boolean): Boolean {
        step = if (allowed) Step.IDLE else Step.ASKING
        return allowed
    }

    /** Android's answer. True: go on now. */
    fun answered(granted: Boolean): Boolean {
        // Given up meanwhile (the call is over): an answer now starts nothing.
        if (step != Step.ASKING) return false
        step = if (granted) Step.IDLE else Step.REFUSED
        return granted
    }

    fun openedSettings(now: Long) {
        step = Step.IN_SETTINGS
        settingsAt = now
    }

    /**
     * The screen is in front again. True: allowed in Android's settings just now, go on. Later than
     * [RETURN_MS], or allowed some other way, nobody waits for the call any more: it mustn't start by itself.
     */
    fun resumed(allowed: Boolean, now: Long): Boolean {
        val fromSettings = step == Step.IN_SETTINGS
        if (!fromSettings && step != Step.REFUSED) return false
        step = if (allowed) Step.IDLE else Step.REFUSED
        return allowed && fromSettings && now - settingsAt in 0..RETURN_MS
    }

    fun giveUp() {
        step = Step.IDLE
    }

    companion object {
        const val RETURN_MS = 60_000L

        val Saver = listSaver<MicGate, Any>(
            save = { listOf(it.step.name, it.settingsAt) },
            restore = { MicGate(Step.valueOf(it[0] as String), it[1] as Long) },
        )
    }
}

/** [ask] runs the call's next step once the microphone is allowed. */
internal class MicAsk(private val gate: MicGate, val ask: () -> Unit) {
    val waiting: Boolean get() = gate.waiting
}

/**
 * Asks for the microphone before a call is placed or answered, and shows its own dialog when Android
 * refuses. [onAllowed] runs once it's allowed. [callId]: what it is asked for; with another call, or none, it's given up.
 */
@Composable
internal fun rememberMicAsk(callId: String? = null, onAllowed: () -> Unit): MicAsk {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val go by rememberUpdatedState(onAllowed)
    val gate = rememberSaveable(callId, saver = MicGate.Saver) { MicGate() }
    fun allowed() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (gate.answered(granted)) go()
    }
    val ask = { if (gate.start(allowed())) go() else activity.unlocked(gate::giveUp) { launcher.launch(Manifest.permission.RECORD_AUDIO) } }

    LifecycleResumeEffect(gate) {
        if (gate.resumed(allowed(), SystemClock.elapsedRealtime())) go()
        onPauseOrDispose { }
    }

    if (gate.step == MicGate.Step.REFUSED || gate.step == MicGate.Step.IN_SETTINGS) {
        // Refused once, Android still asks again; after that only its settings help.
        val asksAgain = activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
        AlertDialog(
            onDismissRequest = gate::giveUp,
            icon = { Icon(Icons.Rounded.MicOff, contentDescription = null) },
            title = { Text(stringResource(R.string.call_mic_title)) },
            text = { Text(stringResource(if (asksAgain) R.string.call_mic_body else R.string.call_mic_body_settings)) },
            confirmButton = {
                if (asksAgain) {
                    TextButton(onClick = ask) { Text(stringResource(R.string.call_mic_allow)) }
                } else {
                    TextButton(onClick = {
                        activity.unlocked({}) {
                            gate.openedSettings(SystemClock.elapsedRealtime())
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

/** Android's question and its settings stay behind the lock screen: has the phone unlocked first. */
private fun Activity?.unlocked(onCancelled: () -> Unit, then: () -> Unit) {
    val keyguard = this?.getSystemService(KeyguardManager::class.java)
    if (this == null || keyguard?.isKeyguardLocked != true) return then()
    keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
        override fun onDismissSucceeded() = then()
        override fun onDismissCancelled() = onCancelled()
        override fun onDismissError() = then()
    })
}
