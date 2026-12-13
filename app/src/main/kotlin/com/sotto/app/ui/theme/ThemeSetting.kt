package com.sotto.app.ui.theme

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalView
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Settings > Theme. Dark is pure black. */
enum class ThemeMode {
    DARK,
    LIGHT,
    /** Light or dark as the phone is. */
    PHONE;

    /** Whether the app is dark, given whether the phone is. */
    fun isDark(phoneDark: Boolean): Boolean = when (this) {
        DARK -> true
        LIGHT -> false
        PHONE -> phoneDark
    }
}

/**
 * The theme setting. It lives in a small SharedPreferences file of its own, not with the other
 * settings in DataStore: an activity reads it as it starts, so Compose's first frame already has
 * the right colours without the main thread waiting on DataStore. Dark unless changed.
 */
object ThemeSetting {
    val DEFAULT = ThemeMode.DARK

    private const val PREFS = "theme"
    private const val KEY = "mode"
    /** The mode last handed to Android (12+), so it's handed over again only when it changes. */
    private const val GIVEN_TO_ANDROID = "given_to_android"

    @Volatile private var state: MutableStateFlow<ThemeMode>? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun flow(context: Context): MutableStateFlow<ThemeMode> = state ?: synchronized(this) {
        state ?: MutableStateFlow(read(context)).also { state = it }
    }

    private fun read(context: Context): ThemeMode =
        prefs(context).getString(KEY, null)
            ?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } }
            ?: DEFAULT

    fun mode(context: Context): StateFlow<ThemeMode> = flow(context).asStateFlow()

    /** [now]: saved before returning (the process is about to end), not in the background. */
    fun set(context: Context, mode: ThemeMode, now: Boolean = false) {
        prefs(context).edit(commit = now) { putString(KEY, mode.name) }
        flow(context).value = mode
        giveToAndroid(context)
    }

    /**
     * Android 12+ keeps a light/dark mode per app: handing it ours makes the window Android shows
     * while Sotto opens (drawn before any of Sotto's code runs) the theme's colour, since the
     * -notnight-v31 resources are the light ones. Older Android has no such mode, and that window
     * is black. Only when the mode changed: each call is a configuration change for the app, and
     * an open screen is rebuilt in the new theme. [set] calls it at once (the screen in front
     * should change); otherwise [giveToAndroidWhileHidden] waits until no screen shows.
     */
    fun giveToAndroid(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val mode = flow(context).value
        val prefs = prefs(context)
        if (prefs.getString(GIVEN_TO_ANDROID, null) == mode.name) return
        val uiModes = context.getSystemService(UiModeManager::class.java) ?: return
        uiModes.setApplicationNightMode(
            when (mode) {
                ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
                ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
                // For an app, AUTO means no mode of its own: the phone's applies.
                ThemeMode.PHONE -> UiModeManager.MODE_NIGHT_AUTO
            },
        )
        prefs.edit { putString(GIVEN_TO_ANDROID, mode.name) }
    }

    /**
     * Hands the mode to Android (if it doesn't have it yet: the first start, or the first since
     * an update) whenever the last Sotto screen leaves the foreground. Not as the app starts:
     * Android has already queued the screen being opened, in the old mode, and would rebuild it at
     * once, and a screen rebuilt before its first frame forgets the chat or call a notification
     * opened it for. A stopped screen is rebuilt only when it comes back, its state kept.
     */
    fun giveToAndroidWhileHidden(app: Application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0

            override fun onActivityStarted(activity: Activity) {
                started++
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started == 0 && !activity.isChangingConfigurations) giveToAndroid(app)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** Whether the app is dark now, outside Compose (an activity before its first frame). */
    fun isDark(context: Context): Boolean {
        val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return flow(context).value.isDark(phoneDark = night == Configuration.UI_MODE_NIGHT_YES)
    }
}

/** Whether the app is dark: the theme setting, kept up to date. Previews follow their own mode. */
@Composable
fun rememberAppDarkTheme(): Boolean {
    val phoneDark = isSystemInDarkTheme()
    val view = LocalView.current
    if (view.isInEditMode) return phoneDark
    val mode by ThemeSetting.mode(view.context).collectAsState()
    return mode.isDark(phoneDark)
}
