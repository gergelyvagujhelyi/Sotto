"""What the relay logs."""

import logging


def test_outbound_requests_are_not_logged():
    """httpx logged every push and release check at INFO: noise, and a timeline of pushes."""
    import app.main  # noqa: F401

    for name in ("httpx", "httpcore"):
        assert logging.getLogger(name).getEffectiveLevel() >= logging.WARNING


def _pressure(folder, io: int, memory: int, cpu: int, steal: int) -> None:
    (folder / "pressure").mkdir(exist_ok=True)
    (folder / "stat").write_text(f"cpu  880643 1473 501170 127159469 527344 0 25630 {steal} 0 0\ncpu0 1 2 3 4 5 6 7 8 9 10\n")
    for name, total in (("io", io), ("memory", memory), ("cpu", cpu)):
        (folder / "pressure" / name).write_text(
            f"some avg10=0.00 avg60=0.00 avg300=0.00 total={total}\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=1\n"
        )


def test_a_slow_send_is_logged_with_its_steps_and_what_the_machine_waited_for(monkeypatch, tmp_path, caplog):
    """/metrics is empty after each restart (#132): the log keeps which step was slow, and why."""
    import app.services.metrics as metrics

    monkeypatch.setattr(metrics, "metrics", metrics.Metrics())
    monkeypatch.setattr(metrics, "_PROC", str(tmp_path))
    caplog.set_level(logging.INFO, logger=metrics.__name__)

    _pressure(tmp_path, io=5_000_000, memory=1_000_000, cpu=100_000, steal=21451)
    timer = metrics.SendTimer(waits=metrics.machine_waits())
    timer.steps = {"before": 0.01, "store": 0.2}
    timer.done()
    assert not caplog.messages  # not a slow one

    timer.steps = {"before": 0.01, "store": 2.5}
    _pressure(tmp_path, io=7_250_000, memory=2_500_000, cpu=400_000, steal=21501)
    timer.done()
    assert caplog.messages == [
        "Slow send: 2.51 s (before 0.01, store 2.50); the machine waited meanwhile: disk 2.25 s, memory 1.50 s, "
        "processor 0.30 s, stolen 0.50 s"
    ]

    # Without the figures (not Linux, or an old kernel) the steps are still there.
    caplog.clear()
    (tmp_path / "pressure" / "io").unlink()
    assert metrics.machine_waits() is None
    for waits in ({"io": 5.0, "memory": 1.0, "cpu": 0.1, "stolen": 214.51}, None):
        slow = metrics.SendTimer(waits=waits)
        slow.steps = {"store": 1.5}
        slow.done()
    assert caplog.messages == ["Slow send: 1.50 s (store 1.50); the machine waited meanwhile: unknown"] * 2
