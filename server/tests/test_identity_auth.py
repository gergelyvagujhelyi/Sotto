"""Tests for authenticated identity endpoints: deletion and key rotation."""

import base64
import os

import pytest
from httpx import AsyncClient

from tests.auth_helpers import (
    FAKE_PQC_SIGNATURE,
    generate_ed25519_keypair,
    make_auth_header,
    make_classical_auth_header,
    pqc_bootstrap_fields,
    pqc_keys_for,
    pqc_rotation_fields,
)
from tests.rotation_helpers import endorse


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
    data["pub_key_b64"] = pub_key_b64
    data["identity_key_b64"] = base64.b64encode(f"id_{label}_padding!".encode()).decode()
    return data


def _endorse(user: dict, body: dict) -> dict:
    old_pqc = pqc_keys_for(user["private_key"])
    return endorse(
        body,
        user_id=user["user_id"],
        old_identity_b64=user["identity_key_b64"],
        old_signing_b64=user["pub_key_b64"],
        ed_private=user["private_key"],
        old_pqc_enc_b64=old_pqc.mlkem_public_b64,
        old_pqc_sign_b64=old_pqc.mldsa_public_b64,
        mldsa_private=old_pqc.mldsa_private,
    )


def _new_pqc_fields(new_private_key) -> dict:
    """The new key set's post-quantum keys, with the ML-DSA-65 proof of possession."""
    return pqc_rotation_fields(pqc_keys_for(new_private_key))


def _auth(user: dict) -> dict:
    return make_auth_header(user["private_key"], user["user_id"])


@pytest.mark.asyncio
async def test_delete_identity(client: AsyncClient):
    """DELETE /v1/identity/me should remove the user and all their data."""
    user = await _bootstrap_user(client, "delete_me")

    resp = await client.delete("/v1/identity/me", headers=_auth(user))
    assert resp.status_code == 200
    assert resp.json()["status"] == "deleted"

    # Verify user is gone
    resp = await client.get(f"/v1/identity/{user['user_id']}/keys")
    assert resp.status_code == 404


@pytest.mark.asyncio
async def test_delete_clears_received_but_delivers_sent_messages(client: AsyncClient):
    """Deleting a user removes messages addressed to them. Messages they sent
    (such as the account_deleted notice the app sends right before deleting)
    must still reach their recipients."""
    alice = await _bootstrap_user(client, "alice_del")
    bob = await _bootstrap_user(client, "bob_del")

    def msg(to: dict, body: str) -> dict:
        return {"recipient_id": to["user_id"], "encrypted_body": body, "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": "nonce"}

    await client.post("/v1/messages/send", json=msg(bob, "goodbye"), headers=_auth(alice))
    await client.post("/v1/messages/send", json=msg(alice, "hi alice"), headers=_auth(bob))

    assert (await client.delete("/v1/identity/me", headers=_auth(alice))).status_code == 200

    pending = (await client.get("/v1/messages/pending", headers=_auth(bob))).json()
    assert [m["encrypted_body"] for m in pending] == ["goodbye"]

    from sqlalchemy import select

    from app.models.db import PendingMessage
    from tests.conftest import test_session

    async with test_session() as db:
        to_alice = (await db.execute(
            select(PendingMessage).where(PendingMessage.recipient_id == alice["user_id"])
        )).scalars().all()
    assert to_alice == []


@pytest.mark.asyncio
async def test_delete_requires_auth(client: AsyncClient):
    """DELETE /v1/identity/me without auth should return 422."""
    resp = await client.delete("/v1/identity/me")
    assert resp.status_code == 422


@pytest.mark.asyncio
async def test_rotate_keys(client: AsyncClient):
    """PUT /v1/identity/me/keys should update signing and identity keys."""
    user = await _bootstrap_user(client, "rotate_me")

    new_private_key, new_pub_key_b64 = generate_ed25519_keypair()
    new_id_key = base64.b64encode(b"new_identity_key_pad!").decode()

    # Sign the new public key with the new private key (proof of possession)
    proof_sig = new_private_key.sign(new_pub_key_b64.encode("utf-8"))
    proof_b64 = base64.b64encode(proof_sig).decode()

    # Rotate — authenticated with the OLD key
    resp = await client.put(
        "/v1/identity/me/keys",
        json=_endorse(user, {
            "public_signing_key": new_pub_key_b64,
            "public_identity_key": new_id_key,
            "new_key_proof": proof_b64,
            **_new_pqc_fields(new_private_key),
        }),
        headers=_auth(user),
    )
    assert resp.status_code == 200
    assert resp.json()["status"] == "ok"

    # Verify old key no longer works
    resp = await client.get("/v1/messages/pending", headers=_auth(user))
    assert resp.status_code == 401

    # Verify new key works
    new_headers = make_auth_header(new_private_key, user["user_id"])
    resp = await client.get("/v1/messages/pending", headers=new_headers)
    assert resp.status_code == 200


@pytest.mark.asyncio
async def test_rotate_keys_updates_key_bundle(client: AsyncClient):
    """After rotation, fetching the key bundle should return the new keys."""
    user = await _bootstrap_user(client, "rotate_bundle")

    new_private_key, new_pub_key_b64 = generate_ed25519_keypair()
    new_id_key = base64.b64encode(b"rotated_id_key_pad!!").decode()

    proof_sig = new_private_key.sign(new_pub_key_b64.encode("utf-8"))
    proof_b64 = base64.b64encode(proof_sig).decode()

    await client.put(
        "/v1/identity/me/keys",
        json=_endorse(user, {
            "public_signing_key": new_pub_key_b64,
            "public_identity_key": new_id_key,
            "new_key_proof": proof_b64,
            **_new_pqc_fields(new_private_key),
        }),
        headers=_auth(user),
    )

    resp = await client.get(f"/v1/identity/{user['user_id']}/keys")
    assert resp.status_code == 200
    bundle = resp.json()
    assert bundle["public_signing_key"] == new_pub_key_b64
    assert bundle["public_identity_key"] == new_id_key


def _rotation(user: dict, **pqc) -> tuple:
    """New keys (post-quantum ones included) and an endorsed rotation body to them;
    [pqc] overrides the post-quantum fields."""
    new_private_key, new_pub_key_b64 = generate_ed25519_keypair()
    body = {
        "public_signing_key": new_pub_key_b64,
        "public_identity_key": base64.b64encode(os.urandom(32)).decode(),
        "new_key_proof": base64.b64encode(new_private_key.sign(new_pub_key_b64.encode("utf-8"))).decode(),
        **_new_pqc_fields(new_private_key),
        **pqc,
    }
    return new_private_key, _endorse(user, body)


async def _bundle(client: AsyncClient, user: dict) -> dict:
    return (await client.get(f"/v1/identity/{user['user_id']}/keys")).json()


@pytest.mark.asyncio
@pytest.mark.parametrize("field", ["pqc_signing_key", "pqc_encapsulation_key"])
async def test_rotation_cannot_clear_a_pqc_key(client: AsyncClient, field: str):
    """"" would remove the key: refused, even with a valid endorsement of the new set."""
    user = await _bootstrap_user(client, "clear_" + field)
    before = await _bundle(client, user)
    _, body = _rotation(user, **{field: ""})
    resp = await client.put("/v1/identity/me/keys", json=body, headers=_auth(user))
    assert resp.status_code == 400
    assert "Cannot clear PQC" in resp.json()["detail"]
    assert await _bundle(client, user) == before


@pytest.mark.asyncio
@pytest.mark.parametrize("field,size", [
    ("pqc_encapsulation_key", 1000),
    ("pqc_encapsulation_key", 1952),
    ("pqc_signing_key", 1184),
    ("pqc_signing_key", 2000),
])
async def test_rotation_refuses_wrong_size_pqc_keys(client: AsyncClient, field: str, size: int):
    user = await _bootstrap_user(client, "size_" + field)
    pqc = {field: base64.b64encode(b"\x02" * size).decode()}
    if field == "pqc_signing_key":
        pqc["pqc_key_proof"] = FAKE_PQC_SIGNATURE
    _, body = _rotation(user, **pqc)
    resp = await client.put("/v1/identity/me/keys", json=body, headers=_auth(user))
    assert resp.status_code == 400
    assert "is not an ML-" in resp.json()["detail"]


@pytest.mark.asyncio
async def test_rotation_requires_the_mldsa_endorsement(client: AsyncClient):
    user = await _bootstrap_user(client, "no_pqc_endorsement")
    _, body = _rotation(user)
    for bad in ("", FAKE_PQC_SIGNATURE):
        resp = await client.put(
            "/v1/identity/me/keys", json=dict(body, rotation_pqc_signature=bad), headers=_auth(user),
        )
        assert resp.status_code == 400
        assert resp.json()["detail"] == "Rotation ML-DSA endorsement invalid"


async def _strip_stored(user: dict, **values) -> None:
    """Make the stored account lack a key (none can be made so through the API)."""
    from sqlalchemy import update

    from app.models.db import Identity
    from tests.conftest import test_session

    async with test_session() as db:
        await db.execute(update(Identity).where(Identity.user_id == user["user_id"]).values(**values))
        await db.commit()


@pytest.mark.asyncio
async def test_an_account_without_a_stored_mldsa_key_can_neither_sign_in_nor_rotate(client: AsyncClient):
    user = await _bootstrap_user(client, "no_stored_mldsa")
    await _strip_stored(user, pqc_signing_key="")
    for headers in (_auth(user), make_classical_auth_header(user["private_key"], user["user_id"])):
        assert (await client.get("/v1/messages/pending", headers=headers)).status_code == 401
        _, body = _rotation(user)
        assert (await client.put("/v1/identity/me/keys", json=body, headers=headers)).status_code == 401


@pytest.mark.asyncio
async def test_rotation_gives_an_account_without_a_stored_mlkem_key_one(client: AsyncClient):
    """An account somehow without an ML-KEM-768 key still has to send both new keys,
    and the rotation gives it one."""
    user = await _bootstrap_user(client, "no_stored_mlkem")
    old = pqc_keys_for(user["private_key"])
    await _strip_stored(user, pqc_encapsulation_key="")

    from tests.rotation_helpers import endorse

    def endorsed(body: dict) -> dict:
        return endorse(
            body, user_id=user["user_id"], old_identity_b64=user["identity_key_b64"],
            old_signing_b64=user["pub_key_b64"], ed_private=user["private_key"],
            old_pqc_enc_b64="", old_pqc_sign_b64=old.mldsa_public_b64, mldsa_private=old.mldsa_private,
        )

    new_private_key, new_pub_key_b64 = generate_ed25519_keypair()
    body = {
        "public_signing_key": new_pub_key_b64,
        "public_identity_key": base64.b64encode(os.urandom(32)).decode(),
        "new_key_proof": base64.b64encode(new_private_key.sign(new_pub_key_b64.encode("utf-8"))).decode(),
        **_new_pqc_fields(new_private_key),
    }
    del body["pqc_encapsulation_key"]
    resp = await client.put("/v1/identity/me/keys", json=endorsed(body), headers=_auth(user))
    assert resp.status_code == 400
    assert resp.json()["detail"] == "A key rotation must include new PQC keys"

    body["pqc_encapsulation_key"] = pqc_keys_for(new_private_key).mlkem_public_b64
    resp = await client.put("/v1/identity/me/keys", json=endorsed(body), headers=_auth(user))
    assert resp.status_code == 200, resp.text
    assert (await _bundle(client, user))["pqc_encapsulation_key"] == body["pqc_encapsulation_key"]


@pytest.mark.asyncio
async def test_three_part_tokens_are_refused(client: AsyncClient):
    """An Ed25519-only token is refused on every authenticated endpoint."""
    user = await _bootstrap_user(client, "classical_token")
    headers = make_classical_auth_header(user["private_key"], user["user_id"])
    assert (await client.get("/v1/messages/pending", headers=headers)).status_code == 401
    assert (await client.delete("/v1/identity/me", headers=make_classical_auth_header(
        user["private_key"], user["user_id"]))).status_code == 401
    assert (await client.get("/v1/messages/pending", headers=_auth(user))).status_code == 200
