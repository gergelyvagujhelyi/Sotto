"""E2E key rotation tests: rotate → re-auth → PQC downgrade prevention.

Tests the full key lifecycle including proof-of-possession, PQC key
rotation with ML-DSA proofs, and the security invariant that every rotation
brings new PQC keys and none can be cleared.
"""

import base64

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives import serialization
from httpx import AsyncClient

from tests.e2e.conftest import User, bootstrap_user
from tests.auth_helpers import FAKE_PQC_SIGNATURE


# ── Helpers ──────────────────────────────────────────────────────────


def _new_ed25519():
    pk = Ed25519PrivateKey.generate()
    pub = pk.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    return pk, base64.b64encode(pub).decode()


def _ed25519_proof(new_private: Ed25519PrivateKey, new_pub_b64: str) -> str:
    sig = new_private.sign(new_pub_b64.encode("utf-8"))
    return base64.b64encode(sig).decode()


# ── Classical key rotation ───────────────────────────────────────────


@pytest.mark.asyncio
async def test_rotate_keys_then_reauth(client: AsyncClient, alice: User):
    """After rotation, old key is rejected and new key works."""
    new_pk, new_pub_b64 = _new_ed25519()
    new_id_key = base64.b64encode(b"rotated_identity_key!").decode()
    proof = _ed25519_proof(new_pk, new_pub_b64)
    new_pqc, pqc_fields = alice.new_pqc()

    resp = await client.put(
        "/v1/identity/me/keys",
        json=alice.endorse({
            "public_signing_key": new_pub_b64,
            "public_identity_key": new_id_key,
            "new_key_proof": proof,
            **pqc_fields,
        }),
        headers=alice.auth_header(),
    )
    assert resp.status_code == 200
    assert resp.json()["status"] == "ok"
    new_share_code = resp.json()["share_code"]

    # Old key rejected
    old_resp = await client.get("/v1/messages/pending", headers=alice.auth_header())
    assert old_resp.status_code == 401

    # New keys work
    alice.adopt(new_pk, new_pub_b64, new_pqc)
    new_resp = await client.get("/v1/messages/pending", headers=alice.auth_header())
    assert new_resp.status_code == 200


@pytest.mark.asyncio
async def test_rotate_updates_key_bundle(client: AsyncClient, alice: User):
    """After rotation, the key bundle endpoint returns the new keys."""
    new_pk, new_pub_b64 = _new_ed25519()
    new_id_key = base64.b64encode(b"new_bundle_id_key!!!").decode()
    proof = _ed25519_proof(new_pk, new_pub_b64)
    new_pqc, pqc_fields = alice.new_pqc()

    resp = await client.put(
        "/v1/identity/me/keys",
        json=alice.endorse({
            "public_signing_key": new_pub_b64,
            "public_identity_key": new_id_key,
            "new_key_proof": proof,
            **pqc_fields,
        }),
        headers=alice.auth_header(),
    )
    assert resp.status_code == 200, resp.text

    bundle = (await client.get(f"/v1/identity/{alice.user_id}/keys")).json()
    assert bundle["public_signing_key"] == new_pub_b64
    assert bundle["public_identity_key"] == new_id_key
    assert bundle["pqc_encapsulation_key"] == new_pqc.mlkem_public_b64
    assert bundle["pqc_signing_key"] == new_pqc.mldsa_public_b64


@pytest.mark.asyncio
async def test_rotate_updates_share_code(client: AsyncClient, alice: User):
    """Share code changes when identity key changes."""
    old_share_code = alice.share_code

    new_pk, new_pub_b64 = _new_ed25519()
    new_id_key = base64.b64encode(b"different_id_key!!!!").decode()
    proof = _ed25519_proof(new_pk, new_pub_b64)
    _, pqc_fields = alice.new_pqc()

    resp = await client.put(
        "/v1/identity/me/keys",
        json=alice.endorse({
            "public_signing_key": new_pub_b64,
            "public_identity_key": new_id_key,
            "new_key_proof": proof,
            **pqc_fields,
        }),
        headers=alice.auth_header(),
    )
    new_share_code = resp.json()["share_code"]
    assert new_share_code != old_share_code

    # Old share code no longer resolves
    old_resolve = await client.get(f"/v1/identity/resolve/{old_share_code}")
    assert old_resolve.status_code == 404

    # New share code works
    new_resolve = await client.get(f"/v1/identity/resolve/{new_share_code}")
    assert new_resolve.status_code == 200
    assert new_resolve.json()["user_id"] == alice.user_id


@pytest.mark.asyncio
async def test_rotate_bad_proof_rejected(client: AsyncClient, alice: User):
    """Rotation with wrong proof-of-possession is rejected."""
    new_pk, new_pub_b64 = _new_ed25519()
    wrong_pk, _ = _new_ed25519()
    bad_proof = _ed25519_proof(wrong_pk, new_pub_b64)

    resp = await client.put(
        "/v1/identity/me/keys",
        json={
            "public_signing_key": new_pub_b64,
            "public_identity_key": alice.identity_key_b64,
            "new_key_proof": bad_proof,
        },
        headers=alice.auth_header(),
    )
    assert resp.status_code == 400


# ── PQC key rotation ────────────────────────────────────────────────


@pytest.mark.asyncio
async def test_rotate_with_pqc_keys(client: AsyncClient, alice: User):
    """Rotate Ed25519, ML-KEM-768 and ML-DSA-65 keys with valid proofs."""
    from pqcrypto.kem.ml_kem_768 import generate_keypair as kem_keygen
    from pqcrypto.sign.ml_dsa_65 import generate_keypair as dsa_keygen, sign as dsa_sign

    new_pk, new_pub_b64 = _new_ed25519()
    new_id_key = base64.b64encode(b"pqc_rotated_id_key!!").decode()
    ed_proof = _ed25519_proof(new_pk, new_pub_b64)

    new_kem_pub_b64 = base64.b64encode(kem_keygen()[0]).decode()
    new_dsa_pub, new_dsa_priv = dsa_keygen()
    new_dsa_pub_b64 = base64.b64encode(new_dsa_pub).decode()
    pqc_proof = base64.b64encode(
        dsa_sign(new_dsa_priv, new_dsa_pub_b64.encode("utf-8"))
    ).decode()

    resp = await client.put(
        "/v1/identity/me/keys",
        json=alice.endorse({
            "public_signing_key": new_pub_b64,
            "public_identity_key": new_id_key,
            "new_key_proof": ed_proof,
            "pqc_encapsulation_key": new_kem_pub_b64,
            "pqc_signing_key": new_dsa_pub_b64,
            "pqc_key_proof": pqc_proof,
        }),
        headers=alice.auth_header(),
    )
    assert resp.status_code == 200

    # Verify new PQC keys are stored
    bundle = (await client.get(f"/v1/identity/{alice.user_id}/keys")).json()
    assert bundle["pqc_encapsulation_key"] == new_kem_pub_b64
    assert bundle["pqc_signing_key"] == new_dsa_pub_b64

    # Auth with new dual-signed token works
    alice.ed25519_private = new_pk
    alice.mldsa_private = new_dsa_priv
    resp = await client.get("/v1/messages/pending", headers=alice.auth_header())
    assert resp.status_code == 200


@pytest.mark.asyncio
async def test_cannot_clear_pqc_key_once_set(client: AsyncClient, alice: User):
    """Security: PQC signing key cannot be removed — prevents auth downgrade."""
    new_pk, new_pub_b64 = _new_ed25519()
    ed_proof = _ed25519_proof(new_pk, new_pub_b64)

    # Try to clear PQC key by sending empty string
    resp = await client.put(
        "/v1/identity/me/keys",
        json={
            "public_signing_key": new_pub_b64,
            "public_identity_key": alice.identity_key_b64,
            "new_key_proof": ed_proof,
            "pqc_signing_key": "",
        },
        headers=alice.auth_header(),
    )
    assert resp.status_code == 400
    assert "Cannot clear PQC" in resp.json()["detail"]


@pytest.mark.asyncio
async def test_cannot_clear_pqc_encapsulation_key(client: AsyncClient, alice: User):
    """Security: the ML-KEM-768 key can't be removed either, even with a valid endorsement."""
    new_pk, new_pub_b64 = _new_ed25519()
    ed_proof = _ed25519_proof(new_pk, new_pub_b64)

    resp = await client.put(
        "/v1/identity/me/keys",
        json=alice.endorse({
            "public_signing_key": new_pub_b64,
            "public_identity_key": alice.identity_key_b64,
            "new_key_proof": ed_proof,
            "pqc_encapsulation_key": "",
        }),
        headers=alice.auth_header(),
    )
    assert resp.status_code == 400
    assert "Cannot clear PQC" in resp.json()["detail"]
    bundle = (await client.get(f"/v1/identity/{alice.user_id}/keys")).json()
    assert bundle["pqc_encapsulation_key"] == alice.pqc_ek_b64


@pytest.mark.asyncio
@pytest.mark.parametrize("omitted", [
    ("pqc_encapsulation_key",),
    ("pqc_signing_key", "pqc_key_proof"),
    ("pqc_encapsulation_key", "pqc_signing_key", "pqc_key_proof"),
])
@pytest.mark.parametrize("as_null", [False, True])
async def test_rotation_without_new_pqc_keys_is_refused(client: AsyncClient, alice: User, omitted, as_null):
    """A rotation renews the whole key set: leaving out (or nulling) either post-quantum
    key is refused, even with a valid endorsement, and nothing changes."""
    before = (await client.get(f"/v1/identity/{alice.user_id}/keys")).json()
    new_pk, new_pub_b64 = _new_ed25519()
    _, pqc_fields = alice.new_pqc()
    body = {
        "public_signing_key": new_pub_b64,
        "public_identity_key": alice.identity_key_b64,
        "new_key_proof": _ed25519_proof(new_pk, new_pub_b64),
        **pqc_fields,
    }
    for field in omitted:
        if as_null and field != "pqc_key_proof":
            body[field] = None
        else:
            del body[field]

    resp = await client.put("/v1/identity/me/keys", json=alice.endorse(body), headers=alice.auth_header())
    assert resp.status_code == 400
    assert resp.json()["detail"] == "A key rotation must include new PQC keys"
    assert (await client.get(f"/v1/identity/{alice.user_id}/keys")).json() == before
    assert (await client.get("/v1/messages/pending", headers=alice.auth_header())).status_code == 200


@pytest.mark.asyncio
async def test_pqc_rotation_without_proof_rejected(client: AsyncClient, alice: User):
    """PQC key rotation without proof-of-possession is rejected."""
    from pqcrypto.sign.ml_dsa_65 import generate_keypair as dsa_keygen

    new_pk, new_pub_b64 = _new_ed25519()
    ed_proof = _ed25519_proof(new_pk, new_pub_b64)
    new_dsa_pub, _ = dsa_keygen()
    new_dsa_pub_b64 = base64.b64encode(new_dsa_pub).decode()
    new_pqc, _ = alice.new_pqc()

    resp = await client.put(
        "/v1/identity/me/keys",
        json={
            "public_signing_key": new_pub_b64,
            "public_identity_key": alice.identity_key_b64,
            "new_key_proof": ed_proof,
            "pqc_encapsulation_key": new_pqc.mlkem_public_b64,
            "pqc_signing_key": new_dsa_pub_b64,
            # Missing pqc_key_proof
        },
        headers=alice.auth_header(),
    )
    assert resp.status_code == 400
    assert resp.json()["detail"] == "pqc_key_proof required when rotating PQC signing key"


# ── Account deletion ─────────────────────────────────────────────────


@pytest.mark.asyncio
async def test_delete_identity_clears_everything(client: AsyncClient):
    """Deleting an account removes identity, received messages, and share code."""
    alice = await bootstrap_user(client, label="del_alice")
    bob = await bootstrap_user(client, label="del_bob")

    # Alice sends a message
    await client.post(
        "/v1/messages/send",
        json={
            "recipient_id": bob.user_id,
            "encrypted_body": "goodbye",
            "pqc_signature": FAKE_PQC_SIGNATURE, "nonce": "n",
        },
        headers=alice.auth_header(),
    )

    # Delete Alice
    resp = await client.delete("/v1/identity/me", headers=alice.auth_header())
    assert resp.status_code == 200

    # Alice's key bundle is gone
    assert (await client.get(f"/v1/identity/{alice.user_id}/keys")).status_code == 404

    # Alice's share code no longer resolves
    assert (await client.get(f"/v1/identity/resolve/{alice.share_code}")).status_code == 404

    # What Alice already sent (in the app: her account_deleted notice) is still
    # delivered to Bob.
    msgs = (await client.get("/v1/messages/pending", headers=bob.auth_header())).json()
    assert [m["encrypted_body"] for m in msgs] == ["goodbye"]


# ── Rate limit ───────────────────────────────────────────────────────


async def _rotate(client: AsyncClient, user: User, *, good_proof: bool = True) -> int:
    new_pk, new_pub_b64 = _new_ed25519()
    new_id_key = base64.b64encode(new_pub_b64.encode()[:24]).decode()
    proof_key = new_pk if good_proof else _new_ed25519()[0]
    new_pqc, pqc_fields = user.new_pqc()
    resp = await client.put(
        "/v1/identity/me/keys",
        json=user.endorse({
            "public_signing_key": new_pub_b64,
            "public_identity_key": new_id_key,
            "new_key_proof": _ed25519_proof(proof_key, new_pub_b64),
            **pqc_fields,
        }),
        headers=user.auth_header(),
    )
    if resp.status_code == 200:
        user.adopt(new_pk, new_pub_b64, new_pqc, new_id_key)
    return resp.status_code


@pytest.mark.asyncio
async def test_key_rotation_is_rate_limited_per_account(client: AsyncClient, alice: User, bob: User):
    """A few rotations an hour per account; failed attempts count too; others unaffected."""
    assert await _rotate(client, alice, good_proof=False) == 400
    for _ in range(4):
        assert await _rotate(client, alice) == 200
    assert await _rotate(client, alice) == 429
    # The limited request changed nothing: the current keys still sign in.
    assert (await client.get("/v1/messages/pending", headers=alice.auth_header())).status_code == 200
    assert await _rotate(client, bob) == 200
