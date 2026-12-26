package com.sotto.app.ui.components

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.sotto.app.R
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest

/** What the bar above every screen says while Sotto can't reach its relay. */
enum class ConnectionProblem { NO_INTERNET, CONNECTING }

/** A short reconnect (a network switch) shows nothing. */
internal const val GRACE_MS = 3_000L

/**
 * Coming on screen, Sotto connects, which can take several seconds on a slow line: "Connecting…"
 * shows only if it still hasn't by then. "No internet connection" doesn't wait for this.
 */
internal const val OPENING_GRACE_MS = 8_000L

/** Calm slate, as the update bar's "on its way": it informs, nothing is wrong with what the user did. */
private val BarColor = Color(0xFF475569)

/**
 * The problem to show, once it has lasted a few seconds ([GRACE_MS], and for "Connecting…" at
 * least [OPENING_GRACE_MS] on screen); null while connected, or until then. Collected only while
 * Sotto is on screen: each collection counts as opening it, so time spent in the background,
 * where the socket is closed on purpose, never counts.
 *
 * [online]: the phone has a network at all. Without one it's "no internet" even while the socket
 * still counts as open: a socket whose network went away only shows as dead once its next ping
 * goes unanswered, up to half a minute later. [now] is a clock in ms.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun connectionProblems(
    connected: Flow<Boolean>,
    online: Flow<Boolean>,
    now: () -> Long = SystemClock::elapsedRealtime,
): Flow<ConnectionProblem?> = flow {
    // At once, so what was shown when Sotto left the screen doesn't flash up on the way back.
    emit(null)
    val openedAt = now()
    var lostAt: Long? = null
    var showing = false
    emitAll(
        combine(connected, online) { c, o -> c to o }.distinctUntilChanged().transformLatest { (isConnected, isOnline) ->
            if (isConnected && isOnline) {
                lostAt = null
                showing = false
                emit(null)
                return@transformLatest
            }
            val since = lostAt ?: now().also { lostAt = it }
            // Once a bar shows, it only changes its text: no gap while the network comes back.
            if (!showing) {
                val due = if (isOnline) maxOf(since + GRACE_MS, openedAt + OPENING_GRACE_MS) else since + GRACE_MS
                delay(due - now())
                showing = true
            }
            emit(if (isOnline) ConnectionProblem.CONNECTING else ConnectionProblem.NO_INTERNET)
        },
    )
}

/**
 * Above every screen while Sotto can't reach its relay: messages wait (and go once it's back),
 * new ones don't come in. Draws under the status bar itself when it's the topmost bar.
 */
@Composable
fun ConnectionBar(problem: ConnectionProblem?, underStatusBar: Boolean, modifier: Modifier = Modifier) {
    problem ?: return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(BarColor)
            .then(if (underStatusBar) Modifier.statusBarsPadding() else Modifier)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (problem == ConnectionProblem.NO_INTERNET) {
            Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
        } else {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White)
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = stringResource(
                if (problem == ConnectionProblem.NO_INTERNET) R.string.connection_no_internet else R.string.connection_connecting,
            ),
            style = MaterialTheme.typography.labelLarge,
            color = Color.White,
        )
    }
}
