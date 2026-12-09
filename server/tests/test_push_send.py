"""Which push target a wake-up push uses, and what a dead one clears."""

import pytest
from firebase_admin import messaging

import app.database as database
import app.services.push as push
import app.services.websocket_manager as wsm
from app.models.db import Identity
from tests.conftest import test_session as session_factory

FID = "cAbCdEfGhIjKlMnOpQr-_0"


@pytest.fixture
def sent(monkeypatch):
    """Pretend Firebase is configured and capture what would be sent."""
    messages = []
    monkeypatch.setattr(push, "_init_firebase", lambda: True)
    monkeypatch.setattr(messaging, "send", lambda message, *a, **kw: messages.append(message) or "ok")
    monkeypatch.setattr(database, "async_session", session_factory)
    return messages


async def _add_identity(**targets):
    async with session_factory() as db:
        db.add(Identity(user_id="u1", public_signing_key="s", public_identity_key="i",
                        share_code="code1", **targets))
        await db.commit()


async def _targets():
    async with session_factory() as db:
        identity = await db.get(Identity, "u1")
        return identity.fcm_token, identity.fcm_fid


async def test_installation_id_is_used_when_registered(sent):
    assert await push.send_push_notification(fcm_token="T", fid=FID, recipient_id="u1")
    assert len(sent) == 1
    assert sent[0].fid == FID and sent[0].token is None
    # Still only a wake-up signal: no sender, no content.
    assert sent[0].data == {"type": "new_message"}


async def test_token_is_used_for_older_apps(sent):
    assert await push.send_push_notification(fcm_token="T", recipient_id="u1")
    assert sent[0].token == "T" and sent[0].fid is None


async def test_nothing_is_sent_without_a_target(sent):
    assert not await push.send_push_notification(recipient_id="u1")
    assert sent == []


async def test_unregistered_installation_id_is_cleared(monkeypatch, sent):
    await _add_identity(fcm_fid=FID)

    def gone(message, *a, **kw):
        raise messaging.UnregisteredError("Requested entity was not found.")

    monkeypatch.setattr(messaging, "send", gone)
    assert not await push.send_push_notification(fid=FID, recipient_id="u1")
    assert await _targets() == (None, None)


async def test_a_dead_token_does_not_clear_a_newer_installation_id(monkeypatch, sent):
    # The app moved to its installation ID while a push to its old token was in flight.
    await _add_identity(fcm_fid=FID)

    def gone(message, *a, **kw):
        raise messaging.UnregisteredError("Requested entity was not found.")

    monkeypatch.setattr(messaging, "send", gone)
    assert not await push.send_push_notification(fcm_token="OLD", recipient_id="u1")
    assert await _targets() == (None, FID)


async def test_a_message_push_waits_for_the_phone_and_never_collapses(sent):
    # A phone without signal for more than a minute still gets woken when it's back. And no
    # collapse key: Firebase lets only 20 collapsible messages through to a phone, then 1 every
    # 3 minutes, so with one (0.6.5 to 0.6.7) messages stayed at "sent" after a busy while.
    assert await push.send_push_notification(fid=FID, recipient_id="u1")
    android = sent[0].android
    assert android.priority == "high"
    assert android.ttl == push.MESSAGE_PUSH_TTL
    assert android.collapse_key is None


async def test_a_call_push_ends_before_the_relay_drops_the_call_and_never_collapses(sent):
    # A phone woken later would find nothing: the relay drops the call's signals after
    # _PENDING_SIGNAL_TTL, and a woken phone needs some seconds to connect and sign in.
    assert await push.send_push_notification(fid=FID, recipient_id="u1", for_call=True)
    android = sent[0].android
    assert android.priority == "high"
    assert android.ttl == push.CALL_PUSH_TTL
    assert push.CALL_PUSH_TTL.total_seconds() <= wsm._PENDING_SIGNAL_TTL - 20
    assert android.collapse_key is None


async def test_a_call_push_says_it_is_for_a_call(sent):
    # The app signs in afresh for it even when it is connected: the relay may have kept the call
    # beside a connection that never got it. Still no sender, and nothing about the call.
    assert await push.send_push_notification(fid=FID, recipient_id="u1", sender_id="u2", for_call=True)
    assert sent[0].data == {"type": "call"}


async def test_each_call_to_firebase_is_timed_in_the_metrics(sent):
    # Totals only, in /metrics: the relay keeps no timeline of pushes.
    from app.services.metrics import metrics

    def total() -> int:
        line = next(line for line in metrics.expose().splitlines() if line.startswith("push_requests_total "))
        return int(line.split()[1])

    before = total()
    assert await push.send_push_notification(fid=FID, recipient_id="u1")
    assert total() == before + 1


async def test_a_refused_push_is_timed_too(monkeypatch, sent):
    from app.services.metrics import metrics

    def total() -> int:
        line = next(line for line in metrics.expose().splitlines() if line.startswith("push_requests_total "))
        return int(line.split()[1])

    def refused(message, *a, **kw):
        raise RuntimeError("Firebase is down")

    monkeypatch.setattr(messaging, "send", refused)
    before = total()
    assert not await push.send_push_notification(fid=FID, recipient_id="u1")
    assert total() == before + 1


def test_push_metrics_count_slow_calls_and_keep_the_longest():
    from app.services.metrics import Metrics, SLOW_PUSH_SECONDS

    m = Metrics()
    m.record_push(0.2)
    m.record_push(SLOW_PUSH_SECONDS + 0.5)
    lines = dict(line.split(" ", 1) for line in m.expose().splitlines() if line.startswith("push_"))
    assert lines["push_requests_total"] == "2"
    assert lines["push_slow_total"] == "1"
    assert float(lines["push_duration_seconds_sum"]) == pytest.approx(SLOW_PUSH_SECONDS + 0.7)
    assert float(lines["push_duration_seconds_max"]) == pytest.approx(SLOW_PUSH_SECONDS + 0.5)


async def test_a_message_push_has_threads_of_its_own_and_a_call_push_does_not(monkeypatch, sent):
    # Message pushes go out in the background, many at once after a burst of sends: in the
    # default pool they would hold up a call's push behind them.
    import threading

    threads: list[str] = []
    monkeypatch.setattr(messaging, "send", lambda message, *a, **kw: threads.append(threading.current_thread().name))
    assert await push.send_push_notification(fid=FID, recipient_id="u1")
    assert await push.send_push_notification(fid=FID, recipient_id="u1", for_call=True)
    assert threads[0].startswith("push")
    assert not threads[1].startswith("push")


def test_firebase_is_timed_in_its_thread(monkeypatch):
    # The time is Firebase's own: a wait for a free thread before it isn't counted.
    import time as _time
    from app.services.metrics import Metrics

    fresh = Metrics()
    monkeypatch.setattr(push, "metrics", fresh)
    push._send_timed(lambda message: _time.sleep(0.05), "message")
    lines = dict(line.split(" ", 1) for line in fresh.expose().splitlines() if line.startswith("push_"))
    assert lines["push_requests_total"] == "1"
    assert 0.04 <= float(lines["push_duration_seconds_sum"]) < 1.0


def test_firebase_calls_time_out_long_before_firebases_default(monkeypatch):
    # A hung call would hold a push thread (and the pushes queued behind it) for Firebase's
    # default 120 s, and the relay's exit at a restart.
    import firebase_admin
    from firebase_admin import credentials

    options: list[dict] = []
    monkeypatch.setattr(push, "_firebase_initialized", False)
    monkeypatch.setattr(push, "FIREBASE_CREDENTIALS", "/nonexistent.json")
    monkeypatch.setattr(credentials, "Certificate", lambda path: object())
    monkeypatch.setattr(firebase_admin, "initialize_app", lambda cred, opts=None: options.append(opts))
    assert push._init_firebase()
    assert options == [{"httpTimeout": push.FIREBASE_HTTP_TIMEOUT_SECONDS}]
    assert push.FIREBASE_HTTP_TIMEOUT_SECONDS <= 10
