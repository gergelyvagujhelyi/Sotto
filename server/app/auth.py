"""Ed25519 + ML-DSA-65 signed-token authentication.

Token format: ``<user_id>.<timestamp_ms>.<ed25519_sig_b64>.<mldsa_sig_b64>``

The client signs ``<user_id>.<timestamp_ms>`` (UTF-8) with its Ed25519 private
signing key and with its ML-DSA-65 private key. The server verifies Ed25519
against the stored ``public_signing_key`` and ML-DSA-65 against the stored
``pqc_signing_key``. Both signatures are always required: a token without the
ML-DSA-65 part is refused, and so is any account without an ML-DSA-65 key
(every account registers one at sign-up; there is no classical-only account).

This provides hybrid post-quantum authentication: an attacker must break
both Ed25519 AND ML-DSA-65 to forge an auth token.
"""

import base64
import logging
import re
import time
from datetime import datetime, timezone
from typing import Optional

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from cryptography.exceptions import InvalidSignature
from fastapi import Depends, Header, HTTPException
from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession

from app import config
from app.database import get_db
from app.models.db import Identity

logger = logging.getLogger(__name__)

# The app names its version on every request (apps 0.7.24+). The relay keeps each account's
# latest and logs when it changes, so an update can be seen spreading. Only a plain version
# is taken: the header is the app's word, and anything else would end up in the log.
APP_VERSION_HEADER = "Sotto-App-Version"
_PLAIN_VERSION = re.compile(r"[0-9]{1,4}(\.[0-9]{1,6}){1,3}")


def plain_app_version(value: object) -> Optional[str]:
    """[value] when it's a plain dotted version ("0.7.24"), else None."""
    # fullmatch: "$" would also let a trailing newline through.
    return value if isinstance(value, str) and _PLAIN_VERSION.fullmatch(value) else None

# Tokens older than 5 minutes are rejected.
TOKEN_MAX_AGE_MS = 5 * 60 * 1000

# Tokens already accepted, by (user_id, timestamp_ms) -> when they expire (epoch ms).
# Each token is good for one request: a copied one can't be used again while it is
# fresh. The app gives every token its own timestamp. The key is not the token text:
# base64 decoding skips stray characters, so a copy with junk added would look new.
# In memory: the relay runs as one process (Dockerfile), and a restart only forgets
# tokens that are at most 5 minutes old.
_used_tokens: dict[tuple[str, int], int] = {}
# Clear out expired entries once the table is this big (cheap at relay traffic).
_USED_TOKENS_SWEEP_AT = 10_000


def _use_once(user_id: str, timestamp_ms: int, now_ms: int) -> None:
    """Record a verified token; raise ``ValueError`` if it was used before."""
    if len(_used_tokens) >= _USED_TOKENS_SWEEP_AT:
        for key in [k for k, expiry in _used_tokens.items() if expiry < now_ms]:
            del _used_tokens[key]
    key = (user_id, timestamp_ms)
    if key in _used_tokens:
        raise ValueError("Token already used")
    _used_tokens[key] = timestamp_ms + TOKEN_MAX_AGE_MS

# ML-DSA-65 raw public key is 1952 bytes.
_MLDSA65_RAW_PK_LEN = 1952
# Expected SPKI/DER header for ML-DSA-65 (22 bytes):
#   SEQUENCE { SEQUENCE { OID 2.16.840.1.101.3.4.3.18 } BIT STRING ... }
_MLDSA65_SPKI_HEADER = bytes.fromhex(
    "308207b2"          # SEQUENCE (outer)
    "300b"              # SEQUENCE (algorithm identifier)
    "0609608648016503040312"  # OID 2.16.840.1.101.3.4.3.18 (ML-DSA-65)
    "038207a100"        # BIT STRING header + unused-bits byte
)


# ML-KEM-768 raw encapsulation key is 1184 bytes.
_MLKEM768_RAW_PK_LEN = 1184
# Expected SPKI/DER header for ML-KEM-768 (22 bytes), as BouncyCastle encodes it:
#   SEQUENCE { SEQUENCE { OID 2.16.840.1.101.3.4.4.2 } BIT STRING ... }
_MLKEM768_SPKI_HEADER = bytes.fromhex(
    "308204b2"          # SEQUENCE (outer)
    "300b"              # SEQUENCE (algorithm identifier)
    "0609608648016503040402"  # OID 2.16.840.1.101.3.4.4.2 (ML-KEM-768)
    "038204a100"        # BIT STRING header + unused-bits byte
)


def _extract_raw_pk(key_bytes: bytes, raw_len: int, spki_header: bytes) -> Optional[bytes]:
    if len(key_bytes) == raw_len:
        return key_bytes  # Already raw (e.g. from pqcrypto library)
    if len(key_bytes) == len(spki_header) + raw_len and key_bytes.startswith(spki_header):
        return key_bytes[len(spki_header):]  # Strip DER header (the app sends SPKI)
    return None


def extract_mlkem_raw_pk(key_bytes: bytes) -> Optional[bytes]:
    """Raw ML-KEM-768 encapsulation key from X509/SPKI DER or raw encoding, else None."""
    return _extract_raw_pk(key_bytes, _MLKEM768_RAW_PK_LEN, _MLKEM768_SPKI_HEADER)


# X25519 raw public key is 32 bytes; its SPKI/DER header, as the app sends it, 12.
_X25519_RAW_PK_LEN = 32
_X25519_SPKI_HEADER = bytes.fromhex("302a300506032b656e032100")


def extract_x25519_raw_pk(key_bytes: bytes) -> Optional[bytes]:
    """Raw X25519 public key from X509/SPKI DER or raw encoding, else None."""
    return _extract_raw_pk(key_bytes, _X25519_RAW_PK_LEN, _X25519_SPKI_HEADER)


_ED25519_SPKI_HEADER = bytes.fromhex("302a300506032b6570032100")


def extract_ed25519_raw_pk(key_bytes: bytes) -> Optional[bytes]:
    """Raw Ed25519 public key from X509/SPKI DER or raw encoding, else None."""
    return _extract_raw_pk(key_bytes, 32, _ED25519_SPKI_HEADER)


def _extract_mldsa_raw_pk(key_bytes: bytes) -> Optional[bytes]:
    """Extract raw ML-DSA-65 public key from X509/SPKI DER or raw encoding."""
    return _extract_raw_pk(key_bytes, _MLDSA65_RAW_PK_LEN, _MLDSA65_SPKI_HEADER)


def _verify_mldsa_signature(
    raw_pk: bytes, message: bytes, signature: bytes,
) -> bool:
    """Verify an ML-DSA-65 signature using pqcrypto. Fails closed.

    pqcrypto 1.x (the relay's, since 2026-12-14) returns None on success and raises
    ``pqcrypto.InvalidSignatureError``, a ``ValueError``, on a bad signature. 0.4.x
    returned a bool (False for a bad signature, no exception), so the return value
    is still checked: under 0.4, ignoring it would accept any signature.
    tests/test_app_signatures.py checks signatures the app made (Bouncy Castle).
    """
    from pqcrypto.sign.ml_dsa_65 import verify
    try:
        result = verify(raw_pk, message, signature)
    except (ValueError, TypeError):
        return False
    except Exception:
        logger.warning("ML-DSA-65 verification raised", exc_info=True)
        return False
    return result is True or result is None


def verify_token(
    token: str,
    public_key_b64: str,
    pqc_signing_key_b64: str,
) -> str:
    """Verify an auth token and return the user_id.

    Both signatures are required: ``pqc_signing_key_b64`` is the account's stored
    ML-DSA-65 key, and an empty one (an account without it) fails.
    Raises ``ValueError`` on any verification failure.
    """
    parts = token.split(".")
    if len(parts) != 4:
        raise ValueError("Malformed token")

    # --- timestamp freshness ---
    try:
        timestamp_ms = int(parts[1])
    except ValueError:
        raise ValueError("Invalid timestamp")

    now_ms = int(time.time() * 1000)
    if abs(now_ms - timestamp_ms) > TOKEN_MAX_AGE_MS:
        raise ValueError("Token expired or clock skew too large")

    user_id = check_token_signatures(token, public_key_b64, pqc_signing_key_b64)

    # Only once the signatures verify: forged tokens must not fill the table.
    if config.AUTH_SINGLE_USE_TOKENS:
        _use_once(user_id, timestamp_ms, now_ms)
    return user_id


def check_token_signatures(
    token: str,
    public_key_b64: str,
    pqc_signing_key_b64: str,
) -> str:
    """The token's user_id if both signatures are by these keys, else ``ValueError``.

    No age or single-use check: also for checking a token again within its own request,
    against keys read under a lock.
    """
    parts = token.split(".")
    if len(parts) != 4:
        raise ValueError("Malformed token")
    if not pqc_signing_key_b64:
        raise ValueError("Account has no ML-DSA-65 key")

    user_id, timestamp_str, sig_b64, pqc_sig_b64 = parts

    # --- Ed25519 signature verification ---
    pub_bytes = base64.b64decode(public_key_b64)
    try:
        # Raw 32-byte Ed25519 public key (Android KeyManager export format)
        public_key = Ed25519PublicKey.from_public_bytes(pub_bytes)
    except Exception:
        # Fallback: the stored key may be in SPKI/DER format (Java default export)
        try:
            from cryptography.hazmat.primitives.serialization import (
                load_der_public_key,
            )
            public_key = load_der_public_key(pub_bytes)
            if not isinstance(public_key, Ed25519PublicKey):
                raise ValueError("Not an Ed25519 key")
        except Exception:
            raise ValueError("Cannot load public signing key")

    signed_payload = f"{user_id}.{timestamp_str}".encode("utf-8")
    signature = base64.b64decode(sig_b64)

    try:
        public_key.verify(signature, signed_payload)
    except InvalidSignature:
        raise ValueError("Invalid Ed25519 signature")

    # --- ML-DSA-65 signature verification ---
    # Always REQUIRED: allowing it to be omitted would let an attacker who
    # breaks Ed25519 bypass the hybrid auth model entirely.
    if not pqc_sig_b64:
        raise ValueError("ML-DSA-65 signature required")
    pqc_key_bytes = base64.b64decode(pqc_signing_key_b64)
    raw_pk = _extract_mldsa_raw_pk(pqc_key_bytes)
    if raw_pk is None:
        raise ValueError("Invalid ML-DSA-65 public key format")
    pqc_sig = base64.b64decode(pqc_sig_b64)
    if not _verify_mldsa_signature(raw_pk, signed_payload, pqc_sig):
        raise ValueError("Invalid ML-DSA-65 signature")
    return user_id


async def key_lookup_auth(
    authorization: Optional[str] = Header(None, alias="Authorization"),
    app_version: Optional[str] = Header(None, alias=APP_VERSION_HEADER),
    db: AsyncSession = Depends(get_db),
) -> Optional[str]:
    """Key lookups by members only, once KEY_LOOKUP_AUTH is on (config.py).

    Off, anyone may look keys up, as before 0.7.11 (IP rate-limited only). On, a valid
    sign-in token is required, so someone outside the relay can't confirm an account exists
    from a share code or user id, or watch when its keys change.
    """
    if not config.KEY_LOOKUP_AUTH:
        return None
    if authorization is None:
        raise HTTPException(status_code=401, detail="Authentication failed")
    return await verify_auth_token(authorization=authorization, app_version=app_version, db=db)


async def verify_auth_token(
    authorization: str = Header(..., alias="Authorization"),
    app_version: Optional[str] = Header(None, alias=APP_VERSION_HEADER),
    db: AsyncSession = Depends(get_db),
) -> str:
    """FastAPI dependency that extracts and verifies a signed auth token.

    Returns the verified ``user_id``.

    Expected header: ``Authorization: Bearer <user_id>.<ts>.<ed25519_sig>.<mldsa_sig>``
    """
    if not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="Authentication failed")

    token = authorization[7:]  # strip "Bearer "

    # Extract user_id from the token *before* DB lookup
    # Both signatures, always: a token without the ML-DSA-65 part is refused.
    parts = token.split(".")
    if len(parts) != 4:
        raise HTTPException(status_code=401, detail="Authentication failed")

    claimed_user_id = parts[0]

    # Fetch the public signing key (and PQC signing key) for this user
    result = await db.execute(
        select(Identity.public_signing_key, Identity.pqc_signing_key, Identity.app_version).where(
            Identity.user_id == claimed_user_id
        )
    )
    row = result.one_or_none()
    if row is None:
        raise HTTPException(status_code=401, detail="Authentication failed")

    public_key_b64, pqc_signing_key_b64, previous_version = row

    try:
        verified_user_id = verify_token(
            token, public_key_b64, pqc_signing_key_b64 or "",
        )
    except ValueError as e:
        logger.debug("Auth token rejected for %s: %s", claimed_user_id[:8], e)
        raise HTTPException(status_code=401, detail="Authentication failed")

    # Update last_seen_at in the request's own session and commit right away, so
    # it sticks whether or not the endpoint commits. A second session here would
    # need a second pooled connection while this one is still checked out: with
    # enough concurrent requests every request holds one and waits for another
    # (pool exhaustion, 30 s stalls).
    # The app's version goes in the same write, only when it changed.
    now = datetime.now(timezone.utc).replace(tzinfo=None)
    values = {"last_seen_at": now}
    version = plain_app_version(app_version)
    if version is not None and version != previous_version:
        values.update(app_version=version, app_version_at=now)
    try:
        await db.execute(
            update(Identity)
            .where(Identity.user_id == verified_user_id)
            .values(**values)
        )
        await db.commit()
    except Exception:
        await db.rollback()
        logger.warning("Failed to update last_seen_at for %s", verified_user_id[:8])
    else:
        if "app_version" in values:
            logger.info("App version: %s %s -> %s", verified_user_id[:8], previous_version or "(unknown)", version)

    return verified_user_id
