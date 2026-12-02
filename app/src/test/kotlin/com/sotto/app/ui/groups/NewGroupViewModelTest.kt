package com.sotto.app.ui.groups

import androidx.lifecycle.SavedStateHandle
import com.sotto.app.domain.model.BlockedUser
import com.sotto.app.domain.model.Contact
import com.sotto.app.domain.model.Conversation
import com.sotto.app.domain.repository.ConversationRepository
import com.sotto.app.domain.repository.GroupRepository
import com.sotto.app.domain.repository.IdentityRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NewGroupViewModelTest {
    private val identities = mockk<IdentityRepository>()
    private val conversations = mockk<ConversationRepository>()
    private val groups = mockk<GroupRepository>()
    private val blocked = MutableStateFlow<List<BlockedUser>>(emptyList())

    private fun contact(id: String, name: String) =
        Contact(userId = id, displayName = name, publicIdentityKey = ByteArray(32), publicSigningKey = ByteArray(32))

    private fun chat(id: String) = mockk<Conversation> {
        every { contactId } returns id
        every { isApproved } returns true
    }

    private val main = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        every { identities.getContacts() } returns flowOf(listOf(contact("u-axel", "Axel"), contact("u-ebba", "Ebba")))
        every { conversations.getConversations() } returns flowOf(listOf(chat("u-axel"), chat("u-ebba")))
        every { conversations.getBlockedUsers() } returns blocked
        coEvery { groups.createGroup(any(), any()) } returns "g-1"
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = NewGroupViewModel(SavedStateHandle(mapOf("groupId" to "new")), identities, conversations, groups)

    @Test
    fun `candidates are null until the contacts have loaded`() {
        val contacts = MutableSharedFlow<List<Contact>>()
        every { identities.getContacts() } returns contacts
        val vm = viewModel()
        val collecting = CoroutineScope(Dispatchers.Main).launch { vm.candidates.collect { } }

        assertNull(vm.candidates.value)
        runBlocking { contacts.emit(listOf(contact("u-ebba", "Ebba"))) }
        assertEquals(listOf("u-ebba"), vm.candidates.value!!.map { it.userId })
        collecting.cancel()
    }

    @Test
    fun `the picks and the name come back after the process is recreated`() {
        val saved = SavedStateHandle(mapOf("groupId" to "new"))
        val first = NewGroupViewModel(saved, identities, conversations, groups)
        val collecting = CoroutineScope(Dispatchers.Main).launch { first.candidates.collect { } }
        first.toggle("u-ebba")
        first.toggle("u-axel")
        first.setTitle("Fika")
        collecting.cancel()

        val again = NewGroupViewModel(saved, identities, conversations, groups)
        assertEquals(listOf("u-ebba", "u-axel"), again.selected.value.toList())
        assertEquals("Fika", again.title.value)
    }

    @Test
    fun `picks don't change while the group is being made`() {
        val gate = CompletableDeferred<String>()
        coEvery { groups.createGroup(any(), any()) } coAnswers { gate.await() }
        val vm = viewModel()
        val collecting = CoroutineScope(Dispatchers.Main).launch { vm.candidates.collect { } }
        vm.toggle("u-ebba")
        vm.setTitle("Fika")
        vm.create { }

        vm.toggle("u-ebba")
        vm.toggle("u-axel")
        assertEquals(setOf("u-ebba"), vm.selected.value)
        gate.complete("g-1")
        collecting.cancel()
    }

    @Test
    fun `someone blocked after being picked is not put in the group`() {
        val vm = viewModel()
        val collecting = CoroutineScope(Dispatchers.Main).launch { vm.candidates.collect { } }
        vm.toggle("u-axel")
        vm.toggle("u-ebba")
        vm.setTitle("Fika")

        blocked.value = listOf(BlockedUser(userId = "u-axel", displayName = "Axel"))
        assertEquals(listOf("u-ebba"), vm.candidates.value!!.map { it.userId })

        var created: String? = null
        vm.create { created = it }

        assertEquals("g-1", created)
        coVerify(exactly = 1) { groups.createGroup("Fika", listOf("u-ebba")) }
        collecting.cancel()
    }

    @Test
    fun `while inviting, the people being invited stay in the list`() {
        val members = MutableStateFlow<List<com.sotto.app.domain.model.GroupMember>>(emptyList())
        every { groups.observeMembers("g-1") } returns members
        val gate = CompletableDeferred<Unit>()
        coEvery { groups.invite("g-1", listOf("u-ebba")) } coAnswers {
            // The repository records them as members before the relay has answered.
            members.value = listOf(mockk { every { userId } returns "u-ebba" })
            gate.await()
        }
        val vm = NewGroupViewModel(SavedStateHandle(mapOf("groupId" to "g-1")), identities, conversations, groups)
        val collecting = CoroutineScope(Dispatchers.Main).launch { vm.candidates.collect { } }
        vm.toggle("u-ebba")
        vm.create { }

        assertEquals(listOf("u-axel", "u-ebba"), vm.candidates.value!!.map { it.userId })
        gate.complete(Unit)
        // Done: the screen is closing, and the list doesn't change under it.
        assertEquals(listOf("u-axel", "u-ebba"), vm.candidates.value!!.map { it.userId })
        collecting.cancel()
    }

    @Test
    fun `an invite that fails lets go of the list`() {
        val members = MutableStateFlow<List<com.sotto.app.domain.model.GroupMember>>(emptyList())
        every { groups.observeMembers("g-1") } returns members
        coEvery { groups.invite("g-1", listOf("u-ebba")) } throws IllegalStateException("full")
        val vm = NewGroupViewModel(SavedStateHandle(mapOf("groupId" to "g-1")), identities, conversations, groups)
        val collecting = CoroutineScope(Dispatchers.Main).launch { vm.candidates.collect { } }
        vm.toggle("u-ebba")
        vm.create { }
        members.value = listOf(mockk { every { userId } returns "u-axel" })

        assertEquals(listOf("u-ebba"), vm.candidates.value!!.map { it.userId })
        assertEquals(setOf("u-ebba"), vm.selected.value)
        collecting.cancel()
    }

    @Test
    fun `the list stays held even after the screen stopped watching it for a while`() {
        val members = MutableStateFlow<List<com.sotto.app.domain.model.GroupMember>>(emptyList())
        every { groups.observeMembers("g-1") } returns members
        val gate = CompletableDeferred<Unit>()
        coEvery { groups.invite("g-1", listOf("u-ebba")) } coAnswers {
            members.value = listOf(mockk { every { userId } returns "u-ebba" })
            gate.await()
        }
        val vm = NewGroupViewModel(SavedStateHandle(mapOf("groupId" to "g-1")), identities, conversations, groups)
        var collecting = CoroutineScope(Dispatchers.Main).launch { vm.candidates.collect { } }
        vm.toggle("u-ebba")
        vm.create { }

        // Away in another app for longer than the flow is kept going, then back.
        collecting.cancel()
        main.scheduler.advanceTimeBy(10_000)
        collecting = CoroutineScope(Dispatchers.Main).launch { vm.candidates.collect { } }

        assertEquals(listOf("u-axel", "u-ebba"), vm.candidates.value!!.map { it.userId })
        gate.complete(Unit)
        collecting.cancel()
    }
}
