"""Invites: a member's one-time code that lets someone create an account here."""

from datetime import timedelta

from fastapi import APIRouter, Depends, HTTPException
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app import config
from app.auth import verify_auth_token
from app.database import get_db
from app.models.db import Identity, Invite
from app.models.schemas import InviteResponse, MemberCodeRequest
from app.services import invites, member_codes
from app.services.call_rate_limiter import SlidingWindowLimiter
from app.services.ip_rate_limiter import check_ip_rate_limit

router = APIRouter(prefix="/v1/invites", tags=["invites"])

# A burst limit on top of the per-day count kept in the database.
limiter = SlidingWindowLimiter(limit=5)


@router.post("", response_model=InviteResponse)
async def create_invite(
    x_user_id: str = Depends(verify_auth_token),
    db: AsyncSession = Depends(get_db),
) -> InviteResponse:
    """Create a one-time invite. Any member may, a few at a time.

    The request is signed with the member's keys like every authenticated one.
    The code is returned once; the relay keeps only its hash.
    """
    return await _create_for(db, x_user_id, timedelta(days=config.INVITE_TTL_DAYS))


@router.post("/from-member-code", response_model=InviteResponse, dependencies=[Depends(check_ip_rate_limit)])
async def create_invite_from_member_code(
    request: MemberCodeRequest,
    db: AsyncSession = Depends(get_db),
) -> InviteResponse:
    """A one-time invite for someone setting up the app who scanned a member's own live QR code.

    Not signed in: the caller has no account yet. The member's signature in the code, made
    moments ago, stands in for them asking. The invite is one of theirs, under the same limits,
    but for an hour only. An unknown account and a bad signature get the same answer, so this can't
    be used to find out who has an account here.
    """
    member = await db.get(Identity, request.user_id)
    member_codes.accept(
        member, request.user_id, request.fingerprint, request.issued_at, request.signature,
    )
    return await _create_for(db, request.user_id, member_codes.INVITE_TTL)


async def _create_for(db: AsyncSession, user_id: str, ttl: timedelta) -> InviteResponse:
    """A new invite from [user_id], within their limits."""
    if not await limiter.allow(user_id):
        raise HTTPException(status_code=429, detail="invite_rate_limited")
    # The member's row, locked: the counts and the insert can't race, and a
    # concurrent account deletion waits for this.
    member = (await db.execute(
        select(Identity.user_id).where(Identity.user_id == user_id).with_for_update()
    )).scalar_one_or_none()
    if member is None:
        raise HTTPException(status_code=404, detail="User not found")
    now = invites.utcnow()
    open_count = (await db.execute(
        select(func.count()).select_from(Invite).where(
            Invite.created_by == user_id, Invite.used_at.is_(None), Invite.expires_at > now
        )
    )).scalar_one()
    if open_count >= config.MAX_OPEN_INVITES_PER_MEMBER:
        raise HTTPException(status_code=429, detail="invite_limit_open")
    today = (await db.execute(
        select(func.count()).select_from(Invite).where(
            Invite.created_by == user_id, Invite.created_at > now - timedelta(days=1)
        )
    )).scalar_one()
    if today >= config.MAX_INVITES_PER_DAY:
        raise HTTPException(status_code=429, detail="invite_limit_daily")

    code = invites.new_code()
    expires_at = now + ttl
    db.add(Invite(code_hash=invites.hash_code(code), created_by=user_id, created_at=now, expires_at=expires_at))
    await db.commit()
    return InviteResponse(code=invites.display_code(code), expires_at=expires_at.isoformat() + "Z")
