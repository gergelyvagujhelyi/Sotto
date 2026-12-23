"""What a rotation must replace, and what the old keys can no longer do once it's through."""

import base64

import pytest
from httpx import AsyncClient

from app.auth import verify_auth_token
from app.main import app
from tests.test_prekeys import Account, MLKEM_SPKI, X25519_SPKI, b64, rotate, sign_up

pytestmark = pytest.mark.asyncio


@pytest.mark.parametrize("kept", ["identity", "signing", "mlkem", "mldsa"])
async def test_a_rotation_must_replace_every_key(client: AsyncClient, kept):
    old = await sign_up(client)
    new = Account(user_id=old.user_id)
    if kept == "identity":
        new.identity_b64 = old.identity_b64
    elif kept == "signing":
        new.private_key, new.signing_b64 = old.private_key, old.signing_b64
    elif kept == "mlkem":
        new.pqc.mlkem_public_b64 = old.pqc.mlkem_public_b64
    else:
        new.pqc.mldsa_public_b64, new.pqc.mldsa_private = old.pqc.mldsa_public_b64, old.pqc.mldsa_private

    resp = await rotate(client, old, new)

    assert (resp.status_code, resp.json()["detail"]) == (400, "A key rotation must bring new keys")


@pytest.mark.parametrize("kept", ["identity", "mlkem"])
async def test_a_kept_key_in_another_encoding_is_still_the_same_key(client: AsyncClient, kept):
    old = await sign_up(client)
    new = Account(user_id=old.user_id)
    if kept == "identity":
        new.identity_b64 = b64(base64.b64decode(old.identity_b64)[len(X25519_SPKI):])
    else:
        new.pqc.mlkem_public_b64 = b64(MLKEM_SPKI + base64.b64decode(old.pqc.mlkem_public_b64))

    assert (await rotate(client, old, new)).status_code == 400


async def test_the_old_keys_cannot_delete_an_account_rotated_since_sign_in(client: AsyncClient):
    """The delete signed in with the old keys, then waited for the rotation to finish."""
    old = await sign_up(client)
    new = Account(user_id=old.user_id)
    stale = old.auth()
    assert (await rotate(client, old, new)).status_code == 200

    # As if sign-in had happened just before the rotation.
    app.dependency_overrides[verify_auth_token] = lambda: old.user_id
    try:
        refused = await client.delete("/v1/identity/me", headers=stale)
    finally:
        del app.dependency_overrides[verify_auth_token]

    assert refused.status_code == 401
    assert (await client.get(f"/v1/identity/{old.user_id}/keys")).status_code == 200
    assert (await client.delete("/v1/identity/me", headers=new.auth())).status_code == 200
