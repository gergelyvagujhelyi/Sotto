package com.sotto.app.call

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.sotto.app.MainActivity
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.domain.repository.SettingsRepository
import com.sotto.app.ui.call.CallScreen
import com.sotto.app.ui.theme.SottoTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The call screen on its own, for the incoming-call notification (Answer and tap) and the
 * ongoing-call notification.
 *
 * The manifest marks it to show over the lock screen, so Answer on a locked phone opens the
 * call without unlocking. Android only lets a notification open an activity over the lock
 * screen when the manifest says so, and MainActivity can't: that would put the chats over the
 * lock screen too. It opens when tapped; an incoming call opens it by itself, on a locked phone,
 * only with Settings > Calls > Full-screen incoming calls. Leaving this screen while the phone is unlocked hands over to the app (with its
 * ongoing-call bar); while it's locked, the screen just goes away.
 */
@AndroidEntryPoint
class CallActivity : ComponentActivity() {

    @Inject lateinit var callManager: CallManager
    @Inject lateinit var settingsRepository: SettingsRepository

    /** The call filled the screen by itself; false once the user opens it (a tap, Answer). */
    private var openedByCall by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Always dark: dark bar scrims (Android 8-9 draws them from these, not from the theme)
        // and light bar icons, in light mode too.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            // The manifest attributes exist from Android 8.1.
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        lifecycleScope.launch {
            settingsRepository.getPrivacySettings().collect { settings ->
                if (settings.screenSecurity) {
                    window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
        }
        // Rebuilt (turned, say), it has the same intent: Answer was tapped once, and counts once.
        if (!handle(intent, tapped = savedInstanceState == null)) return
        // A locked phone's screen goes off within seconds: not while the call still rings.
        lifecycleScope.launch {
            callManager.callState
                .map { it?.direction == CallDirection.INCOMING && it.status == CallStatus.RINGING }
                .distinctUntilChanged()
                .collect { ringing ->
                    val keepOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    if (ringing) window.addFlags(keepOn) else window.clearFlags(keepOn)
                }
        }
        setContent {
            SottoTheme {
                CallScreen(
                    openedByCall = openedByCall,
                    onCallEnded = { finishAndRemoveTask() },
                    onMinimize = {
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        )
                        finishAndRemoveTask()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent, tapped = true)
    }

    override fun onResume() {
        super.onResume()
        // On screen now: the call's service may take the microphone (Android only allows
        // that while the app is in the foreground).
        callManager.refreshCallService()
    }

    /** False (and finishing) when the notification belonged to a call that's already over. */
    private fun handle(intent: Intent?, tapped: Boolean): Boolean {
        val callId = intent?.getStringExtra(CallNotifier.EXTRA_CALL_ID)
        val call = callManager.callState.value
        if (call == null || (callId != null && call.callId != callId)) {
            finishAndRemoveTask()
            return false
        }
        openedByCall = intent?.action == CallNotifier.ACTION_FILL_SCREEN
        if (tapped && intent?.action == CallNotifier.ACTION_ACCEPT_CALL) callManager.requestAutoAccept(call.callId)
        return true
    }
}
