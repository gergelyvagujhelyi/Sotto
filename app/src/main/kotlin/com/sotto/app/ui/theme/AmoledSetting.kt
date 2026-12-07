package com.sotto.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.sotto.app.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Pure black setting as it is now, read before an activity's first frame so a dark launch
 * with it on doesn't draw grey first. Waits at most 300 ms (it's normally a few), then assumes off.
 */
fun SettingsRepository.amoledBlackNow(): Boolean =
    runBlocking { withTimeoutOrNull(300) { getPrivacySettings().first().amoledBlack } } ?: false

/** The Pure black setting, kept up to date while shown; [initial] is [amoledBlackNow]'s answer. */
@Composable
fun rememberAmoledBlack(settings: SettingsRepository, initial: Boolean): Boolean {
    val amoledBlack by remember(settings) { settings.getPrivacySettings().map { it.amoledBlack } }
        .collectAsState(initial = initial)
    return amoledBlack
}
