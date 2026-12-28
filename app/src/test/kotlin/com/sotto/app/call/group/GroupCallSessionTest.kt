package com.sotto.app.call.group

import com.sotto.app.call.FreshKeys
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Several simulated phones in one group call, with a network between them that can be slow or gone. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupCallSessionTest {
    private val group = "0123456789abcdef0123456789abcdef"

    private inner class Net(val scope: TestScope, vararg names: String) {
        val members = names.toMutableSet()
        val phones = names.associateWith { Phone(it) }
        /** Phones whose signals and connections are gone. */
        val off = mutableSetOf<String>()
        /** Whose connections never come up, though their signals do. */
        val noAudio = mutableSetOf<String>()
        var delayMs: (from: String, to: String) -> Long = { _, _ -> 50 }
        val open = mutableSetOf<Set<String>>()
        operator fun get(name: String) = phones.getValue(name)

        inner class Phone(val name: String) : GroupCallWorld {
            var session: GroupCallSession? = null
            var rang = false
            /** Somebody said the call is over. */
            var toldOver = false
            var calls = 0
            /** The room its bar would show; null: no call. */
            var bar: GroupCallRoom? = null
            val view get() = session!!.view.value
            val connected get() = view.people.filter { it.status == PersonStatus.CONNECTED }.map { it.userId }.toSet()

            var blocked = emptySet<String>()
            override fun members() = this@Net.members - name - blocked
            override fun now() = scope.currentTime + 1
            private fun payload(kind: String) = GroupCallPayload(kind = kind, groupId = group, sentAt = now())
            override fun send(to: String, payload: GroupCallPayload) {
                val wire = GroupCallCodec.encode(payload)
                scope.backgroundScope.launch {
                    delay(delayMs(name, to))
                    if (name !in off && to !in off && name !in this@Net[to].blocked) this@Net[to].receive(name, checkNotNull(GroupCallCodec.decode(wire)) { "malformed: $wire" })
                }
            }

            fun start() {
                session = GroupCallSession.start(name, group, "c.1", this, scope.backgroundScope)
            }

            fun receive(from: String, p: GroupCallPayload) {
                if (p.kind == GroupCallPayload.STATE && p.room("c.1") == null) toldOver = true
                if (p.kind == GroupCallPayload.STATE) bar = p.room("c.1")
                if (p.kind == GroupCallPayload.LEAVE) bar = bar?.without(from)?.takeIf { it.seated.isNotEmpty() }
                val current = session
                if (p.kind == GroupCallPayload.ASK) {
                    if (current?.view?.value?.phase == GroupCallPhase.IN) send(from, payload(GroupCallPayload.STATE).copy(seated = current.seated.toWire()))
                    return
                }
                if (p.kind == GroupCallPayload.RING && current == null) {
                    rang = true
                    session = GroupCallSession.invited(name, group, p.room("c.1")!!, this, scope.backgroundScope)
                } else {
                    current?.onSignal(from, p)
                }
            }

            /** Opens the call from the bar, which this phone set itself as it left (GroupCalls). */
            fun comeBack() {
                bar = bar ?: session!!.seated.without(name)
                session = GroupCallSession.invited(name, group, bar!!, this, scope.backgroundScope).also { it.join() }
            }

            override fun link(userId: String) = object : GroupLink {
                private val pair = setOf(name, userId)
                override fun call() {
                    calls++
                    send(userId, signal(GroupCallPayload.OFFER))
                }

                override fun onSignal(payload: GroupCallPayload) {
                    if (payload.kind == GroupCallPayload.OFFER) send(userId, signal(GroupCallPayload.ANSWER))
                    if (name in noAudio || userId in noAudio) return
                    if (payload.kind == GroupCallPayload.OFFER || payload.kind == GroupCallPayload.ANSWER) {
                        open += pair
                        session!!.onLink(userId, up = true)
                    }
                }

                override fun close() {
                    if (open.remove(pair)) this@Net[userId].session?.onLink(name, up = false)
                }

                private fun signal(kind: String) =
                    GroupCallPayload(kind = kind, groupId = group, sentAt = now(), sdp = "v=0", fresh = FreshKeys(1, "x", "k"))
            }
        }

        fun lose(name: String) {
            off += name
            for (pair in open.filter { name in it }) this[(pair - name).single()].session!!.onLink(name, up = false)
        }
    }

    private fun TestScope.net(vararg names: String) = Net(this, *names)
    private fun TestScope.wait(ms: Long) = advanceTimeBy(ms)

    @Test
    fun `everyone rings, and those who answer all hear each other`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david")
        net["astrid"].start()
        wait(200)
        assertTrue(listOf("bjorn", "cecilia", "david").all { net[it].rang })
        assertEquals(3, net["astrid"].view.people.count { it.status == PersonStatus.RINGING })
        for (n in listOf("bjorn", "cecilia", "david")) {
            net[n].session!!.join()
            wait(1_000)
        }
        for (n in net.members) assertEquals(net.members - n, net[n].connected)
        assertEquals(6, net.phones.values.sumOf { it.calls })
        assertNotNull(net["david"].view.connectedAt)
    }

    @Test
    fun `two answer at the same moment for the last place, one gets it and the other is told it is full`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david", "elsa")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        wait(1_000)
        net["david"].session!!.join()
        net["elsa"].session!!.join()
        wait(1_000)
        val (inCall, out) = listOf("david", "elsa").partition { net[it].view.phase == GroupCallPhase.IN }
        assertEquals(1, inCall.size)
        assertEquals(GroupCallEnding.FULL, net[out.single()].view.ending)
        for (n in net.members - out.single()) assertEquals(3, net[n].connected.size)
    }

    @Test
    fun `phones still ringing stop once the call is full`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david", "elsa")
        net["astrid"].start()
        wait(200)
        listOf("bjorn", "cecilia", "david").forEach { net[it].session!!.join() }
        wait(1_000)
        assertEquals(GroupCallEnding.FULL, net["elsa"].view.ending)
        assertTrue(net["elsa"].bar!!.isFull)
    }

    @Test
    fun `all three answer at once and still hear each other`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david")
        // The news of a seat travels slower than the call that follows it.
        net.delayMs = { from, to -> if (from == "astrid" && to == "bjorn") 900 else 30 }
        net["astrid"].start()
        wait(1_000)
        listOf("bjorn", "cecilia", "david").forEach { net[it].session!!.join() }
        wait(5_000)
        for (n in net.members) assertEquals(n, net.members - n, net[n].connected)
    }

    @Test
    fun `nobody answers`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(GroupCallSession.RING_MS + 1_000)
        assertEquals(GroupCallEnding.NO_ANSWER, net["astrid"].view.ending)
        assertEquals(GroupCallPhase.OVER, net["bjorn"].view.phase)
    }

    @Test
    fun `everyone declines, and the call ends at once`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.leave()
        wait(200)
        assertEquals(GroupCallPhase.IN, net["astrid"].view.phase)
        net["cecilia"].session!!.leave()
        wait(200)
        assertEquals(GroupCallEnding.NO_ANSWER, net["astrid"].view.ending)
    }

    @Test
    fun `the caller hangs up before anyone answers, and the phones stop ringing`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["astrid"].session!!.leave()
        wait(200)
        assertEquals(GroupCallEnding.OVER, net["bjorn"].view.ending)
        assertEquals(GroupCallEnding.OVER, net["cecilia"].view.ending)
    }

    @Test
    fun `the one who started leaves, the others go on, and a late one still gets in`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(500)
        net["cecilia"].session!!.join()
        wait(500)
        net["astrid"].session!!.leave()
        wait(500)
        assertEquals(setOf("cecilia"), net["bjorn"].connected)
        net["david"].session!!.join()
        wait(1_000)
        assertEquals(setOf("bjorn", "cecilia"), net["david"].connected)
        assertEquals(setOf("bjorn", "david"), net["cecilia"].connected)
    }

    @Test
    fun `someone who left comes back from the bar`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        wait(1_000)
        net["astrid"].session!!.leave()
        wait(1_000)
        assertEquals(setOf("bjorn", "cecilia"), net["bjorn"].session!!.seated.seated.map { it.userId }.toSet())
        net["astrid"].comeBack()
        wait(1_000)
        for (n in net.members) assertEquals(net.members - n, net[n].connected)
    }

    @Test
    fun `one phone dies, the others drop it after a while and go on`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        wait(1_000)
        net.lose("astrid")
        wait(100)
        assertEquals(PersonStatus.LOST, net["bjorn"].view.people.single { it.userId == "astrid" }.status)
        wait(GroupCallSession.LOSS_MS + 500)
        assertEquals(listOf("cecilia"), net["bjorn"].view.people.map { it.userId })
        assertEquals(setOf("bjorn", "cecilia"), net["bjorn"].session!!.seated.seated.map { it.userId }.toSet())
    }

    @Test
    fun `the seat giver has died, and someone who wants in still gets a seat`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        wait(1_000)
        net.lose("astrid")
        net["david"].session!!.join()
        wait(15_000)
        assertEquals(setOf("bjorn", "cecilia"), net["david"].connected)
    }

    @Test
    fun `also when the others haven't noticed yet that the seat giver is gone`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        wait(1_000)
        net.off += "astrid"
        net["david"].session!!.join()
        wait(9_000)
        // Only one of them has noticed when david asks again.
        net["bjorn"].session!!.onLink("astrid", up = false)
        wait(6_000)
        assertEquals(setOf("bjorn", "cecilia"), net["david"].connected)
        assertTrue("david" in net["cecilia"].connected)
    }

    @Test
    fun `someone who got a seat and is never heard of again goes after a while`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(1_000)
        net["cecilia"].session!!.join()
        wait(60)
        net.off += "cecilia"
        wait(500)
        assertTrue(net["bjorn"].view.people.any { it.userId == "cecilia" })
        wait(GroupCallSession.CONNECT_MS + 1_000)
        assertEquals(listOf("astrid"), net["bjorn"].view.people.map { it.userId })
        assertEquals(setOf("bjorn"), net["astrid"].connected)
    }

    @Test
    fun `the last one left waits a moment, then the call ends for all`() = runTest {
        val net = net("astrid", "bjorn")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(500)
        net["bjorn"].session!!.leave()
        wait(500)
        assertEquals(GroupCallPhase.IN, net["astrid"].view.phase)
        wait(GroupCallSession.ALONE_MS + 500)
        assertEquals(GroupCallEnding.OVER, net["astrid"].view.ending)
        assertEquals(null, net["bjorn"].bar)
    }

    @Test
    fun `everyone leaves at the same moment, and no phone keeps the bar`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        net["david"].session!!.leave()
        wait(1_000)
        assertEquals(3, net["david"].bar!!.seated.size)
        listOf("astrid", "bjorn", "cecilia").forEach { net[it].session!!.leave() }
        wait(1_000)
        assertNull(net["david"].bar)
    }

    @Test
    fun `of two calls started at once, the one that gives way leaves nothing behind`() = runTest {
        val net = net("astrid", "bjorn")
        net["astrid"].start()
        assertTrue(net["astrid"].session!!.isUnsettled)
        wait(200)
        net["bjorn"].session!!.join()
        wait(1_000)
        assertFalse("Someone is in: it stays", net["astrid"].session!!.isUnsettled)
        val other = net("cecilia", "david")
        other["cecilia"].start()
        other["cecilia"].session!!.giveWay()
        wait(200)
        assertEquals(GroupCallEnding.GAVE_WAY, other["cecilia"].view.ending)
        assertEquals(GroupCallPhase.OVER, other["david"].view.phase)
    }

    @Test
    fun `someone on a slow line gets in, from whoever answers`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net.delayMs = { from, to -> if ("bjorn" in setOf(from, to)) 4_000 else 50 }
        net["bjorn"].session!!.join()
        wait(1_000)
        net["cecilia"].session!!.join()
        wait(30_000)
        for (n in net.members) assertEquals(net.members - n, net[n].connected)
    }

    @Test
    fun `someone whose app restarted in the call comes back and is heard by all`() = runTest {
        for (who in listOf("astrid", "bjorn", "cecilia")) {
            val net = net("astrid", "bjorn", "cecilia")
            net["astrid"].start()
            wait(200)
            net["bjorn"].session!!.join()
            wait(500)
            net["cecilia"].session!!.join()
            wait(1_000)
            val bar = (net.members - who).first().let { net[it].session!!.seated.without(who) }
            // Gone without a word, and back before the others gave up on them.
            net[who].bar = bar
            net.open.removeAll { who in it }
            net[who].comeBack()
            wait(2_000)
            for (n in net.members) assertEquals("$who back, $n", net.members - n, net[n].connected)
            assertEquals(who, net[who].session!!.seated.seated.maxByOrNull { it.seat }!!.userId)
            assertEquals(1, net.phones.values.map { it.session!!.seated.seatGiver }.toSet().size)
            wait(GroupCallSession.LOSS_MS + 1_000)
            for (n in net.members) assertEquals("$who still there, $n", net.members - n, net[n].connected)
        }
    }

    @Test
    fun `someone who blocked the one who gives out seats still gets in, and tells them nothing`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["cecilia"].session!!.join()
        wait(1_000)
        net["bjorn"].blocked = setOf("astrid")
        net["bjorn"].session!!.join()
        wait(2_000)
        assertEquals(setOf("cecilia"), net["bjorn"].connected)
        assertEquals(1, net["bjorn"].calls)
        assertEquals(setOf("astrid", "bjorn"), net["cecilia"].connected)
        // Nor does the blocked one keep the call open here once the others have gone.
        assertEquals(listOf("cecilia"), net["bjorn"].view.people.map { it.userId })
        net["astrid"].session!!.leave()
        net["cecilia"].session!!.leave()
        wait(GroupCallSession.ALONE_MS + 500)
        assertEquals(GroupCallPhase.OVER, net["bjorn"].view.phase)
    }

    @Test
    fun `someone the seat giver doesn't hear gets a seat from the next`() = runTest {
        val net = net("astrid", "bjorn", "david")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(1_000)
        // Astrid's phone hasn't got the list with David in it, say.
        net["astrid"].blocked = setOf("david")
        net["david"].session!!.join()
        wait(15_000)
        assertTrue("bjorn" in net["david"].connected)
    }

    @Test
    fun `someone who came in meanwhile and was never heard of doesn't keep the call open`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        // Bjorn's seat comes late, with cecilia, whose phone then dies before it calls.
        net.delayMs = { from, to -> if (from == "astrid" && to == "bjorn") 2_000 else if (from == "cecilia" && to == "bjorn") 60_000 else 50 }
        net["bjorn"].session!!.join()
        net["bjorn"].session!!.onSignal(
            "astrid",
            GroupCallPayload(
                kind = GroupCallPayload.SEAT, groupId = group, sentAt = 1,
                seated = listOf("astrid", "bjorn", "cecilia").mapIndexed { i, id -> GroupCallPayload.Seat(id, i + 1) },
            ),
        )
        net.off += "cecilia"
        wait(GroupCallSession.CONNECT_MS + 500)
        assertEquals(listOf("astrid"), net["bjorn"].view.people.map { it.userId })
    }

    @Test
    fun `someone cut off doesn't end the call for the group's bars`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        net["david"].session!!.leave()
        wait(1_000)
        for (other in listOf("astrid", "cecilia")) net["bjorn"].session!!.onLink(other, up = false)
        wait(GroupCallSession.LOSS_MS + GroupCallSession.ALONE_MS + 1_000)
        assertEquals(GroupCallPhase.OVER, net["bjorn"].view.phase)
        assertEquals(setOf("astrid", "cecilia"), net["david"].bar!!.seated.map { it.userId }.toSet())
        assertEquals(setOf("cecilia"), net["astrid"].connected)
    }

    @Test
    fun `cancelled while joining, nobody keeps them on the bar`() = runTest {
        val net = net("astrid", "bjorn", "david")
        net["astrid"].start()
        wait(200)
        net["david"].session!!.leave()
        net["bjorn"].session!!.join()
        wait(75)
        net["bjorn"].session!!.leave()
        wait(1_000)
        assertFalse(net["david"].bar?.has("bjorn") == true)
        assertFalse(net["astrid"].session!!.seated.has("bjorn"))
    }

    @Test
    fun `a place taken before everyone heard that it was free`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david", "elsa")
        net["astrid"].start()
        wait(200)
        for (n in listOf("bjorn", "cecilia", "david")) {
            net[n].session!!.join()
            wait(500)
        }
        val room = net["astrid"].session!!.seated.without("david")
        net.delayMs = { from, to -> if (from == "david" && to == "bjorn") 3_000 else 50 }
        net["david"].session!!.leave()
        wait(500)
        net["elsa"].bar = room
        net["elsa"].comeBack()
        wait(5_000)
        assertEquals(setOf("astrid", "bjorn", "cecilia"), net["elsa"].connected)
        assertEquals(setOf("astrid", "cecilia", "elsa"), net["bjorn"].connected)
    }

    @Test
    fun `the ringing runs out after someone was there, which is not no answer`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(1_000)
        net["bjorn"].session!!.leave()
        wait(GroupCallSession.RING_MS - 1_000)
        assertEquals(GroupCallPhase.IN, net["astrid"].view.phase)
        wait(GroupCallSession.ALONE_MS + 500)
        assertEquals(GroupCallEnding.OVER, net["astrid"].view.ending)
    }

    @Test
    fun `someone removed from the group is out of its call`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        wait(1_000)
        net.members -= "cecilia"
        net["astrid"].session!!.onMembersChanged()
        net["bjorn"].session!!.onMembersChanged()
        wait(500)
        assertEquals(setOf("bjorn"), net["astrid"].connected)
        assertEquals(setOf("astrid"), net["bjorn"].connected)
    }

    @Test
    fun `a stranger can't come in or end the call`() = runTest {
        val net = net("astrid", "bjorn")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(500)
        val p = GroupCallPayload(kind = GroupCallPayload.JOIN, groupId = group, sentAt = 1)
        net["astrid"].session!!.onSignal("stranger", p)
        net["astrid"].session!!.onSignal("stranger", p.copy(kind = GroupCallPayload.STATE, seated = emptyList()))
        wait(500)
        assertEquals(setOf("bjorn"), net["astrid"].connected)
        assertEquals(2, net["astrid"].session!!.seated.seated.size)
    }

    @Test
    fun `the others see who is muted, also someone who comes in later`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(500)
        net["bjorn"].session!!.setMuted(true)
        wait(200)
        assertTrue(net["astrid"].view.people.single { it.userId == "bjorn" }.muted)
        net["cecilia"].session!!.join()
        wait(1_000)
        assertTrue(net["cecilia"].view.people.single { it.userId == "bjorn" }.muted)
    }

    @Test
    fun `someone whose keys come only during the call is heard then`() = runTest {
        val net = Net(this, "a", "c", "d")
        // c doesn't have d's keys.
        net["c"].blocked = setOf("d")
        net["a"].start()
        advanceTimeBy(1_000)
        net["c"].session!!.join()
        advanceTimeBy(2_000)
        net["d"].session!!.join()
        advanceTimeBy(2_000)
        assertEquals(setOf("a"), net["c"].connected)
        // The keys come: d called this phone when it came in, and that signal is sent again.
        net["c"].blocked = emptySet()
        net["c"].session!!.onMembersChanged()
        advanceTimeBy(1_000)
        assertTrue("d" in net["c"].view.people.map { it.userId })
    }

    @Test
    fun `someone already in the call is called once their keys come`() = runTest {
        val net = Net(this, "a", "u", "c")
        net["c"].blocked = setOf("u")
        net["a"].start()
        advanceTimeBy(1_000)
        net["u"].session!!.join()
        advanceTimeBy(2_000)
        net["c"].session!!.join()
        advanceTimeBy(2_000)
        assertEquals(setOf("a"), net["c"].connected)
        net["c"].blocked = emptySet()
        net["c"].session!!.onMembersChanged()
        advanceTimeBy(2_000)
        assertEquals(setOf("a", "u"), net["c"].connected)
        assertEquals(setOf("a", "c"), net["u"].connected)
    }

    @Test
    fun `someone who left before their keys came isn't shown`() = runTest {
        val net = Net(this, "a", "b", "u", "c")
        net["c"].blocked = setOf("u")
        net["a"].start()
        advanceTimeBy(1_000)
        for (name in listOf("b", "u", "c")) {
            net[name].session!!.join()
            advanceTimeBy(2_000)
        }
        net["u"].session!!.leave()
        advanceTimeBy(1_000)
        net["c"].blocked = emptySet()
        net["c"].session!!.onMembersChanged()
        advanceTimeBy(1_000)
        assertEquals(setOf("a", "b"), net["c"].view.people.map { it.userId }.toSet())
    }

    @Test
    fun `a phone that was off hears of the call within two minutes`() = runTest {
        val net = Net(this, "a", "b", "c")
        net.off += "c"
        net["a"].start()
        advanceTimeBy(1_000)
        net["b"].session!!.join()
        advanceTimeBy(5_000)
        net.off -= "c"
        assertNull(net["c"].bar)
        advanceTimeBy(GroupCallSession.TELL_AGAIN_MS)
        assertEquals(setOf("a", "b"), net["c"].bar?.seated?.map { it.userId }?.toSet())
    }

    @Test
    fun `whoever is in the call stays in it, though their keys come after the others left`() = runTest {
        val net = Net(this, "a", "c", "b")
        net["b"].blocked = setOf("a")
        net["a"].start()
        advanceTimeBy(1_000)
        net["c"].session!!.join()
        advanceTimeBy(2_000)
        net["b"].session = GroupCallSession.invited("b", group, net["c"].session!!.seated, net["b"], backgroundScope).also { it.join() }
        advanceTimeBy(15_000)
        assertEquals(setOf("c"), net["b"].connected)
        net["c"].session!!.leave()
        advanceTimeBy(1_000)
        net["b"].blocked = emptySet()
        net["b"].session!!.onMembersChanged()
        advanceTimeBy(5_000)
        assertEquals(setOf("a"), net["b"].connected)
        assertEquals(setOf("b"), net["a"].connected)
    }

    @Test
    fun `a member whose keys come while the group still rings is rung too`() = runTest {
        val net = Net(this, "a", "b", "c")
        net["a"].blocked = setOf("c")
        net["a"].start()
        advanceTimeBy(4_000)
        assertFalse(net["c"].rang)
        net["a"].blocked = emptySet()
        net["a"].session!!.onMembersChanged()
        advanceTimeBy(1_000)
        assertTrue(net["c"].rang)
    }

    @Test
    fun `two who lost each other, but still hear a third, find each other again`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        wait(1_000)
        net["bjorn"].session!!.onLink("astrid", up = false)
        net["astrid"].session!!.onLink("bjorn", up = false)
        wait(GroupCallSession.LOSS_MS - 1_000)
        assertEquals(setOf("cecilia"), net["bjorn"].connected)
        wait(GroupCallSession.TELL_AGAIN_MS + 2_000)
        for (name in listOf("astrid", "bjorn", "cecilia")) assertEquals(net.members - name, net[name].connected)
        // And they agree on who has been in it longest.
        assertEquals(1, net.members.map { net[it].session!!.seated.seated.associate { s -> s.userId to s.seat } }.toSet().size)
    }

    @Test
    fun `someone cut off knows whom to ask about the call`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        net["cecilia"].session!!.join()
        wait(1_000)
        assertNull(net["astrid"].session!!.cutOffFrom)
        for (other in listOf("bjorn", "cecilia")) net["astrid"].session!!.onLink(other, up = false)
        wait(GroupCallSession.LOSS_MS + GroupCallSession.ALONE_MS + 1_000)
        assertEquals(GroupCallPhase.OVER, net["astrid"].view.phase)
        assertEquals(net.members, net["astrid"].session!!.cutOffFrom!!.seated.map { it.userId }.toSet())
    }

    @Test
    fun `news from before someone left doesn't bring them back, but coming back does`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(1_000)
        net["cecilia"].session!!.join()
        wait(1_000)
        val old = net["astrid"].session!!.seated
        net["cecilia"].session!!.leave()
        wait(500)
        net["bjorn"].receive("astrid", GroupCallPayload(kind = GroupCallPayload.STATE, groupId = net["bjorn"].session!!.groupId, sentAt = 1, seated = old.toWire()))
        wait(100)
        assertEquals(listOf("astrid"), net["bjorn"].view.people.map { it.userId })
        net["cecilia"].comeBack()
        wait(2_000)
        for (name in net.members) assertEquals(net.members - name, net[name].connected)
    }

    @Test
    fun `nobody answers on a bad line - the call isn't said to be over`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net.off += "bjorn"
        net["bjorn"].session!!.join()
        wait(60_000)
        assertEquals(GroupCallEnding.FAILED, net["bjorn"].view.ending)
        assertTrue(net["bjorn"].session!!.seated.has("astrid"))
    }

    @Test
    fun `someone still heard isn't pushed out by a newcomer`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david", "elin")
        net["astrid"].start()
        wait(200)
        for (name in listOf("bjorn", "cecilia", "david")) {
            net[name].session!!.join()
            wait(1_000)
        }
        assertEquals(3, net["bjorn"].connected.size)
        val told = net["astrid"].session!!.seated.without("cecilia").let { room ->
            room.copy(seated = room.seated + Seated("elin", 5))
        }
        val news = GroupCallPayload(kind = GroupCallPayload.STATE, groupId = net["bjorn"].session!!.groupId, sentAt = 1, seated = told.toWire())
        net["bjorn"].receive("astrid", news)
        wait(100)
        assertEquals(setOf("astrid", "cecilia", "david"), net["bjorn"].connected)
        // She leaves: now there's a place.
        net["cecilia"].session!!.leave()
        wait(200)
        assertTrue(net["bjorn"].view.people.any { it.userId == "elin" })
    }

    @Test
    fun `once the call was full nobody is shown as ringing any more`() = runTest {
        val net = net("astrid", "bjorn", "cecilia", "david", "elin")
        net["astrid"].start()
        wait(200)
        for (name in listOf("bjorn", "cecilia", "david")) net[name].session!!.join()
        wait(1_000)
        net["david"].session!!.leave()
        wait(500)
        assertEquals(setOf("bjorn", "cecilia"), net["astrid"].view.people.map { it.userId }.toSet())
        net["bjorn"].session!!.leave()
        net["cecilia"].session!!.leave()
        wait(GroupCallSession.ALONE_MS + 1_000)
        assertEquals(GroupCallPhase.OVER, net["astrid"].view.phase)
    }

    @Test
    fun `someone who never got a connection still knows of the call`() = runTest {
        val net = net("astrid", "bjorn", "cecilia")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(1_000)
        net.noAudio += "cecilia"
        net["cecilia"].session!!.join()
        wait(GroupCallSession.CONNECT_MS + GroupCallSession.ALONE_MS + 3_000)
        assertEquals(GroupCallEnding.OVER, net["cecilia"].view.ending)
        assertTrue(net["cecilia"].session!!.cutOffFrom!!.has("astrid"))
        assertEquals(setOf("bjorn"), net["astrid"].connected)
    }

    @Test
    fun `someone alone doesn't end the call of people they have blocked`() = runTest {
        val net = net("astrid", "bjorn", "david", "elin", "frida")
        net["astrid"].blocked = setOf("david", "elin")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(1_000)
        // Not rung by her: they come in from the bar. She doesn't hear them, so they turn to Bjorn after a while.
        for (name in listOf("david", "elin")) {
            net[name].session = GroupCallSession.invited(name, group, net["bjorn"].session!!.seated, net[name], backgroundScope).also { it.join() }
            wait(20_000)
        }
        val room = net["bjorn"].session!!.seated
        assertTrue(room.has("david") && room.has("elin"))
        net["bjorn"].session!!.leave()
        wait(GroupCallSession.RING_MS + GroupCallSession.ALONE_MS + 2_000)
        assertEquals(GroupCallPhase.OVER, net["astrid"].view.phase)
        assertEquals(setOf("elin"), net["david"].connected)
        assertFalse(net["frida"].toldOver)
    }

    @Test
    fun `someone given up on who then says they left leaves no call behind`() = runTest {
        val net = net("astrid", "bjorn")
        net["astrid"].start()
        wait(200)
        net["bjorn"].session!!.join()
        wait(1_000)
        net["astrid"].session!!.onLink("bjorn", up = false)
        wait(GroupCallSession.LOSS_MS + 1_000)
        assertTrue(net["astrid"].session!!.cutOffFrom!!.has("bjorn"))
        net["bjorn"].session!!.leave()
        wait(500)
        assertNull(net["astrid"].session!!.cutOffFrom)
    }
}
