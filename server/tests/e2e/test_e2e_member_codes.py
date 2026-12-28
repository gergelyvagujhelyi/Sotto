"""Signing up with a member's own live QR code: the relay turns it into one of their invites."""

import asyncio
import base64
import time
from datetime import timedelta

import pytest
from sqlalchemy import func, select

from app import config
from app.models.db import Invite
from app.routers import invites as invites_router
from app.services import invites, member_codes
from tests.conftest import test_session as session_factory
from tests.e2e.conftest import bootstrap_user
from tests.e2e.test_e2e_invites import _invite, _sign_up, invite_only  # noqa: F401 (a fixture)

URL = "/v1/invites/from-member-code"


def _code(member, issued_at: int | None = None, **changes) -> dict:
    """What the member's phone shows at [issued_at] (now)."""
    at = int(time.time()) if issued_at is None else issued_at
    # The share code is the fingerprint's first 12 bytes; the relay can check no more of it.
    fingerprint = base64.urlsafe_b64decode(member.share_code) + bytes(20)
    signature = member.ed25519_private.sign(member_codes.live_payload(member.user_id, fingerprint, at))
    return {
        "user_id": member.user_id,
        "fingerprint": base64.b64encode(fingerprint).decode(),
        "issued_at": at,
        "signature": base64.b64encode(signature).decode(),
        **changes,
    }


async def _refused(client, body, status=403) -> str:
    resp = await client.post(URL, json=body)
    assert resp.status_code == status, resp.text
    return resp.json()["detail"]


def test_the_signed_bytes_are_the_apps():
    # The same values and bytes as in the app's InPersonCodeTest.
    assert member_codes.live_payload("0123456789abcdef", bytes(range(32)), 1_800_000_000).hex() == (
        "536f74746f2d6c6976652d636f64652d7631"
        "0000001030313233343536373839616263646566"
        "00000020000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        "000000006b49d200"
    )


@pytest.mark.asyncio
async def test_a_live_code_admits_one_newcomer(client, invite_only):  # noqa: F811
    member = await bootstrap_user(client, label="member")
    resp = await client.post(URL, json=_code(member))
    assert resp.status_code == 200, resp.text
    assert (await _sign_up(client, resp.json()["code"])).status_code == 200
    again = await _sign_up(client, resp.json()["code"])
    assert again.json()["detail"] == "invite_used"


@pytest.mark.asyncio
async def test_a_code_works_once_even_at_the_same_moment(client):
    member = await bootstrap_user(client, label="member")
    code = _code(member)
    both = await asyncio.gather(client.post(URL, json=code), client.post(URL, json=code))
    assert sorted(r.status_code for r in both) == [200, 403]
    assert await _refused(client, code) == "member_code_used"
    # The next second's code is another one.
    assert (await client.post(URL, json=_code(member, code["issued_at"] + 1))).status_code == 200


@pytest.mark.asyncio
@pytest.mark.parametrize("seconds", [-(member_codes.LIVE_WINDOW_S + 5), member_codes.LIVE_WINDOW_S + 5])
async def test_a_code_from_another_time_is_refused(client, seconds):
    member = await bootstrap_user(client, label="member")
    code = _code(member, int(time.time()) + seconds)
    assert await _refused(client, code) == "member_code_expired"
    # The same for nobody's: an old picture doesn't tell whether its member is still here.
    assert await _refused(client, {**code, "user_id": "0" * 16}) == "member_code_expired"


@pytest.mark.asyncio
async def test_a_used_code_is_remembered_as_long_as_it_is_fresh(client, monkeypatch):
    member = await bootstrap_user(client, label="member")
    now = int(time.time())
    code = _code(member, now + 50)  # a phone whose clock runs ahead
    assert (await client.post(URL, json=code)).status_code == 200
    monkeypatch.setattr(member_codes.time, "time", lambda: now + 105)
    assert await _refused(client, code) == "member_code_used"
    monkeypatch.setattr(member_codes.time, "time", lambda: now + 111)
    assert await _refused(client, code) == "member_code_expired"


@pytest.mark.asyncio
async def test_a_code_the_member_did_not_sign_is_refused(client):
    member = await bootstrap_user(client, label="member")
    other = await bootstrap_user(client, label="other")
    code = _code(member)
    for changed in (
        {**code, "issued_at": code["issued_at"] - 1},
        {**code, "user_id": other.user_id},
        {**code, "user_id": "0" * 16},  # nobody: the same answer as a bad signature
        {**code, "signature": _code(other)["signature"]},
        {**code, "signature": "not base64!"},
        {**code, "fingerprint": base64.b64encode(bytes(32)).decode()},
        # Signed by the member, but for keys that aren't theirs.
        _code_for_other_keys(member),
    ):
        assert await _refused(client, changed) == "member_code_invalid"
    # None of those used the real one up.
    assert (await client.post(URL, json=code)).status_code == 200


def _code_for_other_keys(member) -> dict:
    at, fingerprint = int(time.time()), bytes(32)
    signature = member.ed25519_private.sign(member_codes.live_payload(member.user_id, fingerprint, at))
    return _code(member, at, fingerprint=base64.b64encode(fingerprint).decode(),
                 signature=base64.b64encode(signature).decode())


@pytest.mark.asyncio
async def test_these_invites_count_towards_the_members_limits(client, monkeypatch):
    monkeypatch.setattr(config, "MAX_OPEN_INVITES_PER_MEMBER", 2)
    member = await bootstrap_user(client, label="member")
    now = int(time.time())
    await _invite(client, member)
    assert (await client.post(URL, json=_code(member, now))).status_code == 200
    assert await _refused(client, _code(member, now + 1), 429) == "invite_limit_open"
    invites_router.limiter.reset()
    assert (await client.post("/v1/invites", headers=member.auth_header())).json()["detail"] == "invite_limit_open"


@pytest.mark.asyncio
async def test_an_abandoned_sign_up_blocks_the_member_for_an_hour_only(client, monkeypatch):
    monkeypatch.setattr(config, "MAX_OPEN_INVITES_PER_MEMBER", 1)
    monkeypatch.setattr(config, "MAX_INVITES_PER_DAY", 2)
    member = await bootstrap_user(client, label="member")
    now, start = int(time.time()), invites.utcnow()
    assert (await client.post(URL, json=_code(member, now))).status_code == 200
    assert await _refused(client, _code(member, now + 1), 429) == "invite_limit_open"
    monkeypatch.setattr(invites, "utcnow", lambda: start + timedelta(minutes=61))
    assert (await client.post(URL, json=_code(member, now + 2))).status_code == 200
    # Expired unused, but they still count for the day, also once the relay has cleaned up.
    monkeypatch.setattr(invites, "utcnow", lambda: start + timedelta(minutes=130))
    await _purge()
    assert await _refused(client, _code(member, now + 3), 429) == "invite_limit_daily"
    monkeypatch.setattr(invites, "utcnow", lambda: start + timedelta(hours=26))
    await _purge()
    async with session_factory() as db:
        assert (await db.execute(select(func.count()).select_from(Invite))).scalar_one() == 0


async def _purge() -> None:
    async with session_factory() as db:
        await invites.purge(db)
        await db.commit()


@pytest.mark.asyncio
async def test_a_deleted_members_code_is_refused(client):
    member = await bootstrap_user(client, label="member")
    code = _code(member)
    resp = await client.delete("/v1/identity/me", headers=member.auth_header())
    assert resp.status_code in (200, 204), resp.text
    assert await _refused(client, code) == "member_code_invalid"


@pytest.mark.asyncio
async def test_requests_are_limited_per_address(client):
    from app.services import ip_rate_limiter

    body = {"user_id": "0" * 16, "fingerprint": "", "issued_at": 1, "signature": ""}
    codes = [(await client.post(URL, json=body)).status_code for _ in range(ip_rate_limiter.IP_RATE_LIMIT + 1)]
    assert codes == [403] * ip_rate_limiter.IP_RATE_LIMIT + [429]
