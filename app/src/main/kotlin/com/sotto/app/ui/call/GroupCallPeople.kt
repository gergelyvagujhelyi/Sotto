package com.sotto.app.ui.call

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.sotto.app.R
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.domain.model.GroupCallInfo
import com.sotto.app.domain.model.GroupCallPerson
import com.sotto.app.ui.components.Avatar
import com.sotto.app.ui.theme.CallGreen
import com.sotto.app.ui.theme.SottoTheme

/** More ringing than this are counted in a line, not shown one by one. */
private const val MOST_TILES = 6

/** A group call: its time, and a tile for each other person. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GroupCallPeople(call: CallState, group: GroupCallInfo, speaking: Set<String>, status: @Composable () -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val inCall = group.people.filter { it.status != GroupCallPerson.Status.RINGING }
    val ringing = group.people - inCall.toSet()
    val shown = if (group.people.size <= MOST_TILES) group.people else inCall
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val avatar = if (maxHeight < 360.dp) 56.dp else if (shown.size <= 3) 88.dp else 72.dp
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                call.peerDisplayName,
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            status()
            Spacer(Modifier.height(24.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                shown.forEach { PersonTile(it, speaking = it.userId in speaking && !it.muted, avatar) }
            }
            if (shown.size < group.people.size) {
                Spacer(Modifier.height(20.dp))
                Text(
                    pluralStringResource(R.plurals.call_group_ringing_count, ringing.size, ringing.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            if (group.people.isEmpty() && call.status == CallStatus.CONNECTED) {
                Text(
                    stringResource(R.string.call_group_alone),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun PersonTile(person: GroupCallPerson, speaking: Boolean, avatar: androidx.compose.ui.unit.Dp) {
    val colors = MaterialTheme.colorScheme
    val connected = person.status == GroupCallPerson.Status.CONNECTED
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        // Read out as one: the name, then how it stands with them.
        modifier = Modifier.width(120.dp).semantics(mergeDescendants = true) {},
    ) {
        // The ring's place is always there, so nothing moves when they speak.
        Box(
            Modifier
                .size(avatar + 12.dp)
                .border(3.dp, if (speaking && connected) CallGreen else Color.Transparent, CircleShape)
                .padding(6.dp)
                .alpha(if (connected) 1f else 0.5f),
            contentAlignment = Alignment.Center,
        ) { Avatar(name = person.name, seed = person.userId, size = avatar) }
        Spacer(Modifier.height(6.dp))
        Text(person.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        val word = when (person.status) {
            GroupCallPerson.Status.RINGING -> R.string.call_ringing
            GroupCallPerson.Status.CONNECTING -> R.string.call_connecting
            GroupCallPerson.Status.RECONNECTING -> R.string.call_reconnecting
            GroupCallPerson.Status.CONNECTED -> if (person.muted) R.string.call_muted else null
        }
        val color = if (person.status == GroupCallPerson.Status.RECONNECTING) SottoTheme.colors.warning else colors.onSurfaceVariant
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (connected && person.muted) {
                Icon(Icons.Rounded.MicOff, contentDescription = null, tint = color, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
            }
            // Its line is kept too when there is nothing to say.
            Text(word?.let { stringResource(it) } ?: "", style = MaterialTheme.typography.bodySmall, color = color, maxLines = 1)
        }
    }
}
