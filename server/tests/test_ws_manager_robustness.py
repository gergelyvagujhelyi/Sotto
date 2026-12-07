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
    mgr = WebSocketManager()
    await logged_in(mgr, "bob", FakeSocket())
    await mgr.relay_call_signal("alice", "bob", "call_ice_candidate", "c1", "ice")
    assert "bob" not in mgr._pending_call_signals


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
