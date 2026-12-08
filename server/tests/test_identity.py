"""Tests for identity bootstrap and key discovery endpoints."""

import base64

import pytest
from httpx import AsyncClient

from app.auth import _MLDSA65_SPKI_HEADER, _MLKEM768_SPKI_HEADER
from tests.auth_helpers import generate_pqc_keys


def _b64(data: bytes) -> str:
    return base64.b64encode(data).decode()


def _sign_up_body(label: str, **overrides) -> dict:
    """A sign-up with real ML-KEM-768 and ML-DSA-65 keys (every account has both)."""
    body = {
        "public_signing_key": _b64(f"sign_{label}".encode()),
        "public_identity_key": _b64(f"id_{label}_padding".encode()),
        **generate_pqc_keys().bootstrap_fields(),
    }
    body.update(overrides)
    return body


@pytest.mark.asyncio
async def test_bootstrap_creates_identity(client: AsyncClient):
    """POST /v1/identity/bootstrap should create a new user."""
    response = await client.post("/v1/identity/bootstrap", json=_sign_up_body("create"))
    assert response.status_code == 200
    data = response.json()
    assert "user_id" in data
    assert "share_code" in data
    assert len(data["user_id"]) == 16


@pytest.mark.asyncio
async def test_bootstrap_takes_spki_encoded_pqc_keys(client: AsyncClient):
    """The app sends its keys X.509/SPKI-encoded (BouncyCastle): 1206 and 1974 bytes."""
    keys = generate_pqc_keys()
    body = _sign_up_body(
        "spki",
        pqc_encapsulation_key=_b64(_MLKEM768_SPKI_HEADER + base64.b64decode(keys.mlkem_public_b64)),
        pqc_signing_key=_b64(_MLDSA65_SPKI_HEADER + base64.b64decode(keys.mldsa_public_b64)),
    )
    response = await client.post("/v1/identity/bootstrap", json=body)
    assert response.status_code == 200, response.text
    bundle = (await client.get(f"/v1/identity/{response.json()['user_id']}/keys")).json()
    assert bundle["pqc_encapsulation_key"] == body["pqc_encapsulation_key"]
    assert bundle["pqc_signing_key"] == body["pqc_signing_key"]


@pytest.mark.asyncio
@pytest.mark.parametrize("field", ["pqc_encapsulation_key", "pqc_signing_key"])
async def test_bootstrap_without_a_pqc_key_is_refused(client: AsyncClient, field: str):
    """No classical-only accounts: both post-quantum keys are required."""
    body = _sign_up_body("missing")
    del body[field]
    assert (await client.post("/v1/identity/bootstrap", json=body)).status_code == 422

    body = _sign_up_body("empty", **{field: ""})
    response = await client.post("/v1/identity/bootstrap", json=body)
    assert response.status_code == 400
    assert response.json()["detail"] == f"{field} is required"


@pytest.mark.asyncio
@pytest.mark.parametrize("field,size", [
    ("pqc_encapsulation_key", 1183),
    ("pqc_encapsulation_key", 1185),
    ("pqc_encapsulation_key", 1952),  # an ML-DSA-65 key in the ML-KEM slot
    ("pqc_encapsulation_key", 16),
    ("pqc_signing_key", 1951),
    ("pqc_signing_key", 1953),
    ("pqc_signing_key", 1184),  # an ML-KEM-768 key in the ML-DSA slot
    ("pqc_signing_key", 16),
])
async def test_bootstrap_with_wrong_size_pqc_key_is_refused(client: AsyncClient, field: str, size: int):
    body = _sign_up_body("size", **{field: _b64(b"\x01" * size)})
    response = await client.post("/v1/identity/bootstrap", json=body)
    assert response.status_code == 400
    assert "is not an ML-" in response.json()["detail"]


@pytest.mark.asyncio
@pytest.mark.parametrize("field,header", [
    ("pqc_encapsulation_key", _MLDSA65_SPKI_HEADER),
    ("pqc_signing_key", _MLKEM768_SPKI_HEADER),
])
async def test_bootstrap_with_spki_of_another_algorithm_is_refused(client: AsyncClient, field: str, header: bytes):
    """Right length, wrong SPKI header (OID): not the key it should be."""
    keys = generate_pqc_keys()
    raw = base64.b64decode(keys.mlkem_public_b64 if field == "pqc_encapsulation_key" else keys.mldsa_public_b64)
    wrong = header[:2] + b"\x00" * (len(header) - 2)  # same length, not this algorithm's header
    body = _sign_up_body("oid", **{field: _b64(wrong + raw)})
    assert (await client.post("/v1/identity/bootstrap", json=body)).status_code == 400


@pytest.mark.asyncio
async def test_bootstrap_with_invalid_base64_pqc_key_is_refused(client: AsyncClient):
    body = _sign_up_body("b64", pqc_signing_key="not base64!!")
    response = await client.post("/v1/identity/bootstrap", json=body)
    assert response.status_code == 400
    assert response.json()["detail"] == "Invalid base64 in pqc_signing_key"


@pytest.mark.asyncio
async def test_fetch_key_bundle(client: AsyncClient):
    """GET /v1/identity/{user_id}/keys should return the public key bundle."""
    # Bootstrap first
    body = _sign_up_body("test")
    bootstrap = await client.post("/v1/identity/bootstrap", json=body)
    user_id = bootstrap.json()["user_id"]

    # Fetch keys
    response = await client.get(f"/v1/identity/{user_id}/keys")
    assert response.status_code == 200
    data = response.json()
    assert data["user_id"] == user_id
    assert data["public_signing_key"] == body["public_signing_key"]
    assert data["pqc_encapsulation_key"] == body["pqc_encapsulation_key"]
    assert data["pqc_signing_key"] == body["pqc_signing_key"]


@pytest.mark.asyncio
async def test_fetch_key_bundle_not_found(client: AsyncClient):
    """GET /v1/identity/{unknown}/keys should return 404."""
    response = await client.get("/v1/identity/deadbeef01234567/keys")
    assert response.status_code == 404


@pytest.mark.asyncio
async def test_resolve_share_code(client: AsyncClient):
    """GET /v1/identity/resolve/{share_code} should return the key bundle."""
    body = _sign_up_body("resolve")
    bootstrap = await client.post("/v1/identity/bootstrap", json=body)
    share_code = bootstrap.json()["share_code"]

    response = await client.get(f"/v1/identity/resolve/{share_code}")
    assert response.status_code == 200
    data = response.json()
    assert data["public_signing_key"] == body["public_signing_key"]
    assert data["pqc_signing_key"] == body["pqc_signing_key"]


@pytest.mark.asyncio
async def test_resolve_unknown_share_code(client: AsyncClient):
    """GET /v1/identity/resolve/{unknown} should return 404."""
    response = await client.get("/v1/identity/resolve/UNKNOWN_CODEtest")
    assert response.status_code == 404
