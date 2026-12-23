"""Prekeys: the temporary keys a phone publishes so new chats don't start from its long-term keys.

docs/prekeys.md has the design. The relay keeps one signed set per account and hands it out
with the account's key bundle. It checks a set only so that a broken upload fails at once:
the other phone checks the signatures itself and doesn't trust the relay's word.
"""

import base64
import time

from cryptography.exceptions import InvalidSignature
from fastapi import HTTPException
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth import _extract_mldsa_raw_pk, _verify_mldsa_signature, extract_mlkem_raw_pk, extract_x25519_raw_pk
from app.models.db import Prekeys
from app.models.schemas import PrekeySet

PREKEY_DOMAIN = b"Sotto-prekey-v1"
# How far ahead of the relay's clock a set may be dated. Contacts refuse a set older than the
# newest they have seen, so one dated years ahead would shut out every later one.
MAX_AHEAD_MS = 24 * 60 * 60 * 1000


def _lp(data: bytes) -> bytes:
    return len(data).to_bytes(4, "big") + data


def prekey_payload(
    user_id: str, fingerprint: bytes, prekey_id: str, created_ms: int, x25519_key: bytes, mlkem_key: bytes,
) -> bytes:
    """What both long-term signing keys sign (the app builds the same bytes).

    The keys go in as they were sent, encoding included, as in the fingerprint.
    """
    return b"".join(_lp(part) for part in (
        PREKEY_DOMAIN,
        user_id.encode("utf-8"),
        fingerprint,
        prekey_id.encode("ascii"),
        created_ms.to_bytes(8, "big"),
        x25519_key,
        mlkem_key,
    ))


def _decode(field: str, value: str) -> bytes:
    try:
        return base64.b64decode(value, validate=True)
    except Exception:
        raise HTTPException(status_code=400, detail=f"Invalid base64 in prekeys.{field}")


def check_set(prekeys: PrekeySet, user_id: str, fingerprint: bytes, ed25519_key, mldsa_key: bytes) -> None:
    """400 unless the set is well formed and signed by the account's keys, those of [fingerprint]."""
    x25519 = _decode("x25519_key", prekeys.x25519_key)
    if extract_x25519_raw_pk(x25519) is None:
        raise HTTPException(status_code=400, detail="prekeys.x25519_key is not an X25519 public key")
    mlkem = _decode("mlkem_key", prekeys.mlkem_key)
    if extract_mlkem_raw_pk(mlkem) is None:
        raise HTTPException(status_code=400, detail="prekeys.mlkem_key is not an ML-KEM-768 public key")
    if prekeys.created_ms > int(time.time() * 1000) + MAX_AHEAD_MS:
        raise HTTPException(status_code=400, detail="prekeys.created_ms is in the future")

    payload = prekey_payload(user_id, fingerprint, prekeys.prekey_id, prekeys.created_ms, x25519, mlkem)
    try:
        ed25519_key.verify(_decode("signature", prekeys.signature), payload)
    except InvalidSignature:
        raise HTTPException(status_code=400, detail="prekeys.signature is invalid")
    raw_mldsa = _extract_mldsa_raw_pk(mldsa_key)
    pqc_signature = _decode("pqc_signature", prekeys.pqc_signature)
    if raw_mldsa is None or not _verify_mldsa_signature(raw_mldsa, payload, pqc_signature):
        raise HTTPException(status_code=400, detail="prekeys.pqc_signature is invalid")


async def store_set(db: AsyncSession, user_id: str, prekeys: PrekeySet, *, new_keys: bool = False) -> None:
    """Replace the account's set with a newer one; the caller commits.

    The caller holds the identity row's lock, so uploads and rotations take turns. The stored
    set sent again (its reply got lost) is fine. An older one, or another one with the same
    date, is refused with 409: contacts would refuse it too.

    [new_keys]: the set comes with a key rotation and replaces the stored one whatever its date.
    Whoever stole the old keys may have published a set dated ahead, which must not stop the
    owner from rotating them away. Contacts start over with the dates when the keys change.
    """
    stored = await db.get(Prekeys, user_id, populate_existing=True)
    if stored is None:
        stored = Prekeys(user_id=user_id)
        db.add(stored)
    elif not new_keys:
        same = (
            stored.prekey_id == prekeys.prekey_id
            and stored.created_ms == prekeys.created_ms
            and stored.x25519_key == prekeys.x25519_key
            and stored.mlkem_key == prekeys.mlkem_key
        )
        if not same and (prekeys.created_ms <= stored.created_ms or prekeys.prekey_id == stored.prekey_id):
            raise HTTPException(status_code=409, detail="prekeys_not_newer")
    stored.prekey_id = prekeys.prekey_id
    stored.created_ms = prekeys.created_ms
    stored.x25519_key = prekeys.x25519_key
    stored.mlkem_key = prekeys.mlkem_key
    stored.signature = prekeys.signature
    stored.pqc_signature = prekeys.pqc_signature
