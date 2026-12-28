"""Lightweight Prometheus-compatible metrics.

Exposes request counts, latencies, and active WebSocket connections
at ``/metrics`` in Prometheus text exposition format.

No external dependencies — uses stdlib only.
"""

import logging
import secrets
import time
from collections import defaultdict
from threading import Lock

from fastapi import Request
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.responses import JSONResponse, PlainTextResponse

from app.config import METRICS_TOKEN


logger = logging.getLogger(__name__)

_MAX_METRIC_KEYS = 10_000

# A call to Firebase this long or longer counts as slow (push_slow_total).
SLOW_PUSH_SECONDS = 1.0

# A send (POST /v1/messages/send) this long or longer counts as slow (send_slow_total).
SLOW_SEND_SECONDS = 1.0

# The steps of a send, in order (SendTimer). "before": from the request reaching the relay to
# the send's own code (signature check, database session, reading the body); "after": what
# comes after the socket signal (the push is only started there, not awaited).
SEND_STEPS = ("before", "rate_limit", "recipient_lock", "checks", "store", "socket", "after")


class Metrics:
    def __init__(self) -> None:
        self._lock = Lock()
        self._request_count: dict[str, int] = defaultdict(int)
        self._request_errors: dict[str, int] = defaultdict(int)
        self._latency_sum: dict[str, float] = defaultdict(float)
        self.active_ws_connections = 0
        self._push_count = 0
        self._push_seconds_sum = 0.0
        self._push_seconds_max = 0.0
        self._push_slow_count = 0
        self._send_count = 0
        self._send_slow_count = 0
        self._send_step_max: dict[str, float] = dict.fromkeys(SEND_STEPS, 0.0)
        self._send_slow_step_sum: dict[str, float] = dict.fromkeys(SEND_STEPS, 0.0)
        self._send_slow_longest: dict[str, int] = dict.fromkeys(SEND_STEPS, 0)

    def record_push(self, duration: float) -> None:
        """One call to Firebase to send a push, sent or refused: how long it took."""
        with self._lock:
            self._push_count += 1
            self._push_seconds_sum += duration
            self._push_seconds_max = max(self._push_seconds_max, duration)
            if duration >= SLOW_PUSH_SECONDS:
                self._push_slow_count += 1

    def record_send(self, steps: dict[str, float]) -> None:
        """One send that was answered: how long each of its steps took (SendTimer). Only totals
        are kept here, and the step times of slow sends: no ids, and no timeline of sends. (Slow
        ones have a dated line in the log: SendTimer.done.)"""
        steps = {step: duration for step, duration in steps.items() if step in SEND_STEPS}
        with self._lock:
            self._send_count += 1
            for step, duration in steps.items():
                self._send_step_max[step] = max(self._send_step_max[step], duration)
            if steps and sum(steps.values()) >= SLOW_SEND_SECONDS:
                self._send_slow_count += 1
                for step, duration in steps.items():
                    self._send_slow_step_sum[step] += duration
                self._send_slow_longest[max(steps, key=steps.get)] += 1

    def record(self, method: str, path: str, status: int, duration: float) -> None:
        key = f'{method} {path}'
        with self._lock:
            if key not in self._request_count and len(self._request_count) >= _MAX_METRIC_KEYS:
                return  # Cap cardinality — drop new keys
            self._request_count[key] += 1
            self._latency_sum[key] += duration
            if status >= 400:
                self._request_errors[key] += 1

    @staticmethod
    def _escape_label(value: str) -> str:
        """Escape a Prometheus label value (backslash, double-quote, newline)."""
        return value.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")

    def expose(self) -> str:
        lines = []
        with self._lock:
            lines.append("# HELP http_requests_total Total HTTP requests")
            lines.append("# TYPE http_requests_total counter")
            for key, count in sorted(self._request_count.items()):
                method, path = key.split(" ", 1)
                lines.append(f'http_requests_total{{method="{self._escape_label(method)}",path="{self._escape_label(path)}"}} {count}')

            lines.append("# HELP http_request_errors_total HTTP requests with 4xx/5xx status")
            lines.append("# TYPE http_request_errors_total counter")
            for key, count in sorted(self._request_errors.items()):
                method, path = key.split(" ", 1)
                lines.append(f'http_request_errors_total{{method="{self._escape_label(method)}",path="{self._escape_label(path)}"}} {count}')

            lines.append("# HELP http_request_duration_seconds_sum Total request processing time")
            lines.append("# TYPE http_request_duration_seconds_sum counter")
            for key, total in sorted(self._latency_sum.items()):
                method, path = key.split(" ", 1)
                lines.append(f'http_request_duration_seconds_sum{{method="{self._escape_label(method)}",path="{self._escape_label(path)}"}} {total:.6f}')

            lines.append("# HELP ws_active_connections Current WebSocket connections")
            lines.append("# TYPE ws_active_connections gauge")
            lines.append(f"ws_active_connections {self.active_ws_connections}")

            lines.append("# HELP push_requests_total Calls to Firebase to send a push")
            lines.append("# TYPE push_requests_total counter")
            lines.append(f"push_requests_total {self._push_count}")
            lines.append("# HELP push_duration_seconds_total Time those calls took")
            lines.append("# TYPE push_duration_seconds_total counter")
            lines.append(f"push_duration_seconds_total {self._push_seconds_sum:.6f}")
            lines.append(f"# HELP push_slow_total Calls that took {SLOW_PUSH_SECONDS:g} s or more")
            lines.append("# TYPE push_slow_total counter")
            lines.append(f"push_slow_total {self._push_slow_count}")
            lines.append("# HELP push_duration_seconds_max The longest call since the relay started")
            lines.append("# TYPE push_duration_seconds_max gauge")
            lines.append(f"push_duration_seconds_max {self._push_seconds_max:.6f}")

            lines.append("# HELP send_requests_total Sends answered (POST /v1/messages/send), timed by step")
            lines.append("# TYPE send_requests_total counter")
            lines.append(f"send_requests_total {self._send_count}")
            lines.append(f"# HELP send_slow_total Sends that took {SLOW_SEND_SECONDS:g} s or more at the relay")
            lines.append("# TYPE send_slow_total counter")
            lines.append(f"send_slow_total {self._send_slow_count}")
            lines.append("# HELP send_slow_step_seconds_total Time each step took in those slow sends")
            lines.append("# TYPE send_slow_step_seconds_total counter")
            for step in SEND_STEPS:
                lines.append(f'send_slow_step_seconds_total{{step="{step}"}} {self._send_slow_step_sum[step]:.6f}')
            lines.append("# HELP send_slow_longest_step_total Slow sends whose longest step this was")
            lines.append("# TYPE send_slow_longest_step_total counter")
            for step in SEND_STEPS:
                lines.append(f'send_slow_longest_step_total{{step="{step}"}} {self._send_slow_longest[step]}')
            lines.append("# HELP send_step_seconds_max The longest each step took in any send since the relay started")
            lines.append("# TYPE send_step_seconds_max gauge")
            for step in SEND_STEPS:
                lines.append(f'send_step_seconds_max{{step="{step}"}} {self._send_step_max[step]:.6f}')

        return "\n".join(lines) + "\n"


metrics = Metrics()


_PROC = "/proc"


def machine_waits() -> dict[str, float] | None:
    """How long, in seconds since it started, something on this machine has been held up waiting
    for its disk, for memory (memory taken away and read back in is in both) and for a processor
    (Linux's pressure figures), and "stolen": how long its processors, added up, were ready to run
    but the cloud ran someone else's machine on them. None where they can't be had."""
    try:
        waits = {}
        for name in ("io", "memory", "cpu"):
            with open(f"{_PROC}/pressure/{name}") as f:
                # some avg10=0.00 avg60=0.00 avg300=0.00 total=2537382
                waits[name] = int(f.readline().rsplit("total=", 1)[1]) / 1e6
        with open(f"{_PROC}/stat") as f:
            # cpu user nice system idle iowait irq softirq steal ..., in hundredths of a second
            waits["stolen"] = int(f.readline().split()[8]) / 100
        return waits
    except (OSError, ValueError, IndexError):
        return None


class SendTimer:
    """Times the steps of one send ([SEND_STEPS]) for [Metrics.record_send]. A slow send also
    gets a line in the log, which outlives a restart (deploy.sh's save_slow_sends), as /metrics doesn't: its steps and what
    the machine waited for meanwhile ([waits]: [machine_waits] when the request came). No ids.

    [started]: when the request reached the relay (MetricsMiddleware, time.monotonic); the time
    from then to this timer is the "before" step. None: no such step (no middleware)."""

    def __init__(self, started: float | None = None, waits: dict[str, float] | None = None) -> None:
        self._last = time.monotonic()
        self._waits = waits
        self.steps: dict[str, float] = {}
        if started is not None and started <= self._last:
            self.steps["before"] = self._last - started

    def step(self, name: str) -> None:
        """The step [name] ends now: it took the time since the step before it ended."""
        now = time.monotonic()
        self.steps[name] = self.steps.get(name, 0.0) + (now - self._last)
        self._last = now

    def done(self) -> None:
        """The send is answered: its steps go into /metrics, and a slow one's into the log."""
        metrics.record_send(self.steps)
        total = sum(self.steps.values())
        if total < SLOW_SEND_SECONDS:
            return
        now = machine_waits() if self._waits else None
        waited = ", ".join(
            f"{label} {now[name] - self._waits[name]:.2f} s"
            for name, label in (("io", "disk"), ("memory", "memory"), ("cpu", "processor"), ("stolen", "stolen"))
        ) if now else "unknown"
        steps = ", ".join(f"{step} {duration:.2f}" for step, duration in self.steps.items())
        logger.info("Slow send: %.2f s (%s); the machine waited meanwhile: %s", total, steps, waited)


class MetricsMiddleware(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next):
        if request.url.path == "/metrics":
            return await call_next(request)

        start = time.monotonic()
        # For a handler that times its own steps from here (SendTimer).
        request.state.metrics_started = start
        if request.url.path == "/v1/messages/send":
            request.state.metrics_waits = machine_waits()
        response = await call_next(request)
        duration = time.monotonic() - start

        # Normalize paths to avoid cardinality explosion
        path = request.url.path
        matched = False
        for prefix in ("/v1/identity/", "/v1/messages/", "/v1/calls/", "/v1/push/", "/v1/receipts/"):
            if path.startswith(prefix):
                matched = True
                rest = path[len(prefix):]
                if rest.startswith("resolve/"):
                    path = prefix + "resolve/{code}"
                elif "/" in rest:
                    path = prefix + "{id}" + rest[rest.index("/"):]
                elif rest not in ("bootstrap", "me", "send", "pending", "ack",
                                  "register", "signal", "ice-servers", "me/keys"):
                    path = prefix + "{id}"
                break
        if not matched and path not in ("/health", "/metrics", "/v1/receipts", "/v1/invites",
                                        "/v1/invites/from-member-code",
                                        "/invite", "/.well-known/assetlinks.json"):
            path = "{unknown}"

        metrics.record(request.method, path, response.status_code, duration)
        return response


def metrics_endpoint(request: Request) -> PlainTextResponse:
    if METRICS_TOKEN:
        auth = request.headers.get("authorization", "")
        if not auth.startswith("Bearer ") or not secrets.compare_digest(
            auth[7:], METRICS_TOKEN
        ):
            return JSONResponse(status_code=401, content={"detail": "Unauthorized"})
    return PlainTextResponse(metrics.expose(), media_type="text/plain; version=0.0.4")
