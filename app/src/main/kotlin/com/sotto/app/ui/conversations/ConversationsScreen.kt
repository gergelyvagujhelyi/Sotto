package com.sotto.app.ui.conversations

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.sotto.app.R
import com.sotto.app.domain.model.Conversation
import com.sotto.app.domain.model.Group
import com.sotto.app.ui.components.ScreenBackground
import com.sotto.app.ui.components.CollapsingTitleTopBar
import com.sotto.app.ui.components.ConversationItem
import com.sotto.app.ui.components.EmptyState
import com.sotto.app.ui.components.BackgroundActivity
import com.sotto.app.connection.NotificationsOff
import com.sotto.app.connection.notificationsCard
import com.sotto.app.ui.components.Notifications
import com.sotto.app.ui.components.AppCard
import com.sotto.app.ui.components.TopBarIconButton
import com.sotto.app.ui.components.Avatar
import com.sotto.app.ui.components.AppFab
import com.sotto.app.ui.components.MessageRequestActions
import com.sotto.app.ui.components.SectionLabel
import com.sotto.app.ui.components.TagChip
import com.sotto.app.ui.components.listTimestamp
import com.sotto.app.ui.components.rememberDateFormats
import com.sotto.app.ui.components.rememberToday

@Composable
fun ConversationsScreen(
    onConversationClick: (conversationId: String, contactId: String) -> Unit,
    onAddContact: () -> Unit,
    onSettings: () -> Unit,
    onGroupClick: (groupId: String) -> Unit = {},
    onInvitationClick: (groupId: String) -> Unit = {},
    viewModel: ConversationsViewModel = hiltViewModel(),
) {
    val conversations by viewModel.conversations.collectAsState()
    val messageRequests by viewModel.messageRequests.collectAsState()
    val trust by viewModel.trust.collectAsState()
    val groups by viewModel.groups.collectAsState()
    val invitations by viewModel.groupInvitations.collectAsState()
    val keysMisused by viewModel.keysMisused.collectAsState()
    val pollLifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(pollLifecycleOwner) {
        pollLifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.pollWhileVisible()
        }
    }
    // Offered while Android restricts Sotto (see backgroundOffer); re-checked on coming back
    // from Android's dialog, or to the app after a while.
    val context = LocalContext.current
    val offerState by viewModel.backgroundOfferState.collectAsState()
    var restricted by remember { mutableStateOf(BackgroundActivity.isRestricted(context)) }
    var notificationsOff by remember { mutableStateOf(Notifications.off(context)) }
    var now by remember { androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis()) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        restricted = BackgroundActivity.isRestricted(context)
        notificationsOff = Notifications.off(context)
        now = System.currentTimeMillis()
        onPauseOrDispose { }
    }
    // Also when the "Not now" is read only after the screen showed.
    LaunchedEffect(notificationsOff, offerState.notificationsDismissed) {
        viewModel.notificationsSeen(notificationsOff)
    }

    ConversationsContent(
        conversations = conversations,
        messageRequests = messageRequests,
        onConversationClick = onConversationClick,
        onAddContact = onAddContact,
        onSettings = onSettings,
        onAcceptRequest = viewModel::acceptMessageRequest,
        onRejectRequest = viewModel::rejectMessageRequest,
        onBlockRequest = { request -> viewModel.blockRequest(request.contactId, request.contactDisplayName) },
        trust = trust,
        groups = groups,
        groupInvitations = invitations,
        onGroupClick = onGroupClick,
        onInvitationClick = onInvitationClick,
        onAcceptInvitation = viewModel::acceptInvitation,
        onRejectInvitation = viewModel::rejectInvitation,
        backgroundOffer = if (offerState.known) com.sotto.app.connection.backgroundOffer(restricted, offerState, now) else null,
        onAllowBackground = { BackgroundActivity.requestUnrestricted(context) },
        onDismissBackgroundOffer = viewModel::dismissBackgroundOffer,
        notificationsOff = notificationsCard(notificationsOff, offerState),
        onTurnOnNotifications = { Notifications.openSettings(context, it) },
        onDismissNotificationsOff = viewModel::dismissNotificationsOff,
        keysMisused = keysMisused,
        onDismissKeysMisused = viewModel::dismissKeysMisused,
    )
}

/** A row of the chat list: a one-to-one chat or a group. */
private sealed interface ChatListEntry {
    val key: String
    val time: kotlin.time.Instant?

    data class Direct(val conversation: Conversation) : ChatListEntry {
        override val key get() = "c:${conversation.id}"
        override val time get() = conversation.lastMessageTimestamp
    }

    data class InGroup(val group: Group) : ChatListEntry {
        override val key get() = "g:${group.id}"
        override val time get() = group.sortTime
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationsContent(
    conversations: List<Conversation>,
    messageRequests: List<Conversation>,
    onConversationClick: (conversationId: String, contactId: String) -> Unit,
    onAddContact: () -> Unit,
    onSettings: () -> Unit,
    onAcceptRequest: (conversationId: String) -> Unit,
    onRejectRequest: (conversationId: String) -> Unit,
    onBlockRequest: (request: Conversation) -> Unit,
    /** Each contact's verification, by user id; a chat whose contact isn't listed shows the lock. */
    trust: Map<String, com.sotto.app.domain.model.ContactTrust> = emptyMap(),
    groups: List<Group> = emptyList(),
    groupInvitations: List<Group> = emptyList(),
    onGroupClick: (groupId: String) -> Unit = {},
    onInvitationClick: (groupId: String) -> Unit = {},
    onAcceptInvitation: (groupId: String) -> Unit = {},
    onRejectInvitation: (groupId: String) -> Unit = {},
    /** Android may hold Sotto back in the background: offer to let it run there (null: no card). */
    backgroundOffer: com.sotto.app.connection.BackgroundOffer? = null,
    onAllowBackground: () -> Unit = {},
    onDismissBackgroundOffer: () -> Unit = {},
    /** Android shows none of Sotto's notifications: say so. The background offer waits till that's settled. */
    notificationsOff: NotificationsOff? = null,
    onTurnOnNotifications: (NotificationsOff) -> Unit = {},
    onDismissNotificationsOff: (NotificationsOff) -> Unit = {},
    /** Someone else may have the user's keys: say so, above everything else. */
    keysMisused: Boolean = false,
    onDismissKeysMisused: () -> Unit = {},
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val listState = rememberLazyListState()
    // The list keeps its first row in place when one comes in above it: the warning, or the card about notifications, would be out of sight.
    // Only from the very top (or right below the warning): a list scrolled further stays where it is.
    LaunchedEffect(keysMisused, notificationsOff) {
        if ((keysMisused || notificationsOff != null) && listState.firstVisibleItemIndex <= 1 && listState.firstVisibleItemScrollOffset == 0) listState.scrollToItem(0)
    }
    val fabExpanded by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
    val isEmpty = conversations.isEmpty() && messageRequests.isEmpty() && groups.isEmpty() && groupInvitations.isEmpty()
    // Chats and groups in one list, newest first.
    val entries = remember(conversations, groups) {
        (conversations.map { ChatListEntry.Direct(it) } + groups.map { ChatListEntry.InGroup(it) })
            .sortedByDescending { it.time?.toEpochMilliseconds() ?: 0L }
    }
    val today = rememberToday()
    val dates = rememberDateFormats()

    ScreenBackground(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
            containerColor = Color.Transparent,
            topBar = {
                CollapsingTitleTopBar(
                    title = stringResource(R.string.conversations_title),
                    scrollBehavior = scrollBehavior,
                    actions = {
                        TopBarIconButton(Icons.Rounded.Settings, contentDescription = stringResource(R.string.common_settings), onClick = onSettings)
                        Spacer(Modifier.width(8.dp))
                    },
                )
            },
            floatingActionButton = {
                // Always shown: it is the only way to start a chat or a group and to add a
                // contact, and the empty state may be scrolled or squeezed (landscape, split screen).
                AppFab(
                    text = stringResource(R.string.conversations_new_chat),
                    icon = Icons.Rounded.Edit,
                    expanded = fabExpanded,
                    onClick = onAddContact,
                )
            },
        ) { padding ->
            if (isEmpty) {
                Column(Modifier.padding(padding)) {
                    if (keysMisused) {
                        KeysMisusedCard(onSettings, onDismissKeysMisused, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                    }
                    if (notificationsOff != null) {
                        NotificationsOffCard(
                            notificationsOff, onTurnOnNotifications, onDismissNotificationsOff,
                            Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    } else if (backgroundOffer != null) {
                        BackgroundOfferCard(
                            offer = backgroundOffer,
                            onAllow = onAllowBackground,
                            onDismiss = onDismissBackgroundOffer,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                    EmptyState(
                        icon = Icons.AutoMirrored.Rounded.Chat,
                        title = stringResource(R.string.conversations_empty_title),
                        subtitle = stringResource(R.string.conversations_empty_body),
                    )
                }
            } else {
                val layoutDirection = LocalLayoutDirection.current
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = padding.calculateStartPadding(layoutDirection),
                        top = padding.calculateTopPadding(),
                        end = padding.calculateEndPadding(layoutDirection),
                        bottom = padding.calculateBottomPadding() + 96.dp,
                    ),
                ) {
                    // Keys are namespaced: conversation ids come from the relay, so a raw
                    // id must never be able to equal another row's key (duplicate keys
                    // crash the list).
                    if (keysMisused) {
                        item(key = "h:keys") {
                            KeysMisusedCard(
                                onSettings, onDismissKeysMisused,
                                Modifier.animateItem().padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    }
                    if (notificationsOff != null) {
                        item(key = "h:notifications") {
                            NotificationsOffCard(
                                notificationsOff, onTurnOnNotifications, onDismissNotificationsOff,
                                Modifier.animateItem().padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    } else if (backgroundOffer != null) {
                        item(key = "h:background") {
                            BackgroundOfferCard(
                                offer = backgroundOffer,
                                onAllow = onAllowBackground,
                                onDismiss = onDismissBackgroundOffer,
                                modifier = Modifier
                                    .animateItem()
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    }
                    if (groupInvitations.isNotEmpty()) {
                        item(key = "h:invitations") {
                            SectionLabel(
                                stringResource(R.string.group_invitations),
                                modifier = Modifier.animateItem(),
                                trailing = { TagChip(groupInvitations.size.toString(), highlighted = true) },
                            )
                        }
                        items(groupInvitations, key = { "i:${it.id}" }) { invitation ->
                            GroupInvitationCard(
                                group = invitation,
                                onOpen = { onInvitationClick(invitation.id) },
                                onAccept = { onAcceptInvitation(invitation.id) },
                                onReject = { onRejectInvitation(invitation.id) },
                                modifier = Modifier
                                    .animateItem()
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                        if (entries.isNotEmpty() && messageRequests.isEmpty()) {
                            item(key = "h:chats-after-invitations") {
                                SectionLabel(stringResource(R.string.conversations_chats), modifier = Modifier.animateItem())
                            }
                        }
                    }
                    if (messageRequests.isNotEmpty()) {
                        item(key = "h:requests") {
                            SectionLabel(
                                stringResource(R.string.conversations_requests),
                                modifier = Modifier.animateItem(),
                                trailing = { TagChip(messageRequests.size.toString(), highlighted = true) },
                            )
                        }
                        items(messageRequests, key = { "r:${it.id}" }) { request ->
                            MessageRequestCard(
                                displayName = request.contactDisplayName,
                                avatarSeed = request.contactId,
                                lastMessage = request.lastMessagePreview,
                                timestamp = request.lastMessageTimestamp?.let { listTimestamp(it, today, dates) },
                                onAccept = { onAcceptRequest(request.id) },
                                onReject = { onRejectRequest(request.id) },
                                onBlock = { onBlockRequest(request) },
                                modifier = Modifier
                                    .animateItem()
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                        if (entries.isNotEmpty()) {
                            item(key = "h:chats") {
                                SectionLabel(stringResource(R.string.conversations_chats), modifier = Modifier.animateItem())
                            }
                        }
                    }
                    items(entries, key = { it.key }) { entry ->
                        when (entry) {
                            is ChatListEntry.Direct -> {
                                val conversation = entry.conversation
                                ConversationItem(
                                    displayName = conversation.contactDisplayName,
                                    avatarSeed = conversation.contactId,
                                    lastMessage = conversation.lastMessagePreview,
                                    timestamp = conversation.lastMessageTimestamp?.let { listTimestamp(it, today, dates) },
                                    unreadCount = conversation.unreadCount,
                                    trust = trust[conversation.contactId],
                                    onClick = {
                                        onConversationClick(conversation.id, conversation.contactId)
                                    },
                                    modifier = Modifier
                                        .animateItem()
                                        .padding(vertical = 1.dp),
                                )
                            }
                            is ChatListEntry.InGroup -> {
                                val group = entry.group
                                ConversationItem(
                                    displayName = group.title,
                                    avatarSeed = group.id,
                                    lastMessage = group.lastMessagePreview ?: groupStatusLine(group),
                                    timestamp = group.lastMessageTimestamp?.let { listTimestamp(it, today, dates) },
                                    unreadCount = group.unreadCount,
                                    groupMembers = group.memberCount,
                                    onClick = { onGroupClick(group.id) },
                                    modifier = Modifier
                                        .animateItem()
                                        .padding(vertical = 1.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** What a group without messages says in the list. */
@Composable
private fun groupStatusLine(group: Group): String = when (group.status) {
    com.sotto.app.domain.model.GroupStatus.JOINING -> stringResource(R.string.group_status_joining)
    com.sotto.app.domain.model.GroupStatus.LEFT -> stringResource(R.string.group_status_left)
    com.sotto.app.domain.model.GroupStatus.REMOVED -> stringResource(R.string.group_status_removed)
    com.sotto.app.domain.model.GroupStatus.ENDED -> stringResource(R.string.group_status_ended)
    else -> stringResource(R.string.group_status_new)
}

/** The relay held prekeys this phone didn't make (PrekeyManager): new keys, in Settings, shut the other one out. */
@Composable
private fun KeysMisusedCard(onSettings: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth()) {
        Text(stringResource(R.string.conversations_keys_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.conversations_keys_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
            com.sotto.app.ui.components.SoftButton(
                text = stringResource(R.string.conversations_keys_dismiss),
                onClick = onDismiss,
                compact = true,
                modifier = Modifier.weight(1f),
            )
            com.sotto.app.ui.components.PrimaryButton(
                text = stringResource(R.string.common_settings),
                onClick = onSettings,
                compact = true,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Android (or the phone maker's battery saver) may hold Sotto back in the background, so
 * messages and calls wait until it's opened: offer to let it run there (Android's own dialog).
 * [offer] Late says how late a message was noticed to arrive.
 */
@Composable
private fun BackgroundOfferCard(
    offer: com.sotto.app.connection.BackgroundOffer,
    onAllow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val late = offer as? com.sotto.app.connection.BackgroundOffer.Late
    OfferCard(
        icon = Icons.Rounded.BatteryAlert,
        title = when {
            late == null -> stringResource(R.string.conversations_background_title)
            late.minutes >= 120 -> androidx.compose.ui.res.pluralStringResource(R.plurals.conversations_background_late_hours, late.minutes / 60, late.minutes / 60)
            else -> androidx.compose.ui.res.pluralStringResource(R.plurals.conversations_background_late_minutes, late.minutes, late.minutes)
        },
        body = stringResource(if (late == null) R.string.conversations_background_body else R.string.conversations_background_late_body),
        allow = stringResource(R.string.conversations_background_allow),
        onAllow = onAllow,
        onDismiss = onDismiss,
        modifier = modifier,
    )
}

/** Android shows none of Sotto's notifications, or none of one kind: messages come without a sign, and a call rings with nothing to answer it with. */
@Composable
private fun NotificationsOffCard(
    off: NotificationsOff,
    onTurnOn: (NotificationsOff) -> Unit,
    onDismiss: (NotificationsOff) -> Unit,
    modifier: Modifier = Modifier,
) {
    OfferCard(
        icon = Icons.Rounded.NotificationsOff,
        title = stringResource(notificationsOffTitle(off)),
        body = stringResource(
            when (off) {
                NotificationsOff.ALL -> R.string.conversations_notifications_body
                NotificationsOff.CALLS -> R.string.conversations_notifications_calls_body
                NotificationsOff.MESSAGES -> R.string.conversations_notifications_messages_body
            },
        ),
        allow = stringResource(R.string.conversations_notifications_turn_on),
        onAllow = { onTurnOn(off) },
        onDismiss = { onDismiss(off) },
        modifier = modifier,
    )
}

internal fun notificationsOffTitle(off: NotificationsOff): Int = when (off) {
    NotificationsOff.ALL -> R.string.conversations_notifications_title
    NotificationsOff.CALLS -> R.string.conversations_notifications_calls_title
    NotificationsOff.MESSAGES -> R.string.conversations_notifications_messages_title
}

/** Something Android doesn't allow Sotto, and the way to allow it. */
@Composable
private fun OfferCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    allow: String,
    onAllow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 2.dp).size(24.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
            com.sotto.app.ui.components.SoftButton(
                text = stringResource(R.string.conversations_background_later),
                onClick = onDismiss,
                compact = true,
                modifier = Modifier.weight(1f),
            )
            com.sotto.app.ui.components.PrimaryButton(text = allow, onClick = onAllow, compact = true, modifier = Modifier.weight(1f))
        }
    }
}

/** An open invitation: who from, how many in it, accept or decline (or open it to see who's in). */
@Composable
private fun GroupInvitationCard(
    group: Group,
    onOpen: () -> Unit,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.clickable(onClickLabel = stringResource(R.string.group_invitation_open), onClick = onOpen),
        ) {
            Avatar(name = group.title, seed = group.id, size = 44.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.group_invitation_from, group.invitedByName ?: stringResource(R.string.chat_them)) +
                        " · " + androidx.compose.ui.res.pluralStringResource(R.plurals.group_member_count, group.memberCount, group.memberCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
            com.sotto.app.ui.components.SoftButton(
                text = stringResource(R.string.group_invitation_decline),
                onClick = onReject,
                compact = true,
                modifier = Modifier.weight(1f),
            )
            com.sotto.app.ui.components.PrimaryButton(
                text = stringResource(R.string.group_invitation_accept),
                onClick = onAccept,
                compact = true,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MessageRequestCard(
    displayName: String,
    avatarSeed: String,
    lastMessage: String?,
    timestamp: String?,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    onBlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(name = displayName, seed = avatarSeed, size = 44.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.conversations_request_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (timestamp != null) {
                Text(
                    text = timestamp,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (lastMessage != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = lastMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(14.dp))
        MessageRequestActions(onAccept = onAccept, onReject = onReject, onBlock = onBlock)
    }
}
