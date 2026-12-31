package com.sotto.app.ui.chat

import androidx.compose.ui.platform.LocalResources
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForwardIos
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MarkChatUnread
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PersonOff
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.sotto.app.R
import com.sotto.app.domain.model.DisplayNames
import com.sotto.app.domain.model.Message
import com.sotto.app.domain.model.MediaKind
import com.sotto.app.domain.model.MessageState
import com.sotto.app.domain.model.ReactionPayload
import com.sotto.app.ui.components.AppSnackbarHost
import com.sotto.app.ui.components.ScreenBackground
import com.sotto.app.ui.components.AppTextField
import com.sotto.app.ui.components.BubbleReactions
import com.sotto.app.ui.components.CallEventItem
import com.sotto.app.ui.components.DateFormats
import com.sotto.app.ui.components.DaySeparator
import com.sotto.app.ui.components.TopBarIconButton
import com.sotto.app.ui.components.Avatar
import com.sotto.app.ui.components.KeyChangeEventItem
import com.sotto.app.ui.text.asString
import com.sotto.app.ui.text.namedText
import com.sotto.app.ui.components.MessageBubble
import com.sotto.app.ui.components.MessageRequestActions
import com.sotto.app.ui.components.SoftButton
import com.sotto.app.ui.components.blockTouches
import com.sotto.app.ui.components.clockTime
import com.sotto.app.ui.components.dayLabel
import com.sotto.app.ui.components.cardSurface
import com.sotto.app.ui.components.isExiting
import com.sotto.app.ui.components.rememberDateFormats
import com.sotto.app.ui.components.rememberToday
import com.sotto.app.ui.components.paddingThatGivesWay
import com.sotto.app.ui.contacts.RemoveContactDialog
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.resolve
import com.sotto.app.ui.theme.SottoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Duration.Companion.minutes

@Composable
fun ChatScreen(
    onBack: () -> Unit,
    onCallClick: (String, String) -> Unit = { _, _ -> },
    onVerifyClick: (String) -> Unit = {},
    viewModel: ChatViewModel = hiltViewModel(),
) {
    val messages by viewModel.messages.collectAsState()
    val history = messages
    val conversation by viewModel.conversation.collectAsState()
    val sendError by viewModel.sendError.collectAsState()
    val isReEstablishing by viewModel.isReEstablishing.collectAsState()
    val isBlocked by viewModel.isBlocked.collectAsState()
    val contactOutdated by viewModel.contactOutdated.collectAsState()
    val blockedIds by viewModel.blockedIds.collectAsState()
    val contact by viewModel.contact.collectAsState()
    val replyingTo by viewModel.replyingTo.collectAsState()
    val fileProgress by viewModel.fileProgress.collectAsState()
    val uncompressedVideos by viewModel.uncompressedVideos.collectAsState()
    // A file was decrypted for opening: hand it to whichever app can show it.
    // With no app for it, the user can save a copy somewhere instead.
    val openContext = LocalContext.current
    val openRes = LocalResources.current
    var saving by remember { mutableStateOf<ChatViewModel.OpenedFile?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { target ->
        val file = saving
        saving = null
        if (target != null && file != null) viewModel.saveCopy(file, target)
    }
    LaunchedEffect(Unit) {
        viewModel.openFile.collect { opened ->
            val uri = androidx.core.content.FileProvider.getUriForFile(openContext, "${openContext.packageName}.files", opened.file)
            val view = android.content.Intent(android.content.Intent.ACTION_VIEW)
                .setDataAndType(uri, opened.mime)
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val canOpen = openContext.packageManager.queryIntentActivities(view, 0).isNotEmpty()
            if (canOpen) {
                try {
                    openContext.startActivity(android.content.Intent.createChooser(view, openRes.getString(R.string.chat_open_with)))
                } catch (_: android.content.ActivityNotFoundException) {
                    viewModel.reportError(UiText.res(R.string.chat_error_no_app_for_file))
                }
            } else {
                saving = opened
                saveLauncher.launch(opened.file.name)
            }
        }
    }
    var confirmBlock by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var choosingVerify by rememberSaveable { mutableStateOf(false) }

    // Before the first message to someone not verified in person, warn once (the user's
    // choice: trust comes only from meeting). Not for a request: replying is refused anyway.
    val warnBeforeSending = contact?.let { !it.verifiedInPerson && !it.verifiedByCall && !it.inPersonWarned } == true &&
        conversation?.isApproved != false
    var heldSend by remember { mutableStateOf<HeldSend?>(null) }
    fun gated(onCancel: () -> Unit = {}, send: () -> Unit) {
        if (warnBeforeSending) heldSend = HeldSend(send, onCancel) else send()
    }

    if (renaming) {
        RenameContactDialog(
            currentName = conversation?.contactDisplayName.orEmpty(),
            theirOwnName = contact?.profileName,
            onSave = { name ->
                renaming = false
                viewModel.rename(name)
            },
            onDismiss = { renaming = false },
        )
    }

    if (confirmBlock) {
        BlockContactDialog(
            name = conversation?.contactDisplayName,
            onConfirm = {
                confirmBlock = false
                viewModel.block(onRemoved = onBack)
            },
            onDismiss = { confirmBlock = false },
        )
    }

    if (confirmDelete) {
        DeleteChatDialog(
            name = conversation?.contactDisplayName,
            onConfirm = {
                confirmDelete = false
                viewModel.deleteChat(onDeleted = onBack)
            },
            onDismiss = { confirmDelete = false },
        )
    }

    if (confirmRemove) {
        RemoveContactDialog(
            name = conversation?.contactDisplayName,
            onConfirm = {
                confirmRemove = false
                viewModel.removeContact(onRemoved = onBack)
            },
            onDismiss = { confirmRemove = false },
        )
    }

    val context = LocalContext.current
    val res = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }

    // Request mic permission before navigating to CallScreen for outgoing calls
    // A call from the warning's "Verify by phone": arm the check only once the call is placed.
    var verifyAfterPermission by rememberSaveable { mutableStateOf(false) }
    val mic = com.sotto.app.ui.call.rememberMicAsk {
        if (verifyAfterPermission) com.sotto.app.call.VerifyOnConnect.arm(viewModel.contactId)
        verifyAfterPermission = false
        onCallClick(viewModel.contactId, conversation?.contactDisplayName ?: res.getString(R.string.chat_unknown_contact))
    }

    // Only a resumed (visible) chat suppresses notifications / unread for its messages.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.onScreenResumed()
                Lifecycle.Event.ON_PAUSE -> viewModel.onScreenPaused()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onScreenPaused()
        }
    }

    // Poll only while this chat is the resumed screen.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.pollWhileVisible()
        }
    }
    // A caption a photo send gave back goes into the message field while this chat is shown (#191).
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.takeReturnedCaptions()
        }
    }

    // Show error snackbar
    LaunchedEffect(sendError) {
        sendError?.let {
            snackbarHostState.showSnackbar(it.resolve(context))
            viewModel.clearError()
        }
    }

    // Taps that land while this screen animates out belong to the screen taking
    // its place; ignore them to prevent ghost clicks.
    val isResumed = { lifecycleOwner.lifecycle.currentState == Lifecycle.State.RESUMED }

    // Starts a call to this contact, asking for the microphone first when needed.
    // [verify]: open the code check by itself once the call connects (VerifyOnConnect).
    val startCall: (verify: Boolean) -> Unit = { verify ->
        verifyAfterPermission = verify
        mic.ask()
    }

    heldSend?.let { held ->
        NotVerifiedWarningDialog(
            name = conversation?.contactDisplayName,
            onSendAnyway = {
                heldSend = null
                viewModel.markInPersonWarned()
                held.send()
            },
            onVerify = {
                heldSend = null
                held.cancel()
                onVerifyClick(viewModel.contactId)
            },
            onVerifyByPhone = {
                // A call to them, and the code check opens by itself once it connects.
                heldSend = null
                held.cancel()
                startCall(true)
            },
            onDismiss = {
                heldSend = null
                held.cancel()
            },
        )
    }

    val myself by viewModel.myself.collectAsState()
    ChatContent(
        contactName = conversation?.contactDisplayName,
        avatarSeed = viewModel.contactId,
        myself = myself,
        isEncrypted = conversation?.isEncrypted == true,
        messages = history.orEmpty(),
        historyLoaded = history != null,
        composer = viewModel.composer,
        picked = viewModel.picked,
        needsSessionReset = conversation?.needsSessionReset == true,
        peerDeleted = conversation?.peerDeleted == true,
        isReEstablishing = isReEstablishing,
        isMessageRequest = conversation?.isApproved == false,
        isBlocked = isBlocked,
        contactOutdated = contactOutdated,
        snackbarHostState = snackbarHostState,
        onBack = { if (isResumed()) onBack() },
        onCall = { if (isResumed()) startCall(false) },
        onSend = { gated { viewModel.send() } },
        onRetry = viewModel::retrySend,
        onReEstablishSession = viewModel::reEstablishSession,
        onAcceptRequest = viewModel::acceptMessageRequest,
        onRejectRequest = { viewModel.rejectMessageRequest { onBack() } },
        onBlock = { confirmBlock = true },
        onUnblock = viewModel::unblock,
        onRename = { renaming = true },
        onDelete = { confirmDelete = true },
        onRemoveContact = { confirmRemove = true },
        replyingTo = replyingTo,
        onReply = viewModel::startReply,
        onCancelReply = viewModel::cancelReply,
        onReact = viewModel::react,
        onUnsend = viewModel::unsend,
        onUnsendAlbum = viewModel::unsendAll,
        onSendVoice = { recording -> gated(onCancel = { recording.file.delete() }) { viewModel.sendVoice(recording) } },
        // They stay in the preview until they really go: after a "no" to the warning, too.
        onSendPhotos = { hd, caption -> gated { viewModel.sendPhotos(hd, caption) } },
        loadHd = viewModel::loadHd,
        encryptedFile = viewModel::encryptedFile,
        awaitMayFetchByItself = viewModel::awaitMayFetchByItself,
        onFetchByItself = viewModel::fetchByItself,
        blockedIds = blockedIds,
        onSendFile = { uri -> gated { viewModel.sendFile(uri) } },
        pickedVideo = viewModel.pickedVideo,
        // It stays in the preview until it really goes, as photos do.
        onSendVideo = { gated { viewModel.sendVideo() } },
        checkMediaAllowed = viewModel::checkMediaAllowed,
        onFileTap = viewModel::onFileTap,
        onOpenWith = viewModel::onOpenWith,
        onCancelSend = viewModel::cancelSend,
        fileProgress = fileProgress,
        uncompressedVideos = uncompressedVideos,
        loadMedia = viewModel::loadMedia,
        verifiedInPerson = contact?.verifiedInPerson,
        verifiedByCall = contact?.verifiedByCall == true,
        // Already verified in person: nothing stronger to offer, straight to the screen. Else
        // the choice: in person (stronger) or by phone (weaker).
        onVerify = {
            if (isResumed()) {
                if (contact?.verifiedInPerson == true) onVerifyClick(viewModel.contactId) else choosingVerify = true
            }
        },
    )

    if (choosingVerify) {
        VerifyChoiceDialog(
            name = conversation?.contactDisplayName,
            verifiedByPhone = contact?.verifiedByCall == true,
            onInPerson = {
                choosingVerify = false
                onVerifyClick(viewModel.contactId)
            },
            onByPhone = {
                choosingVerify = false
                startCall(true)
            },
            onDismiss = { choosingVerify = false },
        )
    }
}

/**
 * How to verify someone: in person (stronger: their phone, in front of you) or by phone (weaker:
 * a call and seven emoji, which trusts their voice). Opened from "Not verified" and from ⋮.
 */
@Composable
internal fun VerifyChoiceDialog(
    name: String?,
    verifiedByPhone: Boolean,
    onInPerson: () -> Unit,
    onByPhone: () -> Unit,
    onDismiss: () -> Unit,
) {
    val who = name ?: stringResource(R.string.chat_this_contact)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.GppMaybe, contentDescription = null, tint = SottoTheme.colors.warning) },
        title = { Text(if (name != null) stringResource(R.string.chat_verify_title, name) else stringResource(R.string.chat_verify_title_unnamed)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                VerifyChoice(
                    icon = Icons.Rounded.VerifiedUser,
                    tint = SottoTheme.colors.success,
                    title = stringResource(R.string.chat_verify_in_person),
                    badge = stringResource(R.string.chat_verify_stronger),
                    body = stringResource(R.string.chat_verify_in_person_body),
                    onClick = onInPerson,
                )
                VerifyChoice(
                    icon = Icons.Rounded.PhoneInTalk,
                    tint = MaterialTheme.colorScheme.primary,
                    title = stringResource(R.string.chat_verify_by_phone),
                    badge = stringResource(if (verifiedByPhone) R.string.chat_verify_done_weaker else R.string.chat_verify_weaker),
                    body = stringResource(R.string.chat_verify_by_phone_body, who),
                    onClick = onByPhone,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun VerifyChoice(
    icon: ImageVector,
    tint: Color,
    title: String,
    badge: String,
    body: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(8.dp))
                Text(badge, style = MaterialTheme.typography.labelSmall, color = tint)
            }
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A send held back while the "not verified in person" warning asks first. */
private class HeldSend(val send: () -> Unit, val cancel: () -> Unit)

/** Shown once per contact, before the first message to someone not verified in person. */
@Composable
internal fun NotVerifiedWarningDialog(
    name: String?,
    onSendAnyway: () -> Unit,
    onVerify: () -> Unit,
    onDismiss: () -> Unit,
    /** Calls them, to verify by phone once the call connects. */
    onVerifyByPhone: () -> Unit = {},
) {
    val who = name ?: stringResource(R.string.chat_this_contact)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.GppMaybe, contentDescription = null, tint = SottoTheme.colors.warning) },
        title = {
            Text(if (name != null) stringResource(R.string.chat_not_verified_title, name) else stringResource(R.string.chat_not_verified_title_unnamed))
        },
        text = { Text(stringResource(R.string.chat_not_verified_body, who)) },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onVerify) { Text(stringResource(R.string.chat_verify_in_person_action)) }
                TextButton(onClick = onVerifyByPhone) { Text(stringResource(R.string.chat_verify_by_phone_action)) }
                TextButton(onClick = onSendAnyway) { Text(stringResource(R.string.chat_send_anyway)) }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatContent(
    contactName: String?,
    avatarSeed: String,
    /** The user's own id and name: their row in the who-reacted sheet of a one-to-one chat. */
    myself: Pair<String, String?>? = null,
    isEncrypted: Boolean,
    messages: List<Message>,
    /** False while the stored messages are still loading ([messages] is empty then). */
    historyLoaded: Boolean = true,
    /** What is being typed. */
    composer: TextFieldState,
    /** The pictures in the photo preview. */
    picked: PickedPictures,
    /** The video in the video preview; null for a sample screen. */
    pickedVideo: PickedVideo? = null,
    onSendVideo: () -> Unit = {},
    needsSessionReset: Boolean,
    peerDeleted: Boolean,
    isReEstablishing: Boolean,
    isMessageRequest: Boolean,
    isBlocked: Boolean,
    /** See [ChatRowItem]. */
    contactOutdated: Boolean = false,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onCall: () -> Unit,
    onSend: () -> Unit,
    onRetry: (messageId: String) -> Unit,
    onReEstablishSession: () -> Unit,
    onAcceptRequest: () -> Unit,
    onRejectRequest: () -> Unit,
    onBlock: () -> Unit,
    onUnblock: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onRemoveContact: () -> Unit,
    /** The message the composer replies to, if any. */
    replyingTo: Message? = null,
    onReply: (Message) -> Unit = {},
    onCancelReply: () -> Unit = {},
    /** React to a message with an emoji (its current one takes it back). */
    onReact: (Message, String) -> Unit = { _, _ -> },
    /** Unsend our message (ADR-36), once the user confirmed. */
    onUnsend: (Message) -> Unit = {},
    /** Unsend an album's photos, all of them even if the user leaves; by default one by one with [onUnsend]. */
    onUnsendAlbum: ((List<Message>) -> Unit)? = null,
    /** Send a recorded voice message, or the photo picked. */
    onSendVoice: (com.sotto.app.media.VoiceRecording) -> Unit = {},
    onSendPhotos: (hd: Boolean, caption: String) -> Unit = { _, _ -> },
    loadHd: suspend (String) -> ByteArray? = { null },
    /** A file on this phone, for playing or saving a video. */
    encryptedFile: suspend (String) -> com.sotto.app.data.media.EncryptedMedia? = { null },
    /** Returns once a GIF may come by itself (on Wi-Fi). */
    awaitMayFetchByItself: suspend () -> Unit = { kotlinx.coroutines.awaitCancellation() },
    /** Fetch this GIF, which nobody tapped. */
    onFetchByItself: (Message) -> Unit = {},
    /** Everyone blocked, null while that isn't known yet: whose GIFs don't come down by themselves. */
    blockedIds: Set<String>? = emptySet(),
    onSendFile: (android.net.Uri) -> Unit = {},
    /** Voice, photos and files only once the contact accepted; false (with a note shown) before. */
    checkMediaAllowed: () -> Boolean = { true },
    /** A file's bubble was tapped. */
    onFileTap: (Message) -> Unit = {},
    /** Open a video in another app instead. */
    onOpenWith: (Message) -> Unit = {},
    /** The cross on a file of ours that's on its way. */
    onCancelSend: (Message, () -> Unit) -> Unit = { _, _ -> },
    fileProgress: Map<String, Float> = emptyMap(),
    /** The messages whose video isn't compressed yet. */
    uncompressedVideos: Set<String> = emptySet(),
    /** The decrypted media of a message, for its bubble. */
    loadMedia: suspend (String) -> ByteArray? = { null },
    /** Null while unknown (still loading): the header shows neither state then. */
    verifiedInPerson: Boolean? = null,
    /** Checked by a code compared in a call only: the header says so (ADR-31). */
    verifiedByCall: Boolean = false,
    onVerify: () -> Unit = {},
    /** A group chat (ADR-32): its header, senders and reactions; null for a 1:1 chat. */
    group: GroupChatUi? = null,
) {
    val listState = rememberLazyListState()
    val hasText by remember(composer) { derivedStateOf { composer.text.isNotBlank() } }
    // A clock for the rows: "Not sent yet" turns into tap-to-retry once a failed message is a day old.
    val now by androidx.compose.runtime.produceState(System.currentTimeMillis()) {
        while (true) {
            kotlinx.coroutines.delay(60_000)
            value = System.currentTimeMillis()
        }
    }
    val context = LocalContext.current
    val res = LocalResources.current
    val voicePlayer = remember { com.sotto.app.media.VoicePlayer() }
    var viewingPhoto by rememberSaveable { mutableStateOf<String?>(null) }
    var viewingVideo by rememberSaveable { mutableStateOf<String?>(null) }
    var recordState by remember { mutableStateOf(RecordState.IDLE) }
    val progressState = rememberUpdatedState(fileProgress)
    val uncompressedState = rememberUpdatedState(uncompressedVideos)
    val fileTap = rememberUpdatedState(onFileTap)
    val cancelSend = rememberUpdatedState(onCancelSend)
    val blocked = rememberUpdatedState(blockedIds)
    val chatMedia = remember(loadMedia) {
        ChatMedia(
            loadMedia, voicePlayer, openPhoto = { viewingPhoto = it }, onFile = {
                when {
                    !it.playsHere -> fileTap.value(it)
                    // Its sound would end up in the voice message being recorded, under a player that hides it.
                    recordState == RecordState.IDLE -> viewingVideo = it.id
                }
            },
            onCancelSend = { message, failed -> cancelSend.value(message, failed) },
            fileProgress = progressState, uncompressed = uncompressedState, loadHd = loadHd, encryptedFile = encryptedFile, blockedIds = blocked,
            awaitMayFetchByItself = awaitMayFetchByItself, onFetchByItself = onFetchByItself,
        )
    }
    val savePhoto = rememberPhotoSaver(chatMedia)
    viewingPhoto?.let { id ->
        val shown = messages.firstOrNull { it.id == id }
        if (shown?.state?.isUnsent == true || (shown == null && messages.isNotEmpty())) {
            // Its sender took it back, or it went (a disappearing photo's time ran out), while it
            // was shown: nothing is left to show. (No messages yet: the chat is still loading.)
            LaunchedEffect(id) { viewingPhoto = null }
        } else {
            // An album's photos a swipe apart, in the order its bubble shows them: those still
            // shown (an unsent one is a row of its own, and has nothing to show).
            val key = shown?.albumKey
            val photos = remember(messages, key, id) {
                key?.let { k -> messages.filter { it.albumKey == k }.inAlbumOrder() }
                    ?.takeIf { album -> album.any { it.id == id } }
                    ?: listOfNotNull(shown)
            }
            ProvideChatMedia(chatMedia) {
                androidx.compose.runtime.key(shown?.album ?: id) {
                    PhotoViewer(photos, id, onShown = { viewingPhoto = it }, onSave = savePhoto, onDismiss = { viewingPhoto = null })
                }
            }
        }
    }

    val videoSaver = rememberVideoSaver(chatMedia)
    viewingVideo?.let { id ->
        val shown = messages.firstOrNull { it.id == id }
        if (shown != null && !shown.state.isUnsent) {
            androidx.compose.runtime.key(id) {
                LaunchedEffect(Unit) { voicePlayer.stop() }
                VideoViewer(
                    shown, encryptedFile, videoSaver,
                    onOpenWith = {
                        viewingVideo = null
                        onOpenWith(shown)
                    },
                    onDismiss = { viewingVideo = null },
                )
            }
        } else if (messages.isNotEmpty()) {
            // It went while it was shown, as a photo does above. (No messages yet: still loading.)
            LaunchedEffect(id) { viewingVideo = null }
        }
    }

    // Voice messages: hold the mic to record (see MicButton).
    val recorder = remember { com.sotto.app.media.VoiceRecorder(context.applicationContext) }
    var recordElapsed by remember { mutableLongStateOf(0L) }
    var recordLevel by remember { mutableFloatStateOf(0f) }
    var recordSlide by remember { mutableStateOf(Offset.Zero) }
    val recordHaptics = LocalHapticFeedback.current
    val recordScope = rememberCoroutineScope()
    // The finger that asked has let go by the time it's allowed: say how to record.
    val recordMic = com.sotto.app.ui.call.rememberMicAsk(forVoiceMessage = true) {
        recordScope.launch { snackbarHostState.showSnackbar(res.getString(R.string.chat_hold_to_record)) }
    }
    val finishRecording: (Boolean) -> Unit = { send ->
        if (recordState != RecordState.IDLE) {
            val recording = if (send) recorder.stop() else {
                recorder.cancel()
                null
            }
            recordState = RecordState.IDLE
            recordSlide = Offset.Zero
            if (recording != null) {
                onSendVoice(recording)
            } else if (send) {
                recordScope.launch { snackbarHostState.showSnackbar(res.getString(R.string.chat_hold_to_record)) }
            }
        }
    }
    val startRecording: () -> Boolean = start@{
        if (!checkMediaAllowed()) return@start false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordMic.ask()
            return@start false
        }
        voicePlayer.stop()
        val started = recorder.start(onLimit = { recordScope.launch { finishRecording(true) } })
        if (started) {
            recordState = RecordState.HOLDING
            recordHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
        } else {
            recordScope.launch { snackbarHostState.showSnackbar(res.getString(R.string.chat_microphone_busy)) }
        }
        started
    }
    LaunchedEffect(recordState) {
        while (recordState != RecordState.IDLE) {
            recordElapsed = recorder.elapsedMs
            recordLevel = recorder.level()
            delay(100)
        }
        recordElapsed = 0
    }
    // Leaving the chat or the app throws an unfinished recording away and stops playback.
    val mediaLifecycle = LocalLifecycleOwner.current
    DisposableEffect(mediaLifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                recorder.cancel()
                recordState = RecordState.IDLE
                voicePlayer.stop()
            }
        }
        mediaLifecycle.lifecycle.addObserver(observer)
        onDispose {
            mediaLifecycle.lifecycle.removeObserver(observer)
            recorder.cancel()
            voicePlayer.stop()
        }
    }
    // Picked photos wait in a preview with their caption and the HD switch; the switch remembers
    // its last setting.
    var lastHd by rememberSaveable { mutableStateOf(false) }
    val photoPicker = rememberLauncherForActivityResult(
        PickPhotosInOrder(com.sotto.app.domain.model.MediaPayload.MAX_ALBUM),
    ) { uris -> picked.choose(uris) }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) pickedVideo?.choose(uri)
    }
    val composerFocus = remember { FocusRequester() }
    // Once the preview is gone, back to the message field if that's where the pictures came from.
    LaunchedEffect(picked.uris.isEmpty()) {
        if (picked.uris.isEmpty() && picked.fromKeyboard) {
            picked.keyboardTaken()
            runCatching { composerFocus.requestFocus() }
        }
    }
    val onImages = { uris: List<android.net.Uri>, lender: Any -> if (checkMediaAllowed()) picked.receive(uris, lender) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onSendFile(uri)
    }
    val them = stringResource(R.string.chat_them)
    val quoteName = if (group != null) them else contactName ?: them
    // Who reacted to which message: here, not in the row, so the list scrolling (a new message
    // arriving) doesn't close it.
    var reactionsFor by rememberSaveable { mutableStateOf<String?>(null) }
    var pickFor by remember { mutableStateOf<String?>(null) }
    // Our message the user picked Unsend for: asked first (kept over a rotation).
    var unsendFor by rememberSaveable { mutableStateOf<String?>(null) }
    // Albums whose photos are still being handed over: they can't be unsent yet.
    val albumsSending by AlbumSends.inFlight.collectAsState()
    unsendFor?.let { id ->
        val target = messages.firstOrNull { it.id == id }?.takeIf { it.canUnsend && group?.canSend != false }
        // An album's bubble unsends every photo sent with it, once all of them are out (one still
        // going would arrive anyway).
        val album = target?.albumId
        val photos = if (target == null || album == null) listOfNotNull(target) else {
            messages.filter { it.albumId == album && it.senderId == target.senderId }
        }
        val stillGoing = album != null && (album in albumsSending || photos.any { it.state == MessageState.SENDING })
        val targets = photos.filter { it.canUnsend }
        if (target == null || stillGoing) {
            // Gone, or no longer unsendable (it was unsent, or is being sent again). Not before the
            // history is in: after a restart the list starts empty, and the question should stay.
            if (historyLoaded) LaunchedEffect(id) { unsendFor = null }
        } else {
            UnsendDialog(
                name = if (group != null) null else quoteName,
                photos = if (album != null) targets.size else 0,
                onConfirm = {
                    unsendFor = null
                    if (album != null && onUnsendAlbum != null) onUnsendAlbum(targets) else targets.forEach(onUnsend)
                },
                onDismiss = { unsendFor = null },
            )
        }
    }
    // The message to scroll to for that picker: its own state, so the row taking the pick (and
    // clearing pickFor) doesn't stop the scroll half-way.
    var scrollToPick by remember { mutableStateOf<String?>(null) }
    reactionsFor?.let { rid ->
        val message = messages.firstOrNull { it.id == rid }
        // An album's: the reactions to any of its photos, as its bubble shows them.
        val members = message?.albumKey?.let { key -> messages.filter { it.albumKey == key } } ?: listOfNotNull(message)
        val youName = stringResource(R.string.chat_reactions_you)
        val entries = when {
            message == null -> emptyList()
            group != null -> members.flatMap { group.reactions[it.id].orEmpty() }.distinctBy { it.reactorId to it.emoji }
                .map { ReactionEntry(it.reactorName, it.reactorId, it.emoji, it.isMine) }
            else -> listOfNotNull(
                members.firstNotNullOfOrNull { it.theirReaction }?.let { ReactionEntry(quoteName, avatarSeed, it, isMine = false) },
                members.firstNotNullOfOrNull { it.myReaction }?.let { ReactionEntry(myself?.second ?: youName, myself?.first ?: "", it, isMine = true) },
            )
        }
        // Our reaction is taken back from the photo that has it.
        val mineOn = members.firstOrNull { m ->
            if (group != null) group.reactions[m.id].orEmpty().any { it.isMine } else m.myReaction != null
        } ?: message
        // Closes when all were taken back while it showed, or the message is gone. Kept across a
        // rotation or a restart; then the reactions come a moment after the messages, and if
        // none come within 3 s (taken back meanwhile) it closes rather than wait unseen.
        var shown by remember(rid) { mutableStateOf(false) }
        LaunchedEffect(rid, entries.isEmpty(), historyLoaded, message == null) {
            when {
                entries.isNotEmpty() -> shown = true
                historyLoaded && message == null -> reactionsFor = null
                shown -> reactionsFor = null
                // One-to-one, the reactions are part of the message: nothing more is coming.
                historyLoaded && group == null -> reactionsFor = null
                historyLoaded -> {
                    kotlinx.coroutines.delay(3_000)
                    reactionsFor = null
                }
            }
        }
        if (message != null && entries.isNotEmpty()) {
            val mine = entries.firstOrNull { it.isMine }?.emoji
            ReactionsSheet(
                entries = entries,
                onRemoveMine = if (mineOn != null && mineOn.canReact && mine != null) ({ onReact(mineOn, mine) }) else null,
                onChange = if (message.canReact) ({ scrollToPick = rid }) else null,
                onDismiss = { reactionsFor = null },
            )
        }
    }
    // In a group a quote names the original's sender ("them" when it's gone from this phone).
    val quoteAuthor: (Message) -> String = { reply ->
        if (group == null) {
            quoteName
        } else {
            messages.firstOrNull { it.id == reply.replyTo?.messageId }?.let { group.nameOf(it.senderId) } ?: them
        }
    }
    val scope = rememberCoroutineScope()
    // The message a tapped quote led to, tinted for a moment.
    var highlighted by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(highlighted) {
        if (highlighted != null) {
            delay(1_200)
            highlighted = null
        }
    }
    val today = rememberToday()
    val dates = rememberDateFormats()
    // Built off the main thread, so a long history doesn't cost a frame on every
    // new message. Null (an empty list) until the first pass finishes.
    val rows by produceState<List<ChatRow>?>(initialValue = null, messages, isEncrypted, today, dates) {
        value = withContext(Dispatchers.Default) {
            buildChatRows(messages, showEncryptionNotice = isEncrypted, today = today, dates = dates)
        }
    }
    // Newest first, for a list laid out from the bottom up: it stays anchored on the
    // newest message when the keyboard (or anything else) makes it shorter.
    val newestFirst = remember(rows) { rows.orEmpty().asReversed() }
    // "Change your reaction": the message is scrolled into view, where its row opens the picker
    // (it may have scrolled away while the sheet was open). Gone from the chat: nothing.
    val currentRows = rememberUpdatedState(newestFirst)
    LaunchedEffect(scrollToPick) {
        val id = scrollToPick ?: return@LaunchedEffect
        try {
            // The rows may be being rebuilt (a message just arrived): wait a moment for this one.
            val index = kotlinx.coroutines.withTimeoutOrNull(2_000) {
                androidx.compose.runtime.snapshotFlow { currentRows.value.indexOfFirst { (it as? ChatRow.Entry)?.holds(id) == true } }.first { it >= 0 }
            }
            if (index != null) {
                listState.animateScrollToItem(index)
                // Only once it's in view: a scroll cut short (a touch, a new message) opens
                // nothing, rather than a picker later on a message the user has left.
                pickFor = id
            }
        } finally {
            // Also when a touch stops the scroll: the next "Change" scrolls again. Not a newer
            // request that replaced this one.
            if (scrollToPick == id) scrollToPick = null
        }
    }

    // Scroll to the newest message whenever a new one arrives.
    val newestKey = rows?.lastOrNull { it is ChatRow.Entry }?.key
    // How many of these scrolls run: when messages come close together, the one cut short may end
    // only after the next has begun.
    var followingNewest by remember { mutableIntStateOf(0) }
    LaunchedEffect(newestKey) {
        if (newestKey == null) return@LaunchedEffect
        followingNewest++
        try {
            listState.animateScrollToItem(0)
        } finally {
            followingNewest--
        }
    }
    // The date of what is on screen, while scrolling.
    val floatingDay = rememberFloatingDay(listState, newestFirst, followingNewest = { followingNewest > 0 })

    ProvideChatMedia(chatMedia) {
    ScreenBackground(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                if (group != null) {
                    GroupTopBar(group, onBack)
                } else
                ChatTopBar(
                    name = contactName ?: stringResource(R.string.chat_title_fallback),
                    avatarSeed = avatarSeed,
                    isBlocked = isBlocked,
                    onBack = onBack,
                    onCall = onCall,
                    onBlock = onBlock,
                    onUnblock = onUnblock,
                    onRename = onRename,
                    onDelete = onDelete,
                    onRemoveContact = onRemoveContact,
                    verifiedInPerson = verifiedInPerson,
                    verifiedByCall = verifiedByCall,
                    onVerify = onVerify,
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize()) {
                // The bottom follows the navigation bar and, when it's open, the keyboard.
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .consumeWindowInsets(padding)
                        .imePadding(),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            state = listState,
                            reverseLayout = true,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            items(newestFirst, key = { it.key }, contentType = { it.contentType }) { row ->
                                val id = (row as? ChatRow.Entry)?.message?.id
                                ChatRowItem(
                                    row = row,
                                    onRetry = onRetry,
                                    contactBlocked = isBlocked,
                                    contactOutdated = contactOutdated,
                                    now = now,
                                    contactName = (row as? ChatRow.Entry)?.message?.let(quoteAuthor) ?: quoteName,
                                    peerName = contactName.takeIf { group == null },
                                    onReactionsClick = { id?.let { reactionsFor = it } },
                                    pickRequested = (row as? ChatRow.Entry)?.holds(pickFor) == true,
                                    albumSending = (row as? ChatRow.Entry)?.message?.albumId?.let { it in albumsSending } == true,
                                    onPickHandled = { pickFor = null },
                                    group = group,
                                    onReply = onReply,
                                    onReact = onReact,
                                    onUnsend = { unsendFor = it.id },
                                    onQuoteClick = { targetId ->
                                        val index = newestFirst.indexOfFirst { (it as? ChatRow.Entry)?.holds(targetId) == true }
                                        if (index < 0) {
                                            scope.launch { snackbarHostState.showSnackbar(res.getString(R.string.chat_quote_not_here)) }
                                        } else {
                                            scope.launch { listState.animateScrollToItem(index) }
                                            highlighted = targetId
                                        }
                                    },
                                    highlighted = (row as? ChatRow.Entry)?.holds(highlighted) == true,
                                    modifier = Modifier.animateItem().then(
                                        if (row is ChatRow.DayHeader) {
                                            Modifier.graphicsLayer { alpha = floatingDay.labelAlpha(row.key) }
                                        } else {
                                            Modifier
                                        },
                                    ),
                                )
                            }
                        }
                        FloatingDay(floatingDay)
                        AppSnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter))
                    }

                    // Session reset / account deleted banner. Each state keeps its own
                    // content while it animates out, and a leaving banner takes no taps:
                    // after a successful re-establish it must not flash back to (and
                    // act as) the "tap to resume" card.
                    val sessionNotice = when {
                        !needsSessionReset -> null
                        peerDeleted -> SessionNotice.AccountDeleted
                        isReEstablishing -> SessionNotice.Reestablishing
                        else -> SessionNotice.KeysRotated
                    }
                    AnimatedContent(
                        targetState = sessionNotice,
                        transitionSpec = {
                            (fadeIn(tween(220)) togetherWith fadeOut(tween(150))).using(SizeTransform(clip = true))
                        },
                        label = "sessionNotice",
                    ) { notice ->
                        val guard = Modifier.blockTouches(isExiting)
                        when (notice) {
                            null -> Spacer(Modifier.fillMaxWidth())
                            SessionNotice.AccountDeleted -> NoticeCard(
                                icon = Icons.Rounded.PersonOff,
                                tint = MaterialTheme.colorScheme.error,
                                title = stringResource(R.string.chat_account_deleted),
                                body = namedText(contactName, R.string.chat_error_peer_deleted_named, R.string.chat_error_peer_deleted).asString(),
                                modifier = guard,
                            )
                            SessionNotice.Reestablishing -> NoticeCard(
                                icon = Icons.Rounded.Key,
                                tint = MaterialTheme.colorScheme.primary,
                                title = stringResource(R.string.chat_reestablishing),
                                body = null,
                                loading = true,
                                modifier = guard,
                            )
                            SessionNotice.KeysRotated -> NoticeCard(
                                icon = Icons.Rounded.Key,
                                tint = SottoTheme.colors.warning,
                                title = namedText(contactName, R.string.chat_keys_rotated_named, R.string.chat_keys_rotated).asString(),
                                body = stringResource(R.string.chat_keys_rotated_body),
                                onClick = onReEstablishSession,
                                modifier = guard,
                            )
                        }
                    }

                    // Blocked banner.
                    AnimatedVisibility(
                        visible = isBlocked,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        NoticeCard(
                            icon = Icons.Rounded.Block,
                            tint = MaterialTheme.colorScheme.error,
                            title = stringResource(R.string.chat_blocked_title),
                            body = stringResource(R.string.chat_blocked_body),
                            modifier = Modifier.blockTouches(isExiting),
                        ) {
                            SoftButton(text = stringResource(R.string.chat_unblock), onClick = onUnblock, compact = true, modifier = Modifier.weight(1f))
                        }
                    }

                    // Message request accept/reject/block banner. Once accepted it animates
                    // out; its buttons must not work during that (Reject would delete the
                    // conversation that was just accepted).
                    AnimatedVisibility(
                        visible = isMessageRequest && !isBlocked,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        NoticeCard(
                            icon = Icons.Rounded.MarkChatUnread,
                            tint = MaterialTheme.colorScheme.primary,
                            title = stringResource(R.string.chat_request_title),
                            body = stringResource(R.string.chat_request_body),
                            modifier = Modifier.blockTouches(isExiting),
                        ) {
                            MessageRequestActions(onAccept = onAcceptRequest, onReject = onRejectRequest, onBlock = onBlock)
                        }
                    }

                    // A group's own notices: an invitation, joining, removed, ended...
                    group?.notice?.invoke()

                    // Asking to reply opens the keyboard, as it would to write anything.
                    val keyboard = LocalSoftwareKeyboardController.current
                    LaunchedEffect(replyingTo?.id) {
                        if (replyingTo != null) {
                            runCatching { composerFocus.requestFocus() }
                            keyboard?.show()
                        }
                    }
                    AnimatedVisibility(
                        visible = replyingTo != null && !needsSessionReset && !isBlocked,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        // Keeps showing the last one while it animates out.
                        val shownReply = remember { arrayOfNulls<Message>(1) }
                        replyingTo?.let { shownReply[0] = it }
                        shownReply[0]?.let { ReplyPreview(it, if (group != null) group.nameOf(it.senderId) else quoteName, onCancel = onCancelReply) }
                    }
                    Composer(
                        modifier = Modifier.focusRequester(composerFocus),
                        state = composer,
                        onImages = onImages,
                        onSend = onSend,
                        enabled = !needsSessionReset && !isBlocked && group?.canSend != false,
                        canSend = hasText && !needsSessionReset && !isBlocked && group?.canSend != false,
                        placeholder = when {
                            group != null && !group.canSend -> group.composerHint ?: stringResource(R.string.group_composer_cant_send)
                            isBlocked -> stringResource(R.string.chat_composer_blocked)
                            peerDeleted -> stringResource(R.string.chat_composer_peer_deleted)
                            needsSessionReset -> stringResource(R.string.chat_composer_keys_rotated)
                            else -> stringResource(R.string.chat_composer_hint)
                        },
                        recordState = recordState,
                        recordElapsedMs = recordElapsed,
                        recordLevel = recordLevel,
                        recordSlide = recordSlide,
                        onAttach = {
                            if (checkMediaAllowed()) {
                                photoPicker.launch(
                                    androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            }
                        },
                        onAttachVideo = {
                            if (checkMediaAllowed()) {
                                videoPicker.launch(
                                    androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly),
                                )
                            }
                        },
                        onAttachFile = { if (checkMediaAllowed()) filePicker.launch(arrayOf("*/*")) },
                        onRecordPress = startRecording,
                        onRecordRelease = { finishRecording(true) },
                        onRecordCancel = {
                            // Only a recording that was going on buzzes (not the button merely going away).
                            if (recordState != RecordState.IDLE) recordHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            finishRecording(false)
                        },
                        onRecordLock = {
                            // Only a recording going on locks (not one the limit already sent).
                            if (recordState == RecordState.HOLDING) {
                                recordHaptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                recordState = RecordState.LOCKED
                            }
                            recordSlide = Offset.Zero
                        },
                        onRecordDrag = { dx, dy -> recordSlide = Offset(dx, dy) },
                    )
                }
            }
        }
        // Over everything, the chat's top bar included.
        if (picked.uris.isNotEmpty()) {
            PhotoSendScreen(
                uris = picked.uris,
                caption = picked.caption,
                initialHd = lastHd,
                focusCaption = picked.fromKeyboard,
                onImages = onImages,
                onRemove = picked::remove,
                onSend = { caption, hd ->
                    lastHd = hd
                    onSendPhotos(hd, caption)
                },
                onDismiss = picked::clear,
            )
        }
        if (pickedVideo?.uri != null) VideoSendScreen(pickedVideo, onSendVideo)
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatTopBar(
    name: String,
    avatarSeed: String,
    isBlocked: Boolean,
    onBack: () -> Unit,
    onCall: () -> Unit,
    onBlock: () -> Unit,
    onUnblock: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onRemoveContact: () -> Unit,
    verifiedInPerson: Boolean? = null,
    verifiedByCall: Boolean = false,
    onVerify: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    var showMenu by remember { mutableStateOf(false) }
    // Transparent over the screen's background; the message list ends at the hairline below it.
    Column {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = Color.Transparent,
                scrolledContainerColor = Color.Transparent,
            ),
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                }
            },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(name = name, seed = avatarSeed, size = 40.dp)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (verifiedInPerson == false) {
                            // Not checked face to face: say so where the name is, and lead to the check.
                            // A code compared in a call is said too, as the weaker proof it is.
                            val tint = if (verifiedByCall) colors.primary else SottoTheme.colors.warning
                            Row(
                                modifier = Modifier.clickable(onClickLabel = stringResource(R.string.chat_verify_in_person_action), onClick = onVerify),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                com.sotto.app.ui.components.TrustIcon(
                                    if (verifiedByCall) com.sotto.app.domain.model.ContactTrust.BY_PHONE
                                    else com.sotto.app.domain.model.ContactTrust.NONE,
                                    size = 13.dp,
                                    said = null,
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = stringResource(if (verifiedByCall) R.string.chat_verified_by_phone_only else R.string.chat_not_verified),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tint,
                                    maxLines = 1,
                                )
                            }
                        } else if (verifiedInPerson == true) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                // The strongest level in its colour (green), like everywhere else.
                                com.sotto.app.ui.components.TrustIcon(com.sotto.app.domain.model.ContactTrust.IN_PERSON, size = 13.dp, said = null)
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.chat_verified_in_person),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = com.sotto.app.ui.components.trustColor(com.sotto.app.domain.model.ContactTrust.IN_PERSON),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            },
            actions = {
                if (!isBlocked) {
                    TopBarIconButton(
                        icon = Icons.Rounded.Call,
                        contentDescription = stringResource(R.string.chat_voice_call),
                        onClick = onCall,
                        tint = colors.primary,
                    )
                }
                Box {
                    IconButton(onClick = { showMenu = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.chat_more_options))
                    }
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false },
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(if (verifiedInPerson == true) R.string.chat_verified_in_person else R.string.chat_menu_verify)) },
                            leadingIcon = {
                                Icon(
                                    if (verifiedInPerson == true) Icons.Rounded.VerifiedUser else Icons.Rounded.GppMaybe,
                                    contentDescription = null,
                                    tint = if (verifiedInPerson == true) SottoTheme.colors.success else SottoTheme.colors.warning,
                                )
                            },
                            onClick = {
                                showMenu = false
                                onVerify()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_menu_rename)) },
                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                            onClick = {
                                showMenu = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(if (isBlocked) R.string.chat_unblock else R.string.chat_block)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.Block,
                                    contentDescription = null,
                                    tint = if (isBlocked) colors.onSurfaceVariant else colors.error,
                                )
                            },
                            onClick = {
                                showMenu = false
                                if (isBlocked) onUnblock() else onBlock()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_menu_delete_chat)) },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null, tint = colors.error) },
                            onClick = {
                                showMenu = false
                                onDelete()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_menu_remove_contact)) },
                            leadingIcon = { Icon(Icons.Rounded.PersonRemove, contentDescription = null, tint = colors.error) },
                            onClick = {
                                showMenu = false
                                onRemoveContact()
                            },
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
            },
        )
        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.7f))
    }
}

/** Asks before blocking [name]: their messages and calls stop arriving. */
@Composable
internal fun BlockContactDialog(name: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Block, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(if (name != null) stringResource(R.string.chat_block_title, name) else stringResource(R.string.chat_block_title_unnamed)) },
        text = { Text(stringResource(R.string.chat_block_body)) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.chat_block), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/** Asks before deleting the chat with [name] from this phone. */
@Composable
internal fun DeleteChatDialog(name: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(stringResource(R.string.chat_delete_title)) },
        text = { Text(stringResource(R.string.chat_delete_body, name ?: stringResource(R.string.chat_they))) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/** Asks before unsending our message (ADR-36): from [name]'s phone too, or (null) every member's in a group. */
@Composable
internal fun UnsendDialog(name: String?, onConfirm: () -> Unit, onDismiss: () -> Unit, photos: Int = 0) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.AutoMirrored.Rounded.Undo, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = {
            Text(
                if (photos > 0) {
                    androidx.compose.ui.res.pluralStringResource(R.plurals.chat_unsend_album_title, photos, photos)
                } else {
                    stringResource(R.string.chat_unsend_title)
                },
            )
        },
        text = {
            Text(
                when {
                    photos > 1 && name != null -> stringResource(R.string.chat_unsend_album_body, name)
                    photos > 1 -> stringResource(R.string.chat_unsend_album_body_group)
                    name != null -> stringResource(R.string.chat_unsend_body, name)
                    else -> stringResource(R.string.chat_unsend_body_group)
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.chat_unsend), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/**
 * Names a contact on this phone only. Mentions the name they chose when it differs; saving
 * an empty field goes back to it (or to the start of their id).
 */
@Composable
internal fun RenameContactDialog(
    currentName: String,
    theirOwnName: String?,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
        title = { Text(stringResource(R.string.chat_rename_title)) },
        text = {
            Column {
                AppTextField(
                    value = name,
                    onValueChange = { if (it.codePointCount(0, it.length) <= DisplayNames.MAX_LENGTH) name = it },
                    placeholder = stringResource(R.string.chat_rename_placeholder),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { onSave(name) }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = if (theirOwnName != null && theirOwnName != currentName) {
                        stringResource(R.string.chat_rename_their_name, theirOwnName)
                    } else {
                        stringResource(R.string.chat_rename_only_you)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(name) }) { Text(stringResource(R.string.common_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

private enum class SessionNotice { AccountDeleted, Reestablishing, KeysRotated }

/**
 * One row of the conversation: the encryption notice, a day header or a message.
 * Keys are namespaced ("n:", "d:", "m:"): message ids come from the relay, and a
 * raw id equal to another row's key would crash the list every time it opened.
 */
internal sealed interface ChatRow {
    val key: String
    val contentType: String

    data object EncryptionNotice : ChatRow {
        override val key = "n:encryption"
        override val contentType = "notice"
    }

    data class DayHeader(val label: String, override val key: String) : ChatRow {
        override val contentType get() = "day"
    }

    /**
     * [time] is formatted only when the row is shown, not for the whole history. [album]: the
     * photos sent together with [message] (the first), it included, shown as one bubble;
     * empty for anything else.
     */
    data class Entry(
        val message: Message,
        val time: LocalTime,
        val groupedWithPrevious: Boolean,
        val album: List<Message> = emptyList(),
        /** The album this row shows (MAX_ALBUM photos at most), even while only one has come. */
        val albumKey: String? = null,
    ) : ChatRow {
        // An album's row keeps one key while its photos arrive (its first may come last).
        override val key get() = albumKey?.let { "a:$it" } ?: "m:${message.id}"

        /** Whether this row shows the message [id]: its own, or one of its album's photos. */
        fun holds(id: String?): Boolean = id != null && (message.id == id || album.any { it.id == id })
        override val contentType
            get() = when {
                message.state.isKeyChangeEvent -> "key"
                message.state.isCallEvent -> "call"
                message.state.isGroupEvent -> "group"
                else -> "bubble"
            }
    }
}

/**
 * Turns messages into rows: a day header wherever the local date changes (so a
 * bubble only needs HH:mm), and consecutive bubbles from one side, minutes apart,
 * marked as a group.
 */
internal fun buildChatRows(messages: List<Message>, showEncryptionNotice: Boolean, today: LocalDate, dates: DateFormats): List<ChatRow> {
    val tz = TimeZone.currentSystemDefault()
    val rows = ArrayList<ChatRow>(messages.size + 8)
    if (showEncryptionNotice) rows += ChatRow.EncryptionNotice
    var previous: Message? = null
    var previousDate: LocalDate? = null
    // An album's photos (two or more), in their order in the album: shown as one row where the
    // latest of them arrived, so a photo coming late brings the album down to the newest
    // messages. Not by neighbouring rows: an HD album's photos go out as their uploads finish,
    // so they can arrive in any order, with other messages between.
    // At most MAX_ALBUM photos to an album, as many as an album is sent with: more under one
    // id (a faulty or hostile sender) are rows of their own.
    val position = messages.withIndex().associate { (i, m) -> m.id to i }
    val albums = messages.filter { it.albumKey != null }.groupBy { it.albumKey!! }
        .mapValues { (_, photos) -> photos.inAlbumOrder() }
    val albumOf = albums.flatMap { (key, photos) -> photos.map { it.id to key } }.toMap()
    val albumLast = albums.mapValues { (_, photos) -> photos.maxBy { position.getValue(it.id) }.id }
    for (message in messages) {
        val key = albumOf[message.id]
        val album = key?.let { albums[it] }
        // The album's row comes with its latest photo.
        if (album != null && albumLast[key] != message.id) continue
        val local = message.timestamp.toLocalDateTime(tz)
        val sameDay = local.date == previousDate
        if (!sameDay) {
            rows += ChatRow.DayHeader(dayLabel(local.date, today, dates), key = "d:${local.date}")
        }
        val grouped = sameDay && previous != null &&
            previous.isBubble && message.isBubble &&
            previous.isOutgoing == message.isOutgoing &&
            // In a group, one sender's run of messages (another member's starts anew).
            previous.senderId == message.senderId &&
            message.timestamp - previous.timestamp <= 5.minutes
        rows += ChatRow.Entry(
            // An album's row speaks for its first photo (the one with the caption).
            message = album?.first() ?: message,
            time = local.time,
            groupedWithPrevious = grouped,
            album = album?.takeIf { it.size > 1 }.orEmpty(),
            albumKey = key,
        )
        previous = message
        previousDate = local.date
    }
    return rows
}

/** An album's photos in their order in it; at most MAX_ALBUM (more under one id are rows of their own). */
private fun List<Message>.inAlbumOrder(): List<Message> =
    sortedWith(compareBy<Message>({ it.media?.albumIndex ?: 0 }, { it.timestamp }))
        .take(com.sotto.app.domain.model.MediaPayload.MAX_ALBUM)

private val Message.isBubble get() = !state.isCallEvent && !state.isKeyChangeEvent && !state.isGroupEvent

/** A photo that's part of an album and still shows as one (not unsent). */
private val Message.albumId: String?
    get() = media?.takeIf { it.kind == MediaKind.PHOTO && !state.isUnsent }?.album

/** The album a photo was sent in, also once it's unsent (then it's one "unsent N photos" row). */
private val Message.rowAlbum: String?
    get() = if (state.isUnsent) album else albumId

/**
 * Which album row a message belongs to: its album, its sender, and whether it's unsent (the
 * album's unsent photos are one "unsent N photos" row, the others one album bubble).
 */
private val Message.albumKey: String?
    get() = rowAlbum?.let { "$it|$senderId|${state.isUnsent}" }

/**
 * Which of an album's photos its bubble's ticks follow: the one furthest behind (failed,
 * then still sending, then sent, delivered, seen; in a group, then the one fewest members
 * have), so the bubble never claims more than all of them reached.
 */
private fun behindmost(photos: List<Message>, group: GroupChatUi?): Message = photos.maxWith(
    compareBy<Message> {
        when (it.shownState) {
            MessageState.FAILED -> 4
            MessageState.SENDING -> 3
            MessageState.SENT -> 2
            MessageState.DELIVERED -> 1
            else -> 0
        }
    }.thenByDescending { group?.progress?.get(it.id)?.delivered ?: 0 },
)

@Composable
private fun ChatRowItem(
    row: ChatRow,
    onRetry: (String) -> Unit,
    modifier: Modifier = Modifier,
    contactName: String = "",
    /** The one-to-one chat's other person, for "Bjorn changed their keys"; null in a group. */
    peerName: String? = null,
    /** Tapping the reactions under the message: who reacted (the sheet lives in ChatContent). */
    onReactionsClick: () -> Unit = {},
    /** The sheet's "Change your reaction" asked for the picker; [onPickHandled] once it's open. */
    pickRequested: Boolean = false,
    /** This row's album still has photos being handed over: it can't be unsent yet. */
    albumSending: Boolean = false,
    onPickHandled: () -> Unit = {},
    onReply: (Message) -> Unit = {},
    onReact: (Message, String) -> Unit = { _, _ -> },
    /** Unsend was picked for our message (ChatContent asks first). */
    onUnsend: (Message) -> Unit = {},
    onQuoteClick: (String) -> Unit = {},
    highlighted: Boolean = false,
    group: GroupChatUi? = null,
    /** The contact is blocked: a failed message to them doesn't go by itself. */
    contactBlocked: Boolean = false,
    /** Their Sotto is too old: a failed message goes once they update, not once there's a connection. */
    contactOutdated: Boolean = false,
    /** The time, kept fresh so "Not sent yet" turns into the tap-to-retry when a day has passed. */
    now: Long = System.currentTimeMillis(),
) {
    when (row) {
        ChatRow.EncryptionNotice -> EncryptionNotice(modifier.padding(top = 4.dp, bottom = 6.dp))
        is ChatRow.DayHeader -> DaySeparator(row.label, modifier.padding(top = DAY_HEADER_TOP, bottom = 6.dp))
        is ChatRow.Entry -> {
            val message = row.message
            val time = remember(row.time) { row.time.clockTime() }
            // In a group the user left, nobody can be told: Unsend isn't offered.
            // Nor for an album while any of its photos is still going out (it would arrive anyway).
            val unsendable = message.canUnsend && group?.canSend != false && !albumSending && row.album.none { it.state == MessageState.SENDING }
            // What Copy in the held message's menu takes: its text, or a photo's or file's caption.
            val copyText = message.plaintext.trim().takeIf { message.canReply && it.isNotEmpty() }
            when {
                message.state.isGroupEvent -> GroupEventItem(
                    message = message,
                    timestamp = time,
                    modifier = modifier.padding(vertical = 6.dp),
                )
                message.state.isKeyChangeEvent -> KeyChangeEventItem(
                    state = message.state,
                    name = peerName,
                    timestamp = time,
                    modifier = modifier.padding(vertical = 6.dp),
                )
                message.state.isCallEvent -> CallEventItem(
                    state = message.state,
                    durationSeconds = message.plaintext.toLongOrNull() ?: 0L,
                    timestamp = time,
                    isOutgoing = message.isOutgoing,
                    modifier = modifier.padding(vertical = 6.dp),
                )
                else -> {
                var picking by remember { mutableStateOf(false) }
                var pickingMore by remember { mutableStateOf(false) }
                // "Change your reaction" in the who-reacted sheet (kept in ChatContent) opens the picker here.
                LaunchedEffect(pickRequested) {
                    if (pickRequested) {
                        picking = true
                        onPickHandled()
                    }
                }
                val haptics = LocalHapticFeedback.current
                val clipboard = LocalClipboardManager.current
                val context = LocalContext.current
                // An album's bubble: replying and copying act on its first photo (the one with the
                // caption), reacting on the photo that has our reaction (an older app reacts photo
                // by photo) or else the first; it shows the reactions to any of its photos, and the
                // ticks and the retry follow the photo furthest behind.
                val photos = row.album
                val members = photos.ifEmpty { listOf(message) }
                val reactOn = members.firstOrNull { m ->
                    if (group != null) group.reactions[m.id].orEmpty().any { it.isMine } else m.myReaction != null
                } ?: members.firstOrNull { it.canReact } ?: message
                val react = { emoji: String ->
                    picking = false
                    pickingMore = false
                    onReact(reactOn, emoji)
                }
                // The picker never takes focus (so the keyboard stays): Back closes it here.
                BackHandler(enabled = picking) {
                    picking = false
                    pickingMore = false
                }
                val status = if (photos.isEmpty()) message else behindmost(photos, group)
                val groupReactions = if (group == null) emptyList() else members.flatMap { group.reactions[it.id].orEmpty() }.distinctBy { it.reactorId to it.emoji }
                // Failed, but it goes again by itself once there's a connection: shown as waiting, by
                // the same rules the resend goes by (AutoResend; in a group, the outbox's own count).
                // Not a file that couldn't follow its message (shownState): that's a tap.
                // [now] only ticks once a minute: a message written since would look like one from the
                // future, which never goes by itself, so the time is read again when its state changes.
                val checkedAt = remember(now, status.id, status.state) { System.currentTimeMillis() }
                val waiting = status.isOutgoing && status.state == MessageState.FAILED && if (group != null) {
                    (group.progress[status.id]?.retrying ?: 0) > 0
                } else {
                    com.sotto.app.data.repository.AutoResend.oneToOneDue(
                        writtenAt = status.timestamp.toEpochMilliseconds(),
                        now = checkedAt,
                        blocked = contactBlocked,
                        storeBacked = status.media?.let { it.kind == MediaKind.FILE || (it.kind == MediaKind.PHOTO && it.hd) } == true,
                    )
                }
                // A group message partway delivered or read shows how far ("1/2").
                val ticks = if (group != null && status.isOutgoing) groupTicks(status.shownState, group.progress[status.id]) else status.shownState to null
                val myReaction = if (group != null) groupReactions.firstOrNull { it.isMine }?.emoji else reactOn.myReaction
                SwipeToReply(
                    enabled = message.canReply,
                    onReply = { onReply(message) },
                    modifier = modifier
                        .padding(top = if (row.groupedWithPrevious) 2.dp else 8.dp)
                        .replyHighlight(highlighted || picking),
                ) {
                    Column {
                    // In a group, the sender's name over the first of their messages in a row.
                    if (group != null && !message.isOutgoing && !row.groupedWithPrevious) {
                        Text(
                            text = group.nameOf(message.senderId),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 12.dp, bottom = 2.dp),
                        )
                    }
                    MessageBubble(
                        text = when {
                            message.state == MessageState.REJECTED -> stringResource(R.string.chat_message_rejected)
                            message.state == MessageState.DECRYPT_FAILED -> stringResource(R.string.chat_message_undecryptable)
                            message.state.isUnsent && photos.isNotEmpty() && message.isOutgoing ->
                                androidx.compose.ui.res.pluralStringResource(R.plurals.chat_unsent_photos_by_you, photos.size, photos.size)
                            message.state.isUnsent && photos.isNotEmpty() -> androidx.compose.ui.res.pluralStringResource(
                                R.plurals.chat_unsent_photos_by_them, photos.size, group?.nameOf(message.senderId) ?: contactName, photos.size,
                            )
                            message.state.isUnsent && message.isOutgoing -> stringResource(R.string.chat_unsent_by_you)
                            message.state.isUnsent -> stringResource(R.string.chat_unsent_by_them, group?.nameOf(message.senderId) ?: contactName)
                            message.media != null -> message.plaintext.trim()
                            message.plaintext.isEmpty() -> "..."
                            else -> message.plaintext
                        },
                        media = if (photos.isNotEmpty() && !message.state.isUnsent) {
                            { _ -> AlbumGrid(photos) }
                        } else {
                            message.media?.let { { color -> BubbleMedia(message, color) } }
                        },
                        timestamp = time,
                        isOutgoing = message.isOutgoing,
                        state = ticks.first,
                        // Our message still on its way keeps the time it was written, on this phone's
                        // clock: its clock waits until the send has taken a second. Once sent, the
                        // relay's time replaces it, so a sent file still going up (shown as sending)
                        // shows its clock at once.
                        writtenAt = status.timestamp.toEpochMilliseconds().takeIf { status.state == MessageState.SENDING },
                        stateNote = ticks.second,
                        waiting = waiting,
                        // A group message some members got says so, not a blanket "not sent"; a tap on
                        // our group message opens who has it (with a retry there), so it says "details".
                        failedNote = if (group != null && status.isOutgoing && status.state == MessageState.FAILED) {
                            val p = group.progress[status.id]
                            when {
                                p != null && p.sent > 0 -> stringResource(
                                    when {
                                        waiting && p.waitsForUpdate -> R.string.chat_group_partly_sent_waiting_for_update
                                        waiting -> R.string.chat_group_partly_sent_waiting
                                        else -> R.string.chat_group_partly_sent
                                    },
                                    p.sent, p.total,
                                )
                                waiting && p?.waitsForUpdate == true -> stringResource(R.string.chat_waiting_for_update)
                                waiting -> null
                                else -> stringResource(R.string.chat_group_not_delivered)
                            }
                        } else if (waiting && contactOutdated) {
                            stringResource(R.string.chat_waiting_for_update)
                        } else {
                            null
                        },
                        groupedWithPrevious = row.groupedWithPrevious,
                        quote = message.bubbleQuote(contactName),
                        onQuoteClick = message.replyTo?.let { ref -> { onQuoteClick(ref.messageId) } },
                        // Failed sends (or a file that couldn't follow its message): tap to retry. In a
                        // group, a tap on our message shows who has it (and retries from there).
                        onClick = if (message.state.isUnsent) {
                            null
                        } else if (group != null && message.isOutgoing && photos.count { it.state == MessageState.FAILED } > 1) {
                            // Several of an album's photos failed: all go again, as in a chat with one person.
                            { photos.filter { it.state == MessageState.FAILED }.forEach { onRetry(it.id) } }
                        } else if (group != null && message.isOutgoing) {
                            { group.onMessageInfo(status) }
                        } else if (status.isOutgoing && status.shownState == MessageState.FAILED) {
                            // An album: every photo of it that didn't go.
                            { photos.ifEmpty { listOf(message) }.filter { it.shownState == MessageState.FAILED }.forEach { onRetry(it.id) } }
                        } else {
                            null
                        },
                        onLongClick = if (message.canReact || unsendable || copyText != null) {
                            {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                picking = true
                            }
                        } else {
                            null
                        },
                        // As on Instagram: a double tap hearts it, another takes the heart back.
                        onDoubleClick = if (message.canReact) {
                            {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                react(ReactionPayload.HEART)
                            }
                        } else {
                            null
                        },
                        reactions = (
                            if (group != null) {
                                BubbleReactions(null, myReaction, others = groupReactions.filter { !it.isMine }.map { it.reactorName to it.emoji })
                            } else {
                                BubbleReactions(members.firstNotNullOfOrNull { it.theirReaction }, reactOn.myReaction, contactName)
                            }
                            ).takeUnless { it.isEmpty },
                        onReactionsClick = onReactionsClick,
                        overlay = if (picking) {
                            {
                                ReactionPicker(
                                    current = myReaction,
                                    alignEnd = message.isOutgoing,
                                    expanded = pickingMore,
                                    onPick = react,
                                    onMore = { pickingMore = true },
                                    onDismiss = {
                                        picking = false
                                        pickingMore = false
                                    },
                                    showReactions = message.canReact,
                                    onUnsend = if (unsendable) {
                                        {
                                            picking = false
                                            pickingMore = false
                                            onUnsend(message)
                                        }
                                    } else {
                                        null
                                    },
                                    onCopy = copyText?.let { text ->
                                        {
                                            picking = false
                                            pickingMore = false
                                            clipboard.setText(AnnotatedString(text))
                                            // Android 13+ confirms copies itself.
                                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                                Toast.makeText(context, R.string.chat_copied, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    },
                                )
                            }
                        } else {
                            null
                        },
                    )
                    // Who read up to here (Messenger's little circles), under our group message.
                    if (group != null && message.isOutgoing && !message.state.isUnsent) {
                        // An album: whoever read up to its latest photo, where the row is (one who read
                        // only an earlier photo hasn't read the messages between).
                        group.readUpTo[members.maxBy { it.timestamp }.id]?.let { ids ->
                            ReadCircles(ids.map { group.nameOf(it) to it }, Modifier.align(Alignment.End))
                        }
                    }
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun EncryptionNotice(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .cardSurface(SottoTheme.colors, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.chat_encryption_notice),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Start,
            )
        }
    }
}

/** A floating banner above the composer, tinted by what it's about. */
@Composable
internal fun NoticeCard(
    icon: ImageVector,
    tint: Color,
    title: String,
    body: String?,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    onClick: (() -> Unit)? = null,
    actions: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(22.dp)
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 6.dp)
            .clip(shape)
            .background(if (SottoTheme.colors.isDark) colors.surfaceContainerHigh else colors.surfaceContainerLowest)
            .background(tint.copy(alpha = 0.08f))
            .border(1.dp, tint.copy(alpha = 0.28f), shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(tint.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                if (loading) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = tint)
                } else {
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                if (body != null) {
                    Text(text = body, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            if (onClick != null) {
                Icon(
                    Icons.AutoMirrored.Rounded.ArrowForwardIos,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        if (actions != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                content = actions,
            )
        }
    }
}

@Composable
private fun Composer(
    modifier: Modifier = Modifier,
    state: TextFieldState,
    /** Pictures from the keyboard (GIFs, stickers), the clipboard, or dropped on the field. */
    onImages: (List<android.net.Uri>, lender: Any) -> Unit,
    onSend: () -> Unit,
    enabled: Boolean,
    canSend: Boolean,
    placeholder: String,
    recordState: RecordState = RecordState.IDLE,
    recordElapsedMs: Long = 0,
    recordLevel: Float = 0f,
    recordSlide: Offset = Offset.Zero,
    onAttach: () -> Unit = {},
    onAttachVideo: () -> Unit = {},
    onAttachFile: () -> Unit = {},
    onRecordPress: () -> Boolean = { false },
    onRecordRelease: () -> Unit = {},
    onRecordCancel: () -> Unit = {},
    onRecordLock: () -> Unit = {},
    onRecordDrag: (Float, Float) -> Unit = { _, _ -> },
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 12.dp)
            // Over the keyboard with the phone on its side there is less room than the field and
            // this padding take: the padding gives way, so the field keeps its height.
            .paddingThatGivesWay(top = 8.dp, bottom = 10.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        if (recordState == RecordState.IDLE) {
            AttachButton(enabled = enabled, onPhoto = onAttach, onVideo = onAttachVideo, onFile = onAttachFile)
            AppTextField(
                state = state,
                placeholder = placeholder,
                modifier = Modifier.weight(1f).then(modifier),
                enabled = enabled,
                maxLines = 5,
                onImages = onImages,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
        } else {
            Spacer(Modifier.width(6.dp))
            RecordingBar(
                state = recordState,
                elapsedMs = recordElapsedMs,
                level = recordLevel,
                slideX = recordSlide.x,
                slideY = recordSlide.y,
                onDelete = onRecordCancel,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.width(8.dp))
        when {
            recordState == RecordState.LOCKED -> SendButton(enabled = true, onClick = onRecordRelease)
            // Something typed: Send. Otherwise the mic (it keeps its touch while held).
            state.text.isNotBlank() && recordState == RecordState.IDLE -> SendButton(enabled = canSend, onClick = onSend)
            else -> MicButton(
                enabled = enabled,
                state = recordState,
                onPress = onRecordPress,
                onRelease = onRecordRelease,
                onCancel = onRecordCancel,
                onLock = onRecordLock,
                onDrag = onRecordDrag,
            )
        }
    }
}

/** Round send button with an up arrow, filled with the accent once there's something to send. */
@Composable
private fun SendButton(enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(if (enabled) colors.primary else colors.onSurface.copy(alpha = 0.08f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.ArrowUpward,
            contentDescription = stringResource(R.string.chat_send),
            tint = if (enabled) colors.onPrimary else colors.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.size(24.dp),
        )
    }
}
