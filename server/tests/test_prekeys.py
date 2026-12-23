"""Prekeys: publishing them, handing them out, and what key changes do to them (docs/prekeys.md)."""

import base64
import json
import os
import time
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
from httpx import AsyncClient
from sqlalchemy import select

from app.models.db import Identity
from app.routers.identity import compute_fingerprint
from app.services.prekeys import prekey_payload
from tests.auth_helpers import (
    generate_ed25519_keypair,
    generate_pqc_keys,
    make_auth_header,
    mldsa_sign_b64,
    pqc_bootstrap_fields,
    pqc_keys_for,
    pqc_rotation_fields,
)
from tests.conftest import test_session
from tests.rotation_helpers import endorse

X25519_SPKI = bytes.fromhex("302a300506032b656e032100")
MLKEM_SPKI = bytes.fromhex("308204b2300b0609608648016503040402038204a100")


def b64(data: bytes) -> str:
    return base64.b64encode(data).decode()


def x25519_public() -> bytes:
    return X25519PrivateKey.generate().public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw,
    )


class Account:
    """A test account's current keys; ``user_id`` once it's on the relay."""

    def __init__(self, user_id: str = ""):
        self.private_key, self.signing_b64 = generate_ed25519_keypair()
        self.identity_b64 = b64(X25519_SPKI + x25519_public())
        self.pqc = pqc_keys_for(self.private_key)
        self.user_id = user_id

    @property
    def fingerprint(self) -> bytes:
        return compute_fingerprint(
            self.identity_b64, self.signing_b64, self.pqc.mlkem_public_b64, self.pqc.mldsa_public_b64,
        )

    def auth(self) -> dict:
        return make_auth_header(self.private_key, self.user_id)

    def prekeys(self, **changes) -> dict:
        """A signed set; [changes] go in before signing."""
        body = {
            "prekey_id": os.urandom(8).hex(),
            "created_ms": int(time.time() * 1000),
            "x25519_key": b64(X25519_SPKI + x25519_public()),
            "mlkem_key": b64(MLKEM_SPKI + base64.b64decode(generate_pqc_keys().mlkem_public_b64)),
            **changes,
        }
        return self.sign(body)

    def sign(self, body: dict) -> dict:
        payload = prekey_payload(
            self.user_id, self.fingerprint, body["prekey_id"], body["created_ms"],
            base64.b64decode(body["x25519_key"]), base64.b64decode(body["mlkem_key"]),
        )
        return {
            **body,
            "signature": b64(self.private_key.sign(payload)),
            "pqc_signature": mldsa_sign_b64(self.pqc.mldsa_private, payload),
        }


async def sign_up(client: AsyncClient) -> Account:
    account = Account()
    resp = await client.post("/v1/identity/bootstrap", json={
        "public_signing_key": account.signing_b64,
        "public_identity_key": account.identity_b64,
        **pqc_bootstrap_fields(account.private_key),
    })
    assert resp.status_code == 200, resp.text
    account.user_id = resp.json()["user_id"]
    return account


async def publish(client: AsyncClient, account: Account, body: dict):
    return await client.put("/v1/identity/me/prekeys", json=body, headers=account.auth())


async def published(client: AsyncClient, account: Account):
    resp = await client.get(f"/v1/identity/{account.user_id}/keys")
    assert resp.status_code == 200
    return resp.json()["prekeys"]


async def rotate(client: AsyncClient, old: Account, new: Account, prekeys: dict | None = None, fid: str | None = None):
    body = {
        "public_signing_key": new.signing_b64,
        "public_identity_key": new.identity_b64,
        "new_key_proof": b64(new.private_key.sign(new.signing_b64.encode())),
        **pqc_rotation_fields(new.pqc),
    }
    if prekeys is not None:
        body["prekeys"] = prekeys
    if fid is not None:
        body["fid"] = fid
    return await client.put("/v1/identity/me/keys", headers=old.auth(), json=endorse(
        body,
        user_id=old.user_id,
        old_identity_b64=old.identity_b64,
        old_signing_b64=old.signing_b64,
        ed_private=old.private_key,
        old_pqc_enc_b64=old.pqc.mlkem_public_b64,
        old_pqc_sign_b64=old.pqc.mldsa_public_b64,
        mldsa_private=old.pqc.mldsa_private,
    ))


# --- publishing


@pytest.mark.asyncio
async def test_a_published_set_comes_with_the_key_bundle(client: AsyncClient):
    account = await sign_up(client)
    assert await published(client, account) is None

    body = account.prekeys()
    resp = await publish(client, account, body)

    assert resp.status_code == 200, resp.text
    assert await published(client, account) == body


@pytest.mark.asyncio
async def test_a_newer_set_replaces_the_last_one(client: AsyncClient):
    account = await sign_up(client)
    first = account.prekeys()
    second = account.prekeys(created_ms=first["created_ms"] + 1)
    await publish(client, account, first)

    assert (await publish(client, account, second)).status_code == 200
    assert await published(client, account) == second


@pytest.mark.asyncio
async def test_the_same_set_sent_again_is_fine(client: AsyncClient):
    """Its reply got lost. ML-DSA signatures differ each time, so a phone may sign it anew."""
    account = await sign_up(client)
    body = account.prekeys()
    await publish(client, account, body)

    assert (await publish(client, account, body)).status_code == 200
    again = account.sign(body)
    assert (await publish(client, account, again)).status_code == 200
    assert await published(client, account) == again


@pytest.mark.asyncio
@pytest.mark.parametrize("shift", [-1, 0])
async def test_a_set_that_is_not_newer_is_refused(client: AsyncClient, shift: int):
    account = await sign_up(client)
    body = account.prekeys()
    await publish(client, account, body)

    resp = await publish(client, account, account.prekeys(created_ms=body["created_ms"] + shift))

    assert resp.status_code == 409
    assert resp.json()["detail"] == "prekeys_not_newer"
    assert await published(client, account) == body


@pytest.mark.asyncio
async def test_an_id_is_never_used_for_other_keys(client: AsyncClient):
    account = await sign_up(client)
    body = account.prekeys()
    await publish(client, account, body)

    again = account.prekeys(prekey_id=body["prekey_id"], created_ms=body["created_ms"] + 1)

    assert (await publish(client, account, again)).status_code == 409
    assert await published(client, account) == body


@pytest.mark.asyncio
async def test_raw_keys_are_taken_too(client: AsyncClient):
    account = await sign_up(client)
    body = account.prekeys(x25519_key=b64(x25519_public()), mlkem_key=generate_pqc_keys().mlkem_public_b64)
    assert (await publish(client, account, body)).status_code == 200


# --- what is refused


@pytest.mark.asyncio
@pytest.mark.parametrize("field, value", [
    ("prekey_id", "0123456789abcdef"),
    ("created_ms", 1),
    ("x25519_key", b64(X25519_SPKI + bytes(range(32)))),
    ("mlkem_key", b64(MLKEM_SPKI + bytes(1184))),
])
async def test_a_set_changed_after_signing_is_refused(client: AsyncClient, field, value):
    account = await sign_up(client)
    resp = await publish(client, account, {**account.prekeys(), field: value})
    assert resp.status_code == 400
    assert resp.json()["detail"] == "prekeys.signature is invalid"
    assert await published(client, account) is None


@pytest.mark.asyncio
@pytest.mark.parametrize("field", ["signature", "pqc_signature"])
async def test_both_signatures_must_be_the_accounts(client: AsyncClient, field):
    account = await sign_up(client)
    other = Account(user_id=account.user_id)
    body = account.prekeys()
    # The same payload, down to the fingerprint, signed by someone else's key.
    payload = prekey_payload(
        account.user_id, account.fingerprint, body["prekey_id"], body["created_ms"],
        base64.b64decode(body["x25519_key"]), base64.b64decode(body["mlkem_key"]),
    )
    body[field] = (
        b64(other.private_key.sign(payload)) if field == "signature"
        else mldsa_sign_b64(other.pqc.mldsa_private, payload)
    )

    resp = await publish(client, account, body)

    assert resp.status_code == 400
    assert resp.json()["detail"] == f"prekeys.{field} is invalid"


@pytest.mark.asyncio
async def test_a_set_signed_for_another_account_is_refused(client: AsyncClient):
    account = await sign_up(client)
    real_id, account.user_id = account.user_id, "0" * 16
    body = account.prekeys()
    account.user_id = real_id
    assert (await publish(client, account, body)).status_code == 400


@pytest.mark.asyncio
@pytest.mark.parametrize("changes, detail", [
    ({"x25519_key": b64(bytes(31))}, "prekeys.x25519_key is not an X25519 public key"),
    # An Ed25519 key: as long as an X25519 one, with another header.
    ({"x25519_key": b64(bytes.fromhex("302a300506032b6570032100") + bytes(32))},
     "prekeys.x25519_key is not an X25519 public key"),
    ({"mlkem_key": b64(bytes(1183))}, "prekeys.mlkem_key is not an ML-KEM-768 public key"),
    ({"created_ms": int(time.time() * 1000) + 2 * 24 * 60 * 60 * 1000}, "prekeys.created_ms is in the future"),
])
async def test_malformed_sets_are_refused_even_when_signed(client: AsyncClient, changes, detail):
    account = await sign_up(client)
    resp = await publish(client, account, account.prekeys(**changes))
    assert resp.status_code == 400
    assert resp.json()["detail"] == detail


@pytest.mark.asyncio
@pytest.mark.parametrize("field", ["x25519_key", "mlkem_key", "signature", "pqc_signature"])
async def test_bad_base64_is_refused(client: AsyncClient, field):
    account = await sign_up(client)
    resp = await publish(client, account, {**account.prekeys(), field: "not base64!"})
    assert resp.status_code == 400
    assert resp.json()["detail"] == f"Invalid base64 in prekeys.{field}"


@pytest.mark.asyncio
@pytest.mark.parametrize("changes", [
    {"prekey_id": "ABCDEF0123456789"}, {"prekey_id": "0123"}, {"created_ms": 0}, {"created_ms": 2**63},
])
async def test_fields_out_of_range_are_refused(client: AsyncClient, changes):
    account = await sign_up(client)
    assert (await publish(client, account, {**account.prekeys(), **changes})).status_code == 422


@pytest.mark.asyncio
async def test_publishing_needs_a_sign_in(client: AsyncClient):
    account = await sign_up(client)
    resp = await client.put(
        "/v1/identity/me/prekeys", json=account.prekeys(), headers={"Authorization": "Bearer x.1.y.z"},
    )
    assert resp.status_code == 401


@pytest.mark.asyncio
async def test_uploads_are_limited_per_account(client: AsyncClient, monkeypatch):
    from app.routers import identity
    monkeypatch.setattr(identity.prekey_limiter, "limit", 2)
    account, other = await sign_up(client), await sign_up(client)
    body = account.prekeys()
    # A refused one counts too: each costs the relay two signature checks.
    assert (await publish(client, account, {**body, "created_ms": 1})).status_code == 400
    assert (await publish(client, account, body)).status_code == 200
    assert (await publish(client, account, body)).status_code == 429
    assert (await publish(client, other, other.prekeys())).status_code == 200


# --- key changes and deletion


@pytest.mark.asyncio
async def test_a_rotation_brings_its_own_set(client: AsyncClient):
    old = await sign_up(client)
    first = old.prekeys()
    await publish(client, old, first)
    new = Account(user_id=old.user_id)
    second = new.prekeys(created_ms=first["created_ms"] + 1)

    resp = await rotate(client, old, new, second)

    assert resp.status_code == 200, resp.text
    assert await published(client, new) == second


@pytest.mark.asyncio
async def test_a_rotation_without_a_set_leaves_none(client: AsyncClient):
    """An older app's: the old set is signed by keys the account no longer has."""
    old = await sign_up(client)
    await publish(client, old, old.prekeys())
    new = Account(user_id=old.user_id)

    assert (await rotate(client, old, new)).status_code == 200
    assert await published(client, new) is None
    # The next set only has to be newer than one that's there.
    assert (await publish(client, new, new.prekeys())).status_code == 200


@pytest.mark.asyncio
async def test_a_set_dated_ahead_does_not_stop_a_rotation(client: AsyncClient):
    """Whoever stole the keys published it; rotating is how the owner shuts them out."""
    old = await sign_up(client)
    now = int(time.time() * 1000)
    await publish(client, old, old.prekeys(created_ms=now + 23 * 60 * 60 * 1000))
    new = Account(user_id=old.user_id)
    mine = new.prekeys(created_ms=now)

    assert (await rotate(client, old, new, mine)).status_code == 200
    assert await published(client, new) == mine


@pytest.mark.asyncio
async def test_a_rotation_to_the_same_keys_is_refused(client: AsyncClient):
    """It would put an older set back while contacts still remember the newer one."""
    account = await sign_up(client)
    current = account.prekeys()
    await publish(client, account, current)
    older = account.prekeys(created_ms=current["created_ms"] - 1)

    response = await rotate(client, account, account, older)

    assert (response.status_code, response.json()["detail"]) == (400, "A key rotation must bring new keys")
    assert await published(client, account) == current


@pytest.mark.asyncio
async def test_a_rotation_can_sign_the_same_prekeys_anew(client: AsyncClient):
    old = await sign_up(client)
    first = old.prekeys()
    await publish(client, old, first)
    new = Account(user_id=old.user_id)
    resigned = new.sign(first)

    assert (await rotate(client, old, new, resigned)).status_code == 200
    assert await published(client, new) == resigned


@pytest.mark.asyncio
async def test_a_rotation_with_a_set_the_new_keys_did_not_sign_changes_nothing(client: AsyncClient):
    old = await sign_up(client)
    first = old.prekeys()
    await publish(client, old, first)
    new = Account(user_id=old.user_id)
    prekeys = old.prekeys(created_ms=first["created_ms"] + 1)

    assert (await rotate(client, old, new, prekeys)).status_code == 400

    bundle = (await client.get(f"/v1/identity/{old.user_id}/keys")).json()
    assert bundle["public_signing_key"] == old.signing_b64
    assert bundle["prekeys"] == first


@pytest.mark.asyncio
async def test_after_a_rotation_the_old_keys_sign_no_set(client: AsyncClient):
    old = await sign_up(client)
    new = Account(user_id=old.user_id)
    await rotate(client, old, new)
    resp = await publish(client, new, old.prekeys())
    assert resp.status_code == 400


@pytest.mark.asyncio
async def test_a_deleted_accounts_set_goes_with_it(client: AsyncClient):
    from sqlalchemy import select

    from app.models.db import Prekeys
    from tests.conftest import test_session

    account, other = await sign_up(client), await sign_up(client)
    await publish(client, account, account.prekeys())
    await publish(client, other, other.prekeys())

    assert (await client.delete("/v1/identity/me", headers=account.auth())).status_code == 200

    async with test_session() as db:
        assert (await db.execute(select(Prekeys.user_id))).scalars().all() == [other.user_id]


# --- the bytes both sides must agree on, and the migration


def test_the_signed_payload_is_the_documented_one():
    """The app's tests read the same file: phones and relay must build the same bytes."""
    vector = json.loads((Path(__file__).parent / "fixtures" / "prekey_payload.json").read_text())
    payload = prekey_payload(
        vector["user_id"], bytes.fromhex(vector["fingerprint"]), vector["prekey_id"], vector["created_ms"],
        bytes.fromhex(vector["x25519_key"]), bytes.fromhex(vector["mlkem_key"]),
    )
    assert payload.hex() == vector["payload"]


def test_the_migration_makes_the_models_table(tmp_path, monkeypatch):
    import sqlalchemy as sa
    from alembic import command
    from alembic.config import Config

    from app.models.db import Prekeys

    server = Path(__file__).parent.parent
    db = tmp_path / "migrate.db"
    monkeypatch.setenv("DATABASE_URL", f"sqlite+aiosqlite:///{db}")
    cfg = Config(str(server / "alembic.ini"))
    cfg.set_main_option("script_location", str(server / "migrations"))
    command.upgrade(cfg, "head")
    engine = sa.create_engine(f"sqlite:///{db}")
    columns = {c["name"]: c["nullable"] for c in sa.inspect(engine).get_columns("prekeys")}
    assert columns == {c.name: c.nullable for c in Prekeys.__table__.columns}

    command.downgrade(cfg, "014")
    assert "prekeys" not in sa.inspect(sa.create_engine(f"sqlite:///{db}")).get_table_names()


@pytest.mark.asyncio
@pytest.mark.parametrize("prekeys, fid, expected", [
    (True, "n" * 22, "n" * 22), (True, None, None), (False, None, "c" * 22),
])
async def test_a_rotation_with_prekeys_says_where_pushes_go(client: AsyncClient, prekeys, fid, expected):
    """An app from before prekeys doesn't say, so its registration stays."""
    old = await sign_up(client)
    registered = await client.post("/v1/push/register", json={"fid": "c" * 22}, headers=old.auth())
    assert registered.status_code == 200, registered.text
    new = Account(user_id=old.user_id)

    response = await rotate(client, old, new, new.prekeys() if prekeys else None, fid=fid)
    assert response.status_code == 200, response.text

    async with test_session() as db:
        stored = (await db.execute(select(Identity.fcm_fid).where(Identity.user_id == old.user_id))).scalar_one()
    assert stored == expected
