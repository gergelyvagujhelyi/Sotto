"""Convenience script to run the server."""

import uvicorn

from app.config import DEBUG, HOST, PORT, WS_PING_INTERVAL_SECONDS, WS_PING_TIMEOUT_SECONDS

if __name__ == "__main__":
    uvicorn.run(
        "app.main:app",
        host=HOST,
        port=PORT,
        reload=DEBUG,
        log_level="debug" if DEBUG else "info",
        # As in the Dockerfile: each ping wakes the phone's radio (uvicorn's default is 20 s).
        ws_ping_interval=WS_PING_INTERVAL_SECONDS,
        ws_ping_timeout=WS_PING_TIMEOUT_SECONDS,
    )
