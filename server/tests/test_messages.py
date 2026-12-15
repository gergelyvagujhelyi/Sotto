"""Tests for message send, fetch, and acknowledge endpoints."""

import base64

import pytest
from httpx import AsyncClient

from tests.auth_helpers import FAKE_PQC_SIGNATURE, pqc_bootstrap_fields, generate_ed25519_keypair, make_auth_header


async def _bootstrap_user(client: AsyncClient, label: str) -> dict:
    """Helper to create a test user with real Ed25519 keys.

    Returns dict with 'user_id', 'private_key', and auth helper.
    """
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
    """Shorthand to build auth headers for a bootstrapped user."""
    return make_auth_header(user["private_key"], user["user_id"])


async def _until(condition, what: str) -> None:
    """Waits up to 2 s for [condition]; fails the test, saying [what] never happened, if not."""
    import asyncio

    for _ in range(200):
        if condition():
            return
        await asyncio.sleep(0.01)
    pytest.fail(f"never happened: {what}")


@pytest.mark.asyncio
async def test_send_and_fetch_message(client: AsyncClient):
    """Full flow: Alice sends to Bob, Bob fetches the encrypted envelope."""
    alice = await _bootstrap_user(client, "alice")
    bob = await _bootstrap_user(client, "bob")

    # Alice sends a message
    send_resp = await client.post(
        "/v1/messages/send",
        json={
            "recipient_id": bob["user_id"],
            "encrypted_body": base64.b64encode(b"encrypted_hello").decode(),
            "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": base64.b64encode(b"nonce_12byte").decode(),
        },
        headers=_auth(alice),
    )
    assert send_resp.status_code == 200
    msg_data = send_resp.json()
    assert "message_id" in msg_data
    assert "timestamp" in msg_data

    # Bob fetches pending messages
    fetch_resp = await client.get(
        "/v1/messages/pending",
        headers=_auth(bob),
    )
    assert fetch_resp.status_code == 200
    messages = fetch_resp.json()
    assert len(messages) == 1
    assert messages[0]["sender_id"] == alice["user_id"]
    assert messages[0]["encrypted_body"] == base64.b64encode(b"encrypted_hello").decode()
    assert messages[0]["message_id"] == msg_data["message_id"]


@pytest.mark.asyncio
async def test_ack_deletes_messages(client: AsyncClient):
    """After ACK, messages should be deleted from pending."""
    alice = await _bootstrap_user(client, "alice_ack")
    bob = await _bootstrap_user(client, "bob_ack")

    # Send
    send_resp = await client.post(
        "/v1/messages/send",
        json={
            "recipient_id": bob["user_id"],
            "encrypted_body": "encrypted",
            "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": "nonce",
        },
        headers=_auth(alice),
    )
    message_id = send_resp.json()["message_id"]

    # ACK
    ack_resp = await client.post(
        "/v1/messages/ack",
        json={"message_ids": [message_id]},
        headers=_auth(bob),
    )
    assert ack_resp.status_code == 200

    # Fetch again — should be empty
    fetch_resp = await client.get(
        "/v1/messages/pending",
        headers=_auth(bob),
    )
    assert fetch_resp.json() == []


@pytest.mark.asyncio
async def test_fetch_pending_empty(client: AsyncClient):
    """Fetching with no pending messages returns empty list."""
    user = await _bootstrap_user(client, "lonely")
    resp = await client.get(
        "/v1/messages/pending",
        headers=_auth(user),
    )
    assert resp.status_code == 200
    assert resp.json() == []


@pytest.mark.asyncio
async def test_multiple_messages_ordered(client: AsyncClient):
    """Multiple messages should be returned in chronological order."""
    alice = await _bootstrap_user(client, "alice_multi")
    bob = await _bootstrap_user(client, "bob_multi")

    for i in range(3):
        await client.post(
            "/v1/messages/send",
            json={
                "recipient_id": bob["user_id"],
                "encrypted_body": f"msg_{i}",
                "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": f"nonce_{i}",
            },
            headers=_auth(alice),
        )

    resp = await client.get(
        "/v1/messages/pending",
        headers=_auth(bob),
    )
    messages = resp.json()
    assert len(messages) == 3
    assert messages[0]["encrypted_body"] == "msg_0"
    assert messages[2]["encrypted_body"] == "msg_2"


@pytest.mark.asyncio
async def test_resend_with_same_client_id_is_stored_once(client: AsyncClient):
    """A resend after a lost response must not reach the recipient twice."""
    alice = await _bootstrap_user(client, "alice_resend")
    bob = await _bootstrap_user(client, "bob_resend")
    mallory = await _bootstrap_user(client, "mallory_resend")

    def body(ct: bytes, sender_cid: str) -> dict:
        return {
            "recipient_id": bob["user_id"],
            "encrypted_body": base64.b64encode(ct).decode(),
            "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": base64.b64encode(b"nonce_12byte").decode(),
            "client_message_id": sender_cid,
        }

    first = await client.post("/v1/messages/send", json=body(b"try1", "local-1"), headers=_auth(alice))
    again = await client.post("/v1/messages/send", json=body(b"try2", "local-1"), headers=_auth(alice))
    assert first.status_code == again.status_code == 200
    assert first.json() == again.json()

    # Another sender reusing the same client id gets its own message.
    other = await client.post("/v1/messages/send", json=body(b"m", "local-1"), headers=_auth(mallory))
    assert other.status_code == 200
    assert other.json()["message_id"] != first.json()["message_id"]

    pending = (await client.get("/v1/messages/pending", headers=_auth(bob))).json()
    assert sorted(m["encrypted_body"] for m in pending) == sorted(
        [base64.b64encode(b"try1").decode(), base64.b64encode(b"m").decode()]
    )


@pytest.mark.asyncio
async def test_pending_fetch_is_bounded_by_size(client: AsyncClient, monkeypatch):
    import app.routers.messages as messages

    monkeypatch.setattr(messages, "_MAX_PENDING_RESPONSE_BYTES", 2500)
    alice = await _bootstrap_user(client, "alice_size")
    bob = await _bootstrap_user(client, "bob_size")
    for i in range(5):
        body = {"recipient_id": bob["user_id"], "encrypted_body": str(i) * 1000, "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": "n"}
        assert (await client.post("/v1/messages/send", json=body, headers=_auth(alice))).status_code == 200

    first = (await client.get("/v1/messages/pending", headers=_auth(bob))).json()
    assert [m["encrypted_body"][0] for m in first] == ["0", "1"]

    await client.post("/v1/messages/ack", json={"message_ids": [m["message_id"] for m in first]}, headers=_auth(bob))
    # A single message larger than the budget is still delivered on its own.
    monkeypatch.setattr(messages, "_MAX_PENDING_RESPONSE_BYTES", 10)
    one = (await client.get("/v1/messages/pending", headers=_auth(bob))).json()
    assert [m["encrypted_body"][0] for m in one] == ["2"]


@pytest.mark.asyncio
async def test_failed_sends_count_toward_rate_limit(client: AsyncClient, monkeypatch):
    from app import config

    monkeypatch.setattr(config, "MESSAGE_BURST", 3)
    monkeypatch.setattr(config, "MESSAGE_RATE_PER_MINUTE", 0)
    alice = await _bootstrap_user(client, "alice_rl")
    bob = await _bootstrap_user(client, "bob_rl")
    nobody = {"recipient_id": "doesnotexist0000", "encrypted_body": "x", "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": "n"}
    for _ in range(3):
        assert (await client.post("/v1/messages/send", json=nobody, headers=_auth(alice))).status_code == 404
    ok = {"recipient_id": bob["user_id"], "encrypted_body": "x", "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": "n"}
    assert (await client.post("/v1/messages/send", json=ok, headers=_auth(alice))).status_code == 429


@pytest.mark.asyncio
async def test_send_without_pqc_signature_is_refused(client: AsyncClient):
    """Every envelope carries an ML-DSA-65 signature: the relay refuses one without."""
    alice = await _bootstrap_user(client, "alice_nopqc")
    bob = await _bootstrap_user(client, "bob_nopqc")
    body = {"recipient_id": bob["user_id"], "encrypted_body": "x", "nonce": "n", "signature": "c2ln"}
    assert (await client.post("/v1/messages/send", json=body, headers=_auth(alice))).status_code == 422
    body["pqc_signature"] = ""
    assert (await client.post("/v1/messages/send", json=body, headers=_auth(alice))).status_code == 422
    assert (await client.get("/v1/messages/pending", headers=_auth(bob))).json() == []


@pytest.mark.asyncio
async def test_a_send_is_answered_before_the_push_to_a_phone_without_a_socket(client: AsyncClient, monkeypatch):
    """The message is stored before the push goes out, so the sender's answer (its one tick)
    doesn't wait for Firebase. Awaited, that call made such sends 0.15 to 0.3 s slower, and
    seconds slower at times."""
    import asyncio
    import app.routers.messages as messages

    firebase_answers = asyncio.Event()
    started: list[dict] = []
    done: list[dict] = []

    async def slow_push(**kwargs):
        started.append(kwargs)
        await firebase_answers.wait()
        done.append(kwargs)
        return True

    monkeypatch.setattr(messages, "send_push_notification", slow_push)
    alice = await _bootstrap_user(client, "alice_push_later")
    bob = await _bootstrap_user(client, "bob_push_later")
    register = await client.post("/v1/push/register", json={"fid": "fid_bob_push_later"}, headers=_auth(bob))
    assert register.status_code == 200

    # Bob has no socket: his phone must be woken by push.
    send = client.post(
        "/v1/messages/send",
        json={"recipient_id": bob["user_id"], "encrypted_body": "x", "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": "n"},
        headers=_auth(alice),
    )
    try:
        resp = await asyncio.wait_for(send, timeout=3)
        assert resp.status_code == 200
        assert done == []  # answered while Firebase hasn't answered yet

        # The push still goes out, to Bob's phone.
        await _until(lambda: started, "the push started")
        assert [p["recipient_id"] for p in started] == [bob["user_id"]]
        assert started[0]["fid"] == "fid_bob_push_later"
    finally:
        firebase_answers.set()  # never leaves the push waiting, whatever failed
    await _until(lambda: done, "the push finished")
    assert len(done) == 1
    assert [m["message_id"] for m in (await client.get("/v1/messages/pending", headers=_auth(bob))).json()] == [
        resp.json()["message_id"]
    ]


def _send_metrics(m) -> dict[str, str]:
    return dict(line.rsplit(" ", 1) for line in m.expose().splitlines() if line.startswith("send_"))


def test_send_metrics_keep_slow_sends_steps_and_their_longest():
    """Which step of a send stalls (#132): totals only, and the steps of slow sends."""
    from app.services.metrics import Metrics, SLOW_SEND_SECONDS

    m = Metrics()
    m.record_send({"before": 0.01, "rate_limit": 0.02, "store": 0.03, "socket": 0.01})
    m.record_send({"before": 0.01, "recipient_lock": SLOW_SEND_SECONDS + 0.2, "socket": 0.3})
    m.record_send({"socket": SLOW_SEND_SECONDS + 1.0, "not_a_step": 9.0})
    lines = _send_metrics(m)
    assert lines["send_requests_total"] == "3"
    assert lines["send_slow_total"] == "2"
    assert lines['send_slow_longest_step_total{step="recipient_lock"}'] == "1"
    assert lines['send_slow_longest_step_total{step="socket"}'] == "1"
    assert lines['send_slow_longest_step_total{step="store"}'] == "0"
    # The fast send's steps aren't in the slow sends' sums.
    assert float(lines['send_slow_step_seconds_total{step="socket"}']) == pytest.approx(SLOW_SEND_SECONDS + 1.3)
    assert float(lines['send_slow_step_seconds_total{step="store"}']) == 0
    # The longest of each step is kept from any send.
    assert float(lines['send_step_seconds_max{step="store"}']) == pytest.approx(0.03)
    # A name that isn't a step is left out (no new label from a typo).
    assert not any("not_a_step" in key for key in lines)


@pytest.mark.asyncio
async def test_a_send_slowed_by_its_socket_signal_says_so_in_metrics(client: AsyncClient, monkeypatch):
    import asyncio

    import app.routers.messages as messages
    import app.services.metrics as metrics_module
    from app.services.metrics import Metrics

    fresh = Metrics()
    monkeypatch.setattr(metrics_module, "metrics", fresh)
    monkeypatch.setattr(metrics_module, "SLOW_SEND_SECONDS", 0.05)

    async def stalled_socket(recipient_id: str, sender_id: str) -> bool:
        await asyncio.sleep(0.2)
        return True

    monkeypatch.setattr(messages.ws_manager, "notify_new_message", stalled_socket)
    alice = await _bootstrap_user(client, "alice_timed")
    bob = await _bootstrap_user(client, "bob_timed")
    resp = await client.post(
        "/v1/messages/send",
        json={"recipient_id": bob["user_id"], "encrypted_body": "x", "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": "n"},
        headers=_auth(alice),
    )
    assert resp.status_code == 200

    lines = _send_metrics(fresh)
    assert lines["send_requests_total"] == "1"
    assert lines["send_slow_total"] == "1"
    assert lines['send_slow_longest_step_total{step="socket"}'] == "1"
    assert 0.2 <= float(lines['send_slow_step_seconds_total{step="socket"}']) < 1.0
    # Every step was timed, the time before the send's own code too (from the middleware).
    for step in ("before", "rate_limit", "recipient_lock", "checks", "store", "after"):
        assert float(lines[f'send_step_seconds_max{{step="{step}"}}']) > 0, step


@pytest.mark.asyncio
async def test_a_resend_answered_from_what_is_stored_is_timed_too(client: AsyncClient, monkeypatch):
    import app.services.metrics as metrics_module
    from app.services.metrics import Metrics

    fresh = Metrics()
    monkeypatch.setattr(metrics_module, "metrics", fresh)
    alice = await _bootstrap_user(client, "alice_retimed")
    bob = await _bootstrap_user(client, "bob_retimed")
    body = {"recipient_id": bob["user_id"], "encrypted_body": "x", "pqc_signature": FAKE_PQC_SIGNATURE,
            "nonce": "n", "client_message_id": "local-1"}
    for _ in range(2):
        assert (await client.post("/v1/messages/send", json=body, headers=_auth(alice))).status_code == 200
    assert _send_metrics(fresh)["send_requests_total"] == "2"
