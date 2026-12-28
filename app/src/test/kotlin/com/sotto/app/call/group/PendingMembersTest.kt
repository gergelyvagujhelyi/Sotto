package com.sotto.app.call.group

import com.sotto.app.data.local.dao.GroupDao
import com.sotto.app.data.local.entity.GroupEntity
import com.sotto.app.data.local.entity.GroupMemberEntity
import com.sotto.app.data.repository.FakeGroupDao
import com.sotto.app.data.repository.MemberKeys
import com.sotto.app.domain.model.GroupKeyState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PendingMembersTest {
    private val group = mockk<GroupEntity> { every { status } returns "active" }
    private val fake = FakeGroupDao()
    private val dao = object : GroupDao by fake {
        override suspend fun get(id: String): GroupEntity? = group.takeIf { id == "g" }
    }
    private val keys = mockk<MemberKeys>()
    private val mismatches = mutableListOf<String>()
    private val pending = PendingMembers(dao, keys) { _, userId -> mismatches += userId }

    private fun member(id: String, state: String = "pending", status: String = "active", fingerprint: String = "fp-$id") = GroupMemberEntity(
        groupId = "g", userId = id, name = id, role = "member", status = status, fingerprint = fingerprint, vouchedTrust = "unverified", keyState = state,
    )

    private suspend fun state(id: String) = dao.getMember("g", id)?.keyState

    @Test
    fun `before a call everyone still missing is fetched, side by side`() = runTest {
        dao.upsertMembers(listOf(member("a"), member("b"), member("c", "ok"), member("d", "mismatch"), member("e", status = "invited")))
        coEvery { keys.ensure(any(), any(), any()) } coAnswers { delay(1_000); GroupKeyState.OK }
        pending.fetchAll("g", 3_000)
        assertEquals(1_000L, currentTime)
        assertEquals(listOf("ok", "ok", "ok", "mismatch", "pending"), listOf("a", "b", "c", "d", "e").map { state(it) })
        coVerify(exactly = 2) { keys.ensure(any(), any(), any()) }
    }

    @Test
    fun `a call doesn't wait long for a relay that doesn't answer`() = runTest {
        dao.upsertMembers(listOf(member("a")))
        coEvery { keys.ensure(any(), any(), any()) } coAnswers { delay(60_000); GroupKeyState.OK }
        pending.fetchAll("g", 3_000)
        assertEquals(3_000L, currentTime)
        assertEquals("pending", state("a"))
    }

    @Test
    fun `one that goes wrong doesn't keep the others out`() = runTest {
        dao.upsertMembers(listOf(member("a"), member("b")))
        coEvery { keys.ensure("a", any(), any()) } throws IllegalStateException("odd")
        coEvery { keys.ensure("b", any(), any()) } returns GroupKeyState.OK
        pending.fetchAll("g", 3_000)
        assertEquals(listOf("pending", "ok"), listOf("a", "b").map { state(it) })
    }

    @Test
    fun `a ring from someone missing is tried again until the relay answers`() = runTest {
        dao.upsertMembers(listOf(member("a")))
        coEvery { keys.ensure("a", "fp-a", "a") } returnsMany listOf(GroupKeyState.PENDING, GroupKeyState.PENDING, GroupKeyState.OK)
        var knownAt = -1L
        pending.fetchSender("a", longArrayOf(0, 2_000, 5_000, 10_000)) { knownAt = currentTime }
        // The relay waits only 3 seconds to hear that the ring was read.
        assertEquals(0L, knownAt)
        assertEquals(7_000L, currentTime)
        assertEquals("ok", state("a"))
    }

    @Test
    fun `nothing is looked up for a stranger, or a member whose keys are here`() = runTest {
        dao.upsertMembers(listOf(member("a", "ok")))
        val waits = longArrayOf(0, 2_000)
        pending.fetchSender("a", waits) { fail("nothing is missing") }
        pending.fetchSender("stranger", waits) { fail("not a member") }
        pending.fetchMember("g", "a", waits)
        pending.fetchMember("g", "stranger", waits)
        assertEquals(0L, currentTime)
        coVerify(exactly = 0) { keys.ensure(any(), any(), any()) }
    }

    @Test
    fun `keys fetched for an older list don't count for the new one`() = runTest {
        dao.upsertMembers(listOf(member("a")))
        coEvery { keys.ensure(any(), any(), any()) } coAnswers {
            dao.upsertMembers(listOf(member("a", fingerprint = "new")))
            GroupKeyState.OK
        }
        pending.fetchAll("g", 3_000)
        assertEquals("pending", state("a"))
    }

    @Test
    fun `with the chat open it goes on, also for who joins later`() = runTest {
        dao.upsertMembers(listOf(member("a"), member("b")))
        coEvery { keys.ensure("a", any(), any()) } returns GroupKeyState.OK
        coEvery { keys.ensure("b", any(), any()) } returnsMany listOf(GroupKeyState.PENDING, GroupKeyState.OK)
        backgroundScope.launch { pending.fetchSlowly("g", 1_000, 20_000) }
        advanceTimeBy(30_000)
        assertEquals(listOf("ok", "ok"), listOf("a", "b").map { state(it) })
        // Someone who joins later.
        coEvery { keys.ensure("c", any(), any()) } returns GroupKeyState.OK
        dao.upsertMembers(listOf(member("c")))
        advanceTimeBy(21_000)
        assertEquals("ok", state("c"))
    }

    @Test
    fun `keys that aren't the vouched ones are told of once`() = runTest {
        dao.upsertMembers(listOf(member("a")))
        coEvery { keys.ensure(any(), any(), any()) } returns GroupKeyState.MISMATCH
        repeat(2) { pending.fetchAll("g", 3_000) }
        assertEquals("mismatch", state("a"))
        assertEquals(listOf("a"), mismatches)
    }

    @Test
    fun `a mismatch is told of though the time is up`() = runTest {
        dao.upsertMembers(listOf(member("a")))
        coEvery { keys.ensure(any(), any(), any()) } returns GroupKeyState.MISMATCH
        val told = mutableListOf<String>()
        val slow = PendingMembers(dao, keys) { _, userId ->
            delay(5_000)
            told += userId
        }
        slow.fetchAll("g", 3_000)
        assertEquals("mismatch", state("a"))
        assertEquals(listOf("a"), told)
    }
}
