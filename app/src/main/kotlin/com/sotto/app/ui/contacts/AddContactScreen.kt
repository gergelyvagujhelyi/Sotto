package com.sotto.app.ui.contacts

import androidx.activity.compose.LocalActivity
import android.app.Activity
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.transformLatest
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.hilt.navigation.compose.hiltViewModel
import com.sotto.app.R
import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.model.trust
import com.sotto.app.ui.components.AppSnackbarHost
import com.sotto.app.ui.components.ScreenBackground
import com.sotto.app.ui.components.AppTextField
import com.sotto.app.ui.components.AppCard
import com.sotto.app.ui.components.Avatar
import com.sotto.app.ui.components.PrimaryButton
import com.sotto.app.ui.components.QrCodeImage
import com.sotto.app.ui.components.SectionLabel
import com.sotto.app.ui.components.ShareCodeActions
import com.sotto.app.ui.components.SoftButton
import com.sotto.app.ui.components.SoftButtonTone
import com.sotto.app.ui.components.codeKeyboardOptions
import com.sotto.app.ui.text.asString
import com.sotto.app.ui.theme.SottoTheme

/**
 * @param scannedShareCode a code [ScanQrScreen] handed back, added right away; call
 *   [onScannedShareCodeHandled] once it's taken so it isn't added twice.
 * @param prefilledShareCode a code from an invite link someone sent: only filled in, since a
 *   link can come from anyone and adding someone also sends them your name.
 */
@Composable
fun AddContactScreen(
    onBack: () -> Unit,
    onContactAdded: (conversationId: String, contactId: String) -> Unit,
    scannedShareCode: String?,
    onScannedShareCodeHandled: () -> Unit,
    prefilledShareCode: String? = null,
    onPrefilledShareCodeHandled: () -> Unit = {},
    /** Their request came in while our code was on screen: open Scan to answer it. */
    scanBackRequest: Boolean = false,
    onScanBackRequestHandled: () -> Unit = {},
    /** Setup just verified them from their code: open My code for them to scan. */
    yourTurn: YourTurn? = null,
    onYourTurnHandled: () -> Unit = {},
    /** Starts a group instead (its own two-step screen). */
    onNewGroup: () -> Unit = {},
    viewModel: AddContactViewModel = hiltViewModel(),
) {
    val shareCodeInput by viewModel.shareCodeInput.collectAsState()
    val state by viewModel.state.collectAsState()
    val myShareCode by viewModel.myShareCode.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val hasMyName by viewModel.hasMyName.collectAsState()
    val myCode by viewModel.myCode.collectAsState()
    val query by viewModel.query.collectAsState()
    // Two phones held together here add each other, verified in person.
    com.sotto.app.nfc.InPersonNfcEffect(myCode)
    // The QR code exchange (Scan | My code), on this screen; null shows the list.
    var qrTab by rememberSaveable { mutableStateOf<QrTab?>(null) }
    // They scanned ours first and their request came in: this scan answers theirs.
    var scanBack by rememberSaveable { mutableStateOf(false) }
    // Just verified them from their code: "Your turn" on My code, then the chat. Kept as
    // plain strings, so it survives a rotation like the tab does.
    var yourTurnName by rememberSaveable { mutableStateOf<String?>(null) }
    var yourTurnChat by rememberSaveable { mutableStateOf<String?>(null) }
    var yourTurnContact by rememberSaveable { mutableStateOf<String?>(null) }
    var liveQr by remember { mutableStateOf<String?>(null) }
    val showingMine = qrTab == QrTab.MINE
    // Our live code changes every second while it's on screen (BankID-style).
    LaunchedEffect(showingMine) {
        if (!showingMine) return@LaunchedEffect
        try {
            while (true) {
                liveQr = viewModel.liveQr()
                kotlinx.coroutines.delay(1000)
            }
        } finally {
            LiveQrWatch.hidden()
        }
    }
    fun closeQr() {
        qrTab = null
        scanBack = false
        yourTurnName = null
        yourTurnChat = null
        yourTurnContact = null
    }

    LaunchedEffect(state) {
        when (val s = state) {
            is AddContactState.Success -> {
                if (s.swapRoles) {
                    // Their side is verified here; now they scan ours.
                    yourTurnName = s.contact.displayName
                    yourTurnChat = s.conversationId
                    yourTurnContact = s.contact.userId
                    qrTab = QrTab.MINE
                } else {
                    closeQr()
                    onContactAdded(s.conversationId, s.contact.userId)
                }
                viewModel.resetState()
            }
            // The list shows the error.
            is AddContactState.Error -> if (qrTab != null) closeQr()
            else -> Unit
        }
    }

    LaunchedEffect(yourTurn) {
        val turn = yourTurn ?: return@LaunchedEffect
        onYourTurnHandled()
        yourTurnName = turn.name
        yourTurnChat = turn.conversationId
        yourTurnContact = turn.contactId
        qrTab = QrTab.MINE
    }

    // Their request arrived while our code was on screen (LiveQrWatch, MainActivity): scan theirs.
    LaunchedEffect(scanBackRequest) {
        if (scanBackRequest) {
            onScanBackRequestHandled()
            scanBack = true
            yourTurnName = null
            yourTurnChat = null
            yourTurnContact = null
            qrTab = QrTab.SCAN
        }
    }

    val onScannedCode: (String) -> Unit = { code ->
        // Their full code, read off their phone: added and verified in person at once.
        val inPerson = com.sotto.app.crypto.InPersonCode.parse(code)
        if (inPerson != null) {
            viewModel.addInPerson(inPerson, viaQr = true, scannedBack = scanBack)
        } else {
            closeQr()
            viewModel.submitScannedShareCode(code)
        }
    }

    LaunchedEffect(scannedShareCode) {
        val code = scannedShareCode ?: return@LaunchedEffect
        onScannedShareCodeHandled()
        onScannedCode(code)
    }

    LaunchedEffect(prefilledShareCode) {
        val code = prefilledShareCode ?: return@LaunchedEffect
        onPrefilledShareCodeHandled()
        viewModel.updateShareCode(code)
        viewModel.setQuery("")
    }

    qrTab?.let { tab ->
        androidx.activity.compose.BackHandler { closeQr() }
        QrExchangeScreen(
            tab = tab,
            onTab = { qrTab = it },
            liveQr = liveQr,
            myShareCode = myShareCode,
            yourTurnFor = yourTurnName,
            scanBack = scanBack,
            onScanned = onScannedCode,
            onClose = { closeQr() },
            onDone = {
                val chat = yourTurnChat
                val contact = yourTurnContact
                closeQr()
                if (chat != null && contact != null) onContactAdded(chat, contact)
            },
        )
        return
    }

    AddContactContent(
        shareCodeInput = shareCodeInput,
        state = state,
        myShareCode = myShareCode,
        contacts = contacts,
        onBack = onBack,
        onShareCodeChange = viewModel::updateShareCode,
        onSubmit = viewModel::submitShareCode,
        onScanQr = { qrTab = QrTab.SCAN },
        showNameHint = !hasMyName,
        onRemoveContact = { viewModel.removeContact(it.userId) },
        onOpenChat = viewModel::openChat,
        onNewGroup = onNewGroup,
        query = query,
        onQueryChange = viewModel::setQuery,
    )
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun AddContactContent(
    shareCodeInput: String,
    state: AddContactState,
    myShareCode: String?,
    contacts: List<Contact>,
    onBack: () -> Unit,
    onShareCodeChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onScanQr: () -> Unit,
    showNameHint: Boolean = false,
    onRemoveContact: (Contact) -> Unit = {},
    /** Opens the chat with someone already added. */
    onOpenChat: (Contact) -> Unit = {},
    /** Null: no "New group" row (design previews that leave it out). */
    onNewGroup: (() -> Unit)? = null,
    /** Filters the contacts; while it holds text only the matches show. */
    query: String = "",
    onQueryChange: (String) -> Unit = {},
) {
    // Only while the field is there to clear it (removing the last contact takes it away).
    val searching = contacts.isNotEmpty() && query.isNotBlank()
    val shownContacts = remember(contacts, query) {
        val q = query.trim()
        if (q.isEmpty()) contacts else contacts.filter { it.displayName.contains(q, ignoreCase = true) }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    var removing by remember { mutableStateOf<Contact?>(null) }
    val nfcContext = LocalContext.current
    val nfcAdapter = remember { android.nfc.NfcAdapter.getDefaultAdapter(nfcContext) }
    var nfcOn by remember { mutableStateOf(nfcAdapter?.isEnabled == true) }
    // NFC may have been turned on in Settings meanwhile.
    val nfcLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(nfcLifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) nfcOn = nfcAdapter?.isEnabled == true
        }
        nfcLifecycle.lifecycle.addObserver(observer)
        onDispose { nfcLifecycle.lifecycle.removeObserver(observer) }
    }
    var tapping by rememberSaveable { mutableStateOf(false) }
    // A tap that ended in an error: close the dialog, so the error under it shows.
    LaunchedEffect(state) { if (state is AddContactState.Error) tapping = false }
    // A share code arriving (from an invite link) opens the field with it, once; the user can
    // still close it afterwards.
    var entering by rememberSaveable { mutableStateOf(false) }
    val hasCode = shareCodeInput.isNotBlank()
    // Only when a code arrives, not again for one already there when the screen is recreated
    // (a rotation), which would reopen a field the user closed.
    var hadCode by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(hasCode) {
        if (hasCode && !hadCode) entering = true
        hadCode = hasCode
    }
    val canSubmit = shareCodeInput.isNotBlank() && state !is AddContactState.Loading
    // The list ends at the keyboard's top, and of what is in it only the focused field is kept
    // above the keyboard by itself: the Add contact button under the share code field stayed
    // behind the keyboard, out of sight (the keyboard's own key was the only way to go on).
    // So the field is asked into view together with what stands under it (KeepAboveKeyboard),
    // where both fit above the keyboard; where they don't (a phone on its side), the field alone.
    val codeEntry = remember { BringIntoViewRequester() }
    val codeField = remember { BringIntoViewRequester() }
    var codeFieldFocused by remember { mutableStateOf(false) }
    var codeEntrySize by remember { mutableStateOf(IntSize.Zero) }
    var listHeight by remember { mutableIntStateOf(0) }
    // Gives the bar its solid colour once content scrolls under it.
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val layoutDirection = LocalLayoutDirection.current

    ScreenBackground(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
            containerColor = Color.Transparent,
            snackbarHost = { AppSnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                        }
                    },
                    title = { Text(stringResource(R.string.contacts_new_chat_title)) },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        scrolledContainerColor = MaterialTheme.colorScheme.background,
                    ),
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            val listTop = with(LocalDensity.current) { (padding.calculateTopPadding() + 8.dp).roundToPx() }
            // A little room between what is asked into view and the keyboard.
            val room = with(LocalDensity.current) { 12.dp.roundToPx() }
            KeepAboveKeyboard(
                active = entering && codeFieldFocused,
                // An error under the button, or another one in its place.
                again = state as? AddContactState.Error,
                listHeight = { listHeight },
                target = {
                    val size = codeEntrySize
                    if (wholeEntryFits(size.height + room, listHeight, listTop)) {
                        codeEntry to Rect(0f, 0f, size.width.toFloat(), (size.height + room).toFloat())
                    } else {
                        codeField to null
                    }
                },
            )
            LazyColumn(
                // Edge to edge, the window no longer shrinks for the keyboard: end the list at
                // its top so the focused share code field scrolls above it. (The Scaffold's
                // padding is only content padding here, so it mustn't be consumed first: that
                // left the list 48 dp, the navigation bar, behind the keyboard.)
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    // What is left above the keyboard, for KeepAboveKeyboard.
                    .onSizeChanged { listHeight = it.height },
                contentPadding = PaddingValues(
                    start = padding.calculateStartPadding(layoutDirection) + 16.dp,
                    end = padding.calculateEndPadding(layoutDirection) + 16.dp,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
            ) {
                // Search first, once there's someone to find. The item is always there: the
                // contacts load just after the screen opens, and an item added above the first
                // one shown then would open scrolled past it, the field under the top bar.
                item(key = "search") {
                    if (contacts.isNotEmpty()) {
                        ContactSearchField(query, onQueryChange = onQueryChange)
                    }
                }
                // A group is the other way to start a chat: one entry point for both.
                if (onNewGroup != null && !searching) {
                    item(key = "new_group") {
                        NewGroupRow(onClick = onNewGroup, modifier = Modifier.padding(top = 12.dp))
                    }
                }
                // How to add someone: the two in-person ways first, since only they verify.
                if (!searching) item(key = "ways") {
                    SectionLabel(stringResource(R.string.contacts_add_someone), Modifier.padding(start = 4.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val busy = state is AddContactState.Loading
                        if (nfcAdapter != null) {
                            WayRow(
                                icon = Icons.Rounded.Nfc,
                                title = stringResource(R.string.contacts_way_tap_title),
                                subtitle = if (nfcOn) {
                                    stringResource(R.string.contacts_way_tap_subtitle)
                                } else {
                                    stringResource(R.string.contacts_way_tap_nfc_off)
                                },
                                verifies = true,
                                position = RowPosition.FIRST,
                                enabled = !busy,
                                onClick = {
                                    if (nfcOn) {
                                        tapping = true
                                    } else {
                                        runCatching {
                                            nfcContext.startActivity(android.content.Intent(android.provider.Settings.ACTION_NFC_SETTINGS))
                                        }
                                    }
                                },
                            )
                        }
                        WayRow(
                            icon = Icons.Rounded.QrCodeScanner,
                            title = stringResource(R.string.contacts_way_qr_title),
                            subtitle = stringResource(R.string.contacts_way_qr_subtitle),
                            verifies = true,
                            position = if (nfcAdapter != null) RowPosition.MIDDLE else RowPosition.FIRST,
                            enabled = !busy,
                            onClick = onScanQr,
                        )
                        WayRow(
                            icon = Icons.Rounded.Keyboard,
                            title = stringResource(R.string.contacts_way_code_title),
                            subtitle = stringResource(R.string.contacts_way_code_subtitle),
                            position = RowPosition.LAST,
                            enabled = !busy,
                            onClick = { entering = !entering },
                        )
                    }
                    if (entering) Spacer(Modifier.height(12.dp))
                    // The field with what stands under it, as one piece to keep above the
                    // keyboard (codeEntry). It begins with the field: where all of it doesn't
                    // fit (a phone on its side), its top is what stays in view.
                    Column(
                        Modifier
                            .bringIntoViewRequester(codeEntry)
                            .onSizeChanged { codeEntrySize = it },
                    ) {
                        if (entering) {
                            ShareCodeField(
                                value = shareCodeInput,
                                onValueChange = onShareCodeChange,
                                errorMessage = (state as? AddContactState.Error)?.message?.asString(),
                                onSubmit = { if (canSubmit) onSubmit() },
                                modifier = Modifier
                                    .bringIntoViewRequester(codeField)
                                    .onFocusChanged { codeFieldFocused = it.hasFocus },
                            )
                            // Closed while it had the keyboard: no word comes that the focus is gone.
                            DisposableEffect(Unit) { onDispose { codeFieldFocused = false } }
                            Spacer(Modifier.height(12.dp))
                            PrimaryButton(
                                text = stringResource(R.string.contacts_add_contact),
                                icon = Icons.Rounded.PersonAdd,
                                onClick = onSubmit,
                                enabled = shareCodeInput.isNotBlank(),
                                loading = state is AddContactState.Loading,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (state is AddContactState.Error) {
                            Row(
                                modifier = Modifier.padding(start = 8.dp, top = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = state.message.asString(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                // People already added: tap to open the chat.
                if (searching && shownContacts.isEmpty()) {
                    item(key = "no_match") {
                        Text(
                            stringResource(R.string.contacts_no_match, query.trim()),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 20.dp),
                        )
                    }
                }
                if (shownContacts.isNotEmpty()) {
                    item(key = "contacts_header") {
                        SectionLabel(
                            stringResource(R.string.contacts_your_contacts),
                            Modifier.padding(start = 4.dp, top = if (searching) 4.dp else 16.dp),
                            trailing = {
                                Text(
                                    shownContacts.size.toString(),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                        )
                    }
                    // Namespaced: user ids come from the relay, and one equal to a fixed
                    // key above would crash the list (duplicate key) on every open.
                    itemsIndexed(shownContacts, key = { _, contact -> "contact:${contact.userId}" }) { index, contact ->
                        ContactRow(
                            contact,
                            first = index == 0,
                            last = index == shownContacts.lastIndex,
                            onOpen = { onOpenChat(contact) },
                            onRemove = { removing = contact },
                        )
                    }
                }

                if (!searching) item(key = "my_code") {
                    Spacer(Modifier.height(16.dp))
                    MyShareCodeCard(myShareCode, snackbarHostState, showNameHint)
                }
            }
        }
    }

    if (tapping) {
        TapPhonesDialog(adding = state is AddContactState.Loading, onDismiss = { tapping = false })
    }


    removing?.let { contact ->
        RemoveContactDialog(
            name = contact.displayName,
            onConfirm = {
                removing = null
                onRemoveContact(contact)
            },
            onDismiss = { removing = null },
        )
    }
}

@Composable
private fun MyShareCodeCard(
    myShareCode: String?,
    snackbarHostState: SnackbarHostState,
    showNameHint: Boolean,
) {
    AppCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Rounded.QrCode2,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.contacts_your_share_code),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = myShareCode ?: stringResource(R.string.contacts_loading),
            style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.contacts_share_code_explainer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (showNameHint) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.contacts_set_name_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (myShareCode != null) {
            Spacer(Modifier.height(16.dp))
            ShareCodeActions(shareCode = myShareCode, snackbarHostState = snackbarHostState)
        }
    }
}

/** The user's own share code as a large QR, for someone to scan with "Scan QR code". */
@Composable
internal fun ShareCodeQrDialog(shareCode: String, onDismiss: () -> Unit, qrContent: String? = shareCode) {
    val activity = LocalActivity.current
    // Full brightness makes the code easier to read from another phone's camera.
    DisposableEffect(activity) {
        val window = activity?.window
        val previous = window?.attributes?.screenBrightness
        window?.attributes = window?.attributes?.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
        }
        onDispose {
            if (window != null && previous != null) {
                window.attributes = window.attributes.apply { screenBrightness = previous }
            }
        }
    }
    Dialog(onDismissRequest = onDismiss) {
        AppCard(
            modifier = Modifier.fillMaxWidth(),
            fill = MaterialTheme.colorScheme.surface,
            contentPadding = PaddingValues(24.dp),
        ) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                // A Dialog gives its content no text colour of its own: say it, or dark mode shows dark on dark.
                Text(stringResource(R.string.contacts_your_qr_code), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(20.dp))
                if (qrContent != null) {
                    QrCodeImage(content = qrContent, size = 240.dp)
                } else {
                    Box(Modifier.size(240.dp), contentAlignment = Alignment.Center) {
                        androidx.compose.material3.CircularProgressIndicator(strokeWidth = 3.dp)
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = shareCode,
                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.contacts_qr_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(20.dp))
                SoftButton(text = stringResource(R.string.common_done), onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * Asks [target] into view (all of it, or the part given) each time the keyboard comes up for
 * the share code field ([active]: the field has the focus), and again when [again] changes
 * (an error appearing under the button, or another one in its place).
 *
 * It follows the keyboard while it rises: asked again whenever the keyboard's height or the
 * list's ([listHeight], which changes once the list has been laid out for the keyboard's)
 * changes, a frame later. Asked before that, the list would still have its old size and find
 * nothing to scroll. Once neither has changed for [KEYBOARD_SETTLE_MS] it lets go until the
 * keyboard has gone and comes up again: when the keyboard changes height meanwhile (another
 * panel of it), the list must stay where the user has scrolled it.
 *
 * The heights are read in a flow here, not in the screen's composition, which would run again
 * for every frame of the keyboard's movement.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
private fun KeepAboveKeyboard(
    active: Boolean,
    again: Any?,
    listHeight: () -> Int,
    target: () -> Pair<BringIntoViewRequester, Rect?>,
) {
    val keyboard = WindowInsets.ime
    val density = LocalDensity.current
    val currentTarget by rememberUpdatedState(target)
    val currentListHeight by rememberUpdatedState(listHeight)
    LaunchedEffect(active, again, density) {
        if (!active) return@LaunchedEffect
        val keyboardHeight = snapshotFlow { keyboard.getBottom(density) }
        val heights = snapshotFlow { keyboard.getBottom(density) to currentListHeight() }
        while (true) {
            keyboardHeight.first { it > 0 }
            heights.transformLatest { (height, _) ->
                if (height > 0) {
                    withFrameNanos { }
                    val (requester, part) = currentTarget()
                    requester.bringIntoView(part)
                    delay(KEYBOARD_SETTLE_MS)
                }
                emit(Unit) // settled, or the keyboard is gone
            }.first()
            keyboardHeight.first { it == 0 }
        }
    }
}

/**
 * Whether the share code field with the button under it ([entryHeight]) fits into what the list
 * shows above the keyboard: its height [listHeight] less [listTop], which lies under the top bar.
 * Asked into view when it doesn't fit, the piece would be shown from its end, the button, and
 * the field being typed into would leave the screen; then the field alone is asked for.
 */
internal fun wholeEntryFits(entryHeight: Int, listHeight: Int, listTop: Int): Boolean =
    entryHeight > 0 && entryHeight <= listHeight - listTop

/** How long the keyboard's and the list's heights must stand still for the keyboard to count as up. */
private const val KEYBOARD_SETTLE_MS = 300L

@Composable
private fun ShareCodeField(
    value: String,
    onValueChange: (String) -> Unit,
    errorMessage: String?,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    AppTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = stringResource(R.string.contacts_paste_share_code),
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = codeKeyboardOptions(KeyboardType.Ascii, ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onSubmit() }),
        errorMessage = errorMessage,
        shape = RoundedCornerShape(22.dp),
        minHeight = 56.dp,
        contentPadding = PaddingValues(start = 20.dp, end = 8.dp, top = 16.dp, bottom = 16.dp),
        trailing = {
            IconButton(
                onClick = { clipboard.getText()?.text?.trim()?.let { onValueChange(it) } },
                modifier = Modifier.padding(end = 4.dp),
            ) {
                Icon(Icons.Rounded.ContentPaste, contentDescription = stringResource(R.string.contacts_paste), tint = MaterialTheme.colorScheme.primary)
            }
        },
    )
}

@Composable
private fun ContactRow(contact: Contact, first: Boolean, last: Boolean, onOpen: () -> Unit = {}, onRemove: () -> Unit) {
    val sotto = SottoTheme.colors
    val radius = 24.dp // TilesShape.group's corners
    val small = 6.dp
    val shape = RoundedCornerShape(
        topStart = if (first) radius else small,
        topEnd = if (first) radius else small,
        bottomStart = if (last) radius else small,
        bottomEnd = if (last) radius else small,
    )
    AppCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = if (last) 0.dp else 2.dp),
        shape = shape,
        fill = sotto.card,
        onClick = onOpen,
        // The ⋮ button is 48 dp tall: less padding keeps the row its old height.
        contentPadding = PaddingValues(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(name = contact.displayName, seed = contact.userId, size = 40.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = contact.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val trust = contact.trust
                val label = com.sotto.app.ui.components.trustLabel(trust)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    com.sotto.app.ui.components.TrustIcon(trust, size = 13.dp, said = null)
                    Spacer(Modifier.width(5.dp))
                    Text(label, style = MaterialTheme.typography.labelSmall, color = com.sotto.app.ui.components.trustColor(trust), maxLines = 1)
                }
            }
            Box {
                var menu by remember { mutableStateOf(false) }
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.contacts_options_for, contact.displayName))
                }
                DropdownMenu(
                    expanded = menu,
                    onDismissRequest = { menu = false },
                    shape = RoundedCornerShape(16.dp),
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.contacts_remove_contact)) },
                        leadingIcon = {
                            Icon(Icons.Rounded.PersonRemove, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        },
                        onClick = {
                            menu = false
                            onRemove()
                        },
                    )
                }
            }
        }
    }
}

/** Filters the contact list by name. */
@Composable
private fun ContactSearchField(query: String, onQueryChange: (String) -> Unit) {
    AppTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = stringResource(R.string.contacts_search_hint),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        minHeight = 48.dp,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        trailing = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.common_clear))
                }
            } else {
                Icon(
                    Icons.Rounded.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 16.dp),
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** "New group": a disc with the group mark, its own card above the ways to add someone. */
@Composable
private fun NewGroupRow(onClick: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(
        modifier = modifier.fillMaxWidth(),
        shape = com.sotto.app.ui.theme.TilesShape.group,
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            com.sotto.app.ui.components.IconCircle(Icons.Rounded.Groups, SottoTheme.colors)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.group_new), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(R.string.contacts_new_group_subtitle, com.sotto.app.ui.groups.MAX_PICKS),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private enum class RowPosition { FIRST, MIDDLE, LAST }

/** One way to add someone: an icon, what it is, and whether it verifies them in person. */
@Composable
private fun WayRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    position: RowPosition,
    onClick: () -> Unit,
    verifies: Boolean = false,
    enabled: Boolean = true,
) {
    val radius = 24.dp // TilesShape.group's corners
    val small = 6.dp
    val top = if (position == RowPosition.FIRST) radius else small
    val bottom = if (position == RowPosition.LAST) radius else small
    AppCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
        onClick = if (enabled) onClick else null,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            com.sotto.app.ui.components.IconCircle(icon, SottoTheme.colors)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (verifies) {
                Spacer(Modifier.width(8.dp))
                Icon(
                    Icons.Rounded.VerifiedUser,
                    contentDescription = stringResource(R.string.contacts_verifies_in_person),
                    tint = SottoTheme.colors.success,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** "Tap phones": what to do, while this screen answers and reads taps (InPersonNfcEffect). */
@Composable
private fun TapPhonesDialog(adding: Boolean, onDismiss: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Nfc, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        title = { Text(stringResource(if (adding) R.string.contacts_adding else R.string.contacts_hold_phones_together)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.contacts_tap_dialog_body),
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(20.dp))
                androidx.compose.material3.CircularProgressIndicator(strokeWidth = 3.dp, modifier = Modifier.size(32.dp))
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

