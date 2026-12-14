"""Tests for WebSocket authentication and protocol.

WebSocket tests use the sync Starlette TestClient since httpx doesn't
support WebSocket connections. Each test bootstraps users via the same
sync client to ensure the database is shared.
"""

import base64
import json
import time

import pytest

from tests.auth_helpers import pqc_bootstrap_fields, generate_ed25519_keypair, make_classical_token, make_token


def _make_token(private_key, user_id: str) -> str:
    """A dual-signed (Ed25519 + ML-DSA-65) token."""
    return make_token(private_key, user_id)


def _bootstrap_user_sync(tc, label: str) -> dict:
    """Bootstrap a user via the sync TestClient."""
    private_key, pub_key_b64 = generate_ed25519_keypair()
    resp = tc.post(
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


def test_ws_auth_success():
    """WebSocket should accept a valid signed token and return auth_ok."""
    from starlette.testclient import TestClient
    from app.main import app

    with TestClient(app) as tc:
        user = _bootstrap_user_sync(tc, "ws_user")
        token = _make_token(user["private_key"], user["user_id"])

        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": token}))
            resp = json.loads(ws.receive_text())
            assert resp["type"] == "auth_ok"

            # Ping/pong should work after auth
            ws.send_text(json.dumps({"type": "ping"}))
            pong = json.loads(ws.receive_text())
            assert pong["type"] == "pong"


def test_ws_auth_missing_token():
    """WebSocket should reject auth message without a token."""
    from starlette.testclient import TestClient
    from app.main import app

    with TestClient(app) as tc:
        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth"}))
            resp = json.loads(ws.receive_text())
            assert resp["type"] == "error"


def test_ws_auth_bad_token():
    """WebSocket should reject an invalid/malformed token."""
    from starlette.testclient import TestClient
    from app.main import app

    with TestClient(app) as tc:
        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": "bogus"}))
            resp = json.loads(ws.receive_text())
            assert resp["type"] == "error"


def test_ws_auth_unknown_user():
    """WebSocket should reject a token for a non-existent user."""
    from starlette.testclient import TestClient
    from app.main import app

    private_key, _ = generate_ed25519_keypair()
    token = _make_token(private_key, "nonexistent_user_id")

    with TestClient(app) as tc:
        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": token}))
            resp = json.loads(ws.receive_text())
            assert resp["type"] == "error"


def test_ws_auth_wrong_key():
    """WebSocket should reject a token signed with the wrong key."""
    from starlette.testclient import TestClient
    from app.main import app

    with TestClient(app) as tc:
        user = _bootstrap_user_sync(tc, "ws_wrong_key")
        wrong_key, _ = generate_ed25519_keypair()
        token = _make_token(wrong_key, user["user_id"])

        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": token}))
            resp = json.loads(ws.receive_text())
            assert resp["type"] == "error"


def test_ws_auth_refuses_a_three_part_token():
    """An Ed25519-only token (no ML-DSA-65 part) is refused on the socket too."""
    from starlette.testclient import TestClient
    from app.main import app

    with TestClient(app) as tc:
        user = _bootstrap_user_sync(tc, "ws_classical")
        token = make_classical_token(user["private_key"], user["user_id"])

        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": token}))
            resp = json.loads(ws.receive_text())
            assert resp == {"type": "error", "message": "Authentication failed"}


def test_ws_auth_ok_names_the_relay_version_and_whether_its_app_is_out():
    from starlette.testclient import TestClient
    from app import config
    from app.main import app

    with TestClient(app) as tc:
        user = _bootstrap_user_sync(tc, "ws_version")
        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": _make_token(user["private_key"], user["user_id"])}))
            resp = json.loads(ws.receive_text())
    assert resp == {"type": "auth_ok", "relay_version": config.RELAY_VERSION, "app_ready": False}


def test_signals_sent_while_the_socket_is_still_logging_in_come_after_auth_ok(monkeypatch):
    """The socket is registered before the key re-check, so a frame sent meanwhile
    went out before auth_ok, and the app took it for a failed login and dropped the
    connection. Now it gets nothing until auth_ok: call signals are buffered and
    delivered right after it."""
    from starlette.testclient import TestClient
    from app.main import app
    from app.services.websocket_manager import ws_manager

    real_register = ws_manager.register
    sent_meanwhile = []

    async def register_then_signal(user_id, websocket):
        await real_register(user_id, websocket)
        # What other requests can do during the re-check query:
        sent_meanwhile.append(await ws_manager.notify(user_id, "receipts"))
        sent_meanwhile.append(await ws_manager.relay_call_signal("caller", user_id, "call_hangup", "c1", "enc"))

    monkeypatch.setattr(ws_manager, "register", register_then_signal)
    with TestClient(app) as tc:
        user = _bootstrap_user_sync(tc, "logging_in")
        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": _make_token(user["private_key"], user["user_id"])}))
            assert json.loads(ws.receive_text())["type"] == "auth_ok"
            hangup = json.loads(ws.receive_text())
    assert hangup["type"] == "call_hangup" and hangup["call_id"] == "c1"
    assert sent_meanwhile == [False, False]  # not delivered: a message would get its push


def _register_push_sync(tc, user: dict, fid: bool = False) -> None:
    """Registers a push target: an older app's FCM token, or (fid) a Firebase installation
    ID, which every app since 0.5.5 registers instead."""
    from tests.auth_helpers import make_auth_header

    target = {"fid": "fid_for_ws_test"} if fid else {"token": "fcm_token_for_ws_test"}
    resp = tc.post(
        "/v1/push/register",
        json={**target, "platform": "android"},
        headers=make_auth_header(user["private_key"], user["user_id"]),
    )
    assert resp.status_code == 200


def _quiet_then_ping(tc, user: dict, quiet_s: float) -> dict:
    """Logs in, says nothing for [quiet_s], then pings: the answer, or the close."""
    from starlette.websockets import WebSocketDisconnect

    with tc.websocket_connect("/v1/ws") as ws:
        ws.send_text(json.dumps({"type": "auth", "token": _make_token(user["private_key"], user["user_id"])}))
        assert json.loads(ws.receive_text())["type"] == "auth_ok"
        time.sleep(quiet_s)
        try:
            ws.send_text(json.dumps({"type": "ping"}))
            return json.loads(ws.receive_text())
        except WebSocketDisconnect as e:
            return {"closed": e.code}


def test_a_phone_without_push_keeps_its_quiet_socket_longer(monkeypatch):
    """The Note 9 (no Google Play services) slept 5 minutes between Wi-Fi lease renewals,
    found its socket closed every time and logged in again, all day. Without push the
    socket is all it has, so it may stay quiet for longer; with push it's closed as before,
    so the push isn't held back by a dead socket."""
    from starlette.testclient import TestClient
    from app import config
    from app.main import app

    monkeypatch.setattr(config, "WS_IDLE_TIMEOUT_SECONDS", 0.3)
    monkeypatch.setattr(config, "WS_NO_PUSH_IDLE_TIMEOUT_SECONDS", 5)
    with TestClient(app) as tc:
        no_push = _bootstrap_user_sync(tc, "ws_no_push")
        with_push = _bootstrap_user_sync(tc, "ws_with_push")
        _register_push_sync(tc, with_push)

        assert _quiet_then_ping(tc, no_push, 0.8) == {"type": "pong"}
        assert _quiet_then_ping(tc, with_push, 0.8) == {"closed": 4008}


def test_a_phone_pushed_by_its_installation_id_gets_the_short_timeout(monkeypatch):
    """Every app since 0.5.5 registers a Firebase installation ID, not a token. The relay
    looked only at the token, so all of them got the long timeout meant for phones without
    push, and a dead socket could hold back their pushes for 30 minutes instead of 5."""
    from starlette.testclient import TestClient
    from app import config
    from app.main import app

    monkeypatch.setattr(config, "WS_IDLE_TIMEOUT_SECONDS", 0.3)
    monkeypatch.setattr(config, "WS_NO_PUSH_IDLE_TIMEOUT_SECONDS", 5)
    with TestClient(app) as tc:
        user = _bootstrap_user_sync(tc, "ws_with_fid")
        _register_push_sync(tc, user, fid=True)
        assert _quiet_then_ping(tc, user, 0.8) == {"closed": 4008}


def test_an_installation_id_registered_after_login_brings_back_the_short_timeout(monkeypatch):
    from starlette.testclient import TestClient
    from starlette.websockets import WebSocketDisconnect
    from app import config
    from app.main import app

    monkeypatch.setattr(config, "WS_IDLE_TIMEOUT_SECONDS", 0.3)
    monkeypatch.setattr(config, "WS_NO_PUSH_IDLE_TIMEOUT_SECONDS", 5)
    with TestClient(app) as tc:
        user = _bootstrap_user_sync(tc, "ws_fid_later")
        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": _make_token(user["private_key"], user["user_id"])}))
            assert json.loads(ws.receive_text())["type"] == "auth_ok"
            _register_push_sync(tc, user, fid=True)
            time.sleep(0.8)
            try:
                ws.send_text(json.dumps({"type": "ping"}))
                answer = json.loads(ws.receive_text())
            except WebSocketDisconnect as e:
                answer = {"closed": e.code}
    assert answer == {"closed": 4008}



def test_a_push_token_registered_after_login_brings_back_the_short_timeout(monkeypatch):
    """A phone registers its push token after its socket logged in (first setup, a token
    refresh). That socket mustn't keep the long timeout: once it has push, a dead socket
    would hold back its pushes."""
    from starlette.testclient import TestClient
    from starlette.websockets import WebSocketDisconnect
    from app import config
    from app.main import app

    monkeypatch.setattr(config, "WS_IDLE_TIMEOUT_SECONDS", 0.3)
    monkeypatch.setattr(config, "WS_NO_PUSH_IDLE_TIMEOUT_SECONDS", 5)
    with TestClient(app) as tc:
        user = _bootstrap_user_sync(tc, "ws_push_later")
        with tc.websocket_connect("/v1/ws") as ws:
            ws.send_text(json.dumps({"type": "auth", "token": _make_token(user["private_key"], user["user_id"])}))
            assert json.loads(ws.receive_text())["type"] == "auth_ok"
            _register_push_sync(tc, user)
            time.sleep(0.8)
            try:
                ws.send_text(json.dumps({"type": "ping"}))
                answer = json.loads(ws.receive_text())
            except WebSocketDisconnect as e:
                answer = {"closed": e.code}
    assert answer == {"closed": 4008}

def test_idle_timeouts_by_push():
    from app import config
    from app.routers.websocket import idle_timeout_seconds

    assert idle_timeout_seconds(True) == config.WS_IDLE_TIMEOUT_SECONDS == 300
    assert idle_timeout_seconds(False) == config.WS_NO_PUSH_IDLE_TIMEOUT_SECONDS == 1800
