"""In-memory IP-based rate limiter for unauthenticated endpoints.

Protects bootstrap, key lookup, and share-code resolution from brute-force.
Uses a fixed-window counter per IP address (it resets once IP_RATE_WINDOW has passed
since the window began, so up to twice the limit can pass around a reset), with
periodic cleanup.

WARNING: This rate limiter is per-process and stored in memory only.
In multi-worker deployments (e.g. multiple uvicorn workers), each worker
maintains its own counters, effectively multiplying the allowed rate by
the number of workers. To compensate, the per-worker limit is divided by
the number of workers (set via UVICORN_WORKERS env var, default 1).
For large-scale setups, use a shared store (Redis, database) instead.
"""

import asyncio
import ipaddress
import logging
import os
import time
from typing import NamedTuple

from fastapi import HTTPException, Request

from app.config import TRUSTED_PROXIES

_WORKER_COUNT = max(1, int(os.getenv("UVICORN_WORKERS", "1")))
# Integer division rounds down intentionally — the effective global limit
# (per-worker * workers) is slightly below the configured value, which is
# conservative.  E.g. 30 // 4 = 7 per worker → 28 effective vs 30 configured.
IP_RATE_LIMIT = max(1, int(os.getenv("IP_RATE_LIMIT", "30")) // _WORKER_COUNT)
# Key lookups by user id: a group of 32 is 31 of them on each phone, and a family's phones share
# an address. Counted apart, so they don't use up the sign-ups and share codes either.
KEY_LOOKUP_RATE_LIMIT = max(1, int(os.getenv("KEY_LOOKUP_RATE_LIMIT", "300")) // _WORKER_COUNT)
IP_RATE_WINDOW = 60  # seconds


class _Bucket(NamedTuple):
    count: int
    window_start: float


_MAX_BUCKETS = 100_000
_buckets: dict[str, _Bucket] = {}
_lookup_buckets: dict[str, _Bucket] = {}
_lock = asyncio.Lock()
_last_cleanup = time.monotonic()
_CLEANUP_INTERVAL = 300  # purge stale entries every 5 min


def _parse_networks(entries) -> list:
    nets = []
    for entry in entries:
        try:
            nets.append(ipaddress.ip_network(entry, strict=False))
        except ValueError:
            logging.getLogger(__name__).warning("Ignoring invalid TRUSTED_PROXIES entry: %r", entry)
    return nets


_TRUSTED_NETWORKS = _parse_networks(TRUSTED_PROXIES)


def _is_trusted(ip: str) -> bool:
    try:
        addr = ipaddress.ip_address(ip)
    except ValueError:
        return False
    return any(addr in net for net in _TRUSTED_NETWORKS)


def _client_ip(request: Request) -> str:
    """Extract client IP, honoring X-Forwarded-For only from trusted proxies.

    Uses the rightmost IP not in TRUSTED_PROXIES, which is the last hop
    the proxy chain can vouch for. The leftmost IP is client-controlled
    and trivially spoofable.
    """
    direct_ip = request.client.host if request.client else "unknown"
    if _is_trusted(direct_ip):
        forwarded = request.headers.get("x-forwarded-for")
        if forwarded:
            ips = [ip.strip() for ip in forwarded.split(",")]
            # Walk from right to left; return the first IP not in our trusted set
            for ip in reversed(ips):
                if not _is_trusted(ip):
                    return ip
    return direct_ip


async def _count(buckets: dict[str, _Bucket], ip: str, limit: int) -> None:
    """Counts a request from `ip` in `buckets`; raises 429 once it has made `limit` in the window."""
    now = time.monotonic()

    async with _lock:
        # Periodic cleanup of stale buckets
        global _last_cleanup
        if now - _last_cleanup > _CLEANUP_INTERVAL:
            for kind in (_buckets, _lookup_buckets):
                _drop_stale(kind, now)
            _last_cleanup = now

        # Cap dictionary size to prevent memory exhaustion
        if len(buckets) >= _MAX_BUCKETS and ip not in buckets:
            _drop_stale(buckets, now)
            if len(buckets) >= _MAX_BUCKETS:
                raise HTTPException(status_code=429, detail="Too many requests")

        bucket = buckets.get(ip)
        if bucket is None or now - bucket.window_start > IP_RATE_WINDOW:
            buckets[ip] = _Bucket(1, now)
            return

        if bucket.count >= limit:
            raise HTTPException(status_code=429, detail="Too many requests")

        buckets[ip] = _Bucket(bucket.count + 1, bucket.window_start)


def _drop_stale(buckets: dict[str, _Bucket], now: float) -> None:
    for k in [k for k, v in buckets.items() if now - v.window_start > IP_RATE_WINDOW]:
        del buckets[k]


async def check_ip_rate_limit(request: Request) -> None:
    """FastAPI dependency for sign-ups and share codes: raises 429 if the IP exceeds the rate limit."""
    await _count(_buckets, _client_ip(request), IP_RATE_LIMIT)


async def check_key_lookup_rate_limit(request: Request) -> None:
    """FastAPI dependency for key lookups by user id, which have their own, higher limit."""
    await _count(_lookup_buckets, _client_ip(request), KEY_LOOKUP_RATE_LIMIT)
