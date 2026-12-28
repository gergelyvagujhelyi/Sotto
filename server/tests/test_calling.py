"""Tests for call signaling endpoints."""

import base64

import pytest
from httpx import AsyncClient

from tests.auth_helpers import FAKE_KEM_CIPHERTEXT, FAKE_PQC_SIGNATURE, pqc_bootstrap_fields, generate_ed25519_keypair, make_auth_header


async def _bootstrap_user(client: AsyncClient, label: str) -> dict:
    private_key, pub_key_b64 = generate_ed25519_keypair()
    resp = await client.post(
        "/v1/identity/bootstrap",
        json={
            "public_signing_key": pub_key_b64,
            "public_identity_key": base64.b64encode(f"id_{label}_padding!".encode()).decode(),
            **pqc_bootstrap_fields(private_key),
        },
    )
    data = resp.json()
    data["private_key"] = private_key
    return data


def _auth(user: dict) -> dict:
    return make_auth_header(user["private_key"], user["user_id"])


@pytest.mark.asyncio
async def test_ice_servers_requires_auth(client: AsyncClient):
    """GET /v1/calls/ice-servers without auth should return 422."""
    resp = await client.get("/v1/calls/ice-servers")
    assert resp.status_code == 422


@pytest.mark.asyncio
async def test_ice_servers_with_auth(client: AsyncClient):
    """GET /v1/calls/ice-servers with valid auth returns STUN server."""
    user = await _bootstrap_user(client, "ice_user")
    resp = await client.get("/v1/calls/ice-servers", headers=_auth(user))
    assert resp.status_code == 200
    data = resp.json()
    assert len(data["ice_servers"]) >= 1
    assert "stun:" in data["ice_servers"][0]["urls"]


@pytest.mark.asyncio
async def test_relay_signal_requires_auth(client: AsyncClient):
    """POST /v1/calls/signal without auth should return 422."""
    resp = await client.post(
        "/v1/calls/signal",
        json={
            "recipient_id": "someone",
            "signal_type": "call_offer",
            "call_id": "abc",
            "pqc_signature": FAKE_PQC_SIGNATURE, "kem_ciphertext": FAKE_KEM_CIPHERTEXT, "encrypted_payload": "data",
        },
    )
    assert resp.status_code == 422


@pytest.mark.asyncio
async def test_relay_signal_to_offline_user(client: AsyncClient):
    """Call signal to offline recipient should return delivered=false."""
    alice = await _bootstrap_user(client, "caller")
    bob = await _bootstrap_user(client, "callee")

    resp = await client.post(
        "/v1/calls/signal",
        json={
            "recipient_id": bob["user_id"],
            "signal_type": "call_offer",
            "call_id": "call123",
            "pqc_signature": FAKE_PQC_SIGNATURE, "kem_ciphertext": FAKE_KEM_CIPHERTEXT, "encrypted_payload": "encrypted_sdp",
        },
        headers=_auth(alice),
    )
    assert resp.status_code == 200
    assert resp.json()["delivered"] is False


@pytest.mark.asyncio
async def test_rest_call_offers_are_limited(client: AsyncClient):
    """Each offer to an offline user sends a push: REST offers have their own cap."""
    from app.services.call_rate_limiter import MAX_CALL_OFFERS_PER_MINUTE

    alice = await _bootstrap_user(client, "offer_spammer")
    bob = await _bootstrap_user(client, "offer_victim")

    def offer(i: int) -> dict:
        return {"recipient_id": bob["user_id"], "signal_type": "call_offer",
                "call_id": f"c{i}", "pqc_signature": FAKE_PQC_SIGNATURE, "kem_ciphertext": FAKE_KEM_CIPHERTEXT, "encrypted_payload": "sdp"}

    for i in range(MAX_CALL_OFFERS_PER_MINUTE):
        assert (await client.post("/v1/calls/signal", json=offer(i), headers=_auth(alice))).status_code == 200
    resp = await client.post("/v1/calls/signal", json=offer(99), headers=_auth(alice))
    assert resp.status_code == 429

    # Other signal types are not affected by the offer cap.
    ice = {**offer(0), "signal_type": "call_ice_candidate"}
    assert (await client.post("/v1/calls/signal", json=ice, headers=_auth(alice))).status_code == 200


def _clear_signal_buffer():
    from app.services.websocket_manager import ws_manager
    ws_manager._pending_call_signals.clear()
    ws_manager._pending_signal_bytes = 0
    ws_manager._buffered_by_sender.clear()


@pytest.mark.asyncio
async def test_signals_to_unknown_recipients_are_not_buffered(client: AsyncClient):
    from app.services.websocket_manager import ws_manager
    _clear_signal_buffer()
    alice = await _bootstrap_user(client, "alice")
    resp = await client.post("/v1/calls/signal", headers=_auth(alice), json={
        "recipient_id": "0123456789abcdef", "signal_type": "call_ringing",
        "call_id": "c1", "pqc_signature": FAKE_PQC_SIGNATURE, "encrypted_payload": "x" * 1000,
    })
    assert resp.status_code == 200
    assert resp.json()["delivered"] is False
    assert ws_manager._pending_signal_bytes == 0


@pytest.mark.asyncio
async def test_one_sender_cannot_fill_the_signal_buffer(client: AsyncClient):
    """Junk from a few accounts must not crowd out a real offline call offer."""
    from app.services import websocket_manager as wsm
    from app.services.websocket_manager import ws_manager
    _clear_signal_buffer()
    attacker = await _bootstrap_user(client, "attacker")
    victims = [await _bootstrap_user(client, f"victim{i}") for i in range(10)]
    caller = await _bootstrap_user(client, "caller")
    callee = await _bootstrap_user(client, "callee")  # offline
    for i in range(60):
        await client.post("/v1/calls/signal", headers=_auth(attacker), json={
            "recipient_id": victims[i % 10]["user_id"], "signal_type": "call_ringing",
            "call_id": f"x{i}", "pqc_signature": FAKE_PQC_SIGNATURE, "encrypted_payload": "A" * 60000,
        })
    assert ws_manager._pending_signal_bytes <= wsm._MAX_PENDING_SIGNAL_BYTES_PER_SENDER

    resp = await client.post("/v1/calls/signal", headers=_auth(caller), json={
        "recipient_id": callee["user_id"], "signal_type": "call_offer",
        "call_id": "real", "pqc_signature": FAKE_PQC_SIGNATURE, "kem_ciphertext": FAKE_KEM_CIPHERTEXT, "encrypted_payload": "B" * 10000,
    })
    assert resp.status_code == 200
    assert callee["user_id"] in ws_manager._pending_call_signals
    _clear_signal_buffer()


@pytest.mark.asyncio
async def test_signal_rate_limit_is_shared_by_rest_and_websocket(client: AsyncClient):
    from app.services import call_rate_limiter
    alice = await _bootstrap_user(client, "alice")
    bob = await _bootstrap_user(client, "bob")
    # Signals sent over the WebSocket count against the same budget.
    for _ in range(call_rate_limiter.MAX_CALL_SIGNALS_PER_MINUTE):
        assert await call_rate_limiter.allow_call_signal(alice["user_id"])
    resp = await client.post("/v1/calls/signal", headers=_auth(alice), json={
        "recipient_id": bob["user_id"], "signal_type": "call_ringing",
        "call_id": "c1", "pqc_signature": FAKE_PQC_SIGNATURE, "encrypted_payload": "",
    })
    assert resp.status_code == 429
    _clear_signal_buffer()


@pytest.mark.asyncio
async def test_ice_servers_use_own_stun_with_relay(client: AsyncClient, monkeypatch):
    """With a relay, STUN is our own coturn, never a public server, next to TURN."""
    import hashlib
    import hmac

    import app.routers.calling as calling
    from app.main import app

    monkeypatch.setattr(calling, "TURN_SECRET", "test-secret")
    monkeypatch.setattr(app.state, "turn_relay_ip", "203.0.113.7", raising=False)
    user = await _bootstrap_user(client, "ice_relay")
    resp = await client.get("/v1/calls/ice-servers", headers=_auth(user))
    assert resp.status_code == 200
    servers = resp.json()["ice_servers"]
    assert [s["urls"] for s in servers] == ["stun:203.0.113.7:3478", "turn:203.0.113.7:3478?transport=udp"]
    assert "google" not in resp.text
    turn = servers[1]
    expiry, uid = turn["username"].split(":")
    assert uid == user["user_id"] and int(expiry) > 0
    expected = base64.b64encode(
        hmac.new(b"test-secret", turn["username"].encode(), hashlib.sha1).digest()
    ).decode()
    assert turn["credential"] == expected


@pytest.mark.asyncio
async def test_ice_restart_is_buffered_for_an_offline_peer_and_never_pushed(client: AsyncClient, monkeypatch):
    import json

    import app.routers.calling as calling
    from app.services.websocket_manager import ws_manager

    pushed = []

    async def fake_push(**kwargs):
        pushed.append(kwargs)

    monkeypatch.setattr(calling, "send_push_notification", fake_push)
    _clear_signal_buffer()
    alice = await _bootstrap_user(client, "restart_alice")
    bob = await _bootstrap_user(client, "restart_bob")
    # Bob could be pushed: only a call offer should ever wake him.
    await client.post("/v1/push/register", json={"token": "bob-token"}, headers=_auth(bob))

    resp = await client.post("/v1/calls/signal", headers=_auth(alice), json={
        "recipient_id": bob["user_id"], "signal_type": "call_ice_restart",
        "call_id": "c1", "pqc_signature": FAKE_PQC_SIGNATURE, "encrypted_payload": "restart",
    })
    assert resp.status_code == 200
    assert resp.json()["delivered"] is False
    buffered = [json.loads(p)["type"] for _, p in ws_manager._pending_call_signals[bob["user_id"]]]
    assert buffered == ["call_ice_restart"]
    assert pushed == []
    _clear_signal_buffer()


@pytest.mark.asyncio
async def test_call_verify_is_forwarded_and_never_pushed(client: AsyncClient, monkeypatch):
    """A code compared in a call (ADR-31): the relay passes it on like any in-call signal."""
    import json

    import app.routers.calling as calling
    from app.services.websocket_manager import ws_manager

    pushed = []

    async def fake_push(**kwargs):
        pushed.append(kwargs)

    monkeypatch.setattr(calling, "send_push_notification", fake_push)
    _clear_signal_buffer()
    alice = await _bootstrap_user(client, "verify_alice")
    bob = await _bootstrap_user(client, "verify_bob")
    await client.post("/v1/push/register", json={"token": "bob-token"}, headers=_auth(bob))

    resp = await client.post("/v1/calls/signal", headers=_auth(alice), json={
        "recipient_id": bob["user_id"], "signal_type": "call_verify",
        "call_id": "c1", "pqc_signature": FAKE_PQC_SIGNATURE, "encrypted_payload": "commit",
    })
    assert resp.status_code == 200
    buffered = [json.loads(p)["type"] for _, p in ws_manager._pending_call_signals[bob["user_id"]]]
    assert buffered == ["call_verify"]
    assert pushed == []
    _clear_signal_buffer()


@pytest.mark.asyncio
async def test_a_call_offer_wakes_an_offline_phone_with_a_call_push(client: AsyncClient, monkeypatch):
    import app.routers.calling as calling

    pushed = []

    async def fake_push(**kwargs):
        pushed.append(kwargs)

    monkeypatch.setattr(calling, "send_push_notification", fake_push)
    _clear_signal_buffer()
    alice = await _bootstrap_user(client, "offer_push_alice")
    bob = await _bootstrap_user(client, "offer_push_bob")
    await client.post("/v1/push/register", json={"token": "bob-token"}, headers=_auth(bob))

    resp = await client.post("/v1/calls/signal", headers=_auth(alice), json={
        "recipient_id": bob["user_id"], "signal_type": "call_offer",
        "call_id": "c-offer", "pqc_signature": FAKE_PQC_SIGNATURE, "kem_ciphertext": FAKE_KEM_CIPHERTEXT, "encrypted_payload": "offer",
    })
    assert resp.status_code == 200
    assert resp.json()["delivered"] is False
    # A call's push: it lasts a minute, so it never rings for a call that's over.
    assert len(pushed) == 1 and pushed[0]["for_call"] is True
    _clear_signal_buffer()


@pytest.mark.asyncio
async def test_ice_restarts_count_toward_the_signal_limit_not_the_offer_limit(client: AsyncClient):
    from app.services import call_rate_limiter

    _clear_signal_buffer()
    alice = await _bootstrap_user(client, "restart_limit")
    bob = await _bootstrap_user(client, "restart_limit_bob")
    for i in range(call_rate_limiter.MAX_CALL_OFFERS_PER_MINUTE + 2):
        resp = await client.post("/v1/calls/signal", headers=_auth(alice), json={
            "recipient_id": bob["user_id"], "signal_type": "call_ice_restart",
            "call_id": "c1", "pqc_signature": FAKE_PQC_SIGNATURE, "encrypted_payload": f"r{i}",
        })
        assert resp.status_code == 200
    _clear_signal_buffer()


@pytest.mark.asyncio
@pytest.mark.parametrize("signal_type", ["call_offer", "call_answer", "call_ice_candidate", "call_hangup"])
async def test_signal_without_pqc_signature_is_refused(client: AsyncClient, signal_type: str):
    """Every call signal carries an ML-DSA-65 signature: the relay refuses one without."""
    _clear_signal_buffer()
    alice = await _bootstrap_user(client, "nopqc_alice")
    bob = await _bootstrap_user(client, "nopqc_bob")
    body = {
        "recipient_id": bob["user_id"], "signal_type": signal_type, "call_id": "c1",
        "encrypted_payload": "x", "kem_ciphertext": FAKE_KEM_CIPHERTEXT,
    }
    assert (await client.post("/v1/calls/signal", headers=_auth(alice), json=body)).status_code == 422
    body["pqc_signature"] = ""
    assert (await client.post("/v1/calls/signal", headers=_auth(alice), json=body)).status_code == 422
    from app.services.websocket_manager import ws_manager
    assert bob["user_id"] not in ws_manager._pending_call_signals


@pytest.mark.asyncio
async def test_call_offer_without_kem_ciphertext_is_refused(client: AsyncClient, monkeypatch):
    """Every call is post-quantum: an offer without its ML-KEM-768 ciphertext is refused,
    before it counts against the offer limit or wakes anyone."""
    import app.routers.calling as calling

    pushed = []

    async def fake_push(**kwargs):
        pushed.append(kwargs)

    monkeypatch.setattr(calling, "send_push_notification", fake_push)
    _clear_signal_buffer()
    alice = await _bootstrap_user(client, "nokem_alice")
    bob = await _bootstrap_user(client, "nokem_bob")
    await client.post("/v1/push/register", json={"token": "bob-token"}, headers=_auth(bob))
    body = {
        "recipient_id": bob["user_id"], "signal_type": "call_offer", "call_id": "c1",
        "encrypted_payload": "offer", "pqc_signature": FAKE_PQC_SIGNATURE,
    }
    resp = await client.post("/v1/calls/signal", headers=_auth(alice), json=body)
    assert resp.status_code == 400
    assert resp.json()["detail"] == "kem_ciphertext is required on a call offer"
    resp = await client.post("/v1/calls/signal", headers=_auth(alice), json=dict(body, kem_ciphertext=""))
    assert resp.status_code == 400
    assert pushed == []
    from app.services.websocket_manager import ws_manager
    assert bob["user_id"] not in ws_manager._pending_call_signals

    # Other signals need none.
    ringing = dict(body, signal_type="call_ringing")
    assert (await client.post("/v1/calls/signal", headers=_auth(alice), json=ringing)).status_code == 200
    _clear_signal_buffer()


def _signal(to: dict, kind: str, call_id: str = "g1", **more) -> dict:
    return {"recipient_id": to["user_id"], "signal_type": kind, "call_id": call_id,
            "pqc_signature": FAKE_PQC_SIGNATURE, "encrypted_payload": "sealed", **more}


@pytest.mark.asyncio
async def test_a_group_ring_wakes_an_offline_phone_and_other_group_signals_dont(client: AsyncClient, monkeypatch):
    """The ring is kept and pushed like a call offer; the rest of a group call never pushes."""
    import app.routers.calling as calling

    woken = []

    async def wake(db, callee_id, caller_id):
        woken.append((callee_id, caller_id))

    monkeypatch.setattr(calling, "_wake_for_call", wake)
    _clear_signal_buffer()
    alice = await _bootstrap_user(client, "ringer")
    bob = await _bootstrap_user(client, "member")

    resp = await client.post("/v1/calls/signal", json=_signal(bob, "group_call"), headers=_auth(alice))
    assert resp.status_code == 200
    assert woken == []

    ring = _signal(bob, "group_ring", kem_ciphertext=FAKE_KEM_CIPHERTEXT)
    resp = await client.post("/v1/calls/signal", json=ring, headers=_auth(alice))
    assert resp.status_code == 200
    assert resp.json()["delivered"] is False
    assert woken == [(bob["user_id"], alice["user_id"])]

    from app.services.websocket_manager import ws_manager
    assert ws_manager._offer_kept(bob["user_id"], alice["user_id"], "g1")
    _clear_signal_buffer()


@pytest.mark.asyncio
async def test_a_group_ring_needs_a_kem_ciphertext(client: AsyncClient):
    alice = await _bootstrap_user(client, "ringer_nokem")
    bob = await _bootstrap_user(client, "member_nokem")
    resp = await client.post("/v1/calls/signal", json=_signal(bob, "group_ring"), headers=_auth(alice))
    assert resp.status_code == 400


@pytest.mark.asyncio
async def test_group_rings_have_their_own_limit(client: AsyncClient):
    """The largest group can be rung, twice a minute, and that leaves ordinary calls alone."""
    from app.services.call_rate_limiter import MAX_GROUP_RINGS_PER_MINUTE, MAX_GROUP_RINGS_TO_ONE_PER_MINUTE, allow_group_ring

    assert MAX_GROUP_RINGS_PER_MINUTE >= 31
    alice = await _bootstrap_user(client, "ring_spammer")
    bob = await _bootstrap_user(client, "ring_victim")
    ring = lambda i: _signal(bob, "group_ring", f"g{i}", kem_ciphertext=FAKE_KEM_CIPHERTEXT)
    # One phone is rung only a few times: each unanswered ring wakes it.
    for i in range(MAX_GROUP_RINGS_TO_ONE_PER_MINUTE):
        assert (await client.post("/v1/calls/signal", json=ring(i), headers=_auth(alice))).status_code == 200
    assert (await client.post("/v1/calls/signal", json=ring(98), headers=_auth(alice))).status_code == 429
    for i in range(MAX_GROUP_RINGS_PER_MINUTE - MAX_GROUP_RINGS_TO_ONE_PER_MINUTE):
        assert await allow_group_ring(alice["user_id"], f"member{i}")
    assert not await allow_group_ring(alice["user_id"], "one more")
    assert (await client.post("/v1/calls/signal", json=ring(99), headers=_auth(alice))).status_code == 429
    offer = _signal(bob, "call_offer", "c1", kem_ciphertext=FAKE_KEM_CIPHERTEXT)
    assert (await client.post("/v1/calls/signal", json=offer, headers=_auth(alice))).status_code == 200
    _clear_signal_buffer()


@pytest.mark.asyncio
async def test_a_group_calls_signals_leave_the_limit_of_other_calls_alone(client: AsyncClient):
    """Everyone in the largest group is told of each who comes or goes, and calls still get through."""
    from app.services.call_rate_limiter import MAX_CALL_SIGNALS_PER_MINUTE, MAX_GROUP_SIGNALS_PER_MINUTE, allow_group_signal

    alice = await _bootstrap_user(client, "group_talker")
    bob = await _bootstrap_user(client, "group_listener")
    assert MAX_GROUP_SIGNALS_PER_MINUTE > MAX_CALL_SIGNALS_PER_MINUTE
    for _ in range(MAX_GROUP_SIGNALS_PER_MINUTE):
        assert await allow_group_signal(alice["user_id"])
    news = _signal(bob, "group_call")
    assert (await client.post("/v1/calls/signal", json=news, headers=_auth(alice))).status_code == 429
    hangup = _signal(bob, "call_hangup", "c1")
    assert (await client.post("/v1/calls/signal", json=hangup, headers=_auth(alice))).status_code == 200
    _clear_signal_buffer()


@pytest.mark.asyncio
async def test_a_ring_refused_overall_doesnt_use_up_that_phones_share():
    from app.services.call_rate_limiter import (
        MAX_GROUP_RINGS_PER_MINUTE, MAX_GROUP_RINGS_TO_ONE_PER_MINUTE, _group_rings, allow_group_ring,
    )

    for i in range(MAX_GROUP_RINGS_PER_MINUTE):
        assert await allow_group_ring("alice", f"member{i}")
    for _ in range(MAX_GROUP_RINGS_TO_ONE_PER_MINUTE + 1):
        assert not await allow_group_ring("alice", "bob")
    _group_rings.reset()
    assert await allow_group_ring("alice", "bob")


def test_a_group_ring_called_off_before_the_phone_woke_is_marked_ended():
    import json
    import time

    from app.services.websocket_manager import _mark_ended_offers

    now = time.monotonic()
    ring = json.dumps({"type": "group_ring", "sender_id": "a", "call_id": "g1"})
    hangup = json.dumps({"type": "call_hangup", "sender_id": "a", "call_id": "g1"})
    assert json.loads(_mark_ended_offers([(now, ring), (now, hangup)], now)[0])["ended"] is True
    assert "ended" not in json.loads(_mark_ended_offers([(now, ring)], now)[0])
