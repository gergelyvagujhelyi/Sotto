"""E2E test fixtures — simulated clients with real Ed25519, ML-DSA-65 and ML-KEM-768 keys.

Every account has both post-quantum keys (the relay refuses sign-ups without
them), so every simulated client does too.
"""

import base64
import time
from dataclasses import dataclass, field
from typing import Optional

import pytest_asyncio
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives import serialization
from httpx import AsyncClient
from tests.auth_helpers import PqcKeys, fresh_ts_ms, generate_pqc_keys, mldsa_sign_b64, pqc_rotation_fields


@dataclass
class User:
    """A simulated client with full key material."""

    user_id: str
    share_code: str
    ed25519_private: Ed25519PrivateKey
    ed25519_pub_b64: str
    identity_key_b64: str
    # Post-quantum keys (every account has them)
    mldsa_public_b64: str
    mldsa_private: bytes = field(repr=False)
    pqc_ek_b64: str

    def token(self) -> str:
        """A dual-signed (Ed25519 + ML-DSA-65) token."""
        ts = str(fresh_ts_ms())
        payload = f"{self.user_id}.{ts}"
        payload_bytes = payload.encode("utf-8")
        sig_b64 = base64.b64encode(self.ed25519_private.sign(payload_bytes)).decode()
        return f"{payload}.{sig_b64}.{mldsa_sign_b64(self.mldsa_private, payload_bytes)}"

    def auth_header(self) -> dict:
        """Build Authorization header with dual-signed token."""
        return {"Authorization": f"Bearer {self.token()}"}

    def new_pqc(self) -> tuple[PqcKeys, dict]:
        """New post-quantum keys for a rotation, and the request fields that carry them."""
        keys = generate_pqc_keys()
        return keys, pqc_rotation_fields(keys)

    def adopt(self, ed_private: Ed25519PrivateKey, ed_pub_b64: str, pqc: PqcKeys, identity_key_b64: str = "") -> None:
        """Take the keys of an accepted rotation as this user's current ones."""
        self.ed25519_private = ed_private
        self.ed25519_pub_b64 = ed_pub_b64
        self.mldsa_public_b64 = pqc.mldsa_public_b64
        self.mldsa_private = pqc.mldsa_private
        self.pqc_ek_b64 = pqc.mlkem_public_b64
        if identity_key_b64:
            self.identity_key_b64 = identity_key_b64

    def endorse(self, body: dict) -> dict:
        """Add a rotation endorsement signed with this user's CURRENT keys."""
        from tests.rotation_helpers import endorse
        return endorse(
            body,
            user_id=self.user_id,
            old_identity_b64=self.identity_key_b64,
            old_signing_b64=self.ed25519_pub_b64,
            ed_private=self.ed25519_private,
            old_pqc_enc_b64=self.pqc_ek_b64,
            old_pqc_sign_b64=self.mldsa_public_b64,
            mldsa_private=self.mldsa_private,
        )


async def bootstrap_user(
    client: AsyncClient,
    *,
    label: str = "",
) -> User:
    """Bootstrap a user with real Ed25519, ML-DSA-65 and ML-KEM-768 keys."""
    ed_private = Ed25519PrivateKey.generate()
    ed_pub_bytes = ed_private.public_key().public_bytes(
        serialization.Encoding.Raw,
        serialization.PublicFormat.Raw,
    )
    ed_pub_b64 = base64.b64encode(ed_pub_bytes).decode()
    id_key = base64.b64encode(f"id_{label or 'user'}_{time.monotonic_ns()}".encode()).decode()

    pqc = generate_pqc_keys()
    mldsa_pub_b64 = pqc.mldsa_public_b64
    mldsa_private = pqc.mldsa_private
    pqc_ek_b64 = pqc.mlkem_public_b64

    resp = await client.post(
        "/v1/identity/bootstrap",
        json={
            "public_signing_key": ed_pub_b64,
            "public_identity_key": id_key,
            "pqc_encapsulation_key": pqc_ek_b64,
            "pqc_signing_key": mldsa_pub_b64,
        },
    )
    assert resp.status_code == 200, f"Bootstrap failed: {resp.text}"
    data = resp.json()

    return User(
        user_id=data["user_id"],
        share_code=data["share_code"],
        ed25519_private=ed_private,
        ed25519_pub_b64=ed_pub_b64,
        identity_key_b64=id_key,
        mldsa_public_b64=mldsa_pub_b64,
        mldsa_private=mldsa_private,
        pqc_ek_b64=pqc_ek_b64,
    )


@pytest_asyncio.fixture
async def alice(client: AsyncClient) -> User:
    return await bootstrap_user(client, label="alice")


@pytest_asyncio.fixture
async def bob(client: AsyncClient) -> User:
    return await bootstrap_user(client, label="bob")

