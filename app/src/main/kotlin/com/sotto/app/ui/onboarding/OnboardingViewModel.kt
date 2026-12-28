package com.sotto.app.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sotto.app.BuildConfig
import com.sotto.app.R
import com.sotto.app.connection.PendingInvite
import com.sotto.app.connection.RelayConfig
import com.sotto.app.connection.normalizeRelayUrl
import com.sotto.app.crypto.InPersonCode
import com.sotto.app.crypto.InPersonResult
import com.sotto.app.crypto.InPersonVerifier
import com.sotto.app.crypto.KeyFingerprint
import com.sotto.app.data.remote.ApiHttpException
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.WebSocketClient
import com.sotto.app.data.remote.dto.MemberCodeRequest
import com.sotto.app.domain.model.DisplayNames
import com.sotto.app.domain.model.Identity
import com.sotto.app.domain.model.InviteLink
import com.sotto.app.domain.model.displayInviteCode
import com.sotto.app.domain.model.inviteErrorMessage
import com.sotto.app.domain.model.memberCodeErrorMessage
import com.sotto.app.domain.model.normalizeInviteCode
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.domain.repository.PushTokenRepository
import com.sotto.app.domain.repository.SettingsRepository
import com.sotto.app.domain.usecase.AddContactUseCase
import com.sotto.app.domain.usecase.CreateIdentityUseCase
import com.sotto.app.domain.usecase.SendMyNameUseCase
import com.sotto.app.ui.contacts.YourTurn
import com.sotto.app.ui.text.UiText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val createIdentity: CreateIdentityUseCase,
    private val webSocketClient: WebSocketClient,
    private val pushTokenRepository: PushTokenRepository,
    private val identityRepository: IdentityRepository,
    private val apiService: ApiService,
    private val relayConfig: RelayConfig,
    private val pendingInvite: PendingInvite,
    private val addContact: AddContactUseCase,
    private val conversationRepository: ConversationRepository,
    private val sendMyName: SendMyNameUseCase,
    private val settingsRepository: SettingsRepository,
    private val prekeyManager: com.sotto.app.crypto.PrekeyManager,
    private val inPersonVerifier: InPersonVerifier,
) : ViewModel() {

    private val _state = MutableStateFlow<OnboardingState>(OnboardingState.Welcome)
    val state: StateFlow<OnboardingState> = _state.asStateFlow()

    /** The optional name from the name step; stored once the identity exists. */
    private var pendingName: String? = null

    /** The chosen relay's invite code ("" when it takes new people without one). */
    private var inviteCode: String = ""

    /** Whose invite it was: added as a contact once the account exists. */
    private var inviterShareCode: String? = null

    /** Their live code, when that is what was scanned: checked against the contact, which it verifies. */
    private var inviterCode: ScannedMemberCode? = null

    /** The steps after the relay are done: fixing the relay or invite goes straight to sign-up. */
    private var detailsChosen = false

    private var relayCheck: Job? = null

    init {
        // An invite link that opened the app during setup.
        viewModelScope.launch {
            pendingInvite.invite.filterNotNull().collect {
                val current = _state.value
                if (current == OnboardingState.Welcome || current is OnboardingState.RelayChoice) {
                    pendingInvite.take()?.let(::useInvite)
                }
            }
        }
    }

    fun advanceToRelay() {
        if (_state.value != OnboardingState.Welcome) return
        _state.value = freshRelayChoice()
    }

    /** The relay step, empty; debug builds suggest the development relay. */
    private fun freshRelayChoice() = OnboardingState.RelayChoice(input = BuildConfig.DEFAULT_RELAY_URL)

    /**
     * What was pasted, scanned or typed: an invite link (also inside a whole message), which holds
     * the relay and the code together. A bare relay address only gets someone in where no invite
     * is needed (a new relay's first account); there's no separate code to type.
     */
    fun submitRelayInput(text: String) {
        InviteLink.find(text, RelayConfig.cleartextHosts)?.let {
            useInvite(it)
            return
        }
        val relay = normalizeRelayUrl(text, RelayConfig.cleartextHosts)
        if (relay == null) {
            _state.value = OnboardingState.RelayChoice(
                input = text,
                error = UiText.res(R.string.onboarding_not_an_invite),
            )
            return
        }
        checkRelay(relay, code = "", inviter = null, input = text)
    }

    /**
     * What the QR scanner read: an invite, or a member's own live code, the one they show to be
     * added. Only the camera's word counts for that one, as it verifies them in person: the same
     * code as text could have come from anywhere.
     */
    fun submitScanned(text: String) {
        val code = InPersonCode.parse(text)
        if (code != null) useMemberCode(code) else submitRelayInput(text)
    }

    private fun useInvite(invite: InviteLink) {
        checkRelay(invite.relay, displayInviteCode(invite.code), invite.inviterShareCode, input = "")
    }

    /**
     * The code a member shows under New chat or in Settings: it says who they are, and that their
     * phone showed it just now, so the relay makes an invite of theirs from it. The code doesn't
     * name a relay, so this is for the relay the app is built for.
     */
    private fun useMemberCode(code: InPersonCode) {
        val relay = relayConfig.ownerRelay
        if (relay == null || !code.isLive) {
            relayCheck?.cancel()
            _state.value = OnboardingState.RelayChoice(error = memberCodeErrorMessage(null))
            return
        }
        checkRelay(
            relay,
            code = "",
            inviter = KeyFingerprint.shareCode(code.fingerprint),
            input = "",
            memberCode = ScannedMemberCode(code, System.currentTimeMillis()),
        )
    }

    /** An invite from the member whose code was scanned. Throws [ApiHttpException] with the relay's reason. */
    private suspend fun inviteFrom(relay: String, code: InPersonCode): String {
        val base64 = java.util.Base64.getEncoder()
        return apiService.inviteFromMemberCode(
            relay,
            MemberCodeRequest(
                userId = code.userId,
                fingerprint = base64.encodeToString(code.fingerprint),
                issuedAt = code.issuedAt ?: 0L,
                signature = base64.encodeToString(code.signature ?: ByteArray(0)),
            ),
        ).code
    }

    private fun checkRelay(
        relay: String,
        code: String,
        inviter: String?,
        input: String,
        memberCode: ScannedMemberCode? = null,
    ) {
        relayCheck?.cancel()
        _state.value = OnboardingState.RelayChoice(input = input, checking = true)
        relayCheck = viewModelScope.launch {
            // Unreachable (no network, no such host) vs. something answered that isn't a relay.
            var unreachable = false
            val health = try {
                apiService.relayHealth(relay)
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                unreachable = true
                null
            } catch (e: Exception) {
                null
            }
            val host = relay.substringAfter("://")
            var invite = code
            if (memberCode != null && health != null && health.isSottoRelay && health.inviteRequired) {
                try {
                    invite = inviteFrom(relay, memberCode.code)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiHttpException) {
                    if (e.status >= 500) {
                        unreachable = true // restarting, say: nothing wrong with the code
                    } else {
                        _state.value = OnboardingState.RelayChoice(error = memberCodeErrorMessage(e.message))
                        return@launch
                    }
                } catch (e: Exception) {
                    unreachable = true
                }
            }
            _state.value = when {
                // The code is spent or too old by the next try, and the address alone gets nobody in.
                memberCode != null && (unreachable || health == null || !health.isSottoRelay) ->
                    OnboardingState.RelayChoice(error = UiText.res(R.string.onboarding_member_code_unreachable, host))
                unreachable -> OnboardingState.RelayChoice(
                    input = input.ifEmpty { relay },
                    error = UiText.res(R.string.onboarding_relay_unreachable, host),
                )
                health == null || !health.isSottoRelay -> OnboardingState.RelayChoice(
                    input = input.ifEmpty { relay },
                    error = UiText.res(R.string.onboarding_not_a_relay, host),
                )
                // Only an invite link gets someone in here: it carries the code with the relay.
                health.inviteRequired && normalizeInviteCode(invite) == null -> OnboardingState.RelayChoice(
                    input = input.ifEmpty { relay },
                    error = UiText.res(R.string.onboarding_host_invite_only, host),
                )
                else -> OnboardingState.RelayChoice(
                    relay = relay,
                    inviteRequired = health.inviteRequired,
                    code = invite,
                    inviterShareCode = inviter,
                    inviterCode = memberCode,
                )
            }
        }
    }

    /** Join the relay that answered, with its invite when it wants one. */
    fun confirmRelay() {
        val current = _state.value as? OnboardingState.RelayChoice ?: return
        val relay = current.relay ?: return
        val code = normalizeInviteCode(current.code)
        if (current.inviteRequired && code == null) {
            _state.value = OnboardingState.RelayChoice(
                error = UiText.res(R.string.onboarding_invite_required),
            )
            return
        }
        relayConfig.set(relay)
        inviteCode = code.orEmpty()
        inviterShareCode = current.inviterShareCode
        inviterCode = current.inviterCode
        if (detailsChosen) signUp() else _state.value = OnboardingState.NameEntry
    }

    fun chooseAnotherRelay() {
        relayCheck?.cancel()
        relayConfig.clear()
        inviteCode = ""
        inviterShareCode = null
        inviterCode = null
        _state.value = freshRelayChoice()
    }

    /** The name the user entered; blank or null (Skip) means no name. */
    fun submitName(name: String?) {
        if (_state.value != OnboardingState.NameEntry) return
        pendingName = DisplayNames.sanitize(name)
        _state.value = OnboardingState.NotificationPermission
    }

    fun createGuestIdentity() {
        // Only from the notification step, or as a retry after an error. A second
        // call while one runs (a double tap, a late permission result) would store
        // a second key pair over the first one's, and a permission result replayed
        // after process death would skip the steps before it.
        val current = _state.value
        if (current != OnboardingState.NotificationPermission && current !is OnboardingState.Error) return
        signUp()
    }

    private fun signUp() {
        detailsChosen = true
        _state.value = OnboardingState.CreatingIdentity
        viewModelScope.launch {
            try {
                val identity = createIdentity(inviteCode)
                // Sent to contacts later, when they're added; a failure here mustn't fail setup.
                pendingName?.let { name -> runCatching { identityRepository.setMyName(name) } }
                // Only the owner's relay can push to this app. On any other, stay connected in
                // the background, or calls and messages wouldn't arrive while the app is closed.
                if (!relayConfig.canPush) {
                    runCatching {
                        val settings = settingsRepository.getPrivacySettings().first()
                        if (!settings.backgroundConnection) {
                            settingsRepository.updatePrivacySettings(settings.copy(backgroundConnection = true))
                        }
                    }
                }
                // Identity is now available — force WebSocket reconnect so
                // real-time delivery (messages, call signals) starts immediately
                // instead of waiting for the backoff timer to expire.
                webSocketClient.ensureConnected()
                // FCM may have registered before the identity existed, when the relay
                // couldn't take it; register now or the server can never wake us up.
                pushTokenRepository.syncPushRegistration()
                // So that chats others start with this account begin from prekeys.
                val prekeys = launch {
                    try {
                        kotlinx.coroutines.withTimeoutOrNull(PREKEYS_TIMEOUT_MS) { prekeyManager.refresh() }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The next app start or sync publishes them.
                    }
                }
                // Joined with someone's invite: they become a contact, as if their share
                // code had been added (it's checked against their keys the same way).
                var yourTurn: YourTurn? = null
                inviterShareCode?.let { code ->
                    runCatching {
                        val contact = addContact(code).getOrThrow()
                        val checked = checkScannedCode(contact.userId)
                        if (checked in NOT_THE_SCANNED_MEMBER) {
                            conversationRepository.removeContact(contact.userId)
                            error("the relay's account or keys aren't the scanned code's")
                        }
                        val conversationId = conversationRepository.getOrCreateConversation(contact.userId)
                        if (checked == InPersonResult.Verified) {
                            yourTurn = YourTurn(contact.displayName, conversationId, contact.userId)
                        }
                        sendMyName(contact.userId)
                    }.onFailure { android.util.Log.w("Onboarding", "Couldn't add the inviter as a contact: ${it.message}") }
                }
                prekeys.join()
                _state.value = OnboardingState.Complete(identity, yourTurn)
            } catch (e: ApiHttpException) {
                val message = inviteErrorMessage(e.message)
                _state.value = if (message != null) {
                    // Back to the first step for another invite link; the keys made are kept and
                    // reused, and the steps after the relay aren't asked again.
                    relayConfig.clear()
                    inviteCode = ""
                    inviterShareCode = null
                    inviterCode = null
                    OnboardingState.RelayChoice(error = message)
                } else {
                    OnboardingState.Error(UiText.res(R.string.onboarding_create_failed))
                }
            } catch (e: Exception) {
                _state.value = OnboardingState.Error(UiText.res(R.string.onboarding_create_failed))
            }
        }
    }

    /**
     * Checks [contactId] against the member whose live code was scanned, which marks them verified
     * in person, as scanning it from New chat does. Null without such a code: an invite's share
     * code was checked when they were added. The code was read a few steps ago, so its age counts
     * from the scan.
     */
    private suspend fun checkScannedCode(contactId: String): InPersonResult? = inviterCode?.let {
        inPersonVerifier.verify(contactId, it.code, requireLive = true, nowMs = it.atMs)
    }

    private companion object {
        /** Setup waits this long for the first prekeys at most, beside its other work. */
        const val PREKEYS_TIMEOUT_MS = 5_000L

        /**
         * Not who was scanned, so not kept. With the other results they are, though not proven in
         * person: this phone's clock is off, say.
         */
        val NOT_THE_SCANNED_MEMBER =
            setOf(InPersonResult.OtherAccount, InPersonResult.KeysDiffer, InPersonResult.NotAContact)
    }
}

/** A member's live QR code, and when this phone read it (its own clock). */
data class ScannedMemberCode(val code: InPersonCode, val atMs: Long)

sealed interface OnboardingState {
    data object Welcome : OnboardingState

    /**
     * Choosing the relay. While [relay] is null the user opens, pastes or scans an invite link, or
     * types a relay's address ([input]) for a relay that needs no invite; once a relay answered,
     * they confirm it. The invite's [code] comes only from the link.
     */
    data class RelayChoice(
        val input: String = "",
        val checking: Boolean = false,
        val relay: String? = null,
        val inviteRequired: Boolean = false,
        val code: String = "",
        val inviterShareCode: String? = null,
        val inviterCode: ScannedMemberCode? = null,
        val error: UiText? = null,
    ) : OnboardingState

    data object NameEntry : OnboardingState
    data object NotificationPermission : OnboardingState
    data object CreatingIdentity : OnboardingState
    /** [yourTurn]: the member whose code was scanned, now verified, who should scan this phone's. */
    data class Complete(val identity: Identity, val yourTurn: YourTurn? = null) : OnboardingState
    data class Error(val message: UiText) : OnboardingState
}
