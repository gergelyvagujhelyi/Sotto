package com.sotto.app.ui.contacts

import com.sotto.app.R
import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.model.Identity
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.IdentityRepository
import com.sotto.app.domain.usecase.AddContactUseCase
import com.sotto.app.domain.usecase.SendMyNameUseCase
import com.sotto.app.ui.text.UiText
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AddContactViewModelTest {
    private val mine = "MyOwnShareCode01"
    private val theirs = "TheirShareCode02"
    private val identity = Identity("me", ByteArray(32), ByteArray(32), Instant.fromEpochSeconds(0), mine)

    private val addContact = mockk<AddContactUseCase>()
    private val conversations = mockk<ConversationRepository>()
    private val identities = mockk<IdentityRepository>()
    private val sendMyName = mockk<SendMyNameUseCase>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { identities.getContacts() } returns flowOf(emptyList())
        coEvery { identities.getIdentity() } returns identity
        coEvery { identities.getMyName() } returns "Me"
        coEvery { conversations.isChosen(any()) } returns false
    }

    /** The view models a test made: see [tearDown]. */
    private val made = mutableListOf<AddContactViewModel>()

    @After
    fun tearDown() {
        // Each view model reads the user's in-person code on a real IO thread as it starts, and
        // comes back to Main with it. Coming back after resetMain failed, and the exception
        // surfaced in whichever test ran next (seen in CI). Wait for it before resetting Main.
        try {
            kotlinx.coroutines.runBlocking {
                // Not a failure if it never comes (a test whose start stops early): only a bound.
                kotlinx.coroutines.withTimeoutOrNull(5_000) { made.forEach { vm -> vm.myCode.first { it != null } } }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private val verifier = mockk<com.sotto.app.crypto.InPersonVerifier>()
    private val myCode = com.sotto.app.crypto.InPersonCode("aaaaaaaaaaaaaaaa", ByteArray(32) { 1 })
    private val theirCode = com.sotto.app.crypto.InPersonCode("bbbbbbbbbbbbbbbb", ByteArray(32) { 2 })
    private val theirShareCode = com.sotto.app.crypto.KeyFingerprint.shareCode(theirCode.fingerprint)
    private val them = com.sotto.app.domain.model.Contact(
        userId = theirCode.userId,
        displayName = "Astrid",
        publicIdentityKey = ByteArray(32),
        publicSigningKey = ByteArray(32),
        verified = true,
    )

    private fun viewModel(): AddContactViewModel {
        every { verifier.myCode() } returns myCode
        return AddContactViewModel(addContact, conversations, identities, sendMyName, verifier).also { made += it }
    }

    @Test
    fun `a code read off their phone adds them and verifies them in person`() {
        coEvery { identities.getContact(theirCode.userId) } returns null
        coEvery { addContact(theirShareCode) } returns Result.success(them)
        coEvery { verifier.verify(theirCode.userId, theirCode, any(), any()) } returns com.sotto.app.crypto.InPersonResult.Verified
        coEvery { conversations.getOrCreateConversation(theirCode.userId) } returns "conv-1"

        val vm = viewModel()
        vm.addInPerson(theirCode)

        val state = vm.state.value as AddContactState.Success
        assertEquals("conv-1", state.conversationId)
        assertEquals(true, state.contact.verifiedInPerson)
        coVerify(exactly = 1) { sendMyName(theirCode.userId) }
    }

    /** They scanned the user first, so they are a contact already, with a request (#263). */
    private fun scanBack(accepted: Boolean, result: com.sotto.app.crypto.InPersonResult) {
        every { identities.getContacts() } returns flowOf(listOf(them))
        var chosen = accepted
        coEvery { conversations.isChosen(theirCode.userId) } answers { chosen }
        // Adding them by their code makes them chosen: asked after it, the answer would be no use.
        coEvery { addContact(theirShareCode) } answers { chosen = true; Result.success(them) }
        coEvery { verifier.verify(theirCode.userId, theirCode, any(), any()) } returns result
        coEvery { conversations.getOrCreateConversation(theirCode.userId) } returns "conv-1"
        viewModel().addInPerson(theirCode, viaQr = true, scannedBack = true)
    }

    @Test
    fun `scanning back someone whose request waits sends them the user's name, once`() {
        scanBack(accepted = false, com.sotto.app.crypto.InPersonResult.Verified)
        coVerify(exactly = 1) { sendMyName(theirCode.userId) }
    }

    @Test
    fun `a waiting request accepted by a code that isn't live sends the name too`() {
        scanBack(accepted = false, com.sotto.app.crypto.InPersonResult.NotLive)
        coVerify(exactly = 1) { sendMyName(theirCode.userId) }
    }

    @Test
    fun `scanning someone accepted already doesn't send the name again`() {
        scanBack(accepted = true, com.sotto.app.crypto.InPersonResult.Verified)
        coVerify(exactly = 0) { sendMyName(any()) }
    }

    @Test
    fun `keys that don't match their phone are not kept`() {
        coEvery { identities.getContact(theirCode.userId) } returns null
        coEvery { addContact(theirShareCode) } returns Result.success(them)
        coEvery { verifier.verify(theirCode.userId, theirCode, any(), any()) } returns com.sotto.app.crypto.InPersonResult.KeysDiffer
        coEvery { conversations.removeContact(theirCode.userId) } just Runs

        val vm = viewModel()
        vm.addInPerson(theirCode)

        assertEquals(AddContactState.Error(UiText.res(R.string.contacts_error_keys_differ)), vm.state.value)
        coVerify(exactly = 1) { conversations.removeContact(theirCode.userId) }
        coVerify(exactly = 0) { sendMyName(any()) }
    }

    @Test
    fun `the user's own in-person code is refused`() {
        val vm = viewModel()
        vm.addInPerson(com.sotto.app.crypto.InPersonCode(identity.userId, ByteArray(32) { 1 }))
        assertEquals(AddContactState.Error(OWN_SHARE_CODE_MESSAGE), vm.state.value)
        coVerify(exactly = 0) { addContact(any()) }
    }

    @Test
    fun `a contact removed from the list is removed with the chat`() {
        coEvery { conversations.removeContact("peer-1") } just Runs
        viewModel().removeContact("peer-1")
        coVerify(exactly = 1) { conversations.removeContact("peer-1") }
    }

    @Test
    fun `the user's own share code is refused at once, without asking the relay`() {
        val vm = viewModel()
        vm.updateShareCode(" MyOwn ShareCode01\n") // pasted, with spaces
        vm.submitShareCode()

        assertEquals(AddContactState.Error(OWN_SHARE_CODE_MESSAGE), vm.state.value)
        coVerify(exactly = 0) { addContact(any()) }
    }

    @Test
    fun `the own code is recognised even before the screen has loaded the identity`() {
        coEvery { identities.getIdentity() } returnsMany listOf(null, identity)
        val vm = viewModel()
        vm.submitScannedShareCode(mine)

        assertEquals(AddContactState.Error(OWN_SHARE_CODE_MESSAGE), vm.state.value)
        coVerify(exactly = 0) { addContact(any()) }
    }

    @Test
    fun `someone else's share code is added`() {
        val contact = Contact(theirs, "Them", ByteArray(32), ByteArray(32))
        coEvery { addContact(theirs) } returns Result.success(contact)
        coEvery { conversations.getOrCreateConversation(theirs) } returns "conversation-1"
        val vm = viewModel()
        vm.updateShareCode(theirs)
        vm.submitShareCode()

        val state = vm.state.value
        assertTrue("expected success, got $state", state is AddContactState.Success)
        assertEquals("conversation-1", (state as AddContactState.Success).conversationId)
    }

    @Test
    fun `a QR code that isn't live still adds them, but not verified`() {
        coEvery { identities.getContact(theirCode.userId) } returns null
        coEvery { addContact(theirShareCode) } returns Result.success(them)
        coEvery { verifier.verify(theirCode.userId, theirCode, true, any()) } returns com.sotto.app.crypto.InPersonResult.NotLive
        coEvery { conversations.getOrCreateConversation(theirCode.userId) } returns "conv-1"

        val vm = viewModel()
        vm.addInPerson(theirCode, viaQr = true)

        val state = vm.state.value as AddContactState.Success
        assertEquals(false, state.contact.verifiedInPerson)
        coVerify(exactly = 0) { conversations.removeContact(any()) }
    }

    @Test
    fun `a code whose account and keys belong to different people adds nobody`() {
        val mallory = them.copy(userId = "cccccccccccccccc")
        coEvery { addContact(theirShareCode) } returns Result.success(mallory)
        coEvery { conversations.removeContact(mallory.userId) } just Runs

        val vm = viewModel()
        vm.addInPerson(theirCode, viaQr = false)

        assertEquals(AddContactState.Error(UiText.res(R.string.contacts_error_code_mismatch)), vm.state.value)
        coVerify(exactly = 1) { conversations.removeContact(mallory.userId) }
    }

    @Test
    fun `a contact that was already there is never removed by a failed in-person add`() {
        every { identities.getContacts() } returns flowOf(listOf(them))
        coEvery { addContact(theirShareCode) } returns Result.success(them)
        coEvery { verifier.verify(theirCode.userId, theirCode, any(), any()) } returns com.sotto.app.crypto.InPersonResult.KeysDiffer

        val vm = viewModel()
        vm.addInPerson(theirCode)

        assertEquals(AddContactState.Error(UiText.res(R.string.contacts_error_keys_differ)), vm.state.value)
        coVerify(exactly = 0) { conversations.removeContact(any()) }
    }

    @Test
    fun `an older Sotto's QR code adds them, not verified`() {
        coEvery { addContact(theirShareCode) } returns Result.success(them)
        coEvery { verifier.verify(theirCode.userId, theirCode, true, any()) } returns com.sotto.app.crypto.InPersonResult.OlderApp
        coEvery { conversations.getOrCreateConversation(theirCode.userId) } returns "conv-1"

        val vm = viewModel()
        vm.addInPerson(theirCode, viaQr = true)

        assertEquals(false, (vm.state.value as AddContactState.Success).contact.verifiedInPerson)
    }

    @Test
    fun `verifying them from their QR code asks them to scan ours next, but not when we scanned back`() {
        coEvery { addContact(theirShareCode) } returns Result.success(them)
        coEvery { verifier.verify(theirCode.userId, theirCode, true, any()) } returns com.sotto.app.crypto.InPersonResult.Verified
        coEvery { conversations.getOrCreateConversation(theirCode.userId) } returns "conv-1"

        val first = viewModel()
        first.addInPerson(theirCode, viaQr = true)
        assertEquals(true, (first.state.value as AddContactState.Success).swapRoles)

        val back = viewModel()
        back.addInPerson(theirCode, viaQr = true, scannedBack = true)
        assertEquals(false, (back.state.value as AddContactState.Success).swapRoles)
    }

    @Test
    fun `adding someone that fails clears the contact search, so its error shows`() {
        val vm = viewModel()
        vm.setQuery("eb")
        vm.updateShareCode("not a code")
        vm.submitShareCode()

        assertTrue(vm.state.value is AddContactState.Error)
        assertEquals("", vm.query.value)
    }
}
