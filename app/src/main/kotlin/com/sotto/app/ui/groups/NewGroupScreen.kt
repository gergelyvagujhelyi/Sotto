package com.sotto.app.ui.groups

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sotto.app.R
import com.sotto.app.domain.model.ContactTrust
import com.sotto.app.domain.model.trust
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.GroupRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.group.GroupRoster
import com.sotto.app.ui.components.ScreenBackground
import com.sotto.app.ui.components.AppTextField
import com.sotto.app.ui.components.EmptyState
import com.sotto.app.ui.components.Avatar
import com.sotto.app.ui.components.PrimaryButton
import com.sotto.app.ui.components.AppFab
import com.sotto.app.ui.components.SectionLabel
import com.sotto.app.ui.components.TrustIcon
import com.sotto.app.ui.components.trustLabel
import com.sotto.app.ui.components.listTile
import com.sotto.app.ui.text.UiText
import com.sotto.app.ui.text.asString
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Someone who can be added to a group: an accepted contact, not blocked. */
data class GroupCandidate(val userId: String, val name: String, val trust: ContactTrust)

/** How many people the user can pick for a new group: it holds [GroupRoster.MAX_MEMBERS], the user included. */
const val MAX_PICKS = GroupRoster.MAX_MEMBERS - 1

/** The two steps of a new group: who's in it, then its name. Adding members has only the first. */
private enum class GroupStep { PICK, NAME }

/**
 * Picks contacts for a new group (with a name), or, with a `groupId`, more members for one the
 * user runs. Only the user's own accepted contacts can be added: the admin vouches for each.
 */
@HiltViewModel
class NewGroupViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    identityRepository: IdentityRepository,
    conversationRepository: ConversationRepository,
    private val groups: GroupRepository,
) : ViewModel() {

    /** Adding to this group, or null for a new one. */
    val groupId: String? = savedStateHandle.get<String>("groupId")?.takeIf { it.isNotBlank() && it != "new" }

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** The list as it was when the group or invite started being made; null otherwise. */
    private val held = MutableStateFlow<List<GroupCandidate>?>(null)

    /**
     * Null until the contacts have loaded (so "no contacts" doesn't flash up first). [held]
     * while the group or invite is being made: the people being invited count as members from
     * the start, and would otherwise drop out of the list (and the Invite button with them)
     * before it's done. Kept here rather than in the flow, which starts over when the screen
     * stops watching it for a while (the user away in another app).
     */
    val candidates: StateFlow<List<GroupCandidate>?> = combine(
        identityRepository.getContacts(),
        conversationRepository.getConversations(),
        conversationRepository.getBlockedUsers(),
        if (groupId != null) groups.observeMembers(groupId) else kotlinx.coroutines.flow.flowOf(emptyList()),
    ) { contacts, conversations, blocked, members ->
        val accepted = conversations.filter { it.isApproved }.map { it.contactId }.toSet()
        val blockedIds = blocked.map { it.userId }.toSet()
        val inGroup = members.map { it.userId }.toSet()
        contacts.filter { it.userId in accepted && it.userId !in blockedIds && it.userId !in inGroup }
            .map { GroupCandidate(it.userId, it.displayName, it.trust) }
            .sortedBy { it.name.lowercase() }
    }.combine(held) { list, held -> held ?: list }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** [room] as it was when the invite started being made, like [held]; null otherwise. */
    private val heldRoom = MutableStateFlow<Int?>(null)

    /**
     * How many more people fit: [MAX_PICKS] for a new group; for one that exists, what its
     * roster leaves of [GroupRoster.MAX_MEMBERS] (the user and anyone who left are on it too,
     * as the invite counts them). Nothing fits until the members have loaded. Watched for as
     * long as the screen lives, not only while it's drawn: [toggle] reads it.
     */
    val room: StateFlow<Int> = (
        if (groupId != null) groups.observeMembers(groupId).map { (GroupRoster.MAX_MEMBERS - it.size).coerceIn(0, MAX_PICKS) }
        else kotlinx.coroutines.flow.flowOf(MAX_PICKS)
        ).combine(heldRoom) { room, held -> held ?: room }
        .stateIn(viewModelScope, SharingStarted.Eagerly, if (groupId != null) 0 else MAX_PICKS)

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    fun setQuery(value: String) {
        _query.value = value
    }

    // The name and the picks outlive the process (the step the screen is on does too): kept in
    // the saved state, so Android ending Sotto in the background doesn't empty the naming step.
    private val _title = MutableStateFlow(savedStateHandle.get<String>(KEY_TITLE).orEmpty())
    val title: StateFlow<String> = _title.asStateFlow()

    private val _selected = MutableStateFlow<Set<String>>(
        savedStateHandle.get<ArrayList<String>>(KEY_PICKED)?.toCollection(LinkedHashSet()) ?: emptySet(),
    )
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    private val _error = MutableStateFlow<UiText?>(null)
    val error: StateFlow<UiText?> = _error.asStateFlow()

    fun setTitle(value: String) {
        _title.value = value.take(GroupRoster.MAX_TITLE)
        savedStateHandle[KEY_TITLE] = _title.value
    }

    /**
     * The picks that can still be added, in the order they were picked: someone removed or
     * blocked since (or added to the group meanwhile) drops out, the way the screen drops them.
     */
    private fun stillPicked(): Set<String> {
        val ids = candidates.value.orEmpty().mapTo(HashSet()) { it.userId }
        return _selected.value.filterTo(LinkedHashSet()) { it in ids }
    }

    /** Picks or unpicks someone; the set keeps the order they were picked in (the strip shows it). */
    fun toggle(userId: String) {
        // The invite or group under way goes to who was picked when it started.
        if (_busy.value) return
        val now = stillPicked()
        _selected.value = if (userId in now) now - userId else if (now.size < room.value) now + userId else now
        savedStateHandle[KEY_PICKED] = ArrayList(_selected.value)
        // An error was about the picks before.
        _error.value = null
    }

    private companion object {
        const val KEY_TITLE = "newGroupTitle"
        const val KEY_PICKED = "newGroupPicked"
    }

    /** Creates the group (or invites to it); [onDone] gets its id. */
    fun create(onDone: (String) -> Unit) {
        if (_busy.value) return
        val picked = stillPicked().toList()
        // More than fit (see the screen's button) would only fail at the relay's member check.
        if (picked.isEmpty() || picked.size > room.value) return
        held.value = candidates.value
        heldRoom.value = room.value
        _busy.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                val id = if (groupId != null) {
                    groups.invite(groupId, picked)
                    groupId
                } else {
                    groups.createGroup(_title.value, picked)
                }
                onDone(id)
            } catch (e: Exception) {
                // Inviting to a group that exists isn't creating one.
                _error.value = UiText.res(if (groupId != null) R.string.group_error_change else R.string.group_error_create)
                // Back to the list as it is. (After it worked the screen is leaving: the list
                // stays held, so it doesn't change under the closing screen.)
                held.value = null
                heldRoom.value = null
            } finally {
                _busy.value = false
            }
        }
    }
}

@Composable
fun NewGroupScreen(
    onBack: () -> Unit,
    onCreated: (groupId: String) -> Unit,
    viewModel: NewGroupViewModel = hiltViewModel(),
) {
    val candidates by viewModel.candidates.collectAsState()
    val query by viewModel.query.collectAsState()
    val title by viewModel.title.collectAsState()
    val selected by viewModel.selected.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val error by viewModel.error.collectAsState()
    val room by viewModel.room.collectAsState()
    NewGroupContent(
        adding = viewModel.groupId != null,
        candidates = candidates,
        query = query,
        onQueryChange = viewModel::setQuery,
        selected = selected,
        onToggle = viewModel::toggle,
        title = title,
        onTitleChange = viewModel::setTitle,
        busy = busy,
        error = error?.asString(),
        onBack = onBack,
        onCreate = { viewModel.create(onCreated) },
        maxPicks = room,
    )
}

/**
 * A new group in two steps, like most messengers: pick people (search, a strip of who's
 * picked so far), then name it. Adding members to a group stops after the first step.
 * [startOnName] opens on the second step (design previews).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NewGroupContent(
    adding: Boolean,
    /** Null while loading. */
    candidates: List<GroupCandidate>?,
    query: String,
    onQueryChange: (String) -> Unit,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    title: String,
    onTitleChange: (String) -> Unit,
    busy: Boolean,
    error: String?,
    onBack: () -> Unit,
    onCreate: () -> Unit,
    /** How many can be picked: fewer when adding to a group that has members already. */
    maxPicks: Int = MAX_PICKS,
    startOnName: Boolean = false,
) {
    var step by rememberSaveable { mutableStateOf(if (startOnName && !adding) GroupStep.NAME else GroupStep.PICK) }
    BackHandler(enabled = step == GroupStep.NAME) { step = GroupStep.PICK }
    // The picked people in the order they were picked; someone who stops being a candidate
    // (removed or blocked meanwhile) drops out.
    val byId = remember(candidates) { candidates.orEmpty().associateBy { it.userId } }
    val picked = remember(selected, byId) { selected.mapNotNull { byId[it] } }
    // Naming a group nobody is in any more (all removed or blocked meanwhile): back to picking.
    LaunchedEffect(step, candidates, picked.isEmpty()) {
        if (step == GroupStep.NAME && candidates != null && picked.isEmpty()) step = GroupStep.PICK
    }

    // Whether a step has room for what it keeps in place around its text field, once the
    // keyboard is where it is going: the steps' height without the keyboard, less the keyboard
    // as it will be (less the navigation bar, which is in both). Going by where the keyboard
    // is going, a step changes once, as the keyboard sets off, not somewhere on its way.
    val density = LocalDensity.current
    val keyboardToBe = WindowInsets.imeAnimationTarget
    val navigationBar = WindowInsets.navigationBars
    var stepsHeightPx by remember { mutableIntStateOf(NOT_MEASURED) }
    val roomy by remember(density) {
        derivedStateOf {
            stepsHeightPx == NOT_MEASURED || roomAroundTheField(
                heightDp = stepHeightDp(
                    stepsPx = stepsHeightPx,
                    keyboardPx = keyboardToBe.getBottom(density),
                    navigationBarPx = navigationBar.getBottom(density),
                    density = density.density,
                ),
                fontScale = density.fontScale,
            )
        }
    }
    // Step one moves on with a floating button once someone is picked (adding members invites),
    // and as long as they fit: picks restored after Android ended Sotto, or a group that grew
    // meanwhile, can be more than that ("5 of 3 picked": take some out).
    val buttonForPicks = picked.isNotEmpty() && picked.size <= maxPicks
    // With little room above the keyboard that button comes level with the search field. The
    // field then ends before it instead of running under it. Both are measured where they are
    // on the screen (until then, they are taken to be apart).
    var buttonTopPx by remember { mutableIntStateOf(Int.MAX_VALUE) }
    var buttonWidthPx by remember { mutableIntStateOf(0) }
    var searchBottomPx by remember { mutableIntStateOf(0) }
    val buttonAtSearch by remember { derivedStateOf { buttonTopPx < searchBottomPx } }
    // (Not only while step one is the step: it keeps its shape while it slides out.)
    val besideSearch = if (buttonForPicks && buttonAtSearch) with(density) { buttonWidthPx.toDp() } + 12.dp else 0.dp
    val keyboard = LocalSoftwareKeyboardController.current

    ScreenBackground(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    title = {
                        Column {
                            Text(stringResource(if (adding) R.string.group_add_members else R.string.group_new))
                            Text(
                                text = when {
                                    step == GroupStep.NAME -> stringResource(R.string.group_name_step)
                                    picked.isEmpty() -> stringResource(R.string.group_pick_who)
                                    else -> pluralStringResource(R.plurals.group_picked_of, picked.size, picked.size, maxPicks)
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { if (step == GroupStep.NAME) step = GroupStep.PICK else onBack() }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.common_back))
                        }
                    },
                )
            },
            floatingActionButton = {
                // Up by the keyboard's height. The Scaffold already keeps the button clear of the
                // navigation bar, which the keyboard's height includes, so that part isn't added
                // a second time (the button used to float the navigation bar's height too high).
                // Measured around the button, not on it: it comes and goes by scaling, and its
                // own position would be the scaled one.
                Box(
                    Modifier
                        .consumeWindowInsets(WindowInsets.navigationBars)
                        .imePadding()
                        .onGloballyPositioned {
                            buttonTopPx = it.positionInRoot().y.toInt()
                            buttonWidthPx = it.size.width
                        },
                ) {
                    AnimatedVisibility(
                        visible = step == GroupStep.PICK && buttonForPicks,
                        enter = scaleIn() + fadeIn(),
                        exit = scaleOut() + fadeOut(),
                    ) {
                        if (adding) {
                            AppFab(
                                text = stringResource(R.string.group_invite_action),
                                icon = Icons.Rounded.Check,
                                expanded = true,
                                loading = busy,
                                onClick = {
                                    if (!busy) {
                                        // Where only the search field shows, an error under it
                                        // wouldn't: the keyboard steps aside for what comes of this.
                                        if (!roomy) keyboard?.hide()
                                        onCreate()
                                    }
                                },
                            )
                        } else {
                            AppFab(
                                text = stringResource(R.string.group_next),
                                icon = Icons.AutoMirrored.Rounded.ArrowForward,
                                expanded = true,
                                onClick = { step = GroupStep.NAME },
                            )
                        }
                    }
                }
            },
        ) { padding ->
            AnimatedContent(
                targetState = step,
                transitionSpec = {
                    val forward = targetState == GroupStep.NAME
                    (slideInHorizontally { if (forward) it / 4 else -it / 4 } + fadeIn()) togetherWith
                        (slideOutHorizontally { if (forward) -it / 4 else it / 4 } + fadeOut())
                },
                label = "groupStep",
                modifier = Modifier
                    .padding(padding)
                    .onSizeChanged { stepsHeightPx = it.height }
                    // The steps end at the keyboard. Its height includes the navigation bar,
                    // which the padding above keeps clear already: that part is taken off
                    // here, or as much as the navigation bar is high stays empty over the
                    // keyboard (it did: 24 dp with gesture navigation).
                    .consumeWindowInsets(padding)
                    .imePadding()
                    .fillMaxSize(),
            ) { current ->
                when (current) {
                    GroupStep.PICK -> PickStep(
                        candidates = candidates,
                        picked = picked,
                        query = query,
                        onQueryChange = onQueryChange,
                        selected = selected,
                        onToggle = onToggle,
                        maxPicks = maxPicks,
                        busy = busy,
                        error = if (adding) error else null,
                        roomy = roomy,
                        besideSearch = besideSearch,
                        onSearchBottom = { searchBottomPx = it },
                    )
                    GroupStep.NAME -> NameStep(
                        title = title,
                        onTitleChange = onTitleChange,
                        picked = picked,
                        busy = busy,
                        error = error,
                        onCreate = onCreate,
                        pinned = roomy,
                    )
                }
            }
        }
    }
}

@Composable
private fun PickStep(
    candidates: List<GroupCandidate>?,
    picked: List<GroupCandidate>,
    query: String,
    onQueryChange: (String) -> Unit,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    maxPicks: Int,
    /** An invite is under way: the picks stay as they are. */
    busy: Boolean,
    error: String?,
    /** Whether there is room for what a step keeps in place around its field ([roomAroundTheField]). */
    roomy: Boolean,
    /** What the floating button takes beside the search field where it comes level with it. */
    besideSearch: Dp,
    /** Where the search field ends on the screen, in px from the top. */
    onSearchBottom: (Int) -> Unit,
) {
    // Still loading: nothing yet, rather than "no contacts" for a moment.
    if (candidates == null) return
    if (candidates.isEmpty()) {
        EmptyState(
            icon = Icons.Rounded.Groups,
            title = stringResource(R.string.group_no_contacts_title),
            subtitle = stringResource(R.string.group_no_contacts_body),
        )
        return
    }
    val shown = remember(candidates, query) {
        val q = query.trim()
        if (q.isEmpty()) candidates else candidates.filter { it.name.contains(q, ignoreCase = true) }
    }
    // Counts only who can still be added, like the strip and the view model do.
    val full = picked.size >= maxPicks
    // A new search (or a cleared one) starts from the top: the list would otherwise keep the
    // row it showed first, hiding everyone above it once the search is cleared.
    val listState = rememberLazyListState()
    LaunchedEffect(query) { listState.scrollToItem(0) }
    val keyboard = LocalSoftwareKeyboardController.current
    // The button comes and goes over a moment: so does the room the field leaves it.
    val besideField by animateDpAsState(besideSearch, label = "besideSearch")
    Column(Modifier.fillMaxSize()) {
        // Who's picked so far: tap one to take them out again. Not where there isn't room for
        // them and the search field (the phone on its side, the keyboard up): the strip is
        // higher than what is left, and the field under it couldn't be seen. Their number is
        // in the top bar.
        AnimatedVisibility(visible = picked.isNotEmpty() && roomy) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(picked, key = { "p:${it.userId}" }) { c ->
                    PickedChip(c, enabled = !busy, onRemove = { onToggle(c.userId) }, modifier = Modifier.animateItem())
                }
            }
        }
        AppTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = stringResource(R.string.contacts_search_hint),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            // Where only the field shows, the keyboard's search key puts the keyboard away:
            // that is what brings the people found into sight.
            keyboardActions = KeyboardActions(onSearch = { if (!roomy) keyboard?.hide() }),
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
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp + besideField)
                .padding(vertical = 8.dp)
                .onGloballyPositioned { onSearchBottom((it.positionInRoot().y + it.size.height).toInt()) },
        )
        error?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            // Room for the FAB under the last row.
            contentPadding = PaddingValues(top = 4.dp, bottom = 104.dp),
        ) {
            if (shown.isEmpty()) {
                item(key = "none") {
                    Text(
                        stringResource(R.string.contacts_no_match, query.trim()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                    )
                }
            }
            // Namespaced: user ids come from the relay, and one equal to a fixed key here
            // ("none", "hint") would crash the list (duplicate key).
            itemsIndexed(shown, key = { _, c -> "c:${c.userId}" }) { index, c ->
                val checked = c.userId in selected
                CandidateRow(
                    candidate = c,
                    first = index == 0,
                    last = index == shown.lastIndex,
                    checked = checked,
                    enabled = !busy && (checked || !full),
                    onToggle = {
                        onToggle(c.userId)
                        // Found by searching and picked: back to everyone, for the next one.
                        if (!checked && query.isNotBlank()) onQueryChange("")
                    },
                    modifier = Modifier.animateItem(),
                )
            }
            item(key = "hint") {
                Text(
                    text = stringResource(R.string.group_pick_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NameStep(
    title: String,
    onTitleChange: (String) -> Unit,
    picked: List<GroupCandidate>,
    busy: Boolean,
    error: String?,
    onCreate: () -> Unit,
    /**
     * Whether the button stays put under the list. Not where there isn't room for it and the
     * name field (the phone on its side, the keyboard up): there the button took all that was
     * left, and the name couldn't be seen while it was typed. Then the button is the list's
     * last row.
     */
    pinned: Boolean,
) {
    val canCreate = title.isNotBlank() && picked.isNotEmpty() && !busy
    // With the button in the list, its progress and an error are down there with it, out of
    // sight: the keyboard steps aside for what comes of creating, and the button is back in
    // its place.
    val keyboard = LocalSoftwareKeyboardController.current
    val create = {
        if (!pinned) keyboard?.hide()
        onCreate()
    }
    val focus = remember { FocusRequester() }
    // The keyboard comes up for the name right away. The field may not be laid out yet on the
    // first frame (the step is still sliding in, inside a lazy list): try again on the next few.
    LaunchedEffect(Unit) {
        repeat(5) {
            withFrameNanos { }
            if (runCatching { focus.requestFocus() }.isSuccess) return@LaunchedEffect
        }
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        ) {
            item(key = "name") {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.height(8.dp))
                    NewGroupAvatar(title)
                    Spacer(Modifier.height(20.dp))
                    AppTextField(
                        value = title,
                        onValueChange = onTitleChange,
                        placeholder = stringResource(R.string.group_name_hint),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                when {
                                    canCreate -> create()
                                    // No name yet, and the button that would show it (greyed
                                    // out) is down in the list: the keyboard steps aside.
                                    !pinned -> keyboard?.hide()
                                }
                            },
                        ),
                        trailing = {
                            Text(
                                "${title.length}/${GroupRoster.MAX_TITLE}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(end = 18.dp),
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus),
                    )
                }
            }
            item(key = "members") {
                SectionLabel(
                    stringResource(R.string.group_members),
                    trailing = {
                        // The user is in it too.
                        Text(
                            pluralStringResource(R.plurals.group_member_count, picked.size + 1, picked.size + 1),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }
            item(key = "member-faces") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(horizontal = 4.dp),
                ) {
                    picked.forEach { c -> MemberFace(c) }
                }
            }
            item(key = "hint") {
                Text(
                    text = stringResource(R.string.group_pick_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 20.dp),
                )
            }
            if (!pinned) {
                item(key = "create") {
                    Column { CreateGroupButton(error, canCreate, busy, create, pinned = false) }
                }
            }
        }
        if (pinned) CreateGroupButton(error, canCreate, busy, create, pinned = true)
    }
}

/** The naming step's error, if there is one, and its button: under the list ([pinned]) or as its last row. */
@Composable
private fun CreateGroupButton(error: String?, enabled: Boolean, busy: Boolean, onCreate: () -> Unit, pinned: Boolean) {
    error?.let {
        Text(
            it,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            // The list has its own 16 dp at the sides.
            modifier = Modifier.padding(horizontal = if (pinned) 20.dp else 4.dp),
        )
    }
    PrimaryButton(
        text = stringResource(R.string.group_create_action),
        icon = Icons.Rounded.Check,
        onClick = onCreate,
        enabled = enabled,
        loading = busy,
        // Under the list, the Scaffold's padding keeps it clear of the navigation bar. In the
        // list, the list's own padding is under it: more would push it out of a strip that is
        // just about as high as the button.
        modifier = Modifier
            .fillMaxWidth()
            .then(if (pinned) Modifier.padding(16.dp) else Modifier.padding(top = 16.dp)),
    )
}

private const val NOT_MEASURED = -1

/**
 * How high a step is above the keyboard, in dp: [stepsPx] is the steps' height without a
 * keyboard (from the top bar down to the navigation bar), [keyboardPx] the keyboard's height
 * from the screen's lower edge, which includes a navigation bar that is there under it
 * ([navigationBarPx]; none when the navigation bar is at the side).
 */
internal fun stepHeightDp(stepsPx: Int, keyboardPx: Int, navigationBarPx: Int, density: Float): Float =
    (stepsPx - (keyboardPx - navigationBarPx).coerceAtLeast(0)) / density

/**
 * Whether a step that is [heightDp] high has room for its text field and for what it keeps in
 * place around the field: the strip of picked people above the search field, the button under
 * the name field. With the phone on its side and the keyboard up, 60 dp are left under the top
 * bar (211 px on a Galaxy Note 9): one text field. What is kept in place then takes all of
 * that, and the field can't be seen while typing. Upright with the keyboard up, the same phone
 * has about 400 dp, and a small one still has what both take. With larger text ([fontScale])
 * the parts are higher, so it takes more.
 */
internal fun roomAroundTheField(heightDp: Float, fontScale: Float = 1f): Boolean =
    heightDp >= ROOMY_STEP_HEIGHT_DP * fontScale.coerceAtLeast(1f)

/**
 * What a step's parts take when all of them show, at the usual text size: the picked people
 * (70 dp), the search field with its margins (64 dp) and an error's line under it (28 dp); the
 * naming step's (the name field 52 dp, an error's line 20 dp, the button with its margins
 * 88 dp) take 160.
 */
private const val ROOMY_STEP_HEIGHT_DP = 162f

/**
 * The new group's mark: its initials once it has a name, the group sign before. In the accent's
 * container colour, steady while typing: the list's colours come from the group's id, which it
 * has only once it's created.
 */
@Composable
private fun NewGroupAvatar(title: String) {
    val initials = if (title.isBlank()) "" else com.sotto.app.ui.components.initials(title)
    Box(
        Modifier
            .size(96.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        if (initials.isEmpty()) {
            Icon(Icons.Rounded.Groups, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(44.dp))
        } else {
            Text(
                initials,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.headlineMedium,
                maxLines = 1,
            )
        }
    }
}

/** Someone in the picked strip: their face with a small ✕, and their first name. */
@Composable
private fun PickedChip(candidate: GroupCandidate, enabled: Boolean, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.group_unpick, candidate.name)
    Column(
        modifier = modifier
            .width(60.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(enabled = enabled, onClickLabel = label, onClick = onRemove)
            .semantics(mergeDescendants = true) { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            Avatar(name = candidate.name, seed = candidate.userId, size = 52.dp)
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .border(1.5.dp, MaterialTheme.colorScheme.background, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(12.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            candidate.name.trim().substringBefore(' '),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A member on the naming step: face and first name, nothing to tap. */
@Composable
private fun MemberFace(candidate: GroupCandidate) {
    Column(Modifier.width(60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Avatar(name = candidate.name, seed = candidate.userId, size = 48.dp)
        Spacer(Modifier.height(4.dp))
        Text(
            candidate.name.trim().substringBefore(' '),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CandidateRow(
    candidate: GroupCandidate,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    first: Boolean = true,
    last: Boolean = true,
) {
    Row(
        modifier = modifier
            .listTile(first, last, com.sotto.app.ui.theme.SottoTheme.colors)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
            .alpha(if (enabled) 1f else 0.45f)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Avatar(name = candidate.name, seed = candidate.userId, size = 44.dp)
        Column(Modifier.weight(1f)) {
            Text(candidate.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TrustIcon(candidate.trust, size = 12.dp, said = null)
                Spacer(Modifier.width(4.dp))
                Text(
                    trustLabel(candidate.trust),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        PickMark(checked)
    }
}

/** A round mark: an empty ring, or filled with the accent colour and a tick once picked. */
@Composable
private fun PickMark(checked: Boolean) {
    val scale by animateFloatAsState(if (checked) 1f else 0f, label = "pickMark")
    Box(
        Modifier
            .size(26.dp)
            .border(1.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(26.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
        }
    }
}
