"""WebSocket endpoint for real-time message delivery signals.

Clients authenticate with a signed token and receive JSON notifications when
new messages are available. Message content is never sent over WebSocket —
only a signal to fetch from the REST API.

Protocol:
- Client sends: {"type": "auth", "token": "<user_id>.<ts_ms>.<ed25519_b64>.<mldsa_b64>"} (both signatures required)
- Server sends: {"type": "auth_ok", "relay_version": "...", "app_ready": bool} on success
- Server sends: {"type": "app_release", "version": "..."} when the app of its version is out
- Server sends: {"type": "new_message", "sender_id": "..."}
- Client sends: {"type": "ping"} periodically
- Server sends: {"type": "pong"}
"""

import asyncio
import json
import logging
from typing import Optional

from fastapi import APIRouter, Depends, WebSocket, WebSocketDisconnect
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth import verify_token
from app import config
from app.database import get_db
from app.models.db import Identity
from app.services import app_release as app_release_service
from app.services.websocket_manager import ws_manager

router = APIRouter(tags=["websocket"])
logger = logging.getLogger(__name__)

_MAX_AUTH_MESSAGE_BYTES = 8192      # Auth and ping, the only messages the socket takes


def idle_timeout_seconds(has_push: bool) -> int:
    """How long a socket may stay quiet. A phone with push gets a push for anything a dead
    socket would swallow, but only once the socket is closed, so its socket is closed soon.
    A phone without push has nothing else (config.WS_NO_PUSH_IDLE_TIMEOUT_SECONDS)."""
    return config.WS_IDLE_TIMEOUT_SECONDS if has_push else config.WS_NO_PUSH_IDLE_TIMEOUT_SECONDS


async def _has_push(db: AsyncSession, user_id: str) -> bool:
    try:
        row = (await db.execute(
            select(Identity.fcm_token, Identity.fcm_fid).where(Identity.user_id == user_id)
        )).one_or_none()
    finally:
        await db.close()
    return row is not None and _push_target(*row)


def _push_target(fcm_token: Optional[str], fcm_fid: Optional[str]) -> bool:
    """Whether the account can be pushed: by its Firebase installation ID (every app since
    0.5.5) or by an older app's FCM token. Until 2026-12-14 only the token counted, so every
    current phone got the long timeout meant for phones without push."""
    return bool(fcm_fid or fcm_token)


async def _next_frame(websocket: WebSocket, db: AsyncSession, user_id: str, has_push: bool) -> tuple[Optional[str], bool]:
    """The next text frame, or None once the socket has been quiet too long; and whether the
    account has push now. A socket that logged in without push is checked again after every
    WS_IDLE_TIMEOUT_SECONDS of quiet: a token registered since (a phone registers it after its
    first login) gives it the short timeout, so a dead socket can't hold back its pushes for
    longer than before."""
    receive = asyncio.ensure_future(websocket.receive_text())
    quiet = 0.0
    try:
        while True:
            step = min(config.WS_IDLE_TIMEOUT_SECONDS, idle_timeout_seconds(has_push) - quiet)
            if step <= 0:
                return None, has_push
            done, _ = await asyncio.wait({receive}, timeout=step)
            if done:
                return receive.result(), has_push
            quiet += step
            if not has_push:
                has_push = await _has_push(db, user_id)
    finally:
        if not receive.done():
            receive.cancel()


@router.websocket("/v1/ws")
async def websocket_endpoint(
    websocket: WebSocket,
    db: AsyncSession = Depends(get_db),
) -> None:
    """Handle a WebSocket connection for real-time delivery signals."""
    user_id: Optional[str] = None

    try:
        # Wait for auth message (with timeout to prevent pre-auth resource exhaustion)
        await websocket.accept()
        try:
            raw = await asyncio.wait_for(websocket.receive_text(), timeout=10)
        except asyncio.TimeoutError:
            await websocket.close(code=4008, reason="Auth timeout")
            return
        if len(raw) > _MAX_AUTH_MESSAGE_BYTES:
            await websocket.close(code=4009, reason="Message too large")
            return
        try:
            msg = json.loads(raw)
        except json.JSONDecodeError:
            await websocket.send_text(
                json.dumps({"type": "error", "message": "Invalid JSON"})
            )
            await websocket.close(code=4002)
            return

        if msg.get("type") != "auth" or not msg.get("token"):
            await websocket.send_text(
                json.dumps({"type": "error", "message": "Expected auth message with token"})
            )
            await websocket.close(code=4001)
            return

        token = msg["token"]

        # Verify signed auth token against stored public keys: both the Ed25519
        # and the ML-DSA-65 signature, always (four parts).
        parts = token.split(".")
        if len(parts) != 4:
            await websocket.send_text(
                json.dumps({"type": "error", "message": "Authentication failed"})
            )
            await websocket.close(code=4003)
            return

        claimed_user_id = parts[0]
        result = await db.execute(
            select(Identity.public_signing_key, Identity.pqc_signing_key, Identity.fcm_token, Identity.fcm_fid).where(
                Identity.user_id == claimed_user_id
            )
        )
        row = result.one_or_none()
        # Explicitly close the DB session after auth to release the connection
        # back to the pool. Without this, the session stays open for the entire
        # WebSocket lifetime (potentially hours), exhausting the pool.
        # Any later DB use must be short and close the session again.
        await db.close()
        if row is None:
            await websocket.send_text(
                json.dumps({"type": "error", "message": "Authentication failed"})
            )
            await websocket.close(code=4003)
            return
        pub_key_b64, pqc_signing_key_b64, fcm_token, fcm_fid = row
        has_push = _push_target(fcm_token, fcm_fid)

        try:
            user_id = verify_token(token, pub_key_b64, pqc_signing_key_b64 or "")
        except ValueError as e:
            await websocket.send_text(
                json.dumps({"type": "error", "message": "Authentication failed"})
            )
            await websocket.close(code=4003)
            return

        # Register with the manager (accept was already called above)
        await ws_manager.register(user_id, websocket)

        # A key rotation or deletion that committed after the lookup above ran
        # its disconnect_user() before this socket was registered, so the purge
        # missed it. Re-check now that we are registered: anything committing
        # from here on will find and close this socket.
        # (A closed AsyncSession can be used again; close it again right after.)
        try:
            current = (await db.execute(
                select(Identity.public_signing_key).where(Identity.user_id == user_id)
            )).scalar_one_or_none()
        finally:
            await db.close()
        if current != pub_key_b64:
            await ws_manager.disconnect(user_id, websocket)
            await websocket.send_text(
                json.dumps({"type": "error", "message": "Authentication failed"})
            )
            await websocket.close(code=4003)
            user_id = None  # already unregistered; skip the cleanup in finally
            return
        logger.debug("WebSocket authenticated: %s", user_id[:8])

        # Which Sotto the relay runs, and whether that app is out: a phone on an older app
        # says so (services/app_release.py). Older apps ignore the extra fields.
        release = app_release_service.app_release
        await websocket.send_text(
            json.dumps({"type": "auth_ok", "relay_version": release.version, "app_ready": release.ready})
        )

        # Flush pending call signals AFTER auth_ok so the client doesn't
        # mistake a buffered signal for a failed auth response. The flush also
        # opens the socket to sends: until now everything for it was held back.
        await ws_manager.flush_pending_signals(user_id, websocket)

        # Keep alive loop — idle connections are closed after timeout
        while True:
            raw, has_push = await _next_frame(websocket, db, user_id, has_push)
            if raw is None:
                await websocket.close(code=4008, reason="Idle timeout")
                break
            if len(raw) > _MAX_AUTH_MESSAGE_BYTES:
                await websocket.send_text(
                    json.dumps({"type": "error", "message": "Message too large"})
                )
                continue
            try:
                msg = json.loads(raw)
            except json.JSONDecodeError:
                await websocket.send_text(
                    json.dumps({"type": "error", "message": "Invalid JSON"})
                )
                continue

            msg_type = msg.get("type")

            if msg_type == "ping":
                await websocket.send_text(json.dumps({"type": "pong"}))
            else:
                # Nothing else is taken from the socket: call signals go through
                # POST /v1/calls/signal (no app ever sent them here). Say so, rather
                # than leave a caller waiting for a ring that never comes.
                await websocket.send_text(
                    json.dumps({"type": "error", "message": "Unsupported message type"})
                )

    except WebSocketDisconnect:
        pass
    except Exception:
        logger.exception("WebSocket error for user %s", user_id[:8] if user_id else "unknown")
    finally:
        if user_id:
            await ws_manager.disconnect(user_id, websocket)
