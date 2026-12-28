package com.sotto.app.call.group

import com.sotto.app.data.local.dao.GroupDao
import com.sotto.app.data.local.entity.GroupMemberEntity
import com.sotto.app.data.repository.MemberKeys
import com.sotto.app.domain.model.GroupKeyState
import com.sotto.app.domain.model.GroupStatus
import com.sotto.app.util.Diag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Members whose keys couldn't be fetched when they joined: the relay was out of reach, or had answered
 * too many lookups. A message to or from them fetches the keys, but a call may come first, and without
 * them they can't ring this phone or be rung. Only keys the group's admin vouched for are ever taken
 * ([MemberKeys.ensure]).
 */
internal class PendingMembers(
    private val groupDao: GroupDao,
    private val memberKeys: MemberKeys,
    /** Someone's keys turned out not to be those the admin vouched for: the chat says so. */
    private val onMismatch: suspend (groupId: String, userId: String) -> Unit,
) {
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Before a call: everyone still missing in [groupId], side by side, for at most [atMostMs]. */
    suspend fun fetchAll(groupId: String, atMostMs: Long) {
        val missing = missingIn(groupId).ifEmpty { return }
        withTimeoutOrNull(atMostMs) { coroutineScope { missing.forEach { launch { fetch(it) } } } }
    }

    /** While there's time: one after the other. Goes on until cancelled, as people can join meanwhile. */
    suspend fun fetchSlowly(groupId: String, gapMs: Long, againMs: Long) {
        while (true) {
            for (member in missingIn(groupId)) {
                fetch(member)
                delay(gapMs)
            }
            delay(againMs)
        }
    }

    /**
     * [userId], of whom no keys are stored, sent a call signal: fetches them if a group the user is in
     * misses them, until one try succeeds. For anyone else nothing is looked up. [waits]: before each
     * try. [known]: called first, when they are such a member; the tries can take a while.
     */
    suspend fun fetchSender(userId: String, waits: LongArray, known: () -> Unit) {
        val missing = groupDao.getMemberships(userId).filter { it.isMissing() && isActive(it.groupId) }.ifEmpty { return }
        known()
        for (wait in waits) {
            delay(wait)
            missing.forEach { fetch(it) }
            if (missing.any { groupDao.getMember(it.groupId, it.userId)?.isMissing() != true }) return
        }
    }

    /** The same for a member of [groupId] whose keys are stored, but not yet matched to that group's list. */
    suspend fun fetchMember(groupId: String, userId: String, waits: LongArray) {
        for (wait in waits) {
            val member = groupDao.getMember(groupId, userId)?.takeIf { it.isMissing() } ?: return
            delay(wait)
            fetch(member)
        }
    }

    private suspend fun missingIn(groupId: String) =
        if (isActive(groupId)) groupDao.getMembers(groupId).filter { it.isMissing() } else emptyList()

    private suspend fun isActive(groupId: String) = groupDao.get(groupId)?.status == GroupStatus.ACTIVE.wire

    private fun GroupMemberEntity.isMissing() = status == "active" && keyState == GroupKeyState.PENDING.wire

    private suspend fun fetch(member: GroupMemberEntity) = locks.computeIfAbsent(member.userId) { Mutex() }.withLock {
        // Another call signal, or a message, may have brought them meanwhile.
        val now = groupDao.getMember(member.groupId, member.userId)?.takeIf { it.isMissing() } ?: return@withLock
        try {
            val state = memberKeys.ensure(now.userId, now.fingerprint, now.name)
            if (state == GroupKeyState.PENDING) return@withLock
            // Both or neither, also if the time is up just now: nobody would tell of it later.
            withContext(NonCancellable) {
                val changed = groupDao.setPendingKeyState(now.groupId, now.userId, now.fingerprint, state.wire) > 0
                if (changed && state == GroupKeyState.MISMATCH) onMismatch(now.groupId, now.userId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Still missing: a call with the others goes on without them.
            Diag.i("GroupCall", "A member's keys not fetched: ${e::class.simpleName}: ${e.message}")
        }
    }
}
