"""A member's live QR code, shown to someone who is setting up the app.

The app shows it under New chat and in Settings, and makes a new one every second: the
member's user id, their key fingerprint and the time, signed with their Ed25519 key
(``InPersonCode`` in the app). It is proof that the member's phone showed it moments ago,
which is what an invite takes. So a code is good only while it's fresh, and only once.
"""

import base64
import struct
import time
from datetime import timedelta
from typing import Optional

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from fastapi import HTTPException

from app.auth import extract_ed25519_raw_pk
from app.models.db import Identity

# How old a code may be, or how new with a phone's clock running ahead: the window the app
# itself allows when it verifies someone (InPersonVerifier.LIVE_WINDOW_S).
LIVE_WINDOW_S = 60

# How long an invite made from a code can be used: setup goes on with it at once. Short, so that
# one left behind (setup given up, a lost reply) doesn't take up one of the member's few open
# invites for a week, which they couldn't see or cancel.
INVITE_TTL = timedelta(hours=1)

_DOMAIN = b"Sotto-live-code-v1"

# Codes already accepted, (user_id, issued_at) -> when they stop being fresh (epoch s). In
# memory, like the used sign-in tokens (app/auth.py): the relay is one process, and a restart
# forgets only codes that are fresh for two more minutes at most.
_used: dict[tuple[str, int], int] = {}


def reset() -> None:
    """For tests."""
    _used.clear()


def _lp(data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + data


def live_payload(user_id: str, fingerprint: bytes, issued_at: int) -> bytes:
    """What the code's signature covers (InPersonCode.livePayload in the app)."""
    return _DOMAIN + _lp(user_id.encode()) + _lp(fingerprint) + struct.pack(">Q", issued_at)


def _signed_by(member: Optional[Identity], user_id: str, fingerprint_b64: str, issued_at: int, signature_b64: str) -> bool:
    if member is None:
        return False
    try:
        fingerprint = base64.b64decode(fingerprint_b64, validate=True)
        signature = base64.b64decode(signature_b64, validate=True)
        key = extract_ed25519_raw_pk(base64.b64decode(member.public_signing_key))
    except ValueError:
        return False
    if len(fingerprint) != 32 or key is None:
        return False
    # The code is for the keys the member has now: a share code is its fingerprint's start.
    if base64.urlsafe_b64encode(fingerprint[:12]).decode() != member.share_code:
        return False
    try:
        Ed25519PublicKey.from_public_bytes(key).verify(signature, live_payload(user_id, fingerprint, issued_at))
    except (InvalidSignature, ValueError):
        return False
    return True


def accept(member: Optional[Identity], user_id: str, fingerprint_b64: str, issued_at: int, signature_b64: str) -> None:
    """Take the code as [member]'s, once, or refuse (403 with the reason).

    No await between the check for an earlier use and noting this one, so two requests with
    the same code can't both pass.
    """
    now = int(time.time())
    # The age first: an old picture of a code gets the same answer whether or not its member
    # still has an account here with those keys.
    if abs(now - issued_at) > LIVE_WINDOW_S:
        raise HTTPException(status_code=403, detail="member_code_expired")
    if not _signed_by(member, user_id, fingerprint_b64, issued_at, signature_b64):
        raise HTTPException(status_code=403, detail="member_code_invalid")
    for key in [k for k, until in _used.items() if until < now]:
        del _used[key]
    if (user_id, issued_at) in _used:
        raise HTTPException(status_code=403, detail="member_code_used")
    _used[(user_id, issued_at)] = issued_at + LIVE_WINDOW_S
