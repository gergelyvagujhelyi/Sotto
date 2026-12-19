"""WebSocket connection manager for real-time message delivery.

Each connected client registers with their user_id. When a new message
arrives for a user, the server pushes a notification through the WebSocket.

Privacy note: WebSocket messages contain only a generic delivery signal —
never message content or sender identity. The client then fetches and
decrypts the envelope via the REST API.
"""

import asyncio
import json
import logging
import time
from collections import defaultdict, OrderedDict
from dataclasses import dataclass, field
from typing import Awaitable, Callable, Dict, Optional

from fastapi import WebSocket

from app.services.metrics import metrics

logger = logging.getLogger(__name__)


MAX_WS_CONNECTIONS_PER_USER = 5

# A socket can take a call offer without anybody reading it: Android pauses ("freezes")
# background apps that have no foreground service, and their sockets stay open. The
# relay then counted the offer as delivered and sent no push, so the call was lost. An
# offer whose app doesn't answer (ringing, busy, reject, hangup) within this many
# seconds is presumed unread: see park_unconfirmed_offer.
OFFER_CONFIRM_SECONDS = 3.0
_CONFIRMING_SIGNALS = frozenset({"call_ringing", "call_answer", "call_busy", "call_reject", "call_hangup"})
# Signals that end a call. Delivered to a socket, a copy is kept for _DELIVERED_COPY_TTL as well:
# a socket that died without closing (a phone losing its network mid-call) still takes the
# send, and the phone, reconnecting, would otherwise never hear the call is over and keep
# trying to reconnect it. Phones drop a signal they've already seen (same signature).
_CALL_ENDING_SIGNALS = frozenset({"call_hangup", "call_reject", "call_busy"})
_UNCONFIRMED_MAX_AGE = 60.0  # seconds; a safety net, entries normally go within seconds
# While waiting for an app to show it reads its socket, how often to check whether that
# socket died meanwhile. A dead phone's kernel answers the relay's send with a reset, so
# a socket that only looked open is usually gone within a round trip.
SOCKET_CHECK_INTERVAL = 0.25


@dataclass
class _UnconfirmedOffer:
    """A call offer that went to open sockets whose app hasn't answered yet."""

    caller_id: str
    sockets: list
    # (signal_type, payload) as relayed, in order: the offer, then the caller's candidates.
    signals: list = field(default_factory=list)
    created: float = field(default_factory=time.monotonic)


# How long a call's signals wait here for a phone that isn't connected; older ones are discarded.
# Two minutes: a call's push sometimes reaches the phone 30 to 50 s late (seen on 2026-12-07),
# and a phone woken that late must still find the call. While the caller still calls
# (up to a minute, the app's RINGING_TIMEOUT_MS) it rings; later it gets the offer together with
# the caller's hangup (the offer marked ended: _mark_ended_offers) and shows a missed call. With
# 30 s such a phone found nothing (or only the hangup): it never rang, and the call wasn't even in
# its history. The call's push lasts a little less (push.CALL_PUSH_TTL).
_PENDING_SIGNAL_TTL = 120  # seconds
_MAX_PENDING_SIGNAL_USERS = 10_000  # global cap on distinct recipient entries
# Global cap on buffered signal bytes. Without it, signals to many (possibly
# non-existent) recipients could hold ~10k users x 20 signals x ~73 KB in memory.
_MAX_PENDING_SIGNAL_BYTES = 32 * 1024 * 1024
_MAX_PENDING_SIGNALS_PER_USER = 20
# Per-sender share of the buffer (bytes buffered within _PENDING_SIGNAL_TTL). Without it a
# few accounts could keep the global budget full, so every offline call offer
# (the one signal that must be buffered) would be dropped. A real call buffers
# an offer (~10 KB) plus its ICE candidates and hangup (~5 KB each with their signatures):
# up to ~65 KB. 512 KB since the buffer time went from 30 s to 2 minutes (2026-12-07): a
# caller trying an offline phone several times in a row still fits; filling the 32 MB takes
# 64 accounts (128 before, when the share was 256 KB per 30 s).
_MAX_PENDING_SIGNAL_BYTES_PER_SENDER = 512 * 1024
# Copies of call-ending signals that went to a socket (_CALL_ENDING_SIGNALS) only cover a socket
# that died as it took them: they're kept 30 s, as all signals were until 2026-12-07.
_DELIVERED_COPY_TTL = 30  # seconds
# The callee's answer, and its ICE candidates, delivered to the caller's socket are kept as well,
# for this long: that socket may have died without closing too, and the caller's phone then kept
# calling a phone that had answered (2026-12-19). Its next socket gets them. The app finds a dead
# socket at its next ping (every 30 s during a call) once the ping has gone 20 s unanswered, and
# its next sign-in can take up to 30 s more: as long as any call signal is kept.
_ANSWER_COPY_TTL = _PENDING_SIGNAL_TTL
# Those copies are kept apart from the buffer (_answer_copies): they mostly go unused (the caller's
# socket worked), so they mustn't take a buffered signal's place or the callee's share of the
# buffer. At most this many per caller (a call's answer and candidates fit), the oldest giving way,
# and this many bytes in all; past that a copy isn't kept.
_ANSWER_COPIES_PER_USER = 12
_MAX_ANSWER_COPY_BYTES = 4 * 1024 * 1024
# An offer that waited here longer than this is over even without its hangup: no caller calls
# longer (the app's RINGING_TIMEOUT_MS, 60 s; 35 s before 2026-12-07), plus a margin.
_CALLER_GIVES_UP = 65  # seconds
_SENDER_ACCOUNTING_HIGH_WATER = 2000
_ICE_SIGNAL = "call_ice_candidate"
# A peer that stops reading must not block senders (or the manager) forever.
_SEND_TIMEOUT = 5.0  # seconds
# How many answered calls, and how many offered calls, are remembered at most (each for _PENDING_SIGNAL_TTL).
_MAX_ANSWERED_CALLS = 10_000


class WebSocketManager:
    """Manages active WebSocket connections per user."""

    def __init__(self) -> None:
        # user_id → insertion-ordered dict of active WebSocket connections → whether the
        # socket is ready: it got auth_ok (see flush_pending_signals). Sends skip a socket
        # that isn't: the app takes any other first frame for a failed login and drops it.
        # Using OrderedDict (instead of set) so eviction removes the oldest.
        self._connections: Dict[str, OrderedDict[WebSocket, bool]] = defaultdict(OrderedDict)
        self._lock = asyncio.Lock()
        # Pending call signals for users who are not currently connected.
        # user_id → list of (timestamp, payload_json) tuples.
        self._pending_call_signals: Dict[str, list[tuple[float, str]]] = {}
        self._pending_signal_bytes = 0
        # sender_id → (timestamp, bytes) of signals it buffered within _PENDING_SIGNAL_TTL.
        self._buffered_by_sender: Dict[str, list[tuple[float, int]]] = {}
        # (callee_id, call_id) → an offer delivered to sockets whose app hasn't answered.
        self._unconfirmed: Dict[tuple[str, str], _UnconfirmedOffer] = {}
        # (callee_id, caller_id, call_id) → when the callee's app answered that call (ringing,
        # busy, reject, hangup), for _PENDING_SIGNAL_TTL: its offer, sent again, isn't watched.
        self._answered: Dict[tuple[str, str, str], float] = {}
        # (caller_id, callee_id, call_id) → when the caller's offer of that call came, for
        # _PENDING_SIGNAL_TTL: which way the call's later signals go (_callee_to_caller).
        self._offered: Dict[tuple[str, str, str], float] = {}
        # caller_id → (kept at, payload) of the callee's answer and candidates (_ANSWER_COPY_TTL).
        self._answer_copies: Dict[str, list[tuple[float, str]]] = {}
        self._answer_copy_bytes = 0
        self._tasks: set[asyncio.Task] = set()

    def spawn(self, job: Awaitable[None]) -> None:
        """Run a background job, keeping a reference until it ends; cancelled on shutdown."""
        task = asyncio.ensure_future(job)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    def offer_sockets_open(self, callee_id: str, call_id: str) -> bool:
        """True while an unanswered offer still has an open socket that took it."""
        entry = self._unconfirmed.get((callee_id, call_id))
        if entry is None:
            return False
        open_sockets = self._connections.get(callee_id, {})
        return any(ws in open_sockets for ws in entry.sockets)

    async def park_unconfirmed_offer(self, callee_id: str, call_id: str) -> Optional[str]:
        """The callee's app never answered the offer: nobody reads the sockets that
        took it. Close them, keep the call's signals for the app's next connection, and
        return the caller, so the app can be woken by push. None when the app answered,
        or the call ended, meanwhile."""
        # In one step (nothing in here waits): the offer stops being watched and the phone's
        # sockets stop taking signals. A candidate of the caller's that comes from now on is
        # kept, where it would have gone into a socket nobody reads.
        # The call's signals are kept in that same step, before the sockets are closed (that can
        # take seconds when a peer stopped reading): the caller, for the push, goes back at once,
        # and an app that connects again meanwhile finds the call. Kept after the lock was let
        # go, a sign-in waiting for it had its delivery first (of an empty buffer) and the phone
        # never rang.
        async with self._lock:
            entry = self._unconfirmed.pop((callee_id, call_id), None)
            if entry is None:
                return None
            dropped = self._drop_ready_sockets(callee_id)
            for signal_type, payload in entry.signals:
                self._store_pending_signal_locked(callee_id, payload, signal_type, entry.caller_id)
        dropped += [ws for ws in entry.sockets if ws not in dropped]
        metrics.active_ws_connections = self.connection_count()
        logger.info("Call offer to %s unanswered: closing its unread socket, keeping the call", callee_id[:8])
        self.spawn(self._close_all(dropped, code=4011, reason="Not reading"))
        return entry.caller_id

    def _drop_ready_sockets(self, user_id: str) -> list:
        """Take every socket of the user that is ready (it had its delivery of what was kept) out
        of use and return them, to be closed. Caller holds the lock.

        For a call that is kept from now on: a socket that didn't get its offer (one that signed
        in after the offer went to the phone's old, dead socket) would leave the call waiting
        beside a connected phone, and the push would wake an app that sees no reason to connect
        again. Closed by the relay, the app connects again by itself, and that sign-in hands it
        the call. A socket still signing in stays: its own delivery will bring the call."""
        conns = self._connections.get(user_id)
        if conns is None:
            return []
        ready = [ws for ws, is_ready in conns.items() if is_ready]
        for ws in ready:
            del conns[ws]
        if not conns:
            del self._connections[user_id]
        return ready

    async def _close_all(self, sockets: list, code: int, reason: str) -> None:
        await asyncio.gather(*(self._close(ws, code=code, reason=reason) for ws in sockets))

    def _note_answered(self, callee_id: str, caller_id: str, call_id: str) -> None:
        _note_call(self._answered, (callee_id, caller_id, call_id))

    def _answered_lately(self, callee_id: str, caller_id: str, call_id: str) -> bool:
        at = self._answered.get((callee_id, caller_id, call_id))
        return at is not None and time.monotonic() - at <= _PENDING_SIGNAL_TTL

    async def connect(self, user_id: str, websocket: WebSocket) -> None:
        await websocket.accept()
        await self.register(user_id, websocket)

    async def register(self, user_id: str, websocket: WebSocket) -> None:
        """Register an already-accepted WebSocket, enforcing per-user cap.

        The socket counts against the cap, and disconnect_user() closes it, at once,
        but it gets nothing until the caller has sent auth_ok and then called
        flush_pending_signals(). Otherwise the client receives a signal where it
        expects auth_ok and disconnects. Call signals sent meanwhile are buffered.
        """
        evicted = None
        async with self._lock:
            if len(self._connections[user_id]) >= MAX_WS_CONNECTIONS_PER_USER:
                # Evict the oldest (first-inserted) connection
                evicted, _ = self._connections[user_id].popitem(last=False)
            self._connections[user_id][websocket] = False
        # Close OUTSIDE the lock: closing a socket whose peer stopped reading can
        # block indefinitely, which would stall every user's delivery.
        if evicted is not None:
            await self._close(evicted, code=4008, reason="Too many connections")
        metrics.active_ws_connections = self.connection_count()
        # Debug only: at INFO, every login by account would be a record of who was online when.
        logger.debug("WebSocket connected: %s", user_id[:8])

    async def disconnect(self, user_id: str, websocket: WebSocket) -> None:
        async with self._lock:
            conns = self._connections.get(user_id)
            if conns is not None:
                conns.pop(websocket, None)
                if not conns:
                    del self._connections[user_id]
        metrics.active_ws_connections = self.connection_count()
        logger.debug("WebSocket disconnected: %s", user_id[:8])

    async def disconnect_user(self, user_id: str, reason: str) -> None:
        """Close every connection of a user and drop their buffered signals.

        Called when the user's keys change or the identity is deleted: sockets
        authenticated with the old keys must not stay alive. Offers to the user that
        await an answer go too: park_unconfirmed_offer would buffer them again.
        """
        async with self._lock:
            sockets = list(self._connections.pop(user_id, {}))
            dropped = self._pending_call_signals.pop(user_id, [])
            self._pending_signal_bytes -= sum(len(p) for _, p in dropped)
            self._answer_copy_bytes -= sum(len(p) for _, p in self._answer_copies.pop(user_id, []))
            for key in [k for k in self._unconfirmed if k[0] == user_id]:
                del self._unconfirmed[key]
        for ws in sockets:
            await self._close(ws, code=4001, reason=reason)
        metrics.active_ws_connections = self.connection_count()

    def connection_count(self) -> int:
        return sum(len(c) for c in self._connections.values())

    @staticmethod
    async def _close(ws: WebSocket, code: int, reason: str) -> None:
        try:
            await asyncio.wait_for(ws.close(code=code, reason=reason), timeout=_SEND_TIMEOUT)
        except Exception:
            pass

    async def _send(self, user_id: str, ws: WebSocket, payload: str) -> bool:
        """Send with a timeout; a socket that can't take the message is dropped."""
        try:
            await asyncio.wait_for(ws.send_text(payload), timeout=_SEND_TIMEOUT)
            return True
        except Exception:
            await self.disconnect(user_id, ws)
            await self._close(ws, code=1011, reason="Send failed")
            return False

    def _ready_sockets(self, user_id: str) -> list:
        """The user's sockets that got auth_ok, the ones a send may use."""
        # get() with explicit default to avoid defaultdict creating empty entries
        return [ws for ws, ready in self._connections.get(user_id, {}).items() if ready]

    def is_online(self, user_id: str) -> bool:
        """True if a send to the user would reach a socket (one that got auth_ok)."""
        return bool(self._ready_sockets(user_id))

    async def notify_new_message(
        self,
        recipient_id: str,
        sender_id: str,
    ) -> bool:
        """Push a new-message signal to the recipient if they're connected.

        Returns True if at least one WebSocket was notified.
        """
        return await self.notify(recipient_id, "new_message")

    async def notify(self, recipient_id: str, signal_type: str) -> bool:
        """Push a content-free ``{"type": signal_type}`` signal to a connected user."""
        async with self._lock:
            sockets = self._ready_sockets(recipient_id)
        if not sockets:
            return False
        payload = json.dumps({"type": signal_type})
        results = await asyncio.gather(*(self._send(recipient_id, ws, payload) for ws in sockets))
        return any(results)

    async def broadcast(self, payload: str) -> int:
        """Send [payload] to every open socket; returns how many took it."""
        async with self._lock:
            targets = [
                (user_id, ws)
                for user_id, sockets in self._connections.items()
                for ws, ready in sockets.items()
                if ready
            ]
        results = await asyncio.gather(*(self._send(user_id, ws, payload) for user_id, ws in targets))
        return sum(results)

    async def shutdown(self) -> None:
        """Gracefully close all connections (called on server shutdown)."""
        async with self._lock:
            all_sockets = [
                (uid, ws)
                for uid, conns in self._connections.items()
                for ws in conns
            ]
            self._connections.clear()

        await asyncio.gather(*(self._close(ws, code=1012, reason="Server shutting down") for _, ws in all_sockets))
        for task in list(self._tasks):
            task.cancel()
        logger.info("All WebSocket connections closed for shutdown")

    async def flush_pending_signals(self, user_id: str, websocket: WebSocket) -> None:
        """Mark a socket ready (the caller sent it auth_ok) and deliver the user's
        pending call signals to it.

        Signals relayed until this point were buffered and are delivered here;
        later ones go to the socket directly."""
        now = time.monotonic()
        async with self._lock:
            conns = self._connections.get(user_id)
            if conns is not None and websocket in conns:
                conns[websocket] = True
            signals = self._pending_call_signals.pop(user_id, [])
            self._pending_signal_bytes -= sum(len(p) for _, p in signals)
            copies = self._answer_copies.pop(user_id, [])
            self._answer_copy_bytes -= sum(len(p) for _, p in copies)
        # First the copies of what went to the phone's last socket (they came before anything kept
        # since); one the buffer holds as well goes once.
        held = {p for _, p in signals}
        copies = [(ts, p) for ts, p in copies if now - ts <= _ANSWER_COPY_TTL and p not in held]
        for i, (_, payload) in enumerate(copies):
            if not await self._send(user_id, websocket, payload):
                # The socket died: the copies that didn't go wait for the next one, and so does
                # everything the buffer held; one of the user's sockets that signed in meanwhile
                # (its flush found nothing) gets them now.
                async with self._lock:
                    for kept_at, copy in copies[i:]:
                        self._keep_answer_copy_locked(user_id, copy, kept_at)
                await self._requeue_signals(user_id, signals)
                async with self._lock:
                    others = [ws for ws in self._ready_sockets(user_id) if ws is not websocket]
                if others:
                    await self.flush_pending_signals(user_id, others[-1])
                return
        signals = [(ts, p) for ts, p in signals if now - ts <= _PENDING_SIGNAL_TTL]
        for i, payload in enumerate(_mark_ended_offers(signals, now)):
            if not await self._send(user_id, websocket, payload):
                # The socket died mid-flush: keep the undelivered signals (the failed
                # one too, it may not have arrived) for the app's next connection. The
                # app ignores a signal it already has. They're kept as they came: the
                # next flush marks them again.
                await self._requeue_signals(user_id, signals[i:])
                # Another socket of the user that connected meanwhile already had its
                # flush (of nothing): hand the signals to it.
                async with self._lock:
                    others = [ws for ws in self._ready_sockets(user_id) if ws is not websocket]
                if others:
                    await self.flush_pending_signals(user_id, others[-1])
                return
            logger.info("Delivered pending call signal to %s", user_id[:8])

    async def _requeue_signals(self, user_id: str, signals: list[tuple[float, str]]) -> None:
        """Put signals a flush couldn't deliver back in front of any buffered since,
        keeping their timestamps so the TTL still counts from when they were sent.

        Over the per-user cap, as in _store_pending_signal: ICE candidates give way first, the
        oldest first; then the oldest call that is over (offer and hangup); only then the oldest
        signal that isn't a hangup, so a call still ringing keeps its offer and its hangup."""
        async with self._lock:
            newer = self._pending_call_signals.get(user_id, [])
            merged = signals + newer
            while len(merged) > _MAX_PENDING_SIGNALS_PER_USER:
                ice = next((i for i, (_, p) in enumerate(merged) if _signal_type_of(p) == _ICE_SIGNAL), None)
                if ice is not None:
                    del merged[ice]
                    continue
                oldest = _oldest_call_over(merged)
                if oldest is not None:
                    merged = [(ts, p) for ts, p in merged if _call_key(_signal_fields(p)) != oldest]
                    continue
                # The oldest that isn't a hangup: a hangup may be for a phone ringing for its call.
                other = next((i for i, (_, p) in enumerate(merged) if _signal_type_of(p) != "call_hangup"), 0)
                del merged[other]
            self._pending_signal_bytes += sum(len(p) for _, p in merged) - sum(len(p) for _, p in newer)
            self._pending_call_signals[user_id] = merged

    def _prune_expired_signals(self, now: float) -> None:
        """Drop expired buffered signals for all recipients. Caller holds the lock."""
        for uid in list(self._pending_call_signals):
            sigs = self._pending_call_signals[uid]
            kept = [(ts, p) for ts, p in sigs if now - ts <= _PENDING_SIGNAL_TTL]
            self._pending_signal_bytes -= sum(len(p) for _, p in sigs) - sum(len(p) for _, p in kept)
            if kept:
                self._pending_call_signals[uid] = kept
            else:
                del self._pending_call_signals[uid]

    def _charge_sender(self, sender_id: str, size: int, now: float, stored_at: float) -> bool:
        """Count ``size`` buffered bytes against ``sender_id``; False if over its share.
        Caller holds the lock."""
        if len(self._buffered_by_sender) > _SENDER_ACCOUNTING_HIGH_WATER:
            for sid in [s for s, e in self._buffered_by_sender.items()
                        if not e or now - max(ts for ts, _ in e) > _PENDING_SIGNAL_TTL]:
                del self._buffered_by_sender[sid]
        entries = self._buffered_by_sender.setdefault(sender_id, [])
        entries[:] = [(ts, n) for ts, n in entries if now - ts <= _PENDING_SIGNAL_TTL]
        if sum(n for _, n in entries) + size > _MAX_PENDING_SIGNAL_BYTES_PER_SENDER:
            return False
        entries.append((stored_at, size))  # counted for as long as the signal is kept
        return True

    async def _store_pending_signal(
        self, recipient_id: str, payload: str, signal_type: str = "", sender_id: str = "",
        ttl: float = _PENDING_SIGNAL_TTL, unless_online: bool = False,
    ) -> list:
        """Buffer a call signal for a user who is currently offline, for ``ttl`` seconds (at
        most _PENDING_SIGNAL_TTL).

        ``unless_online``: if the user has a socket that got its delivery of what was kept, the
        signal isn't kept and those sockets are returned, for the caller to send it to. Checked
        under the same lock as the buffer: a phone can't sign in between the check and the store.
        Otherwise an empty list.

        A hangup frees its call's ICE candidates: they're no use any more. When the per-user
        buffer is full, ICE candidates give way to control signals (a dropped hangup would leave
        the callee ringing for a call that is already over, a dropped offer loses the call
        entirely), then the oldest call that is over gives way, offer and hangup: a new call
        matters more than showing an old one as missed. An ICE candidate pushes out such a call
        only when its own offer waits here (a later try must still connect); otherwise it is
        dropped without room, as before. A signal never pushes out its own call.
        """
        async with self._lock:
            return self._store_pending_signal_locked(
                recipient_id, payload, signal_type, sender_id, ttl=ttl, unless_online=unless_online,
            )

    def _store_pending_signal_locked(
        self, recipient_id: str, payload: str, signal_type: str = "", sender_id: str = "",
        ttl: float = _PENDING_SIGNAL_TTL, unless_online: bool = False,
    ) -> list:
        """_store_pending_signal for a caller that holds the lock: kept in the same step as what
        the caller did under it (nothing else gets the lock in between)."""
        now = time.monotonic()
        # Stored as if older, so the one expiry check (_PENDING_SIGNAL_TTL) ends it after ttl.
        stored_at = now - (_PENDING_SIGNAL_TTL - min(ttl, _PENDING_SIGNAL_TTL))
        if unless_online and (online := self._ready_sockets(recipient_id)):
            return online
        pending = self._pending_call_signals.get(recipient_id, [])
        for i, (ts, p) in enumerate(pending):
            if p == payload:
                # The same signal again (a second try of the sender's, sent on a fresh connection
                # while the first was on its way): kept once, for the longer of the two times.
                pending[i] = (max(ts, stored_at), p)
                return []
        if sender_id and not self._charge_sender(sender_id, len(payload), now, stored_at):
            logger.warning("Signal buffer share used up by %s; dropping %s", sender_id[:8], signal_type)
            return []
        over_users = (
            recipient_id not in self._pending_call_signals
            and len(self._pending_call_signals) >= _MAX_PENDING_SIGNAL_USERS
        )
        over_bytes = self._pending_signal_bytes + len(payload) > _MAX_PENDING_SIGNAL_BYTES
        if over_users or over_bytes:
            self._prune_expired_signals(now)
            if (
                recipient_id not in self._pending_call_signals
                and len(self._pending_call_signals) >= _MAX_PENDING_SIGNAL_USERS
            ) or self._pending_signal_bytes + len(payload) > _MAX_PENDING_SIGNAL_BYTES:
                return []  # Still full after pruning — drop the signal

        pending = self._pending_call_signals.setdefault(recipient_id, [])
        # Evict expired entries
        kept = [(ts, p) for ts, p in pending if now - ts <= _PENDING_SIGNAL_TTL]
        self._pending_signal_bytes -= sum(len(p) for _, p in pending) - sum(len(p) for _, p in kept)
        pending[:] = kept
        if signal_type == "call_hangup" and (key := _call_key(_signal_fields(payload))):
            self._drop_pending(pending, lambda f: f.get("type") == _ICE_SIGNAL and _call_key(f) == key)
        # Cap at a reasonable number to prevent abuse
        if len(pending) >= _MAX_PENDING_SIGNALS_PER_USER and signal_type != _ICE_SIGNAL:
            for i, (_, p) in enumerate(pending):
                if _signal_type_of(p) == _ICE_SIGNAL:
                    self._pending_signal_bytes -= len(p)
                    del pending[i]
                    break
        # An ICE candidate only for a call whose offer waits here: alone it's no use.
        own = _call_key(_signal_fields(payload))
        offer_waits = signal_type != _ICE_SIGNAL or any(
            f.get("type") == "call_offer" and _call_key(f) == own for f in (_signal_fields(p) for _, p in pending)
        )
        if len(pending) >= _MAX_PENDING_SIGNALS_PER_USER and offer_waits:
            # Never the signal's own call: a repeated hangup would push out its own offer.
            oldest = _oldest_call_over(pending, besides=own)
            if oldest is not None:
                self._drop_pending(pending, lambda f: _call_key(f) == oldest)
        if len(pending) < _MAX_PENDING_SIGNALS_PER_USER:
            pending.append((stored_at, payload))
            self._pending_signal_bytes += len(payload)
        return []

    def _drop_pending(self, pending: list[tuple[float, str]], drop: Callable[[dict], bool]) -> None:
        """Remove the buffered signals ``drop`` picks (by their fields). Caller holds the lock."""
        kept = [(ts, p) for ts, p in pending if not drop(_signal_fields(p))]
        self._pending_signal_bytes -= sum(len(p) for _, p in pending) - sum(len(p) for _, p in kept)
        pending[:] = kept

    async def relay_call_signal(
        self,
        sender_id: str,
        recipient_id: str,
        signal_type: str,
        call_id: str,
        encrypted_payload: str,
        signature: str = "",
        pqc_signature: str = "",
        kem_ciphertext: str = "",
        recipient_exists: Optional[Callable[[], Awaitable[bool]]] = None,
        expect_answer: bool = False,
    ) -> bool:
        """Relay an opaque encrypted call signal to the recipient.

        Returns True if at least one WebSocket received the signal. An offline
        recipient's signals are buffered only if ``recipient_exists`` (when
        given) confirms the account: signals to made-up ids would only take
        buffer space from real calls.

        ``expect_answer`` (a call offer): remember the offer, and the caller's signals
        that follow, until the callee's app answers; the caller of this method then
        calls park_unconfirmed_offer after OFFER_CONFIRM_SECONDS.
        """
        # The callee's app answered (it reads its socket), or the call is over.
        if signal_type in _CONFIRMING_SIGNALS:
            answered = self._unconfirmed.pop((sender_id, call_id), None)
            # Remembered only when it is the callee's answer: ringing, answer, busy and reject
            # are, and a hangup is when it ends an offer that waited for an answer. (A caller's own
            # hangup comes this way too, and names no call of the other phone's.)
            if signal_type != "call_hangup" or (answered is not None and answered.caller_id == recipient_id):
                self._note_answered(callee_id=sender_id, caller_id=recipient_id, call_id=call_id)
        if signal_type == "call_hangup":
            self._unconfirmed.pop((recipient_id, call_id), None)
        if signal_type == "call_offer":
            _note_call(self._offered, (sender_id, recipient_id, call_id))
        if signal_type in _CALL_ENDING_SIGNALS:
            async with self._lock:
                # Ended by the callee (copies kept for the recipient) or by the caller (for the sender).
                self._drop_answer_copies_locked(recipient_id, (sender_id, call_id))
                self._drop_answer_copies_locked(sender_id, (recipient_id, call_id))

        async with self._lock:
            sockets = self._ready_sockets(recipient_id)

        msg: dict[str, str] = {
            "type": signal_type,
            "sender_id": sender_id,
            "call_id": call_id,
            "encrypted_payload": encrypted_payload,
            "signature": signature,
        }
        if pqc_signature:
            msg["pqc_signature"] = pqc_signature
        if kem_ciphertext:
            msg["kem_ciphertext"] = kem_ciphertext
        payload = json.dumps(msg)

        if not sockets:
            # Recipient offline — buffer the signal for delivery when they connect
            if recipient_exists is not None and not await recipient_exists():
                return False
            # Kept, in one step with looking for a socket once more: the account check took a
            # moment (a database query), and a phone that signed in during it has had its
            # delivery of what was kept. Kept now, the signal would wait beside a connected
            # phone (a candidate was lost for the call): it's sent instead.
            sockets = await self._store_pending_signal(
                recipient_id, payload, signal_type, sender_id, unless_online=True,
            )
            if not sockets:
                return False

        key = (recipient_id, call_id)
        watched: Optional[_UnconfirmedOffer] = None
        # An offer is watched until the callee's app answers it. Not one it answered already:
        # the caller's app sends its offer again when the relay's reply to the first got lost,
        # the callee's app drops the repeat without a word, and watching it ended with the
        # relay closing the socket of a phone that was ringing.
        is_offer = expect_answer and signal_type == "call_offer"
        answered = is_offer and self._answered_lately(recipient_id, sender_id, call_id)
        if is_offer and not answered:
            now = time.monotonic()
            for stale in [k for k, e in self._unconfirmed.items() if now - e.created > _UNCONFIRMED_MAX_AGE]:
                del self._unconfirmed[stale]
            watched = self._unconfirmed.get(key)
            if watched is not None and watched.caller_id == sender_id:
                # The same offer again, before any answer: still one call, with the candidates
                # gathered so far, watched on these sockets as well.
                watched.sockets.extend(ws for ws in sockets if ws not in watched.sockets)
            else:
                # Watched from before it goes out: the caller's first candidates follow at once,
                # and one relayed while this send is under way must count as part of the call.
                watched = self._unconfirmed[key] = _UnconfirmedOffer(
                    caller_id=sender_id, sockets=list(sockets), signals=[(signal_type, payload)],
                )

        results = await asyncio.gather(*(self._send(recipient_id, ws, payload) for ws in sockets))
        took = [ws for ws, ok in zip(sockets, results) if ok]
        # Whether this offer is still the one waited on: not if the callee's app answered, the
        # caller hung up, or the relay gave up on it (park_unconfirmed_offer), during the send.
        still_watched = watched is not None and self._unconfirmed.get(key) is watched
        orphaned = False
        late: list = []
        if still_watched:
            # Watched on the sockets that took it and are still the phone's; with none left
            # there's nothing to wait for.
            async with self._lock:
                open_sockets = self._connections.get(recipient_id, {})
                watched.sockets = [
                    ws for ws in watched.sockets
                    if ws in open_sockets and (ws in took or ws not in sockets)
                ]
                # Still the one waited on: the relay may have given up on it (and kept it)
                # while this waited for the lock.
                if not watched.sockets and self._unconfirmed.get(key) is watched:
                    # An offer nobody is left to answer: every socket failed (each had closed a
                    # moment before, and the relay hadn't noticed yet), or was dropped while the
                    # send was under way. Kept with what was relayed with it, as for a phone
                    # that isn't connected, and its push follows (routers/calling.py). The offer
                    # used to be dropped here, and the phone its push woke found no call. A
                    # socket that signed in while the failed ones were being dropped had its
                    # delivery before this: it is closed, so its app connects again and gets the
                    # call (_drop_ready_sockets). All in one step, as in park_unconfirmed_offer:
                    # a candidate of the caller's that comes meanwhile joins the offer, and a
                    # sign-in waiting for the lock finds the call.
                    del self._unconfirmed[key]
                    late = self._drop_ready_sockets(recipient_id)
                    for kept_type, kept in watched.signals:
                        self._store_pending_signal_locked(recipient_id, kept, kept_type, sender_id)
                    orphaned = True

        if orphaned:
            if late:
                metrics.active_ws_connections = self.connection_count()
                self.spawn(self._close_all(late, code=4011, reason="Not reading"))
            return False

        if not took:
            if still_watched:
                # The same offer again, and this send failed, but the first is still waited on
                # over other sockets: that wait keeps the call and pushes if nobody answers.
                return True
            if is_offer and (answered or self._offer_kept(recipient_id, sender_id, call_id)):
                # The same offer again, failed, for a call the phone has answered, or one the
                # relay keeps already (given up on during this send, and pushed for): nothing
                # to add, and no second push.
                return True
            # Not an offer, or an offer no longer waited on (the caller hung up during the
            # send), and every socket failed: kept as for a phone that isn't connected (a
            # candidate used to be dropped here), or sent to a socket that signed in meanwhile.
            took = await self._keep_unless_a_socket_takes_it(recipient_id, payload, signal_type, sender_id)
            if not took:
                return False

        waiting = self._unconfirmed.get(key)
        with_offer = waiting is not None and waiting.caller_id == sender_id
        if with_offer and watched is None and all(p != payload for _, p in waiting.signals):
            # E.g. the caller's ICE candidates: kept with the offer if nobody answers it. (Once:
            # a second try of the caller's brings the same signal again.)
            waiting.signals.append((signal_type, payload))
        kept = False
        if not with_offer:
            # Sockets the relay dropped while the send was under way (an unanswered offer's,
            # given up on just then; one its phone had just closed) took it for nobody.
            async with self._lock:
                open_sockets = self._connections.get(recipient_id, {})
                reached = any(ws in open_sockets for ws in took)
            if not reached and not (is_offer and (answered or self._offer_kept(recipient_id, sender_id, call_id))):
                # Kept for the phone's next connection, or sent to a socket that signed in
                # meanwhile. (An offer the relay gave up on during this send is kept already.)
                kept = not await self._keep_unless_a_socket_takes_it(recipient_id, payload, signal_type, sender_id)
        if signal_type in _CALL_ENDING_SIGNALS and not kept:
            # Also for the phone's next socket, in case this one was already dead.
            await self._store_pending_signal(recipient_id, payload, signal_type, sender_id, ttl=_DELIVERED_COPY_TTL)
        elif not kept and self._callee_to_caller(signal_type, sender_id, recipient_id, call_id):
            # The same for the answer and what the call needs with it (_ANSWER_COPY_TTL).
            async with self._lock:
                self._keep_answer_copy_locked(recipient_id, payload, time.monotonic())
        return True

    def _keep_answer_copy_locked(self, caller_id: str, payload: str, kept_at: float) -> None:
        """Keep a copy of the callee's answer or candidate for the caller's next socket, apart from
        the buffer (_ANSWER_COPIES_PER_USER, _MAX_ANSWER_COPY_BYTES). Caller holds the lock.

        Past the per-caller cap a candidate gives way, the oldest; an answer only when no candidate
        is left: the answer is what the caller waits for. Past the byte cap the copy isn't kept."""
        now = time.monotonic()
        self._prune_answer_copies(now, only=caller_id)
        copies = self._answer_copies.get(caller_id, [])
        if any(p == payload for _, p in copies):
            return  # a second try of the callee's: kept once
        if self._answer_copy_bytes + len(payload) > _MAX_ANSWER_COPY_BYTES:
            self._prune_answer_copies(now)
            if self._answer_copy_bytes + len(payload) > _MAX_ANSWER_COPY_BYTES:
                return
        copies = self._answer_copies.setdefault(caller_id, [])
        if len(copies) >= _ANSWER_COPIES_PER_USER:
            ice = [i for i, (_, p) in enumerate(copies) if _signal_type_of(p) == _ICE_SIGNAL]
            if ice:
                gone = ice[0]
            elif _signal_type_of(payload) == _ICE_SIGNAL:
                return  # every place holds an answer
            else:
                gone = 0
            self._answer_copy_bytes -= len(copies.pop(gone)[1])
        copies.append((kept_at, payload))
        self._answer_copy_bytes += len(payload)

    def _prune_answer_copies(self, now: float, only: Optional[str] = None) -> None:
        """Drop expired answer copies, of one caller or of all. Caller holds the lock."""
        for uid in [only] if only is not None else list(self._answer_copies):
            copies = self._answer_copies.get(uid)
            if copies is None:
                continue
            kept = [(ts, p) for ts, p in copies if now - ts <= _ANSWER_COPY_TTL]
            self._answer_copy_bytes -= sum(len(p) for _, p in copies) - sum(len(p) for _, p in kept)
            if kept:
                copies[:] = kept
            else:
                del self._answer_copies[uid]

    def _drop_answer_copies_locked(self, caller_id: str, call: tuple) -> None:
        """The call is over: its copies are no use to the caller. Caller holds the lock."""
        copies = self._answer_copies.get(caller_id)
        if not copies:
            return
        kept = [(ts, p) for ts, p in copies if _call_key(_signal_fields(p)) != call]
        self._answer_copy_bytes -= sum(len(p) for _, p in copies) - sum(len(p) for _, p in kept)
        if kept:
            self._answer_copies[caller_id] = kept
        else:
            del self._answer_copies[caller_id]

    def _callee_to_caller(self, signal_type: str, sender_id: str, recipient_id: str, call_id: str) -> bool:
        """Whether this is the callee's answer, or one of the callee's ICE candidates, for a call
        the recipient offered lately: what a caller waiting for an answer needs. Known from the
        offer, which always comes first: the callee's candidates can come before its answer (they
        go out beside it), and its ringing may never come. The caller's own candidates aren't
        kept: the callee's socket has just shown that it works (it took the offer)."""
        if signal_type not in ("call_answer", _ICE_SIGNAL):
            return False
        at = self._offered.get((recipient_id, sender_id, call_id))
        return at is not None and time.monotonic() - at <= _PENDING_SIGNAL_TTL

    async def _keep_unless_a_socket_takes_it(
        self, recipient_id: str, payload: str, signal_type: str, sender_id: str,
    ) -> list:
        """Keep a signal that no socket took for the phone's next connection; but if a socket of
        the phone signed in meanwhile (looked for in one step with keeping it), send it there
        instead: kept, it would wait beside a connected phone, and nothing follows a candidate
        or a hangup to wake that phone. Returns the sockets that took it; empty when it is kept."""
        sockets = await self._store_pending_signal(
            recipient_id, payload, signal_type, sender_id, unless_online=True,
        )
        if not sockets:
            return []
        results = await asyncio.gather(*(self._send(recipient_id, ws, payload) for ws in sockets))
        took = [ws for ws, ok in zip(sockets, results) if ok]
        if not took:
            await self._store_pending_signal(recipient_id, payload, signal_type, sender_id)
        return took

    def _offer_kept(self, recipient_id: str, caller_id: str, call_id: str) -> bool:
        """Whether the offer of this call waits in the recipient's buffer."""
        key = (caller_id, call_id)
        return any(
            f.get("type") == "call_offer" and _call_key(f) == key
            for f in (_signal_fields(p) for _, p in self._pending_call_signals.get(recipient_id, []))
        )


def _note_call(calls: Dict[tuple[str, str, str], float], key: tuple[str, str, str]) -> None:
    """Remember a call (in _answered or _offered) as of now; the oldest goes past _MAX_ANSWERED_CALLS."""
    calls.pop(key, None)  # noted again: it moves to the end, the newest
    while len(calls) >= _MAX_ANSWERED_CALLS:
        del calls[next(iter(calls))]  # the oldest goes
    calls[key] = time.monotonic()


def _signal_type_of(payload: str) -> str:
    try:
        return json.loads(payload).get("type", "")
    except (ValueError, AttributeError):
        return ""


def _mark_ended_offers(signals: list[tuple[float, str]], now: float) -> list[str]:
    """The signals a flush delivers (as (stored at, payload), at ``now``), with the offer of every
    call that is over marked ``"ended": true``: its caller's hangup waits here as well (a phone
    woken after the caller gave up), or the offer waited longer than any caller calls
    (_CALLER_GIVES_UP: the caller's phone died or lost its network, so no hangup came). The app
    then shows that call as missed without ringing for it. It handles a flush's signals at the same
    time, so the offer could set it ringing before the hangup ended it, and a second call from the
    same caller in the same flush would then be answered "busy". Both times are the relay's.

    Not signed (it isn't the caller's): it can only turn a ring into a missed call, and a relay
    can keep any call from ringing anyway. Older apps ignore it."""
    fields = [_signal_fields(p) for _, p in signals]
    hung_up = {_call_key(f) for f in fields if f.get("type") == "call_hangup"} - {None}
    return [
        json.dumps({**f, "ended": True})
        if f.get("type") == "call_offer" and (_call_key(f) in hung_up or now - ts > _CALLER_GIVES_UP)
        else payload
        for (ts, payload), f in zip(signals, fields)
    ]


def _signal_fields(payload: str) -> dict:
    """A buffered signal's fields; empty for anything that isn't a JSON object."""
    try:
        signal = json.loads(payload)
    except ValueError:
        return {}
    return signal if isinstance(signal, dict) else {}


def _oldest_call_over(signals: list[tuple[float, str]], besides: Optional[tuple[str, str]] = None) -> Optional[tuple[str, str]]:
    """The oldest call among ``signals`` with both its offer and its hangup among them; None if
    there's none. A hangup whose offer already went out is for a phone that may be ringing."""
    fields = [_signal_fields(p) for _, p in signals]
    hung_up = {_call_key(f) for f in fields if f.get("type") == "call_hangup"} - {None}
    offered = {_call_key(f) for f in fields if f.get("type") == "call_offer"}
    over = (hung_up & offered) - {besides}
    return next((_call_key(f) for f in fields if _call_key(f) in over), None)


def _call_key(fields: dict) -> Optional[tuple[str, str]]:
    """Which call a signal belongs to: its sender and call id; None without them."""
    sender, call_id = fields.get("sender_id"), fields.get("call_id")
    return (sender, call_id) if sender and call_id else None


# Singleton instance
ws_manager = WebSocketManager()
