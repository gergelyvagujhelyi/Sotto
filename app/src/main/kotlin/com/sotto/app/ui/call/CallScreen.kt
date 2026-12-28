package com.sotto.app.ui.call

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PersonSearch
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.SwapCalls
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sotto.app.R
import com.sotto.app.call.hasRouteChoice
import com.sotto.app.domain.model.AudioRoute
import com.sotto.app.domain.model.AudioRouteKind
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallPath
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.ui.components.AppSnackbarHost
import com.sotto.app.ui.components.ScreenBackground
import com.sotto.app.ui.components.Avatar
import com.sotto.app.ui.components.InfoPill
import com.sotto.app.ui.components.cardSurface
import com.sotto.app.ui.text.asString
import com.sotto.app.ui.text.resolve
import com.sotto.app.ui.theme.SottoTheme
import com.sotto.app.ui.theme.CallGreen
import com.sotto.app.ui.theme.CallRed
import com.sotto.app.ui.theme.ForcedDarkTheme
import com.sotto.app.ui.theme.LocalReduceMotion
import kotlinx.coroutines.delay

@Composable
fun CallScreen(
    onCallEnded: () -> Unit,
    onMinimize: () -> Unit = {},
    /** The call filled a locked phone's screen by itself, wherever the phone is. */
    openedByCall: Boolean = false,
    viewModel: CallViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val callState by viewModel.callState.collectAsState()
    // The call as last seen, shown once it's gone: CallManager forgets an ended call 2 s after
    // it ends, while this screen may still be on its way out (it closes after 1.5 s, and the
    // closing animation can run past 2 s on a slow phone). The name turned to "Unknown" then.
    var lastCall by remember { mutableStateOf(callState) }
    LaunchedEffect(callState) { if (callState != null) lastCall = callState }
    val callError by viewModel.callError.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    // Back during a live call leaves this screen while the call goes on: the rest of the
    // app shows a bar that returns here, and so does the ongoing-call notification. On a
    // locked phone the call shows over the lock screen, so Back sends the app to the
    // background instead of revealing the chats.
    val callLive = callState?.status?.let {
        it !in setOf(
            CallStatus.ENDED, CallStatus.FAILED, CallStatus.NO_RELAY,
            CallStatus.REJECTED, CallStatus.BUSY, CallStatus.UNAVAILABLE, CallStatus.PEER_GONE,
            CallStatus.NO_NETWORK,
            CallStatus.PEER_OUTDATED,
        )
    } == true
    val pocket = rememberPocketState(
        active = openedByCall && callState?.direction == CallDirection.INCOMING && callState?.status == CallStatus.RINGING,
        callId = callState?.callId,
    )
    val minimize: () -> Unit = minimize@{
        if (pocket.blocks) return@minimize
        val locked = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        if (locked) (context as? android.app.Activity)?.moveTaskToBack(true) else onMinimize()
    }
    androidx.activity.compose.BackHandler(enabled = callLive, onBack = minimize)

    LaunchedEffect(callError) {
        callError?.let {
            snackbarHostState.showSnackbar(it.resolve(context))
            viewModel.clearCallError()
        }
    }

    // Permission launcher — shared by outgoing auto-start and incoming Accept button.
    // The callback checks current state to decide what to do after grant.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val state = viewModel.callState.value
            if (state?.direction == CallDirection.INCOMING && state.status == CallStatus.RINGING) {
                // User pressed Accept → permission dialog → granted → accept the call
                viewModel.acceptCall()
            } else {
                viewModel.onMicPermissionGranted()
            }
        }
    }

    // Accepted from the incoming-call notification: answer like the Accept button.
    val autoAcceptRequest by viewModel.autoAcceptRequest.collectAsState()
    LaunchedEffect(autoAcceptRequest, callState?.callId) {
        if (autoAcceptRequest == null || !viewModel.consumeAutoAccept()) return@LaunchedEffect
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.acceptCall()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // For outgoing calls: request permission immediately so the call can start.
    // For incoming calls: skip — let the user see who's calling first.
    // The Accept button handles permission when they choose to answer.
    LaunchedEffect(Unit) {
        val state = viewModel.callState.value
        if (state?.direction == CallDirection.INCOMING && !(state.status.isOver && viewModel.dials)) return@LaunchedEffect

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.onMicPermissionGranted()
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Auto-navigate back when call ends
    LaunchedEffect(callState) {
        val state = callState
        if (state == null) {
            // Give a moment for state to be set (e.g. incoming call navigation)
            delay(500)
            if (viewModel.callState.value == null) {
                onCallEnded()
            }
        } else when (state.status) {
            CallStatus.ENDED, CallStatus.FAILED, CallStatus.NO_RELAY,
            CallStatus.REJECTED, CallStatus.BUSY, CallStatus.UNAVAILABLE -> {
                delay(1500)
                onCallEnded()
            }
            // Why the call ended takes reading (CallManager keeps these states as long).
            CallStatus.PEER_GONE, CallStatus.NO_NETWORK, CallStatus.PEER_OUTDATED -> {
                delay(4000)
                onCallEnded()
            }
            else -> {}
        }
    }

    CallContent(
        callState = callState ?: lastCall,
        speaking = if (callState?.group != null) viewModel.speaking.collectAsStateWithLifecycle(emptySet()).value else emptySet(),
        snackbarHostState = snackbarHostState,
        onAccept = {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) {
                viewModel.acceptCall()
            } else {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        onDecline = viewModel::rejectCall,
        blocked = pocket.blocks,
        covered = pocket.covered,
        onUnblock = pocket::release,
        onHangup = viewModel::hangup,
        onToggleMute = viewModel::toggleMute,
        onToggleSpeaker = viewModel::toggleSpeaker,
        onSelectAudioRoute = viewModel::selectAudioRoute,
        onToggleLouder = viewModel::toggleLouder,
        onMinimize = if (callLive) minimize else null,
        onVerify = viewModel::startVerification,
        onVerifyAnswer = viewModel::answerVerification,
        onVerifyDismiss = viewModel::dismissVerification,
        onClose = onCallEnded,
    )
}

/** The call UI. Always dark and immersive, whatever the system theme. */
@Composable
fun CallContent(
    callState: CallState?,
    snackbarHostState: SnackbarHostState,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    /** Leave this screen while the call goes on; null hides the button. */
    onMinimize: (() -> Unit)? = null,
    onSelectAudioRoute: (AudioRoute) -> Unit = {},
    onToggleLouder: () -> Unit = {},
    /** Verify by phone: compare seven emoji with the other person (ADR-31). */
    onVerify: () -> Unit = {},
    onVerifyAnswer: (matches: Boolean) -> Unit = {},
    onVerifyDismiss: () -> Unit = {},
    /** Leave the screen now, once the call is over. */
    onClose: () -> Unit = {},
    /** Accept and Decline take no touch: the phone may be in a pocket (see rememberPocketState). */
    blocked: Boolean = false,
    /** Its front reads covered: say so. */
    covered: Boolean = false,
    onUnblock: () -> Unit = {},
    /** Who is speaking in a group call. */
    speaking: Set<String> = emptySet(),
) = ForcedDarkTheme {
    val name = callState?.peerDisplayName ?: stringResource(R.string.call_unknown_caller)
    val colors = MaterialTheme.colorScheme

    ScreenBackground(
        modifier = Modifier.fillMaxSize(),
        color = colors.surfaceContainerLowest,
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            snackbarHost = { AppSnackbarHost(snackbarHostState) },
        ) { padding ->
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 24.dp, vertical = 16.dp),
            ) {
                // A phone on its side has too little height for the details above the
                // controls (they were squeezed out): there the two go side by side, given
                // the width for both (not in an upright phone's half of a split screen).
                val sideBySide = maxHeight < SIDE_BY_SIDE_BELOW && maxWidth >= SIDE_BY_SIDE_MIN_WIDTH
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        if (onMinimize != null) {
                            IconButton(onClick = onMinimize, modifier = Modifier.align(Alignment.CenterStart)) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.call_back_to_app))
                            }
                        }
                    }
                    callState?.verify?.let { verify ->
                        CallVerifyDialog(
                            verify = verify,
                            name = name,
                            onStart = onVerify,
                            onAnswer = onVerifyAnswer,
                            onDismiss = onVerifyDismiss,
                        )
                    }

                    val controls = @Composable {
                        CallControls(
                            callState = callState,
                            onAccept = onAccept,
                            onDecline = onDecline,
                            onHangup = onHangup,
                            onToggleMute = onToggleMute,
                            onToggleSpeaker = onToggleSpeaker,
                            onSelectAudioRoute = onSelectAudioRoute,
                            onToggleLouder = onToggleLouder,
                            onClose = onClose,
                            blocked = blocked,
                            covered = covered,
                            onUnblock = onUnblock,
                        )
                    }
                    if (sideBySide) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                // On its side a camera cutout is at the left or right edge.
                                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CallInfo(callState, name, onVerify, Modifier.weight(1f).fillMaxHeight(), speaking)
                            Spacer(Modifier.width(24.dp))
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { controls() }
                        }
                    } else {
                        CallInfo(callState, name, onVerify, Modifier.weight(1f).fillMaxWidth(), speaking)
                        controls()
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }
}

/** Shorter than this, and at least [SIDE_BY_SIDE_MIN_WIDTH] wide, the details sit beside the controls. */
private val SIDE_BY_SIDE_BELOW = 480.dp
private val SIDE_BY_SIDE_MIN_WIDTH = 540.dp

/** The avatar with the caller's details under it; the avatar shrinks to fit, and the rest scrolls. */
@Composable
private fun CallInfo(callState: CallState?, name: String, onVerify: () -> Unit, modifier: Modifier, speaking: Set<String> = emptySet()) {
    val status = callState?.status
    val group = callState?.group
    // Once the user is in it, or calling: the people. While it only rings: the group, as for one caller.
    if (group != null && !status!!.isOver && !(status == CallStatus.RINGING && callState.direction == CallDirection.INCOMING)) {
        GroupCallPeople(callState, group, speaking, status = { GroupCallStatus(callState) }, modifier)
        return
    }
    // Stacked, the controls below are measured before this weighted area, so they always get
    // their full height; side by side, each has half the width. The caller's details shrink
    // into what is left and scroll when even that is too little (split screen, large fonts).
    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val compact = maxHeight < 360.dp
        val available = maxHeight
        val avatarGap = if (compact) 12.dp else 24.dp
        // The name, the time, the path and any warning are measured first, at the
        // phone's own font size; the avatar gets what's left, so it's the avatar
        // that shrinks on a shorter screen, not the space above the controls.
        // (A fixed allowance for them let the path pill reach the controls on an
        // S25 with a larger display or font size.)
        SubcomposeLayout(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp),
        ) { constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0, maxHeight = Constraints.Infinity)
            val details = subcompose("details") {
                CallDetails(callState = callState, name = name, compact = compact, onVerify = onVerify)
            }.map { it.measure(loose) }
            val detailsHeight = details.sumOf { it.height }
            val room = available.roundToPx() - (24.dp + avatarGap + MIN_CONTROLS_GAP * 2).roundToPx() - detailsHeight
            val size = room.toDp().coerceIn(64.dp, 240.dp)
            val avatar = subcompose("avatar") {
                CallAvatar(
                    name = name,
                    seed = callState?.peerId ?: name,
                    pulsing = status == CallStatus.RINGING || status == CallStatus.CONNECTING,
                    size = size,
                )
            }.map { it.measure(loose) }
            val width = constraints.maxWidth
            val height = avatar.sumOf { it.height } + avatarGap.roundToPx() + detailsHeight
            layout(width, height) {
                var y = 0
                avatar.forEach { it.placeRelative((width - it.width) / 2, y); y += it.height }
                y += avatarGap.roundToPx()
                details.forEach { it.placeRelative((width - it.width) / 2, y); y += it.height }
            }
        }
    }
}

/** The group call's time, or how far it is; and that everyone's connection is lost. */
@Composable
private fun GroupCallStatus(call: CallState) {
    val connectedAt = call.connectedAt
    if (connectedAt != null) CallDurationTimer(connectedAt) else {
        Text(
            stringResource(if (call.status == CallStatus.RINGING) R.string.call_ringing else R.string.call_connecting),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (call.reconnecting) {
        Spacer(Modifier.height(14.dp))
        ReconnectingIndicator()
    }
}

/** The caller's name, the call's time or status, and its path or trouble, under the avatar. */
@Composable
private fun CallDetails(callState: CallState?, name: String, compact: Boolean, onVerify: () -> Unit = {}) {
    val status = callState?.status
    val colors = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = name,
            style = if (compact) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.displaySmall,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (callState?.isNewContact == true) {
            Spacer(Modifier.height(10.dp))
            InfoPill(text = stringResource(R.string.call_unknown_contact), icon = Icons.Rounded.PersonSearch, tint = colors.error)
        }
        Spacer(Modifier.height(10.dp))
        if (status == CallStatus.CONNECTED) {
            val fallback = remember { System.currentTimeMillis() }
            CallDurationTimer(connectedAt = callState?.connectedAt ?: fallback)
        } else {
            Text(
                text = callState?.group?.let { groupStatusText(callState, it) } ?: statusText(
                    status, callState?.direction, callState?.peerDisplayName,
                    wasConnected = callState?.connectedAt != null,
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }

        val reconnecting = status == CallStatus.CONNECTED && callState?.reconnecting == true
        // Nothing arriving from the other phone: said even while ICE claims to be
        // connected, and until their audio is back.
        val peerUnreachable = status == CallStatus.CONNECTED && callState?.peerUnreachable == true
        val justReconnected = rememberJustReconnected(reconnecting || peerUnreachable)
        if (peerUnreachable) {
            Spacer(Modifier.height(14.dp))
            ReconnectingIndicator(
                title = callState?.peerDisplayName?.let { stringResource(R.string.call_cant_reach, it) }
                    ?: stringResource(R.string.call_cant_reach_other_phone),
                detail = stringResource(R.string.call_peer_unreachable_detail),
            )
        } else if (reconnecting) {
            Spacer(Modifier.height(14.dp))
            ReconnectingIndicator()
        } else if (status == CallStatus.CONNECTED && justReconnected) {
            Spacer(Modifier.height(14.dp))
            InfoPill(text = stringResource(R.string.call_reconnected), icon = Icons.Rounded.CheckCircle, tint = SottoTheme.colors.success)
        } else if (status == CallStatus.CONNECTED && callState?.path != null) {
            Spacer(Modifier.height(14.dp))
            val hd = if (callState.highQuality) " \u00b7 HD" else ""
            if (callState.path == CallPath.DIRECT) {
                InfoPill(text = stringResource(R.string.call_path_direct) + hd, icon = Icons.Rounded.SwapCalls)
            } else {
                InfoPill(text = stringResource(R.string.call_path_relayed) + hd, icon = Icons.Rounded.Dns, tint = colors.onSurfaceVariant)
            }
        }

        // Verify by phone (ADR-31): a labelled pill, so it says what it's for.
        if (status == CallStatus.CONNECTED && callState?.isNewContact == false && callState.group == null) {
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(colors.primary.copy(alpha = 0.18f))
                    .clickable(onClickLabel = stringResource(R.string.call_verify_by_phone_name, name), onClick = onVerify)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.VerifiedUser, contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.call_verify_by_phone), style = MaterialTheme.typography.labelLarge, color = colors.primary)
            }
        }

        // Relay unavailable warning
        if (callState?.relayUnavailable == true && status != CallStatus.NO_RELAY) {
            Spacer(Modifier.height(14.dp))
            InfoPill(
                text = stringResource(R.string.call_relay_unavailable_warning),
                icon = Icons.Rounded.WarningAmber,
                tint = SottoTheme.colors.warning,
                maxLines = 3,
            )
        }
    }
}

/** At least this much space above and below the caller's details (before the area scrolls). */
private val MIN_CONTROLS_GAP = 16.dp

@Composable
private fun CallControls(
    callState: CallState?,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onSelectAudioRoute: (AudioRoute) -> Unit,
    onToggleLouder: () -> Unit,
    onClose: () -> Unit = {},
    blocked: Boolean = false,
    covered: Boolean = false,
    onUnblock: () -> Unit = {},
) {
    val state = callState
    when {
        state != null && state.status == CallStatus.RINGING && state.direction == CallDirection.INCOMING -> {
            // Incoming: Accept / Decline
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (blocked && covered) {
                    Text(
                        stringResource(R.string.call_uncover),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .combinedClickable(onLongClick = onUnblock, onClick = {})
                            .padding(vertical = 12.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    val decline = stringResource(R.string.call_decline)
                    val accept = stringResource(R.string.call_accept)
                    val slide = rememberSlideState()
                    RoundCallButton(
                        Icons.Rounded.CallEnd, decline, CallRed, onDecline, label = decline,
                        modifier = Modifier.onGloballyPositioned { slide.decline = it }, enabled = !blocked,
                    )
                    RoundCallButton(
                        Icons.Rounded.Call, accept, CallGreen, onAccept, label = accept, beckon = true, slide = slide,
                        enabled = !blocked,
                    )
                }
            }
        }
        state != null && state.status == CallStatus.CONNECTED -> {
            // In-call: Mute, Louder and Speaker on a tray, End centred below them
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .cardSurface(SottoTheme.colors, RoundedCornerShape(40.dp))
                    .padding(vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Top,
                ) {
                    CallToggleButton(
                        icon = if (state.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        contentDescription = stringResource(R.string.call_mute),
                        label = stringResource(if (state.isMuted) R.string.call_muted else R.string.call_mute),
                        checked = state.isMuted,
                        onToggle = onToggleMute,
                    )
                    // Lifts the other person's voice more; remembered for them (ADR-23).
                    CallToggleButton(
                        icon = Icons.Rounded.RecordVoiceOver,
                        contentDescription = stringResource(R.string.call_louder),
                        label = stringResource(R.string.call_louder),
                        checked = state.louder,
                        onToggle = onToggleLouder,
                    )
                    AudioRouteButton(
                        routes = state.audioRoutes,
                        current = state.audioRoute,
                        onToggleSpeaker = onToggleSpeaker,
                        onSelect = onSelectAudioRoute,
                    )
                }
                Spacer(Modifier.height(20.dp))
                RoundCallButton(
                    Icons.Rounded.CallEnd,
                    stringResource(if (state.group != null) R.string.call_group_leave else R.string.call_end_call),
                    CallRed,
                    onHangup,
                    label = stringResource(if (state.group != null) R.string.call_group_leave else R.string.call_end),
                    size = 64.dp,
                )
            }
        }
        // Over: the screen closes by itself in a moment; "Close" closes it now. ("Cancel"
        // here did nothing: there's no call left to cancel.)
        state != null && state.status.isOver -> {
            val close = stringResource(R.string.common_close)
            RoundCallButton(
                Icons.Rounded.Close,
                close,
                Color(0xFF4A4A5A),
                onClose,
                label = close,
            )
        }
        else -> {
            // Calling out, not answered yet: cancel the call.
            val cancel = stringResource(R.string.common_cancel)
            RoundCallButton(Icons.Rounded.CallEnd, cancel, CallRed, onHangup, label = cancel)
        }
    }
}

/**
 * A big round button; [beckon] adds a pulse (an incoming call waiting for an answer). With
 * [slide] a press that moves counts too, unless it's taken back (see [slideAnswers]).
 */
@Composable
private fun RoundCallButton(
    icon: ImageVector,
    contentDescription: String,
    color: Color,
    onClick: () -> Unit,
    label: String? = null,
    beckon: Boolean = false,
    slide: SlideState? = null,
    size: Dp = 72.dp,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    // The pulse draws outside the button's bounds, so it doesn't change the layout.
    val pulse = if (beckon) rememberPulse() else null
    val interaction = remember { MutableInteractionSource() }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        // The whole button takes the tap, its label too. Only the circle used to, so a tap on
        // "End" under it did nothing, and a call went on that way.
        modifier = modifier.clickable(
            interactionSource = interaction,
            indication = null,
            role = Role.Button,
            enabled = enabled,
            onClick = onClick,
        ).then(if (slide != null) Modifier.slides(slide, enabled, onClick) else Modifier),
    ) {
        Box(
            modifier = Modifier
                .then(if (slide != null) with(slide) { Modifier.followsSlide() } else Modifier)
                .size(size)
                .drawWithCache {
                    val ring = Stroke(width = 1.5.dp.toPx())
                    val start = this.size.minDimension / 2f
                    val travel = (size * 0.36f).toPx()
                    onDrawBehind {
                        if (pulse != null) drawPulseRings(pulse.value, color, start, travel, ring)
                    }
                }
                .background(color, CircleShape)
                .clip(CircleShape)
                // The ripple stays on the circle.
                .indication(interaction, ripple()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = contentDescription, tint = Color.White, modifier = Modifier.size(size * 0.44f))
        }
        if (label != null) {
            Spacer(Modifier.height(10.dp))
            // Read out once, as the icon's description: the label only repeats it.
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

/**
 * Where the call plays. With only the phone's earpiece and speaker it's a Speaker toggle;
 * with a headset, Bluetooth device or car connected it shows the route in use and opens a
 * list to pick one (output and microphone switch together).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioRouteButton(
    routes: List<AudioRoute>,
    current: AudioRoute?,
    onToggleSpeaker: () -> Unit,
    onSelect: (AudioRoute) -> Unit,
) {
    if (!hasRouteChoice(routes)) {
        CallToggleButton(
            icon = Icons.AutoMirrored.Rounded.VolumeUp,
            contentDescription = stringResource(R.string.call_speaker),
            label = stringResource(R.string.call_speaker),
            checked = current?.kind == AudioRouteKind.SPEAKER,
            onToggle = onToggleSpeaker,
        )
        return
    }
    var choosing by remember { mutableStateOf(false) }
    val kind = current?.kind ?: AudioRouteKind.EARPIECE
    CallToggleButton(
        icon = routeIcon(kind),
        contentDescription = stringResource(
            R.string.call_audio_route_description,
            current?.name?.asString() ?: stringResource(R.string.call_route_phone),
        ),
        label = current?.name?.asString() ?: stringResource(R.string.call_audio),
        checked = kind != AudioRouteKind.EARPIECE,
        onToggle = { choosing = true },
    )
    if (choosing) {
        ModalBottomSheet(onDismissRequest = { choosing = false }) {
            Text(
                stringResource(R.string.call_play_on),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            routes.forEach { route ->
                ListItem(
                    headlineContent = { Text(route.name.asString(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingContent = { Icon(routeIcon(route.kind), contentDescription = null) },
                    trailingContent = {
                        if (route.key == current?.key) Icon(Icons.Rounded.Check, contentDescription = stringResource(R.string.call_route_in_use))
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable {
                        onSelect(route)
                        choosing = false
                    },
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun routeIcon(kind: AudioRouteKind): ImageVector = when (kind) {
    AudioRouteKind.EARPIECE -> Icons.Rounded.PhoneInTalk
    AudioRouteKind.SPEAKER -> Icons.AutoMirrored.Rounded.VolumeUp
    AudioRouteKind.WIRED, AudioRouteKind.USB -> Icons.Rounded.Headphones
    AudioRouteKind.BLUETOOTH -> Icons.Rounded.BluetoothAudio
    AudioRouteKind.HEARING_AID -> Icons.Rounded.Hearing
}

/** Faint when off, solid white when on — like the toggles of a phone's dialer. */
@Composable
private fun CallToggleButton(
    icon: ImageVector,
    contentDescription: String,
    label: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        // The whole button toggles, its label too (see RoundCallButton).
        modifier = Modifier.toggleable(
            value = checked,
            interactionSource = interaction,
            indication = null,
            role = Role.Switch,
            onValueChange = { onToggle() },
        ),
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(if (checked) Color.White else Color.White.copy(alpha = 0.10f))
                .border(1.dp, Color.White.copy(alpha = if (checked) 0f else 0.12f), CircleShape)
                .indication(interaction, ripple()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = contentDescription,
                tint = if (checked) Color(0xFF0B0B12) else Color.White,
                modifier = Modifier.size(28.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // Read out once, as the icon's description and the switch's state.
            modifier = Modifier.widthIn(max = 96.dp).clearAndSetSemantics {},
        )
    }
}

@Composable
private fun CallAvatar(name: String, seed: String, pulsing: Boolean, size: Dp) {
    val ringColor = MaterialTheme.colorScheme.primary
    val avatar = size * 0.55f
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        // Rings only animate while ringing/connecting; a connected call stays still.
        if (pulsing) PulseRings(color = ringColor, baseRadius = avatar / 2, modifier = Modifier.matchParentSize())
        Avatar(name = name, seed = seed, size = avatar)
    }
}

@Composable
private fun PulseRings(color: Color, baseRadius: Dp, modifier: Modifier = Modifier) {
    val pulse = rememberPulse()
    Spacer(
        modifier.drawWithCache {
            val ring = Stroke(width = 1.5.dp.toPx())
            val start = baseRadius.toPx()
            val travel = size.minDimension / 2f - start
            onDrawBehind { drawPulseRings(pulse.value, color, start, travel, ring) }
        },
    )
}

@Composable
private fun rememberPulse(): State<Float> = if (LocalReduceMotion.current) {
    remember { mutableFloatStateOf(0.35f) } // the rings hold still
} else {
    rememberInfiniteTransition(label = "pulse").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2_400, easing = LinearEasing)),
        label = "pulseProgress",
    )
}

/** Three rings expanding from [start] by up to [travel] and fading as they go. */
private fun DrawScope.drawPulseRings(progress: Float, color: Color, start: Float, travel: Float, ring: Stroke) {
    repeat(3) { i ->
        val p = (progress + i / 3f) % 1f
        val radius = start + travel * p
        val alpha = (1f - p) * 0.5f
        drawCircle(color.copy(alpha = alpha * 0.25f), radius = radius)
        drawCircle(color.copy(alpha = alpha), radius = radius, style = ring)
    }
}

@Composable
private fun CallDurationTimer(connectedAt: Long) {
    var elapsed by remember { mutableLongStateOf(0L) }

    LaunchedEffect(connectedAt) {
        while (true) {
            elapsed = System.currentTimeMillis() - connectedAt
            // Wake on the whole second, like the ongoing-call bar, so no second is skipped and both show the same.
            delay(1_000 - elapsed % 1_000)
        }
    }

    Text(
        text = formatElapsed(elapsed),
        style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurface,
    )
}

/** True for a moment after a loss the call said is over, to say so (the call chimes, CallManager). */
@Composable
private fun rememberJustReconnected(reconnecting: Boolean): Boolean {
    var wasReconnecting by remember { mutableStateOf(false) }
    var justBack by remember { mutableStateOf(false) }
    LaunchedEffect(reconnecting) {
        if (reconnecting) {
            wasReconnecting = true
            justBack = false
        } else if (wasReconnecting) {
            wasReconnecting = false
            justBack = true
            kotlinx.coroutines.delay(2_500)
            justBack = false
        }
    }
    return justBack
}

/**
 * The connection is lost and being restored: an amber banner with a spinning icon that
 * TalkBack announces. The call keeps beeping softly meanwhile (CallManager).
 */
@Composable
private fun ReconnectingIndicator(
    title: String = stringResource(R.string.call_reconnecting),
    detail: String = stringResource(R.string.call_no_connection_now),
) {
    val warning = SottoTheme.colors.warning
    val transition = rememberInfiniteTransition(label = "reconnecting")
    val turn by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1_100, easing = LinearEasing)),
        label = "spin",
    )
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(warning.copy(alpha = 0.16f))
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Rounded.Sync,
            contentDescription = null,
            tint = warning,
            modifier = Modifier.size(22.dp).graphicsLayer { rotationZ = -turn },
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = warning,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** What a group call says in other words than a call between two; null: the same. */
@Composable
private fun groupStatusText(call: CallState, group: com.sotto.app.domain.model.GroupCallInfo): String? = when {
    group.full -> stringResource(R.string.call_group_full)
    call.status == CallStatus.RINGING && call.direction == CallDirection.INCOMING -> stringResource(R.string.call_group_ringing, group.ringerName)
    call.status == CallStatus.UNAVAILABLE -> stringResource(R.string.call_history_no_answer)
    else -> null
}

@Composable
private fun statusText(
    status: CallStatus?,
    direction: CallDirection?,
    peerName: String? = null,
    wasConnected: Boolean = false,
): String = when (status) {
    CallStatus.RINGING -> stringResource(if (direction == CallDirection.INCOMING) R.string.call_status_incoming else R.string.call_ringing)
    CallStatus.CONNECTING ->
        if (direction == CallDirection.OUTGOING && peerName != null) stringResource(R.string.call_connecting_to, peerName)
        else stringResource(R.string.call_connecting)
    CallStatus.CONNECTED -> stringResource(R.string.call_connected)
    CallStatus.ENDED -> stringResource(R.string.call_ended)
    CallStatus.FAILED -> stringResource(if (wasConnected) R.string.call_connection_lost else R.string.call_failed)
    CallStatus.NO_RELAY -> stringResource(R.string.call_failed_no_relay)
    CallStatus.NO_NETWORK -> stringResource(R.string.call_no_internet)
    CallStatus.REJECTED -> stringResource(R.string.call_declined)
    CallStatus.BUSY -> stringResource(R.string.call_busy)
    CallStatus.UNAVAILABLE -> stringResource(R.string.call_contact_unavailable)
    CallStatus.PEER_GONE ->
        if (peerName != null) stringResource(R.string.call_peer_gone, peerName)
        else stringResource(R.string.call_peer_gone_other_phone)
    CallStatus.PEER_OUTDATED ->
        if (peerName != null) stringResource(R.string.call_peer_outdated, peerName)
        else stringResource(R.string.call_peer_outdated_other_phone)
    else -> ""
}


/** Verify by phone: comparing seven emoji with the other person (CallVerification, ADR-31). */
@Composable
private fun CallVerifyDialog(
    verify: com.sotto.app.domain.model.CallVerifyState,
    name: String,
    onStart: () -> Unit,
    onAnswer: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val step = verify.step
    val colors = MaterialTheme.colorScheme
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                when (step) {
                    com.sotto.app.domain.model.CallVerifyState.Step.MATCHED -> Icons.Rounded.CheckCircle
                    com.sotto.app.domain.model.CallVerifyState.Step.DIFFERENT -> Icons.Rounded.WarningAmber
                    else -> Icons.Rounded.VerifiedUser
                },
                contentDescription = null,
                tint = when (step) {
                    com.sotto.app.domain.model.CallVerifyState.Step.MATCHED -> SottoTheme.colors.success
                    com.sotto.app.domain.model.CallVerifyState.Step.DIFFERENT -> colors.error
                    else -> colors.primary
                },
            )
        },
        title = {
            Text(
                when (step) {
                    com.sotto.app.domain.model.CallVerifyState.Step.ASKED -> stringResource(R.string.call_verify_asked_title, name)
                    com.sotto.app.domain.model.CallVerifyState.Step.CODE -> stringResource(R.string.call_verify_code_title, name)
                    com.sotto.app.domain.model.CallVerifyState.Step.MATCHED -> stringResource(R.string.call_verify_matched_title, name)
                    com.sotto.app.domain.model.CallVerifyState.Step.DIFFERENT -> stringResource(R.string.call_verify_different_title)
                    com.sotto.app.domain.model.CallVerifyState.Step.UNAVAILABLE -> stringResource(R.string.call_verify_unavailable_title)
                    else -> stringResource(R.string.call_verify_by_phone)
                },
                textAlign = TextAlign.Center,
            )
        },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                if (step == com.sotto.app.domain.model.CallVerifyState.Step.CODE && verify.code != null) {
                    // Seven emoji in two rows (4 + 3), each with its name to read out.
                    verify.code.chunked(4).forEach { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            row.forEach { emoji ->
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.width(64.dp).semantics(mergeDescendants = true) {},
                                ) {
                                    Text(emoji.symbol, style = MaterialTheme.typography.headlineLarge)
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        stringResource(emoji.label),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
                Text(
                    when (step) {
                        com.sotto.app.domain.model.CallVerifyState.Step.WAITING -> stringResource(R.string.call_verify_waiting_text, name)
                        com.sotto.app.domain.model.CallVerifyState.Step.ASKED -> stringResource(R.string.call_verify_asked_text)
                        com.sotto.app.domain.model.CallVerifyState.Step.EXCHANGING -> stringResource(R.string.call_verify_exchanging_text)
                        com.sotto.app.domain.model.CallVerifyState.Step.CODE -> stringResource(R.string.call_verify_code_text, name)
                        com.sotto.app.domain.model.CallVerifyState.Step.MATCHED -> stringResource(R.string.call_verify_matched_text)
                        com.sotto.app.domain.model.CallVerifyState.Step.DIFFERENT -> stringResource(R.string.call_verify_different_text, name)
                        com.sotto.app.domain.model.CallVerifyState.Step.UNAVAILABLE -> stringResource(R.string.call_verify_unavailable_text, name)
                    },
                    textAlign = TextAlign.Center,
                )
            }
        },
        confirmButton = {
            when (step) {
                com.sotto.app.domain.model.CallVerifyState.Step.ASKED ->
                    androidx.compose.material3.TextButton(onClick = onStart) { Text(stringResource(R.string.call_verify)) }
                com.sotto.app.domain.model.CallVerifyState.Step.CODE ->
                    androidx.compose.material3.TextButton(onClick = { onAnswer(true) }) { Text(stringResource(R.string.call_verify_matches)) }
                com.sotto.app.domain.model.CallVerifyState.Step.WAITING,
                com.sotto.app.domain.model.CallVerifyState.Step.EXCHANGING ->
                    androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
                else -> androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_ok)) }
            }
        },
        dismissButton = when (step) {
            com.sotto.app.domain.model.CallVerifyState.Step.ASKED -> {
                { androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(R.string.call_not_now)) } }
            }
            com.sotto.app.domain.model.CallVerifyState.Step.CODE -> {
                { androidx.compose.material3.TextButton(onClick = { onAnswer(false) }) { Text(stringResource(R.string.call_verify_differs)) } }
            }
            else -> null
        },
    )
}
