"""Copies of a callee's answer and ICE candidates, kept for the caller's next socket.

The relay passes a call's signals on to the open sockets of the other phone. A socket that died
without closing still takes the send, and on 2026-12-19 a caller's phone kept calling a phone that
had answered. WebSocketManager keeps a copy of what the callee sent the caller here, for
``ttl`` seconds, and hands it to the caller's next socket.

Kept apart from the call-signal buffer: the copies mostly go unused (the caller's socket worked),
so they mustn't take a buffered signal's place or the callee's share of that buffer. Limits:

- ``per_caller`` copies per caller. Past it a candidate gives way, the oldest; an answer only to
  another answer: the answer is what the caller waits for.
- ``per_sender`` bytes per callee, so a few accounts can't fill the store for everyone.
- ``total`` bytes in all.

A copy that doesn't fit, with what would give way for it already counted as gone, isn't kept.
Not thread-safe: WebSocketManager calls it under its lock.
"""

import json
import time
from typing import Optional

_ICE = "call_ice_candidate"


def _kind(payload: str) -> str:
    try:
        return json.loads(payload).get("type", "")
    except (ValueError, AttributeError):
        return ""


def _call(payload: str) -> Optional[tuple[str, str]]:
    try:
        fields = json.loads(payload)
    except ValueError:
        return None
    sender, call_id = fields.get("sender_id"), fields.get("call_id")
    return (sender, call_id) if sender and call_id else None


class AnswerCopies:
    def __init__(self, ttl: float, per_caller: int, per_sender: int, total: int):
        self.ttl = ttl
        self.per_caller = per_caller
        self.per_sender = per_sender
        self.total = total
        # caller_id → [(kept_at, payload, sender_id)], oldest first.
        self._copies: dict[str, list[tuple[float, str, str]]] = {}
        self._by_sender: dict[str, int] = {}
        self.bytes = 0

    # --- read (tests, and the flush)

    def __contains__(self, caller_id: str) -> bool:
        return caller_id in self._copies

    def __len__(self) -> int:
        return len(self._copies)

    def __getitem__(self, caller_id: str) -> list[tuple[float, str]]:
        return [(ts, p) for ts, p, _ in self._copies[caller_id]]

    def callers(self) -> list[str]:
        return list(self._copies)

    def sender_bytes(self, sender_id: str) -> int:
        return self._by_sender.get(sender_id, 0)

    # --- change

    def keep(self, caller_id: str, sender_id: str, payload: str, kept_at: Optional[float] = None) -> bool:
        """Keep a copy for the caller's next socket; False if it isn't kept (no room, or it's
        there already: a second try of the callee's comes as the same signal)."""
        now = time.monotonic()
        kept_at = now if kept_at is None else kept_at
        self.prune(now, only=caller_id)
        if any(p == payload for _, p, _ in self._copies.get(caller_id, [])):
            return False
        for pruned_all in (False, True):
            if pruned_all:
                self.prune(now)
            copies = self._copies.get(caller_id, [])
            gone = self._gives_way(copies, payload)
            if gone is False:
                return False
            freed = copies[gone] if gone is not None else None
            freed_bytes = len(freed[1]) if freed else 0
            mine = self.sender_bytes(sender_id) + len(payload) - (freed_bytes if freed and freed[2] == sender_id else 0)
            if self.bytes + len(payload) - freed_bytes <= self.total and mine <= self.per_sender:
                break
        else:
            return False
        if gone is not None:
            self._uncount(copies.pop(gone))
        self._copies.setdefault(caller_id, []).append((kept_at, payload, sender_id))
        self.bytes += len(payload)
        self._by_sender[sender_id] = self.sender_bytes(sender_id) + len(payload)
        return True

    def _gives_way(self, copies: list, payload: str):
        """Which copy gives way for ``payload`` (its index); None if there's room; False if none may."""
        if len(copies) < self.per_caller:
            return None
        ice = next((i for i, (_, p, _) in enumerate(copies) if _kind(p) == _ICE), None)
        if ice is not None:
            return ice
        if _kind(payload) == _ICE:
            return False  # every place holds an answer
        return 0

    def take(self, caller_id: str, now: Optional[float] = None) -> list[tuple[float, str, str]]:
        """Remove and return the caller's copies that haven't expired, oldest first."""
        now = time.monotonic() if now is None else now
        copies = self._copies.pop(caller_id, [])
        for entry in copies:
            self._uncount(entry)
        return [e for e in copies if now - e[0] <= self.ttl]

    def put_back(self, caller_id: str, entries: list[tuple[float, str, str]]) -> None:
        """Copies a flush couldn't deliver (from take): kept again, as they were."""
        for kept_at, payload, sender_id in entries:
            self.keep(caller_id, sender_id, payload, kept_at)

    def drop_call(self, caller_id: str, call: tuple[str, str]) -> None:
        """The call (callee, call id) is over: its copies are no use to the caller."""
        copies = self._copies.get(caller_id)
        if not copies:
            return
        for entry in [e for e in copies if _call(e[1]) == call]:
            copies.remove(entry)
            self._uncount(entry)
        if not copies:
            del self._copies[caller_id]

    def drop_user(self, user_id: str) -> None:
        """The account is gone (or its keys changed): its copies go."""
        for entry in self._copies.pop(user_id, []):
            self._uncount(entry)

    def prune(self, now: float, only: Optional[str] = None) -> None:
        """Drop expired copies, of one caller or of all."""
        for caller_id in [only] if only is not None else list(self._copies):
            copies = self._copies.get(caller_id)
            if copies is None:
                continue
            for entry in [e for e in copies if now - e[0] > self.ttl]:
                copies.remove(entry)
                self._uncount(entry)
            if not copies:
                del self._copies[caller_id]

    def _uncount(self, entry: tuple[float, str, str]) -> None:
        _, payload, sender_id = entry
        self.bytes -= len(payload)
        left = self.sender_bytes(sender_id) - len(payload)
        if left > 0:
            self._by_sender[sender_id] = left
        else:
            self._by_sender.pop(sender_id, None)
