"""Settings that only work if docker-compose.yml forwards them from .env to the relay."""

import re
from pathlib import Path

COMPOSE = (Path(__file__).resolve().parents[1] / "docker-compose.yml").read_text()


def _server_environment() -> str:
    """The relay service's `environment:` block."""
    service = COMPOSE.split("\n  server:\n", 1)[1].split("\n  nginx:", 1)[0]
    return service.split("environment:", 1)[1].split("depends_on:", 1)[0]


def test_single_use_tokens_reach_the_relay_and_stay_off_by_default():
    # Without this line, AUTH_SINGLE_USE_TOKENS=true in .env never reached the relay.
    line = re.search(r"AUTH_SINGLE_USE_TOKENS:\s*(\S+)", _server_environment())
    assert line, "docker-compose.yml must forward AUTH_SINGLE_USE_TOKENS to the server"
    assert line.group(1) == "${AUTH_SINGLE_USE_TOKENS:-false}"


def test_key_lookup_auth_reaches_the_relay_and_stays_off_by_default():
    # Without this line, KEY_LOOKUP_AUTH=true in .env would leave lookups open, silently.
    line = re.search(r"KEY_LOOKUP_AUTH:\s*(\S+)", _server_environment())
    assert line, "docker-compose.yml must forward KEY_LOOKUP_AUTH to the server"
    assert line.group(1) == "${KEY_LOOKUP_AUTH:-false}"


def test_the_limits_per_address_reach_the_relay_with_the_apps_defaults():
    from app.services import ip_rate_limiter

    env = _server_environment()
    assert f"IP_RATE_LIMIT: ${{IP_RATE_LIMIT:-{ip_rate_limiter.IP_RATE_LIMIT}}}" in env
    assert f"KEY_LOOKUP_RATE_LIMIT: ${{KEY_LOOKUP_RATE_LIMIT:-{ip_rate_limiter.KEY_LOOKUP_RATE_LIMIT}}}" in env


def test_attachment_settings_reach_the_relay():
    # .env alone does nothing: docker-compose.yml must pass each one on.
    env = _server_environment()
    for name in (
        "S3_ENDPOINT", "S3_BUCKET", "S3_ACCESS_KEY_ID", "S3_SECRET", "S3_REGION",
        "ATTACHMENT_MAX_BYTES", "ATTACHMENT_MONTHLY_BYTES_PER_USER",
        "ATTACHMENT_STORE_LIMIT_BYTES", "ATTACHMENT_MONTHLY_UPLOADS", "ATTACHMENT_PART_BYTES", "ATTACHMENT_TTL_DAYS",
    ):
        assert re.search(rf"\b{name}:\s*\$\{{{name}:-", env), f"docker-compose.yml must forward {name}"


def test_websocket_pings_reach_uvicorn_once_a_minute_by_default():
    # uvicorn's own default (every 20 s) woke each connected phone's radio three times a minute.
    env = _server_environment()
    assert re.search(r"WS_PING_INTERVAL_SECONDS:\s*\$\{WS_PING_INTERVAL_SECONDS:-60\}", env)
    assert re.search(r"WS_PING_TIMEOUT_SECONDS:\s*\$\{WS_PING_TIMEOUT_SECONDS:-20\}", env)
    dockerfile = (Path(__file__).resolve().parents[1] / "Dockerfile").read_text()
    assert "--ws-ping-interval ${WS_PING_INTERVAL_SECONDS:-60}" in dockerfile
    assert "--ws-ping-timeout ${WS_PING_TIMEOUT_SECONDS:-20}" in dockerfile
    # run.py takes them from app.config: the same defaults.
    from app import config
    assert (config.WS_PING_INTERVAL_SECONDS, config.WS_PING_TIMEOUT_SECONDS) == (60, 20)


def test_the_memory_reserved_for_the_group_is_the_sum_of_the_services():
    # Linux caps a container's reservation at its group's (system.slice), which deploy.sh sets.
    reserved = {}
    for part in re.split(r"\n  (?=\w+:\n)", COMPOSE):
        if found := re.search(r"^    mem_reservation: (\d+)m\b", part, re.M):
            reserved[part.split(":", 1)[0].strip()] = int(found.group(1))
    assert set(reserved) == {"db", "server", "nginx"}
    deploy = (Path(__file__).resolve().parents[1] / "deploy.sh").read_text()
    assert int(re.search(r"RESERVED_MEMORY_MB:-(\d+)", deploy).group(1)) == sum(reserved.values())
