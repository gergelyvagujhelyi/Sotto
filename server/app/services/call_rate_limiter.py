"""Per-user sliding-window limits kept in memory.

Call signals come only through ``POST /v1/calls/signal``. Every offer to an
offline user triggers a high-priority FCM push, so ``allow_call_offer`` limits
offers much more tightly than ``allow_call_signal`` limits the rest.
"""

import asyncio
import time
from collections import defaultdict

MAX_CALL_OFFERS_PER_MINUTE = 10
# One ring per member: two calls a minute in a group of 32, the largest.
MAX_GROUP_RINGS_PER_MINUTE = 62
# And to one phone: each ring it doesn't answer wakes it, and takes its connection for dead.
MAX_GROUP_RINGS_TO_ONE_PER_MINUTE = 5
# The other signals of a group call. Each person who comes or goes is told to all 31 other
# members, by whoever gives out seats; none of them wakes a phone.
MAX_GROUP_SIGNALS_PER_MINUTE = 600
# 200 since the app sends a call signal a second time on a fresh connection when the relay hasn't
# answered it within 3 s: on a poor line a call's signals may all come twice.
MAX_CALL_SIGNALS_PER_MINUTE = 200


class SlidingWindowLimiter:
    """At most ``limit`` events per key within ``window`` seconds."""

    _HIGH_WATER = 2000

    def __init__(self, limit: int, window: float = 60.0):
        self.limit = limit
        self.window = window
        self._lock = asyncio.Lock()
        self._times: dict[str, list[float]] = defaultdict(list)

    async def allow(self, key: str) -> bool:
        """Record an event for ``key``; False if it is over the limit."""
        async with self._lock:
            now = time.monotonic()
            if len(self._times) > self._HIGH_WATER:
                for k in [k for k, ts in self._times.items() if not ts or now - ts[-1] > self.window]:
                    del self._times[k]
            times = self._times[key]
            times[:] = [t for t in times if now - t < self.window]
            if len(times) >= self.limit:
                return False
            times.append(now)
            return True

    def take_back(self, key: str) -> None:
        """Forget the last event recorded for ``key``: it was refused elsewhere."""
        if self._times.get(key):
            self._times[key].pop()

    def reset(self) -> None:
        self._times.clear()


_call_offers = SlidingWindowLimiter(MAX_CALL_OFFERS_PER_MINUTE)
_group_rings = SlidingWindowLimiter(MAX_GROUP_RINGS_PER_MINUTE)
_group_rings_to_one = SlidingWindowLimiter(MAX_GROUP_RINGS_TO_ONE_PER_MINUTE)
_group_signals = SlidingWindowLimiter(MAX_GROUP_SIGNALS_PER_MINUTE)
# All call signals of an account but those of group calls.
_call_signals = SlidingWindowLimiter(MAX_CALL_SIGNALS_PER_MINUTE)


async def allow_call_offer(user_id: str) -> bool:
    """Record a call_offer by ``user_id``; False if over the limit."""
    return await _call_offers.allow(user_id)


async def allow_group_ring(user_id: str, recipient_id: str) -> bool:
    """Record a group_ring by ``user_id`` to ``recipient_id``; False if over either limit."""
    pair = f"{user_id}:{recipient_id}"
    if not await _group_rings_to_one.allow(pair):
        return False
    if await _group_rings.allow(user_id):
        return True
    # Nobody rang: it mustn't count against that phone's own limit.
    _group_rings_to_one.take_back(pair)
    return False


async def allow_group_signal(user_id: str) -> bool:
    """Record a group_call signal by ``user_id``; False if over the limit."""
    return await _group_signals.allow(user_id)


async def allow_call_signal(user_id: str) -> bool:
    """Record a call signal by ``user_id``; False if over the limit."""
    return await _call_signals.allow(user_id)


def reset() -> None:
    """Clear all state (tests)."""
    _call_offers.reset()
    _group_rings.reset()
    _group_rings_to_one.reset()
    _group_signals.reset()
    _call_signals.reset()
