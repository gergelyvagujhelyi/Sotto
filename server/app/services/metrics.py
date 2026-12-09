"""Lightweight Prometheus-compatible metrics.

Exposes request counts, latencies, and active WebSocket connections
at ``/metrics`` in Prometheus text exposition format.

No external dependencies — uses stdlib only.
"""

import secrets
import time
from collections import defaultdict
from threading import Lock

from fastapi import Request
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.responses import JSONResponse, PlainTextResponse

from app.config import METRICS_TOKEN


_MAX_METRIC_KEYS = 10_000

# A call to Firebase this long or longer counts as slow (push_slow_total).
SLOW_PUSH_SECONDS = 1.0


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

    def record_push(self, duration: float) -> None:
        """One call to Firebase to send a push, sent or refused: how long it took."""
        with self._lock:
            self._push_count += 1
            self._push_seconds_sum += duration
            self._push_seconds_max = max(self._push_seconds_max, duration)
            if duration >= SLOW_PUSH_SECONDS:
                self._push_slow_count += 1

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

        return "\n".join(lines) + "\n"


metrics = Metrics()


class MetricsMiddleware(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next):
        if request.url.path == "/metrics":
            return await call_next(request)

        start = time.monotonic()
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
