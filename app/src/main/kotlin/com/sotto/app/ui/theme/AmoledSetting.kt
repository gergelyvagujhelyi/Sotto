package com.sotto.app.ui.theme

import android.app.Activity
import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.edit
import androidx.core.graphics.drawable.toDrawable
import com.sotto.app.R
import com.sotto.app.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.map

/**
 * A copy of the Pure black setting (which lives in DataStore with the other settings) in a small
 * SharedPreferences file, read as an activity starts: Compose then draws black from its first
 * frame without the main thread waiting on DataStore. Written whenever the setting is.
 */
object AmoledStartCopy {
    private const val PREFS = "theme_start"
    private const val KEY = "amoled_black"

    fun read(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    /** [now]: saved before returning (the process is about to end), not in the background. */
    fun write(context: Context, on: Boolean, now: Boolean = false) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = now) { putBoolean(KEY, on) }
}

/**
 * The Pure black setting, kept up to date while shown; [initial] is [AmoledStartCopy]'s answer.
 * Puts the copy right if it differs from the setting (a lost write, a build from before the copy),
 * so a wrong first frame happens once, not on every start.
 */
@Composable
fun rememberAmoledBlack(settings: SettingsRepository, initial: Boolean): Boolean {
    val context = LocalContext.current
    val amoledBlack by remember(settings) { settings.getPrivacySettings().map { it.amoledBlack } }
        .collectAsState(initial = initial)
    LaunchedEffect(amoledBlack) {
        if (AmoledStartCopy.read(context) != amoledBlack) AmoledStartCopy.write(context, amoledBlack)
    }
    return amoledBlack
}

/**
 * The window behind Compose (seen during transitions) in the screen's background: black with
 * Pure black in dark mode, otherwise colors.xml's window_background, or call_window_background
 * for an [alwaysDark] screen (the call). The system's starting window, drawn before the app runs,
 * can't read the setting: it shows the manifest theme's colour (Theme.Sotto's grey, or
 * Theme.SottoCall's dark one for the call) until then.
 */
@Composable
fun WindowBackgroundFollows(amoledBlack: Boolean, alwaysDark: Boolean = false) {
    val view = LocalView.current
    val black = amoledBlack && isSystemInDarkTheme()
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val color = when {
            black -> android.graphics.Color.BLACK
            // A screen that's dark in light mode too (a call): its own dark colour, not the light window.
            alwaysDark -> view.context.getColor(R.color.call_window_background)
            else -> view.context.getColor(R.color.window_background)
        }
        window.setBackgroundDrawable(color.toDrawable())
    }
}
