package com.sotto.app.ui.contacts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sotto.app.R
import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.domain.usecase.AddContactUseCase
import com.sotto.app.domain.usecase.SendMyNameUseCase
import com.sotto.app.ui.text.UiText
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AddContactViewModel @Inject constructor(
    private val addContact: AddContactUseCase,
    private val conversationRepository: ConversationRepository,
    private val identityRepository: IdentityRepository,
    private val sendMyName: SendMyNameUseCase,
    private val inPersonVerifier: com.sotto.app.crypto.InPersonVerifier,
) : ViewModel() {

    private val _myCode = MutableStateFlow<com.sotto.app.crypto.InPersonCode?>(null)

    /**
     * This phone's code: "Show my QR code" shows it, and an NFC tap sends it. Someone who reads
     * it in person adds this phone and verifies it in one step ([addInPerson]).
     */
    val myCode: StateFlow<com.sotto.app.crypto.InPersonCode?> = _myCode.asStateFlow()

    private val _shareCodeInput = MutableStateFlow("")
    val shareCodeInput: StateFlow<String> = _shareCodeInput.asStateFlow()

    private val _state = MutableStateFlow<AddContactState>(AddContactState.Idle)
    val state: StateFlow<AddContactState> = _state.asStateFlow()

    private val _query = MutableStateFlow("")

    /**
     * The contact search. Adding someone shows its progress and errors with the ways to add,
     * which a search hides, so it's cleared when adding starts or fails, or a code is filled in
     * from an invite link: here, when that happens, whether or not the screen is showing then.
     */
    val query: StateFlow<String> = _query.asStateFlow()

    fun setQuery(value: String) {
        _query.value = value
    }

    private val _myShareCode = MutableStateFlow<String?>(null)
    val myShareCode: StateFlow<String?> = _myShareCode.asStateFlow()

    /** Whether the user has set a name to send to the people they add (shows a hint when not). */
    private val _hasMyName = MutableStateFlow(true)
    val hasMyName: StateFlow<Boolean> = _hasMyName.asStateFlow()

    val contacts = identityRepository.getContacts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            val identity = identityRepository.getIdentity()
            _myShareCode.value = identity?.shareCode
            _hasMyName.value = identityRepository.getMyName() != null
            _myCode.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { inPersonVerifier.myCode() }
        }
        // Two phones held together on this screen: each adds the other, verified in person.
        viewModelScope.launch {
            com.sotto.app.nfc.InPersonNfc.received.collect { addInPerson(it) }
        }
        viewModelScope.launch {
            _state.collect { if (it is AddContactState.Loading || it is AddContactState.Error) _query.value = "" }
        }
    }

    /**
     * Adds the person whose code was read straight off their phone (NFC tap or their QR code)
     * and marks them verified in person: the share code inside the fingerprint finds them on
     * the relay, and their whole fingerprint must match the keys it hands out.
     */
    /**
     * [scannedBack]: this scan answers theirs (they verified us a moment ago), so no "Your
     * turn" afterwards.
     */
    fun addInPerson(code: com.sotto.app.crypto.InPersonCode, viaQr: Boolean = false, scannedBack: Boolean = false) {
        if (_state.value is AddContactState.Loading) return
        _state.value = AddContactState.Loading
        viewModelScope.launch {
            if (code.userId == identityRepository.getIdentity()?.userId) {
                _state.value = AddContactState.Error(OWN_SHARE_CODE_MESSAGE)
                return@launch
            }
            val shareCode = com.sotto.app.crypto.KeyFingerprint.shareCode(code.fingerprint)
            try {
                // Who was a contact before: whatever this adds that wasn't is taken back on failure.
                val before = identityRepository.getContacts().first().map { it.userId }.toSet()
                // Accepted by this scan: they get the user's name, also when their request was waiting
                // or they were known only from a group (#263).
                val wasAccepted = conversationRepository.isChosen(code.userId)
                val contact = addContact(shareCode).getOrThrow()
                val added = contact.userId !in before
                if (contact.userId != code.userId) {
                    // The code names one account and carries another's fingerprint: never keep either.
                    if (added) conversationRepository.removeContact(contact.userId)
                    _state.value = AddContactState.Error(UiText.res(R.string.contacts_error_code_mismatch))
                    return@launch
                }
                // A QR code must be live (it changes every second); NFC reaches only a phone held close.
                val result = inPersonVerifier.verify(contact.userId, code, requireLive = viaQr)
                // No keys or names: the outcome, so a tap that adds without verifying can be told apart.
                com.sotto.app.util.Diag.i(
                    "AddContactVM",
                    "In-person add via ${if (viaQr) "QR" else "NFC"}: $result (new contact: $added, live code: ${code.isLive})",
                )
                when (result) {
                    com.sotto.app.crypto.InPersonResult.Verified -> {
                        val conversationId = conversationRepository.getOrCreateConversation(contact.userId)
                        if (!wasAccepted) sendMyName(contact.userId)
                        _state.value = AddContactState.Success(
                            contact.copy(verifiedInPerson = true),
                            conversationId,
                            // A QR code verifies one way only: their turn to scan ours, unless
                            // this already was the scan back.
                            swapRoles = viaQr && !scannedBack,
                        )
                    }
                    com.sotto.app.crypto.InPersonResult.NotLive,
                    com.sotto.app.crypto.InPersonResult.OlderApp,
                    com.sotto.app.crypto.InPersonResult.CantCheck -> {
                        // Their keys (the share code in the fingerprint matched), but not proven in
                        // person: a picture of their code, an older Sotto, or no connection to check
                        // a key change. Added like a share code, as not verified.
                        val conversationId = conversationRepository.getOrCreateConversation(contact.userId)
                        if (!wasAccepted) sendMyName(contact.userId)
                        _state.value = AddContactState.Success(contact, conversationId)
                    }
                    else -> {
                        // KeysDiffer, OtherAccount, NotAContact: the relay's keys aren't the ones on
                        // their phone. Don't keep what this added.
                        if (added) conversationRepository.removeContact(contact.userId)
                        _state.value = AddContactState.Error(UiText.res(R.string.contacts_error_keys_differ))
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("AddContactVM", "Failed to add contact in person", e)
                _state.value = AddContactState.Error(UiText.res(R.string.contacts_error_add_in_person_failed))
            }
        }
    }

    /** A fresh live QR code for "Show my QR code" (it changes every second, as BankID's does). */
    suspend fun liveQr(): String? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { inPersonVerifier.myLiveCode() }?.encode()
            ?.also { LiveQrWatch.shown() }

    /** Opens the chat with someone already added (started now if there's none yet). */
    fun openChat(contact: Contact) {
        if (_state.value is AddContactState.Loading) return
        viewModelScope.launch {
            val conversationId = conversationRepository.getOrCreateConversation(contact.userId)
            _state.value = AddContactState.Success(contact, conversationId)
        }
    }

    /** Remove [userId] from the contacts, and the chat with them, from this phone. */
    fun removeContact(userId: String) {
        viewModelScope.launch { conversationRepository.removeContact(userId) }
    }

    fun updateShareCode(code: String) {
        _shareCodeInput.value = code
    }

    /** Adds the contact behind a code read by the QR scanner, without another tap. */
    fun submitScannedShareCode(code: String) {
        if (_state.value is AddContactState.Loading) return
        _shareCodeInput.value = code
        submitShareCode()
    }

    fun submitShareCode() {
        // Codes pasted from a message often carry spaces or line breaks.
        val code = _shareCodeInput.value.filterNot { it.isWhitespace() }
        if (code.isBlank()) return
        // Share codes are exactly 16 base64url characters; anything else can't be one
        // (and must not be put into the request path as-is).
        if (!SHARE_CODE_PATTERN.matches(code)) {
            _state.value = AddContactState.Error(UiText.res(R.string.contacts_error_not_a_share_code))
            return
        }

        _state.value = AddContactState.Loading
        viewModelScope.launch {
            // The user's own code (pasted, or from their own invite link): say so, rather than
            // asking the relay and failing with a generic error. Read here as well, in case
            // the screen's copy hasn't loaded yet.
            val mine = _myShareCode.value ?: identityRepository.getIdentity()?.shareCode
            if (code == mine) {
                _state.value = AddContactState.Error(OWN_SHARE_CODE_MESSAGE)
                return@launch
            }
            try {
                val contact = addContact(code).getOrThrow()
                val conversationId = conversationRepository.getOrCreateConversation(contact.userId)
                // A new connection: send the user's name so they see it instead of an id.
                sendMyName(contact.userId)
                _state.value = AddContactState.Success(contact, conversationId)
                _shareCodeInput.value = ""
            } catch (e: Exception) {
                android.util.Log.e("AddContactVM", "Failed to add contact", e)
                _state.value = AddContactState.Error(
                    UiText.res(
                        if (e is com.sotto.app.domain.repository.NoPostQuantumKeysException) R.string.contacts_error_no_pq_keys
                        else R.string.contacts_error_add_failed,
                    ),
                )
            }
        }
    }

    fun resetState() {
        _state.value = AddContactState.Idle
    }
}

/** Shown when the user tries to add their own share code. */
val OWN_SHARE_CODE_MESSAGE: UiText = UiText.res(R.string.contacts_error_own_share_code)

sealed interface AddContactState {
    data object Idle : AddContactState
    data object Loading : AddContactState
    /**
     * [swapRoles]: we just verified them from their live QR code; now they should scan ours,
     * so both phones are verified (the screen shows our code before opening the chat).
     */
    data class Success(val contact: Contact, val conversationId: String, val swapRoles: Boolean = false) : AddContactState
    data class Error(val message: UiText) : AddContactState
}
