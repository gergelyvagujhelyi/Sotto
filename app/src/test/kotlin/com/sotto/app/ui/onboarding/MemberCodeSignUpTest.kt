package com.sotto.app.ui.onboarding

import com.sotto.app.R
import com.sotto.app.connection.PendingInvite
import com.sotto.app.connection.RelayConfig
import com.sotto.app.crypto.InPersonCode
import com.sotto.app.crypto.InPersonResult
import com.sotto.app.crypto.InPersonVerifier
import com.sotto.app.crypto.KeyFingerprint
import com.sotto.app.data.remote.ApiHttpException
import com.sotto.app.data.remote.ApiService
import com.sotto.app.data.remote.dto.InviteDto
import com.sotto.app.data.remote.dto.MemberCodeRequest
import com.sotto.app.data.remote.dto.RelayHealthDto
import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.usecase.AddContactUseCase
import com.sotto.app.domain.usecase.CreateIdentityUseCase
import com.sotto.app.domain.usecase.SendMyNameUseCase
import com.sotto.app.ui.contacts.YourTurn
import com.sotto.app.ui.text.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Setting up with a member's own live QR code in place of an invite. */
@OptIn(ExperimentalCoroutinesApi::class)
class MemberCodeSignUpTest {
    private val relay = "https://relay.example.com"
    private val code = InPersonCode("bbbbbbbbbbbbbbbb", ByteArray(32) { 2 }, 1_800_000_000, ByteArray(64) { 7 })
    private val shareCode = KeyFingerprint.shareCode(code.fingerprint)
    private val member = mockk<Contact> {
        every { userId } returns code.userId
        every { displayName } returns "Björn"
    }

    private val api = mockk<ApiService>()
    private val relayConfig = mockk<RelayConfig>(relaxed = true) { every { ownerRelay } returns relay }
    private val createIdentity = mockk<CreateIdentityUseCase>()
    private val addContact = mockk<AddContactUseCase>()
    private val conversations = mockk<ConversationRepository>(relaxed = true)
    private val sendMyName = mockk<SendMyNameUseCase>(relaxed = true)
    private val verifier = mockk<InPersonVerifier>()

    @Before
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        Dispatchers.setMain(UnconfinedTestDispatcher())
        health(inviteRequired = true)
        coEvery { api.inviteFromMemberCode(any(), any()) } returns InviteDto("K7QX-M2PA-9TRB", "2099-01-01T00:00:00Z")
        coEvery { createIdentity(any()) } returns mockk(relaxed = true)
        coEvery { addContact(any()) } returns Result.success(member)
        coEvery { conversations.getOrCreateConversation(any()) } returns "chat"
        coEvery { verifier.verify(any(), any(), any(), any()) } returns InPersonResult.Verified
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(android.util.Log::class)
    }

    private fun health(inviteRequired: Boolean) {
        coEvery { api.relayHealth(relay) } returns
            RelayHealthDto(status = "ok", version = "0.0.0", service = "sotto-relay", inviteRequired = inviteRequired)
    }

    private fun viewModel() = OnboardingViewModel(
        createIdentity, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), api, relayConfig,
        PendingInvite(), addContact, conversations, sendMyName, mockk(relaxed = true), mockk(relaxed = true), verifier,
    )

    private fun OnboardingViewModel.scan(text: String = code.encode()): OnboardingState.RelayChoice {
        advanceToRelay()
        submitScanned(text)
        return state.value as OnboardingState.RelayChoice
    }

    private fun OnboardingViewModel.finish() {
        confirmRelay()
        submitName(null)
        createGuestIdentity()
    }

    private fun refusal(detail: String): UiText? {
        coEvery { api.inviteFromMemberCode(any(), any()) } throws ApiHttpException(403, detail)
        val state = viewModel().scan()
        assertEquals(null, state.relay)
        return state.error
    }

    @Test
    fun `the relay makes an invite from the code, and setup goes on as with a link`() {
        val state = viewModel().scan()
        assertEquals(relay, state.relay)
        assertEquals("K7QX-M2PA-9TRB", state.code)
        assertEquals(shareCode, state.inviterShareCode)
        val base64 = java.util.Base64.getEncoder()
        coVerify(exactly = 1) {
            api.inviteFromMemberCode(
                relay,
                MemberCodeRequest(
                    code.userId, base64.encodeToString(code.fingerprint), 1_800_000_000, base64.encodeToString(code.signature),
                ),
            )
        }
    }

    @Test
    fun `signing up spends the invite and adds the member, checked as of the scan`() {
        val before = System.currentTimeMillis()
        val vm = viewModel()
        vm.scan()
        val after = System.currentTimeMillis()
        vm.finish()
        assertTrue(vm.state.value is OnboardingState.Complete)
        // Their phone asks to scan this one's code now.
        assertEquals(YourTurn("Björn", "chat", code.userId), (vm.state.value as OnboardingState.Complete).yourTurn)
        coVerify { createIdentity("K7QXM2PA9TRB") }
        coVerify { addContact(shareCode) }
        coVerify { verifier.verify(code.userId, code, requireLive = true, nowMs = range(before, after)) }
        coVerify { conversations.getOrCreateConversation(code.userId) }
        coVerify { sendMyName(code.userId) }
    }

    @Test
    fun `someone with other keys than the code's isn't kept, and setup still finishes`() {
        for (result in listOf(InPersonResult.KeysDiffer, InPersonResult.OtherAccount)) {
            coEvery { verifier.verify(any(), any(), any(), any()) } returns result
            val vm = viewModel()
            vm.scan()
            vm.finish()
            assertEquals(null, (vm.state.value as OnboardingState.Complete).yourTurn)
        }
        coVerify(exactly = 2) { conversations.removeContact(code.userId) }
        coVerify(exactly = 0) { sendMyName(any()) }
    }

    @Test
    fun `someone who couldn't be verified is kept, without asking them to scan back`() {
        coEvery { verifier.verify(any(), any(), any(), any()) } returns InPersonResult.NotLive
        val vm = viewModel()
        vm.scan()
        vm.finish()
        assertEquals(null, (vm.state.value as OnboardingState.Complete).yourTurn)
        coVerify(exactly = 0) { conversations.removeContact(any()) }
        coVerify { sendMyName(code.userId) }
    }

    @Test
    fun `a relay that needs no invite isn't asked for one`() {
        health(inviteRequired = false)
        val state = viewModel().scan()
        assertEquals(relay, state.relay)
        assertEquals("", state.code)
        coVerify(exactly = 0) { api.inviteFromMemberCode(any(), any()) }
    }

    @Test
    fun `each refusal says what to do`() {
        assertEquals(UiText.res(R.string.onboarding_member_code_old), refusal("member_code_expired"))
        assertEquals(UiText.res(R.string.onboarding_member_code_old), refusal("member_code_used"))
        assertEquals(UiText.res(R.string.onboarding_member_code_limit), refusal("invite_limit_open"))
        assertEquals(UiText.res(R.string.onboarding_member_code_limit), refusal("invite_limit_daily"))
        assertEquals(UiText.res(R.string.settings_invite_rate_limited), refusal("Too many requests"))
        assertEquals(UiText.res(R.string.onboarding_member_code_refused), refusal("member_code_invalid"))
        // A relay from before this.
        assertEquals(UiText.res(R.string.onboarding_member_code_refused), refusal("Not Found"))
    }

    @Test
    fun `a relay that can't answer now says to scan again, without its address to try`() {
        val again = OnboardingState.RelayChoice(
            error = UiText.res(R.string.onboarding_member_code_unreachable, "relay.example.com"),
        )
        coEvery { api.inviteFromMemberCode(any(), any()) } throws java.io.IOException("gone")
        assertEquals(again, viewModel().scan())
        coEvery { api.inviteFromMemberCode(any(), any()) } throws ApiHttpException(502, "Bad Gateway")
        assertEquals(again, viewModel().scan())
        coEvery { api.relayHealth(relay) } throws java.io.IOException("gone")
        assertEquals(again, viewModel().scan())
    }

    @Test
    fun `without a relay built in, or a live code, an invite is needed`() {
        assertEquals(
            UiText.res(R.string.onboarding_member_code_refused),
            viewModel().scan(InPersonCode(code.userId, code.fingerprint).encode()).error,
        )
        every { relayConfig.ownerRelay } returns null
        assertEquals(UiText.res(R.string.onboarding_member_code_refused), viewModel().scan().error)
        coVerify(exactly = 0) { api.relayHealth(any()) }
    }

    @Test
    fun `the same code pasted as text is not taken`() {
        val vm = viewModel()
        vm.advanceToRelay()
        vm.submitRelayInput(code.encode())
        assertEquals(UiText.res(R.string.onboarding_not_an_invite), (vm.state.value as OnboardingState.RelayChoice).error)
        coVerify(exactly = 0) { api.inviteFromMemberCode(any(), any()) }
    }

    @Test
    fun `a scanned invite link still works`() {
        val state = viewModel().scan("$relay/invite#c=K7QXM2PA9TRB&s=$shareCode")
        assertEquals("K7QX-M2PA-9TRB", state.code)
        assertEquals(null, state.inviterCode)
    }

    @Test
    fun `an invite link used after a code forgets the code`() {
        val vm = viewModel()
        vm.scan()
        vm.chooseAnotherRelay()
        vm.submitRelayInput("$relay/invite#c=K7QXM2PA9TRB&s=$shareCode")
        vm.finish()
        assertEquals(null, (vm.state.value as OnboardingState.Complete).yourTurn)
        coVerify(exactly = 0) { verifier.verify(any(), any(), any(), any()) }
    }
}
