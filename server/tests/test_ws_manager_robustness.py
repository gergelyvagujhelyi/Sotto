"""Regression tests: a stalled socket must not block delivery for anyone else."""

import asyncio
import json
import time

import pytest

import app.services.websocket_manager as wsm
from app.services.ip_rate_limiter import _is_trusted, _parse_networks
from app.services.websocket_manager import WebSocketManager


class FakeSocket:
    """Socket whose send/close can be made to hang like a peer that stopped reading."""

    def __init__(self, hang: bool = False):
        self.hang = hang
        self.sent: list[str] = []
        self.closed = False

    async def send_text(self, payload: str) -> None:
        if self.hang:
            await asyncio.sleep(3600)
        self.sent.append(payload)

    async def close(self, code: int = 1000, reason: str = "") -> None:
        if self.hang:
            await asyncio.sleep(3600)
        self.closed = True


@pytest.fixture(autouse=True)
def short_timeout(monkeypatch):
    monkeypatch.setattr(wsm, "_SEND_TIMEOUT", 0.05)


async def logged_in(mgr: WebSocketManager, user_id: str, ws) -> None:
    """Register a socket that already got auth_ok and had its flush (of nothing)."""
    await mgr.register(user_id, ws)
    mgr._connections[user_id][ws] = True


async def test_eviction_of_stalled_socket_does_not_block_other_users():
    mgr = WebSocketManager()
    stalled = FakeSocket(hang=True)
    await mgr.register("mallory", stalled)
    for _ in range(wsm.MAX_WS_CONNECTIONS_PER_USER - 1):
        await mgr.register("mallory", FakeSocket())

    victim = FakeSocket()
    await logged_in(mgr, "victim", victim)

    async def evict():
        # 6th connection evicts the stalled one.
        await mgr.register("mallory", FakeSocket())

    started = time.monotonic()
    await asyncio.wait_for(asyncio.gather(evict(), mgr.notify_new_message("victim", "x")), timeout=2)
    assert time.monotonic() - started < 1
    assert victim.sent  # delivery to an unrelated user went through


async def test_send_to_stalled_socket_times_out_and_drops_it():
    mgr = WebSocketManager()
    stalled = FakeSocket(hang=True)
    healthy = FakeSocket()
    await logged_in(mgr, "bob", stalled)
    await logged_in(mgr, "bob", healthy)

    delivered = await asyncio.wait_for(mgr.notify_new_message("bob", "alice"), timeout=2)
    assert delivered
    assert healthy.sent
    assert mgr.connection_count() == 1  # stalled socket was dropped


async def test_disconnect_user_closes_sockets_and_drops_buffered_signals():
    mgr = WebSocketManager()
    ws = FakeSocket()
    await mgr.register("alice", ws)
    await mgr._store_pending_signal("alice", "{}")
    await mgr.disconnect_user("alice", "Keys rotated")
    assert ws.closed
    assert not mgr.is_online("alice")
    assert "alice" not in mgr._pending_call_signals
    assert mgr._pending_signal_bytes == 0


async def test_disconnect_user_also_drops_offers_awaiting_an_answer():
    # The account is deleted (or its keys change) in the seconds before its app answers
    # an offer. The wake task then parks the offer: it must find nothing to buffer.
    mgr = WebSocketManager()
    ws = FakeSocket()
    await logged_in(mgr, "bob", ws)
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer", expect_answer=True)
    await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "ice")
    assert ("bob", "c1") in mgr._unconfirmed

    await mgr.disconnect_user("bob", "Identity deleted")

    assert not mgr.offer_sockets_open("bob", "c1")
    assert await mgr.park_unconfirmed_offer("bob", "c1") is None
    assert "bob" not in mgr._pending_call_signals
    assert mgr._pending_signal_bytes == 0


async def test_buffered_signals_have_a_global_byte_budget(monkeypatch):
    monkeypatch.setattr(wsm, "_MAX_PENDING_SIGNAL_BYTES", 1000)
    mgr = WebSocketManager()
    payload = "x" * 300
    for i in range(10):
        await mgr._store_pending_signal(f"nobody{i}", payload)
    assert mgr._pending_signal_bytes <= 1000
    assert sum(len(v) for v in mgr._pending_call_signals.values()) == 3


def test_trusted_proxies_accept_cidr(monkeypatch):
    import app.services.ip_rate_limiter as rl

    monkeypatch.setattr(rl, "_TRUSTED_NETWORKS", _parse_networks(["127.0.0.1", "172.16.0.0/12", "bogus"]))
    assert _is_trusted("127.0.0.1")
    assert _is_trusted("172.18.0.5")
    assert not _is_trusted("8.8.8.8")
    assert not _is_trusted("unknown")


async def test_stale_token_cleanup_keeps_a_newer_token(monkeypatch):
    import app.database as database
    from app.models.db import Identity
    from app.services.push import _clear_stale_token
    from tests.conftest import test_session

    monkeypatch.setattr(database, "async_session", test_session)
    async with test_session() as db:
        db.add(Identity(user_id="u1", public_signing_key="s", public_identity_key="i",
                        share_code="code1", fcm_token="NEW"))
        await db.commit()

    # A push to the OLD token failed after the app registered NEW.
    await _clear_stale_token("u1", "OLD")
    async with test_session() as db:
        assert (await db.get(Identity, "u1")).fcm_token == "NEW"

    await _clear_stale_token("u1", "NEW")
    async with test_session() as db:
        assert (await db.get(Identity, "u1")).fcm_token is None


async def test_full_signal_buffer_still_takes_the_hangup():
    import json

    mgr = WebSocketManager()
    await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    for i in range(wsm._MAX_PENDING_SIGNALS_PER_USER + 5):
        await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", f"ice{i}")
    await mgr.relay_call_signal("alice", "bob", "call_hangup", "c1", "")

    # The hangup got in, and freed the call's candidates: no use once the call is over.
    types = [json.loads(p)["type"] for _, p in mgr._pending_call_signals["bob"]]
    assert types == ["call_offer", "call_hangup"]
    assert mgr._pending_signal_bytes == sum(len(p) for _, p in mgr._pending_call_signals["bob"])


async def test_full_signal_buffer_still_takes_an_ice_restart():
    import json

    mgr = WebSocketManager()
    await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    for i in range(wsm._MAX_PENDING_SIGNALS_PER_USER + 5):
        await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", f"ice{i}")
    await mgr.relay_call_signal("alice", "bob", "call_ice_restart", "c1", "restart")

    types = [json.loads(p)["type"] for _, p in mgr._pending_call_signals["bob"]]
    assert len(types) == wsm._MAX_PENDING_SIGNALS_PER_USER
    assert types[0] == "call_offer"
    assert types[-1] == "call_ice_restart"


async def test_group_call_signals_give_way_to_a_call_and_a_hangup():
    """A phone out of reach during a group call still gets the call that comes meanwhile."""
    import json

    for last in ("call_offer", "group_ring", "call_hangup"):
        mgr = WebSocketManager()
        for i in range(wsm._MAX_PENDING_GROUP_SIGNALS_PER_USER + 5):
            await mgr.relay_call_signal("alice", "bob", "group_call", "g1", f"s{i}")
        await mgr.relay_call_signal("elsa", "bob", last, "c2", "x")
        kept = [json.loads(p) for _, p in mgr._pending_call_signals["bob"]]
        assert len(kept) == wsm._MAX_PENDING_GROUP_SIGNALS_PER_USER + 1
        assert kept[-1]["type"] == last
        # The newest of the group call stays, the oldest goes.
        assert kept[0]["encrypted_payload"] == "s5"
        assert kept[-2]["encrypted_payload"] == f"s{wsm._MAX_PENDING_GROUP_SIGNALS_PER_USER + 4}"
        assert mgr._pending_signal_bytes == sum(len(p) for _, p in mgr._pending_call_signals["bob"])


async def test_group_call_signals_never_cost_a_waiting_call_its_candidates():
    import json

    limit = wsm._MAX_PENDING_GROUP_SIGNALS_PER_USER
    mgr = WebSocketManager()
    for i in range(limit):
        await mgr.relay_call_signal("alice", "bob", "group_call", "g1", f"s{i}")
    await mgr.relay_call_signal("elsa", "bob", "call_offer", "c2", "offer")
    for i in range(6):
        await mgr.relay_call_signal("elsa", "bob", "call_ice_candidate", "c2", f"ice{i}")
    for i in range(limit):
        await mgr.relay_call_signal("alice", "bob", "group_call", "g1", f"later{i}")
    types = [json.loads(p)["type"] for _, p in mgr._pending_call_signals["bob"]]
    assert types.count("call_offer") == 1 and types.count("call_ice_candidate") == 6
    assert types.count("group_call") == limit
    # A delivery that broke off puts everything back, within the same bounds.
    signals = mgr._pending_call_signals.pop("bob")
    mgr._pending_signal_bytes = 0
    await mgr._requeue_signals("bob", signals)
    assert mgr._pending_call_signals["bob"] == signals
    assert mgr._pending_signal_bytes == sum(len(p) for _, p in mgr._pending_call_signals["bob"])


async def test_ringing_a_large_group_leaves_the_callers_share_for_other_calls():
    mgr = WebSocketManager()
    signal = "x" * 6500
    for i in range(31):
        await mgr.relay_call_signal("alice", f"m{i}", "group_ring", "g1", signal)
    for n in range(12):
        for i in range(31):
            await mgr.relay_call_signal("alice", f"m{i}", "group_call", "g1", f"{n}{signal}")
    # News is no longer kept, but a second ring and an ordinary call are.
    await mgr.relay_call_signal("alice", "m0", "group_ring", "g2", signal)
    await mgr.relay_call_signal("alice", "elsa", "call_offer", "c1", signal)
    assert mgr._offer_kept("m0", "alice", "g2")
    assert mgr._offer_kept("elsa", "alice", "c1")


async def test_calling_a_large_group_off_leaves_the_callers_share_for_other_calls():
    mgr = WebSocketManager()
    signature = "x" * 4700
    for call in range(4):
        for i in range(31):
            await mgr.relay_call_signal("alice", f"m{i}", "group_ring", f"g{call}", "ring")
            await mgr.relay_call_signal("alice", f"m{i}", "call_hangup", f"g{call}", "", pqc_signature=signature)
    kept = [json.loads(p)["type"] for _, p in mgr._pending_call_signals["m30"]]
    assert kept.count("call_hangup") == 4
    await mgr.relay_call_signal("alice", "elsa", "call_offer", "c1", "x" * 10_000)
    assert mgr._offer_kept("elsa", "alice", "c1")
    # The end of any other call still counts as before.
    before = sum(n for _, n in mgr._buffered_by_sender["alice"])
    await mgr.relay_call_signal("alice", "elsa", "call_hangup", "c1", "", pqc_signature=signature)
    assert sum(n for _, n in mgr._buffered_by_sender["alice"]) > before


class BreaksAfter:
    """Socket that takes [ok] messages, then fails every send."""

    def __init__(self, ok: int):
        self.ok = ok
        self.sent: list[str] = []

    async def send_text(self, payload: str) -> None:
        if len(self.sent) >= self.ok:
            raise ConnectionError("socket broke")
        self.sent.append(payload)

    async def close(self, code: int = 1000, reason: str = "") -> None:
        pass


async def _buffer(mgr: WebSocketManager, user: str, types: list[str]) -> list[str]:
    payloads = [f'{{"type": "{t}", "n": {i}}}' for i, t in enumerate(types)]
    for p, t in zip(payloads, types):
        await mgr._store_pending_signal(user, p, t, "alice")
    return payloads


async def test_signals_a_broken_flush_missed_wait_for_the_next_connection():
    mgr = WebSocketManager()
    payloads = await _buffer(mgr, "bob", ["call_offer", "call_ice_candidate", "call_ice_candidate", "call_hangup"])
    total = sum(len(p) for p in payloads)

    broken = BreaksAfter(ok=1)
    await mgr.register("bob", broken)
    await mgr.flush_pending_signals("bob", broken)
    assert broken.sent == payloads[:1]
    assert mgr.connection_count() == 0  # the broken socket was dropped
    # The rest, the one whose send failed included, stays buffered and counted.
    assert [p for _, p in mgr._pending_call_signals["bob"]] == payloads[1:]
    assert mgr._pending_signal_bytes == total - len(payloads[0])

    fresh = FakeSocket()
    await mgr.register("bob", fresh)
    await mgr.flush_pending_signals("bob", fresh)
    assert fresh.sent == payloads[1:]
    assert "bob" not in mgr._pending_call_signals
    assert mgr._pending_signal_bytes == 0


async def test_requeued_signals_go_before_ones_buffered_during_the_flush():
    mgr = WebSocketManager()
    first = await _buffer(mgr, "bob", ["call_offer", "call_ice_candidate"])

    class BuffersMoreThenBreaks(BreaksAfter):
        async def send_text(self, payload: str) -> None:
            await mgr._store_pending_signal("bob", '{"type": "call_hangup"}', "call_hangup", "alice")
            raise ConnectionError("socket broke")

    broken = BuffersMoreThenBreaks(ok=0)
    await mgr.register("bob", broken)
    await mgr.flush_pending_signals("bob", broken)
    queued = [p for _, p in mgr._pending_call_signals["bob"]]
    assert queued == first + ['{"type": "call_hangup"}']
    assert mgr._pending_signal_bytes == sum(len(p) for p in queued)


async def test_a_broken_flush_hands_its_signals_to_the_users_other_socket():
    mgr = WebSocketManager()
    payloads = await _buffer(mgr, "bob", ["call_offer", "call_ice_candidate"])
    broken, other = BreaksAfter(ok=0), FakeSocket()
    await mgr.register("bob", broken)
    await logged_in(mgr, "bob", other)  # connected after; its own flush found nothing

    await mgr.flush_pending_signals("bob", broken)
    assert other.sent == payloads
    assert "bob" not in mgr._pending_call_signals
    assert mgr._pending_signal_bytes == 0


def _call_signal(kind: str, call_id: str, sender: str = "alice") -> str:
    """A buffered call signal as relay_call_signal makes it."""
    return json.dumps({"type": kind, "sender_id": sender, "call_id": call_id, "encrypted_payload": "e", "signature": "s"})


async def _store(mgr: WebSocketManager, user: str, payloads: list[str]) -> None:
    for p in payloads:
        signal = json.loads(p)
        await mgr._store_pending_signal(user, p, signal["type"], signal["sender_id"])


async def test_a_phone_woken_late_still_gets_the_call_with_its_hangup(monkeypatch):
    """A call's push sometimes reaches the phone 30 to 50 s late (seen on 2026-12-07). With signals
    kept for 30 s such a phone got only the caller's hangup: it never rang and showed no missed
    call. Now it gets the offer with the hangup, the offer marked as ended, and shows the call as
    missed without ringing for it."""
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    offer, ice, hangup = (_call_signal(kind, "c1") for kind in ("call_offer", "call_ice_candidate", "call_hangup"))
    await _store(mgr, "bob", [offer, ice])
    clock["now"] = start + 60  # the caller gives up
    await _store(mgr, "bob", [hangup])
    clock["now"] = start + 90  # the push finally wakes the phone

    phone = FakeSocket()
    await mgr.register("bob", phone)
    await mgr.flush_pending_signals("bob", phone)
    assert json.loads(phone.sent[0]) == {**json.loads(offer), "ended": True}
    assert phone.sent[1:] == [hangup]  # the call's ICE candidate went with its hangup
    assert mgr._pending_signal_bytes == 0


async def test_only_offers_whose_caller_hung_up_are_marked_ended():
    """The caller called again right after giving up: the second call must ring. Were the first
    one's offer unmarked, it could set the phone ringing, and the second be answered "busy"."""
    mgr = WebSocketManager()
    first = [_call_signal(kind, "c1") for kind in ("call_offer", "call_ice_candidate", "call_hangup")]
    second = [_call_signal(kind, "c2") for kind in ("call_offer", "call_ice_candidate")]
    # Someone else's call with the same id: alice's hangup doesn't end it.
    other = [_call_signal("call_offer", "c1", sender="carol")]
    await _store(mgr, "bob", first + second + other)

    phone = FakeSocket()
    await mgr.register("bob", phone)
    await mgr.flush_pending_signals("bob", phone)
    ended = [(s["sender_id"], s["call_id"]) for s in map(json.loads, phone.sent) if s.get("ended")]
    assert ended == [("alice", "c1")]
    assert phone.sent[1:] == [first[2]] + second + other  # c1's candidate went with its hangup


async def test_a_broken_flush_keeps_the_signals_as_they_came():
    """The mark is made as a flush sends them: the next flush marks again what's still there."""
    mgr = WebSocketManager()
    call = [_call_signal(kind, "c1") for kind in ("call_offer", "call_hangup")]
    await _store(mgr, "bob", call)

    broken = BreaksAfter(ok=0)
    await mgr.register("bob", broken)
    await mgr.flush_pending_signals("bob", broken)
    assert [p for _, p in mgr._pending_call_signals["bob"]] == call
    assert mgr._pending_signal_bytes == sum(len(p) for p in call)


async def test_flush_does_not_requeue_expired_signals(monkeypatch):
    mgr = WebSocketManager()
    await _buffer(mgr, "bob", ["call_offer"])
    later = time.monotonic() + wsm._PENDING_SIGNAL_TTL + 1
    monkeypatch.setattr(wsm.time, "monotonic", lambda: later)

    broken = BreaksAfter(ok=0)
    await mgr.register("bob", broken)
    await mgr.flush_pending_signals("bob", broken)
    assert broken.sent == []
    assert "bob" not in mgr._pending_call_signals
    assert mgr._pending_signal_bytes == 0


async def test_a_full_requeue_drops_ice_candidates_not_a_hangup_buffered_meanwhile():
    mgr = WebSocketManager()
    cap = wsm._MAX_PENDING_SIGNALS_PER_USER
    first = await _buffer(mgr, "bob", ["call_offer"] + ["call_ice_candidate"] * (cap - 1))
    hangup = '{"type": "call_hangup"}'

    class BuffersHangupThenBreaks(BreaksAfter):
        async def send_text(self, payload: str) -> None:
            await mgr._store_pending_signal("bob", hangup, "call_hangup", "carol")
            raise ConnectionError("socket broke")

    broken = BuffersHangupThenBreaks(ok=0)
    await mgr.register("bob", broken)
    await mgr.flush_pending_signals("bob", broken)
    queued = [p for _, p in mgr._pending_call_signals["bob"]]
    assert len(queued) == cap
    assert queued[0] == first[0]  # the offer stays
    assert queued[-1] == hangup  # and so does the hangup
    assert first[1] not in queued  # the oldest ICE candidate gave way
    assert mgr._pending_signal_bytes == sum(len(p) for p in queued)


async def test_a_socket_gets_nothing_until_its_flush():
    """Until the endpoint sent auth_ok and called flush_pending_signals, a socket is
    not offered to sends: the app takes any other first frame for a failed login."""
    mgr = WebSocketManager()
    ws = FakeSocket()
    await mgr.register("bob", ws)

    assert not mgr.is_online("bob")
    assert not await mgr.notify("bob", "receipts")
    assert await mgr.broadcast('{"type": "app_release"}') == 0
    assert not await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc")
    assert ws.sent == []
    assert mgr.connection_count() == 1  # still counted, and closed by disconnect_user

    await mgr.flush_pending_signals("bob", ws)
    assert [json.loads(p)["type"] for p in ws.sent] == ["call_offer"]
    assert mgr.is_online("bob")
    assert await mgr.notify("bob", "receipts")


async def test_a_hangup_delivered_to_a_socket_is_kept_for_the_next_one_too():
    """A socket that died without closing still takes the send; the phone, reconnecting,
    must still hear that the call is over (it kept trying to reconnect the call)."""
    mgr = WebSocketManager()
    stale = FakeSocket()
    await logged_in(mgr, "bob", stale)

    delivered = await mgr.relay_call_signal("alice", "bob", "call_hangup", "c1", "")
    assert delivered is True

    # Bob's phone comes back on a new socket: the hangup is there for it.
    fresh = FakeSocket()
    await mgr.register("bob", fresh)
    await mgr.flush_pending_signals("bob", fresh)
    assert [json.loads(p)["type"] for p in fresh.sent] == ["call_hangup"]


async def test_other_delivered_signals_are_not_kept():
    """Ringing, and the caller's own candidates: the callee's socket has just shown that it works."""
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    await logged_in(mgr, "bob", FakeSocket())
    await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "ice")
    await mgr.relay_call_signal("bob", "alice", "call_ringing", "c1", "")
    await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "ice")
    assert mgr._pending_call_signals == {} and len(mgr._answer_copies) == 0


async def test_the_callees_answer_and_candidates_wait_for_the_callers_next_socket():
    """2026-12-19: the caller's socket had died without closing and took the answer: the caller's
    phone kept calling a phone that had answered. Its next socket gets the answer and the callee's
    candidates (ringing is no use by then)."""
    mgr = WebSocketManager()
    stale = FakeSocket()  # dead without closing: the relay's sends still "succeed"
    await logged_in(mgr, "alice", stale)
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_ringing", "c1", "")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    assert await mgr.relay_call_signal("bob", "alice", "call_ice_candidate", "c1", "ice")
    assert [json.loads(p)["type"] for p in stale.sent] == ["call_ringing", "call_answer", "call_ice_candidate"]

    fresh = FakeSocket()
    await mgr.register("alice", fresh)
    await mgr.flush_pending_signals("alice", fresh)
    assert [json.loads(p)["type"] for p in fresh.sent] == ["call_answer", "call_ice_candidate"]


async def test_the_callees_candidates_are_kept_before_its_answer_and_without_ringing():
    """The callee's candidates go out beside its answer and can come first, and its ringing can be
    lost on a poor uplink: the offer tells the relay which phone is the caller."""
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_ice_candidate", "c1", "ice")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    assert [json.loads(p)["type"] for _, p in mgr._answer_copies["alice"]] == ["call_ice_candidate", "call_answer"]


async def test_answer_copies_take_no_place_in_the_buffer_nor_the_callees_share():
    """They mostly go unused: a hangup copy, or another call's candidates, must still fit."""
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    for i in range(wsm._ANSWER_COPIES_PER_USER + 5):
        assert await mgr.relay_call_signal("bob", "alice", "call_ice_candidate", "c1", f"ice{i}")
    assert mgr._pending_call_signals == {}
    assert "bob" not in mgr._buffered_by_sender
    assert mgr._answer_copies.sender_bytes("bob") == mgr._answer_copies.bytes
    kept = [json.loads(p)["encrypted_payload"] for _, p in mgr._answer_copies["alice"]]
    assert kept == [f"ice{i}" for i in range(5, wsm._ANSWER_COPIES_PER_USER + 5)]  # the oldest gave way
    assert mgr._answer_copies.bytes == sum(len(p) for _, p in mgr._answer_copies["alice"])


async def test_the_answer_outlasts_its_candidates_in_a_full_store():
    """The callee answers, then sends more candidates than there are places (IPv4 and IPv6, Wi-Fi
    and mobile, a restart): the caller must still get the answer."""
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    for i in range(wsm._ANSWER_COPIES_PER_USER + 3):
        assert await mgr.relay_call_signal("bob", "alice", "call_ice_candidate", "c1", f"ice{i}")
    kinds = [json.loads(p)["type"] for _, p in mgr._answer_copies["alice"]]
    assert kinds[0] == "call_answer" and len(kinds) == wsm._ANSWER_COPIES_PER_USER
    assert mgr._answer_copies.bytes == sum(len(p) for _, p in mgr._answer_copies["alice"])


async def test_a_full_byte_budget_keeps_its_count_right_and_takes_new_copies_once_old_ones_expire(monkeypatch):
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    big = "x" * 1000
    mgr._answer_copies.total = 3 * len(json.dumps({"type": "call_answer", "sender_id": "bob", "call_id": "c0", "encrypted_payload": big, "signature": ""})) + 10
    await logged_in(mgr, "bob", FakeSocket())
    for i in range(4):  # four callers, room for three
        await logged_in(mgr, f"caller{i}", FakeSocket())
        assert await mgr.relay_call_signal(f"caller{i}", "bob", "call_offer", f"c{i}", "offer")
        assert await mgr.relay_call_signal("bob", f"caller{i}", "call_answer", f"c{i}", big)
    assert "caller3" not in mgr._answer_copies  # no room: not kept, nothing else lost
    assert len(mgr._answer_copies) == 3
    assert mgr._answer_copies.bytes == sum(len(p) for c in mgr._answer_copies.callers() for _, p in mgr._answer_copies[c])

    clock["now"] = start + wsm._ANSWER_COPY_TTL + 1
    await logged_in(mgr, "caller4", FakeSocket())
    assert await mgr.relay_call_signal("caller4", "bob", "call_offer", "c4", "offer")
    assert await mgr.relay_call_signal("bob", "caller4", "call_answer", "c4", big)
    assert mgr._answer_copies.callers() == ["caller4"]  # the expired ones made room
    assert mgr._answer_copies.bytes == sum(len(p) for _, p in mgr._answer_copies["caller4"])


async def test_a_hangup_from_either_phone_drops_the_calls_answer_copies():
    for ender, other in (("bob", "alice"), ("alice", "bob")):
        mgr = WebSocketManager()
        await logged_in(mgr, "alice", FakeSocket())
        await logged_in(mgr, "bob", FakeSocket())
        assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
        assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
        assert await mgr.relay_call_signal(ender, other, "call_hangup", "c1", "")
        assert len(mgr._answer_copies) == 0 and mgr._answer_copies.bytes == 0


async def test_an_answer_that_comes_after_the_hangup_is_not_kept():
    """A copy of the answer held back on a stalled line can reach the relay after the hangup."""
    for ender, other in (("bob", "alice"), ("alice", "bob")):
        mgr = WebSocketManager()
        await logged_in(mgr, "alice", FakeSocket())
        await logged_in(mgr, "bob", FakeSocket())
        assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
        assert await mgr.relay_call_signal(ender, other, "call_hangup", "c1", "")
        assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
        assert "alice" not in mgr._answer_copies


async def test_a_copy_whose_buffered_twin_expired_still_comes(monkeypatch):
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    await logged_in(mgr, "bob", FakeSocket())
    answer = json.dumps({"type": "call_answer", "sender_id": "bob", "call_id": "c1", "encrypted_payload": "answer", "signature": ""})
    await mgr._store_pending_signal("alice", answer, "call_answer", "bob")  # alice wasn't connected
    clock["now"] = start + 3
    mgr._answer_copies.keep("alice", "bob", answer)  # the second try went to a socket that was dead
    clock["now"] = start + wsm._PENDING_SIGNAL_TTL + 1  # the buffered one expired, the copy not
    fresh = FakeSocket()
    await mgr.register("alice", fresh)
    await mgr.flush_pending_signals("alice", fresh)
    assert fresh.sent == [answer]


async def test_a_caller_socket_that_signs_in_during_the_answers_send_gets_it(monkeypatch):
    """The caller's old socket takes its time over the send (a dead one whose buffers still take
    it); meanwhile the caller's phone signs in again and has its delivery of the copies."""
    monkeypatch.setattr(wsm, "_SEND_TIMEOUT", 5)  # the old socket takes the send, slowly
    mgr = WebSocketManager()
    release = asyncio.Event()

    class Slow(FakeSocket):
        async def send_text(self, payload: str) -> None:
            await release.wait()
            self.sent.append(payload)

    await logged_in(mgr, "alice", Slow())
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    send = asyncio.ensure_future(mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer"))
    await asyncio.sleep(0.01)
    fresh = FakeSocket()
    await mgr.register("alice", fresh)
    await mgr.flush_pending_signals("alice", fresh)  # nothing kept yet
    assert fresh.sent == []
    release.set()
    assert await send
    assert [json.loads(p)["type"] for p in fresh.sent] == ["call_answer"]


async def test_only_the_callers_restart_proves_the_answer_arrived():
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    # Bob changes network during setup. Alice's old socket silently lost the answer.
    assert await mgr.relay_call_signal("bob", "alice", "call_ice_restart", "c1", "request")
    fresh = FakeSocket()
    await mgr.register("alice", fresh)
    await mgr.flush_pending_signals("alice", fresh)
    assert [json.loads(p)["type"] for p in fresh.sent] == ["call_answer"]
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_restart", "c1", "restart")
    assert await mgr.relay_call_signal("bob", "alice", "call_ice_candidate", "c1", "ice")
    assert "alice" not in mgr._answer_copies


async def test_what_the_buffer_holds_comes_before_the_copies():
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    other = _call_signal("call_offer", "c2", sender="carol")
    await _store(mgr, "alice", [other])
    fresh = FakeSocket()
    await mgr.register("alice", fresh)
    await mgr.flush_pending_signals("alice", fresh)
    assert [json.loads(p)["type"] for p in fresh.sent] == ["call_offer", "call_answer"]


async def test_an_answer_the_relay_had_kept_is_copied_when_a_flush_delivers_it():
    """The caller had no socket when the answer came; the one it signs in on may stall too."""
    mgr = WebSocketManager()
    await logged_in(mgr, "bob", FakeSocket())
    await logged_in(mgr, "alice", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    await mgr.disconnect("alice", next(iter(mgr._connections["alice"])))
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer") is False  # kept
    stalls = FakeSocket()
    await mgr.register("alice", stalls)
    await mgr.flush_pending_signals("alice", stalls)
    fresh = FakeSocket()
    await mgr.register("alice", fresh)
    await mgr.flush_pending_signals("alice", fresh)
    assert [json.loads(p)["type"] for p in fresh.sent] == ["call_answer"]


async def test_a_second_try_of_a_signal_is_kept_once():
    """The app sends a call signal again on a fresh connection when the relay is slow to answer:
    both copies come, and the second mustn't take another place."""
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c0", "ice") is False  # bob isn't connected
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c0", "ice") is False
    assert len(mgr._pending_call_signals["bob"]) == 1
    assert len(mgr._buffered_by_sender["alice"]) == 1

    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    assert len(mgr._answer_copies["alice"]) == 1


async def test_a_signal_sent_over_and_over_counts_against_the_senders_share(monkeypatch):
    """Kept once, but not for free: a refresh charges like a new signal, and an expired copy isn't refreshed."""
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    signal = _call_signal("call_offer", "c1")
    await _store(mgr, "bob", [signal])
    clock["now"] = start + 100
    await _store(mgr, "bob", [signal])  # refreshed, and charged again
    assert mgr._pending_call_signals["bob"] == [(start + 100, signal)]
    assert len(mgr._buffered_by_sender["alice"]) == 2

    clock["now"] = start + 100 + wsm._PENDING_SIGNAL_TTL + 1
    await _store(mgr, "bob", [signal])  # the old one expired: kept anew, charged anew
    assert mgr._pending_call_signals["bob"] == [(clock["now"], signal)]
    assert mgr._buffered_by_sender["alice"] == [(clock["now"], len(signal))]


async def test_a_refresh_past_the_senders_share_keeps_the_old_time(monkeypatch):
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    signal = _call_signal("call_offer", "c1")
    await _store(mgr, "bob", [signal])
    mgr._buffered_by_sender["alice"].append((start, wsm._MAX_PENDING_SIGNAL_BYTES_PER_SENDER))
    clock["now"] = start + 50
    await _store(mgr, "bob", [signal])
    assert mgr._pending_call_signals["bob"] == [(start, signal)]


async def test_a_second_try_of_a_candidate_joins_a_waiting_offer_once():
    mgr = WebSocketManager()
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer", expect_answer=True)
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "ice")
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "ice")
    assert [t for t, _ in mgr._unconfirmed[("bob", "c1")].signals] == ["call_offer", "call_ice_candidate"]


async def test_copies_go_to_every_socket_that_signs_in_until_they_expire():
    mgr = WebSocketManager()
    stale = FakeSocket()
    await logged_in(mgr, "alice", stale)
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    assert await mgr.relay_call_signal("bob", "alice", "call_ice_candidate", "c1", "ice")
    await mgr.disconnect("alice", stale)  # the relay found it dead at last
    broken = BreaksAfter(ok=1)
    await mgr.register("alice", broken)
    await mgr.flush_pending_signals("alice", broken)
    assert [json.loads(p)["type"] for p in broken.sent] == ["call_answer"]

    fresh = FakeSocket()  # the one that took the answer may have been dying as well
    await mgr.register("alice", fresh)
    await mgr.flush_pending_signals("alice", fresh)
    assert [json.loads(p)["type"] for p in fresh.sent] == ["call_answer", "call_ice_candidate"]


async def test_an_answer_to_a_call_nobody_offered_is_not_kept():
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "other", "answer")  # another call
    assert await mgr.relay_call_signal("carol", "alice", "call_answer", "c1", "answer")  # another phone
    assert await mgr.relay_call_signal("alice", "bob", "call_answer", "c1", "answer")  # the wrong way
    assert len(mgr._answer_copies) == 0


async def test_an_answers_copy_lasts_as_long_as_any_call_signal_is_kept(monkeypatch):
    """The caller's phone finds a dead socket only at its next ping, 30 s apart during a call, once
    the ping has gone 20 s unanswered; its next sign-in can take up to 30 s more."""
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    await logged_in(mgr, "alice", FakeSocket())
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")

    clock["now"] = start + wsm._ANSWER_COPY_TTL - 1
    soon = FakeSocket()
    await mgr.register("alice", soon)
    await mgr.flush_pending_signals("alice", soon)
    assert [json.loads(p)["type"] for p in soon.sent] == ["call_answer"]

    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c2", "offer")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c2", "answer")
    clock["now"] += wsm._ANSWER_COPY_TTL + 1
    late = FakeSocket()
    await mgr.register("alice", late)
    await mgr.flush_pending_signals("alice", late)
    assert late.sent == []


async def test_an_answer_shows_the_callee_reads_its_socket():
    """Like ringing: an offer answered right away (ringing lost on the way) isn't given up on."""
    mgr = WebSocketManager()
    bob = FakeSocket()
    await logged_in(mgr, "bob", bob)
    await logged_in(mgr, "alice", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "offer", expect_answer=True)
    assert mgr.offer_sockets_open("bob", "c1")
    assert await mgr.relay_call_signal("bob", "alice", "call_answer", "c1", "answer")
    assert not mgr.offer_sockets_open("bob", "c1")
    assert await mgr.park_unconfirmed_offer("bob", "c1") is None
    assert not bob.closed


async def test_a_caller_trying_an_offline_phone_several_times_keeps_every_call():
    """With 2 minutes of buffer the share counts 2 minutes of a caller's signals: at 256 KB a few
    tries in a row ran out of it, and the next offer or hangup was dropped."""
    mgr = WebSocketManager()
    signed = "s" * 4_400  # an ML-DSA signature in base64
    sent, charged = [], 0
    for i in range(8):
        call = [json.dumps({"type": "call_offer", "sender_id": "alice", "call_id": f"c{i}", "encrypted_payload": "e" * 6_000, "signature": signed})]
        call += [json.dumps({"type": "call_ice_candidate", "sender_id": "alice", "call_id": f"c{i}", "encrypted_payload": "e" * 300, "signature": signed})] * 4
        call += [json.dumps({"type": "call_hangup", "sender_id": "alice", "call_id": f"c{i}", "encrypted_payload": "", "signature": signed})]
        await _store(mgr, "bob", call)
        sent += [call[0], call[-1]]
        charged += sum(map(len, call))
    assert 256 * 1024 < charged < wsm._MAX_PENDING_SIGNAL_BYTES_PER_SENDER  # over the old share, inside the new
    assert [p for _, p in mgr._pending_call_signals["bob"]] == sent  # every offer and hangup kept


async def test_a_delivered_hangups_copy_lasts_30_s_not_the_whole_buffer_time(monkeypatch):
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_hangup", "c1", "")
    assert len(mgr._pending_call_signals["bob"]) == 1  # the copy, for bob's next socket

    clock["now"] = start + wsm._DELIVERED_COPY_TTL + 1
    later = FakeSocket()
    await mgr.register("bob", later)
    await mgr.flush_pending_signals("bob", later)
    assert later.sent == []


async def test_a_hangup_frees_its_calls_ice_candidates():
    mgr = WebSocketManager()
    offer, ice1, ice2 = (_call_signal(kind, "c1") for kind in ("call_offer", "call_ice_candidate", "call_ice_candidate"))
    other_ice = _call_signal("call_ice_candidate", "c2")
    hangup = _call_signal("call_hangup", "c1")
    await _store(mgr, "bob", [offer, ice1, other_ice, ice2, hangup])
    assert [p for _, p in mgr._pending_call_signals["bob"]] == [offer, other_ice, hangup]
    assert mgr._pending_signal_bytes == len(offer) + len(other_ice) + len(hangup)


async def test_a_new_call_pushes_out_the_oldest_call_thats_over_from_a_full_buffer():
    mgr = WebSocketManager()
    cap = wsm._MAX_PENDING_SIGNALS_PER_USER
    over = [p for i in range(cap // 2) for p in (_call_signal("call_offer", f"old{i}"), _call_signal("call_hangup", f"old{i}"))]
    await _store(mgr, "bob", over)
    assert len(mgr._pending_call_signals["bob"]) == cap

    new = _call_signal("call_offer", "new")
    await _store(mgr, "bob", [new])
    queued = [p for _, p in mgr._pending_call_signals["bob"]]
    assert queued == over[2:] + [new]  # old0's offer and hangup gave way
    assert mgr._pending_signal_bytes == sum(len(p) for p in queued)

    # Full again: an ICE candidate doesn't push out a call, it would be no use without its offer.
    await _store(mgr, "bob", [_call_signal("call_offer", "new2")])
    full = [p for _, p in mgr._pending_call_signals["bob"]]
    assert len(full) == cap
    await _store(mgr, "bob", [_call_signal("call_ice_candidate", "other")])
    assert [p for _, p in mgr._pending_call_signals["bob"]] == full


async def test_a_requeue_over_the_cap_drops_a_call_thats_over_not_a_ringing_ones_offer():
    mgr = WebSocketManager()
    ringing = _call_signal("call_offer", "live")
    over = [p for i in range(3) for p in (_call_signal("call_offer", f"old{i}"), _call_signal("call_hangup", f"old{i}"))]
    await _store(mgr, "bob", [_call_signal("call_offer", f"filler{i}") for i in range(wsm._MAX_PENDING_SIGNALS_PER_USER - 1)])

    broken = BreaksAfter(ok=0)
    await mgr.register("bob", broken)
    # The flush takes the buffered signals and fails; meanwhile nothing else waits. Requeue a
    # list that starts with the ringing call's offer and is over the cap.
    await mgr._requeue_signals("bob", [(time.monotonic(), ringing)] + [(time.monotonic(), p) for p in over])
    queued = [p for _, p in mgr._pending_call_signals["bob"]]
    assert len(queued) == wsm._MAX_PENDING_SIGNALS_PER_USER
    assert queued[0] == ringing
    assert over[0] not in queued and over[1] not in queued


async def test_an_offer_that_waited_longer_than_any_caller_calls_comes_marked_ended(monkeypatch):
    """The caller's phone died while calling: no hangup ever comes. Woken after the caller would
    have given up anyway, the phone shows a missed call instead of ringing for nobody."""
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    await _store(mgr, "bob", [_call_signal("call_offer", "c1")])
    clock["now"] = start + 50  # the caller may still be calling: it rings
    early = FakeSocket()
    await mgr.register("bob", early)
    await mgr.flush_pending_signals("bob", early)
    assert "ended" not in json.loads(early.sent[0])

    await _store(mgr, "bob", [_call_signal("call_offer", "c2")])
    clock["now"] = start + 50 + wsm._CALLER_GIVES_UP + 1
    late = FakeSocket()
    await mgr.register("bob", late)
    await mgr.flush_pending_signals("bob", late)
    assert json.loads(late.sent[0])["ended"] is True


async def test_a_hangup_whose_offer_already_went_out_is_never_pushed_out():
    """Its phone may be ringing for that call: without the hangup it rings on."""
    mgr = WebSocketManager()
    lone_hangup = _call_signal("call_hangup", "ringing")
    over = [_call_signal("call_offer", "old"), _call_signal("call_hangup", "old")]
    fillers = [_call_signal("call_offer", f"f{i}") for i in range(wsm._MAX_PENDING_SIGNALS_PER_USER - 3)]
    await _store(mgr, "bob", [lone_hangup] + over + fillers)
    await _store(mgr, "bob", [_call_signal("call_offer", "new")])
    queued = [p for _, p in mgr._pending_call_signals["bob"]]
    assert lone_hangup in queued
    assert over[0] not in queued and over[1] not in queued  # the call that is over gave way


async def test_a_waiting_calls_ice_candidate_may_push_out_a_call_thats_over():
    """Otherwise a caller's tenth try in two minutes rings with no candidates and can't connect."""
    mgr = WebSocketManager()
    cap = wsm._MAX_PENDING_SIGNALS_PER_USER
    over = [p for i in range(cap // 2 - 1) for p in (_call_signal("call_offer", f"old{i}"), _call_signal("call_hangup", f"old{i}"))]
    offer, ice = _call_signal("call_offer", "new"), _call_signal("call_ice_candidate", "new")
    await _store(mgr, "bob", over + [offer, _call_signal("call_offer", "other")])
    assert len(mgr._pending_call_signals["bob"]) == cap
    await _store(mgr, "bob", [ice])
    queued = [p for _, p in mgr._pending_call_signals["bob"]]
    assert ice in queued and offer in queued
    assert over[0] not in queued and over[1] not in queued


async def test_a_delivered_hangups_copy_counts_against_the_share_only_while_kept(monkeypatch):
    mgr = WebSocketManager()
    start = time.monotonic()
    clock = {"now": start}
    monkeypatch.setattr(wsm.time, "monotonic", lambda: clock["now"])
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_hangup", "c1", "")
    assert mgr._buffered_by_sender["alice"]
    clock["now"] = start + wsm._DELIVERED_COPY_TTL + 1
    assert mgr._charge_sender("alice", 0, clock["now"], clock["now"])
    assert mgr._buffered_by_sender["alice"] == [(clock["now"], 0)]  # the copy no longer counts


async def test_a_repeated_hangup_never_pushes_out_its_own_call():
    """The caller's app sends a hangup again when the relay's answer got lost."""
    mgr = WebSocketManager()
    cap = wsm._MAX_PENDING_SIGNALS_PER_USER
    mine = [_call_signal("call_offer", "c1"), _call_signal("call_hangup", "c1")]
    fillers = [_call_signal("call_offer", f"f{i}") for i in range(cap - 2)]
    await _store(mgr, "bob", mine + fillers)
    await _store(mgr, "bob", [mine[1]])
    queued = [p for _, p in mgr._pending_call_signals["bob"]]
    assert mine[0] in queued and mine[1] in queued


async def test_a_requeue_with_nothing_else_to_drop_keeps_a_hangup():
    mgr = WebSocketManager()
    lone_hangup = _call_signal("call_hangup", "ringing")
    offers = [_call_signal("call_offer", f"o{i}") for i in range(wsm._MAX_PENDING_SIGNALS_PER_USER)]
    await mgr._requeue_signals("bob", [(time.monotonic(), p) for p in [lone_hangup] + offers])
    queued = [p for _, p in mgr._pending_call_signals["bob"]]
    assert lone_hangup in queued and offers[0] not in queued


async def test_a_senders_accounting_isnt_wiped_by_a_back_dated_copy(monkeypatch):
    """Copies are stored as if older: the newest entry isn't always the last one."""
    mgr = WebSocketManager()
    now = time.monotonic()
    monkeypatch.setattr(wsm, "_SENDER_ACCOUNTING_HIGH_WATER", 0)
    mgr._buffered_by_sender["alice"] = [(now - 10, 500_000), (now - 100, 5_000)]  # an offer, then a copy
    mgr._charge_sender("bob", 0, now + 30, now + 30)  # the clean-up of idle senders runs
    assert "alice" in mgr._buffered_by_sender


async def test_a_signal_isnt_left_waiting_when_its_phone_signs_in_during_the_account_check():
    """Before a signal for a phone without a socket is kept, the relay looks its account up (a
    database query). A phone that signed in during that query had its delivery of what was kept
    (nothing yet) already, so the signal sat in the buffer though the phone was connected: an
    offer never rang, a candidate was lost. It goes to the socket instead."""
    mgr = WebSocketManager()
    ws = FakeSocket()

    async def recipient_exists() -> bool:
        await mgr.register("bob", ws)
        await mgr.flush_pending_signals("bob", ws)
        return True

    delivered = await mgr.relay_call_signal(
        "alice", "bob", "call_ice_candidate", "c1", "enc", recipient_exists=recipient_exists,
    )
    assert [json.loads(p)["type"] for p in ws.sent] == ["call_ice_candidate"]
    assert delivered
    assert "bob" not in mgr._pending_call_signals


async def test_an_offer_that_meets_a_sign_in_is_watched_like_any_delivered_offer():
    """Sent to the socket that signed in meanwhile, it still gets its push if nobody answers."""
    mgr = WebSocketManager()
    ws = FakeSocket()

    async def recipient_exists() -> bool:
        await mgr.register("bob", ws)
        await mgr.flush_pending_signals("bob", ws)
        return True

    assert await mgr.relay_call_signal(
        "alice", "bob", "call_offer", "c1", "enc", recipient_exists=recipient_exists, expect_answer=True,
    )
    assert [json.loads(p)["type"] for p in ws.sent] == ["call_offer"]
    # Nobody answers: the call is kept for the phone's next connection and its caller named for the push.
    assert await mgr.park_unconfirmed_offer("bob", "c1") == "alice"
    assert [json.loads(p)["type"] for _, p in mgr._pending_call_signals["bob"]] == ["call_offer"]


async def test_an_unanswered_offer_is_kept_before_its_unread_socket_is_closed():
    """Closing a socket can take a moment. The app that didn't answer may connect again in that
    moment (the user opens it): it must find the call, not an empty buffer filled just after."""
    mgr = WebSocketManager()
    new_socket = FakeSocket()

    class UnreadSocket(FakeSocket):
        async def close(self, code: int = 1000, reason: str = "") -> None:
            # While this one closes, the app connects again.
            await mgr.register("bob", new_socket)
            await mgr.flush_pending_signals("bob", new_socket)
            self.closed = True

    unread = UnreadSocket()
    await logged_in(mgr, "bob", unread)
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    assert await mgr.park_unconfirmed_offer("bob", "c1") == "alice"
    await asyncio.gather(*mgr._tasks)  # the close, after the caller's name went back for the push
    assert unread.closed
    assert [json.loads(p)["type"] for p in new_socket.sent] == ["call_offer"]
    assert "bob" not in mgr._pending_call_signals


class BrokenSocket(FakeSocket):
    """A socket that closed a moment ago: the relay hasn't noticed yet, and a send to it fails."""

    async def send_text(self, payload: str) -> None:
        raise RuntimeError("Cannot call send once a close message has been sent")


async def test_a_signal_whose_only_socket_fails_is_kept_for_the_next_connection():
    """The phone's socket closed just as the signal came (Sotto left the screen, say). The send
    fails and the relay pushes for an offer, but it kept nothing: the phone the push woke found
    no call. The signal is kept as for a phone that isn't connected."""
    mgr = WebSocketManager()
    await logged_in(mgr, "bob", BrokenSocket())

    delivered = await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)

    assert not delivered  # so the offer's push goes out
    assert [json.loads(p)["type"] for _, p in mgr._pending_call_signals["bob"]] == ["call_offer"]
    assert ("bob", "c1") not in mgr._unconfirmed  # nothing to wait for: no socket took it
    # And the phone the push wakes gets the call.
    woken = FakeSocket()
    await mgr.register("bob", woken)
    await mgr.flush_pending_signals("bob", woken)
    assert [json.loads(p)["type"] for p in woken.sent] == ["call_offer"]


async def test_a_hangup_whose_only_socket_fails_is_kept_as_long_as_any_signal():
    mgr = WebSocketManager()
    await logged_in(mgr, "bob", BrokenSocket())
    assert not await mgr.relay_call_signal("alice", "bob", "call_hangup", "c1", "")
    (stored_at, payload), = mgr._pending_call_signals["bob"]
    assert json.loads(payload)["type"] == "call_hangup"
    assert time.monotonic() - stored_at < 1  # the full two minutes, not the 30 s of a delivered copy


def _types(payloads) -> list:
    return [json.loads(p)["type"] for p in payloads]


async def test_a_candidate_whose_send_crosses_the_giving_up_is_kept():
    """The candidate is on its way into the unread socket as the relay gives up on that socket.
    The send still succeeds (into a socket nobody reads), and the call was kept without it."""
    mgr = WebSocketManager()
    candidate_may_go = asyncio.Event()

    class SlowSecondSend(FakeSocket):
        async def send_text(self, payload: str) -> None:
            self.sent.append(payload)
            if len(self.sent) == 2:
                await candidate_may_go.wait()

    await logged_in(mgr, "bob", SlowSecondSend())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    candidate = asyncio.ensure_future(mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "cand"))
    await asyncio.sleep(0)
    await asyncio.sleep(0)  # the candidate's send is under way
    assert await mgr.park_unconfirmed_offer("bob", "c1") == "alice"
    candidate_may_go.set()
    await candidate

    assert _types(p for _, p in mgr._pending_call_signals["bob"]) == ["call_offer", "call_ice_candidate"]
    for task in list(mgr._tasks):
        task.cancel()


async def test_a_candidate_whose_socket_fails_goes_to_one_that_signed_in_meanwhile():
    """Dropping the failed socket takes a moment; the app connected again in it. Kept now, the
    candidate would wait beside a connected phone, and no push follows a candidate."""
    mgr = WebSocketManager()
    new = FakeSocket()

    class JustClosed(BrokenSocket):
        async def close(self, code: int = 1000, reason: str = "") -> None:
            await mgr.register("bob", new)
            await mgr.flush_pending_signals("bob", new)

    await logged_in(mgr, "bob", JustClosed())
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "cand")
    assert _types(new.sent) == ["call_ice_candidate"]
    assert "bob" not in mgr._pending_call_signals


async def test_an_unanswered_offer_takes_the_phones_other_sockets_with_it():
    """The phone changed networks: the offer went to its old, dead socket, and its new one signed
    in within the 3 s the relay waits for an answer. The call was then kept beside that connected
    socket, and the push woke an app that saw no reason to connect again: it never rang. The new
    socket is closed with the old one, so its app connects again and is handed the call."""
    mgr = WebSocketManager()
    old, new, signing_in = FakeSocket(), FakeSocket(), FakeSocket()
    await logged_in(mgr, "bob", old)
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    await mgr.register("bob", new)
    await mgr.flush_pending_signals("bob", new)  # nothing kept yet
    await mgr.register("bob", signing_in)  # a third, not signed in yet

    assert await mgr.park_unconfirmed_offer("bob", "c1") == "alice"
    await asyncio.gather(*mgr._tasks)
    assert old.closed and new.closed
    assert not signing_in.closed  # its own delivery brings the call
    assert _types(p for _, p in mgr._pending_call_signals["bob"]) == ["call_offer"]
    await mgr.flush_pending_signals("bob", signing_in)
    assert _types(signing_in.sent) == ["call_offer"]


async def test_an_offer_whose_socket_fails_is_kept_and_a_socket_that_signed_in_meanwhile_is_closed():
    mgr = WebSocketManager()
    new = FakeSocket()

    class JustClosed(BrokenSocket):
        async def close(self, code: int = 1000, reason: str = "") -> None:
            await mgr.register("bob", new)
            await mgr.flush_pending_signals("bob", new)

    await logged_in(mgr, "bob", JustClosed())
    assert not await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    await asyncio.gather(*mgr._tasks)
    assert _types(p for _, p in mgr._pending_call_signals["bob"]) == ["call_offer"]
    assert new.closed  # its app connects again and gets the call

async def test_an_offer_sent_again_after_the_phone_answered_isnt_watched():
    """The caller's app repeats its offer when the relay's reply got lost. The callee's app,
    already ringing, drops the repeat without a word; watched, it ended with the relay closing
    the ringing phone's socket and pushing."""
    mgr = WebSocketManager()
    bob = FakeSocket()
    await logged_in(mgr, "bob", bob)
    await logged_in(mgr, "alice", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    await mgr.relay_call_signal("bob", "alice", "call_ringing", "c1", "")

    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)

    assert ("bob", "c1") not in mgr._unconfirmed
    assert await mgr.park_unconfirmed_offer("bob", "c1") is None
    assert not bob.closed


async def test_an_offer_sent_again_before_any_answer_stays_one_call():
    mgr = WebSocketManager()
    await logged_in(mgr, "bob", FakeSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "cand")
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)

    assert await mgr.park_unconfirmed_offer("bob", "c1") == "alice"
    # The candidate gathered before the repeat is still part of the call.
    assert _types(p for _, p in mgr._pending_call_signals["bob"]) == ["call_offer", "call_ice_candidate"]
    for task in list(mgr._tasks):
        task.cancel()


async def test_the_push_for_an_unanswered_offer_doesnt_wait_for_sockets(monkeypatch):
    """Closing the unread socket, or sending to another of the phone's sockets, can take seconds
    when the peer stopped reading. The caller's name for the push comes back before that."""
    monkeypatch.setattr(wsm, "_SEND_TIMEOUT", 5.0)
    mgr = WebSocketManager()

    class UnreadSocket(FakeSocket):
        async def close(self, code: int = 1000, reason: str = "") -> None:
            await asyncio.sleep(3600)

    await logged_in(mgr, "bob", UnreadSocket())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    started = time.monotonic()
    assert await asyncio.wait_for(mgr.park_unconfirmed_offer("bob", "c1"), timeout=2) == "alice"
    assert time.monotonic() - started < 0.5
    assert [json.loads(p)["type"] for _, p in mgr._pending_call_signals["bob"]] == ["call_offer"]
    for task in list(mgr._tasks):
        task.cancel()


async def test_a_candidate_sent_while_the_offer_is_still_going_out_is_kept_with_the_call():
    """The caller's first candidate follows its offer at once. If the offer's send to the socket
    hasn't returned yet, the candidate must still count as part of the call: otherwise an
    unanswered call is kept without it, and the phone the push wakes can't connect the call."""
    mgr = WebSocketManager()
    offer_may_go = asyncio.Event()

    class SlowFirstSend(FakeSocket):
        async def send_text(self, payload: str) -> None:
            if not self.sent:
                self.sent.append(payload)
                await offer_may_go.wait()
                return
            self.sent.append(payload)

    await logged_in(mgr, "bob", SlowFirstSend())
    offer = asyncio.ensure_future(
        mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    )
    await asyncio.sleep(0)  # the offer's send is in flight
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "cand")
    offer_may_go.set()
    assert await offer

    assert await mgr.park_unconfirmed_offer("bob", "c1") == "alice"
    kept = [json.loads(p)["type"] for _, p in mgr._pending_call_signals["bob"]]
    assert kept == ["call_offer", "call_ice_candidate"]
    for task in list(mgr._tasks):
        task.cancel()


async def test_a_repeated_offer_that_fails_after_the_phone_answered_leaves_its_new_socket_alone():
    """The repeat goes into the phone's old, dead socket while the phone, on a new network,
    answers the first offer and signs in. The repeat's failure must not close that socket (the
    phone is ringing) nor push."""
    mgr = WebSocketManager()
    new = FakeSocket()
    await logged_in(mgr, "alice", FakeSocket())

    class DiesOnTheRepeat(FakeSocket):
        async def send_text(self, payload: str) -> None:
            if self.sent:
                # Meanwhile the phone answers over its new connection, which signs in.
                await mgr.relay_call_signal("bob", "alice", "call_ringing", "c1", "")
                await mgr.register("bob", new)
                await mgr.flush_pending_signals("bob", new)
                raise RuntimeError("closed")
            self.sent.append(payload)

    await logged_in(mgr, "bob", DiesOnTheRepeat())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    delivered = await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    await asyncio.gather(*mgr._tasks)

    assert not new.closed
    assert delivered  # so no push
    assert await mgr.park_unconfirmed_offer("bob", "c1") is None


async def test_a_repeated_offer_that_fails_on_a_new_socket_keeps_the_call_once():
    """The first offer went to a socket that is gone since; the repeat fails on the phone's new
    one. One kept call and one push, not the offer kept twice with a push each."""
    mgr = WebSocketManager()
    first = FakeSocket()
    await logged_in(mgr, "bob", first)
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    assert await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "cand")
    await mgr.disconnect("bob", first)
    await logged_in(mgr, "bob", BrokenSocket())

    assert not await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)

    assert _types(p for _, p in mgr._pending_call_signals["bob"]) == ["call_offer", "call_ice_candidate"]
    assert await mgr.park_unconfirmed_offer("bob", "c1") is None  # the first offer's wait finds nothing left to do


async def test_only_a_callees_answer_is_remembered_and_the_oldest_goes_first(monkeypatch):
    monkeypatch.setattr(wsm, "_MAX_ANSWERED_CALLS", 2)
    mgr = WebSocketManager()
    await mgr.relay_call_signal("caller", "bob", "call_hangup", "c0", "")  # a caller's own hangup: no answer
    assert not mgr._answered
    await mgr.relay_call_signal("bob", "alice", "call_ringing", "c1", "")
    await mgr.relay_call_signal("bob", "alice", "call_ringing", "c2", "")
    await mgr.relay_call_signal("bob", "alice", "call_reject", "c1", "")  # c1 again: now the newest
    await mgr.relay_call_signal("bob", "alice", "call_busy", "c3", "")
    assert list(mgr._answered) == [("bob", "alice", "c1"), ("bob", "alice", "c3")]


async def test_a_signal_sent_into_a_socket_that_closed_meanwhile_goes_to_the_phones_new_one():
    """The phone closed its socket while a hangup was on its way into it, and its new socket
    signed in. The send still succeeds, into a socket that is gone. Kept, the hangup would wait
    beside the connected phone, which would go on ringing for a call that is over."""
    mgr = WebSocketManager()
    new = FakeSocket()

    class ClosedDuringTheSend(FakeSocket):
        async def send_text(self, payload: str) -> None:
            await mgr.disconnect("bob", self)
            await mgr.register("bob", new)
            await mgr.flush_pending_signals("bob", new)
            self.sent.append(payload)

    await logged_in(mgr, "bob", ClosedDuringTheSend())
    assert await mgr.relay_call_signal("alice", "bob", "call_hangup", "c1", "")
    assert _types(new.sent) == ["call_hangup"]


async def test_a_repeated_offer_that_fails_after_the_call_was_kept_isnt_kept_or_pushed_twice():
    """The relay gave up on the first offer while its repeat was on the way into the same dead
    socket: the call is kept and pushed for once."""
    mgr = WebSocketManager()
    parked = []

    class DiesOnTheRepeat(FakeSocket):
        async def send_text(self, payload: str) -> None:
            if self.sent:
                parked.append(await mgr.park_unconfirmed_offer("bob", "c1"))
                raise RuntimeError("closed")
            self.sent.append(payload)

    await logged_in(mgr, "bob", DiesOnTheRepeat())
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    delivered = await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    for task in list(mgr._tasks):
        task.cancel()

    assert parked == ["alice"]  # the one push
    assert delivered  # no second push from the repeat
    assert _types(p for _, p in mgr._pending_call_signals["bob"]) == ["call_offer"]


async def test_a_repeat_of_an_offer_the_phone_declined_isnt_kept_when_its_socket_fails():
    mgr = WebSocketManager()
    await logged_in(mgr, "alice", FakeSocket())
    bob = FakeSocket()
    await logged_in(mgr, "bob", bob)
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    await mgr.relay_call_signal("bob", "alice", "call_reject", "c1", "")
    await mgr.disconnect("bob", bob)
    await logged_in(mgr, "bob", BrokenSocket())

    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)  # no push
    assert "bob" not in mgr._pending_call_signals  # and nothing to ring for at its next sign-in


async def test_a_sign_in_queued_behind_the_giving_up_still_finds_the_call():
    """park_unconfirmed_offer drops the phone's sockets and keeps the call in one step. A sign-in
    whose flush waits for the lock must get the call: kept after the lock was let go, the flush
    went first (asyncio.Lock wakes waiters in order), found an empty buffer, and the phone,
    connected and not quiet, never rang."""
    mgr = WebSocketManager()
    unread = FakeSocket()
    await logged_in(mgr, "bob", unread)
    assert await mgr.relay_call_signal("alice", "bob", "call_offer", "c1", "enc", expect_answer=True)
    new_socket = FakeSocket()
    await mgr.register("bob", new_socket)

    await mgr._lock.acquire()  # someone else holds it: park and the flush queue up, park first
    park = asyncio.create_task(mgr.park_unconfirmed_offer("bob", "c1"))
    await asyncio.sleep(0)
    flush = asyncio.create_task(mgr.flush_pending_signals("bob", new_socket))
    await asyncio.sleep(0)
    mgr._lock.release()
    assert await park == "alice"
    await flush

    assert [json.loads(p)["type"] for p in new_socket.sent] == ["call_offer"]

