"""`visionrig` CLI: help and refusal happen before the service starts (#200)."""
from __future__ import annotations

import re
from pathlib import Path
from types import SimpleNamespace

import pytest

import visionrig.__main__ as cli

ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def started(monkeypatch: pytest.MonkeyPatch) -> list[dict]:
    """Record what would have been started instead of opening a port."""
    calls: list[dict] = []

    class FakeConfig:
        max_sensor_frame_bytes = 123

        @classmethod
        def from_env(cls) -> "FakeConfig":
            calls.append({"event": "config"})
            return cls()

        def build_bundle(self) -> SimpleNamespace:
            return SimpleNamespace(pipeline="pipeline")

        def build_modelrig_publisher(self) -> None:
            return None

        def build_sensor_registry(self) -> None:
            return None

        def build_sensor_change_journal(self) -> None:
            return None

    monkeypatch.setattr(cli, "ServiceConfig", FakeConfig)
    monkeypatch.setattr(cli, "create_app", lambda *a, **k: "app")
    monkeypatch.setattr(
        cli.uvicorn, "run", lambda app, **kw: calls.append({"event": "run", "app": app, **kw})
    )
    return calls


def test_help_prints_usage_and_every_env_var_without_starting(started, capsys) -> None:
    with pytest.raises(SystemExit) as exc:
        cli.main(["--help"])
    assert exc.value.code == 0
    out = capsys.readouterr().out
    assert "usage: visionrig" in out
    assert "127.0.0.1:8110" in out
    for name in cli.SERVICE_ENV_VARS:
        assert name in out
    assert started == []


def test_an_unknown_argument_is_refused_before_anything_starts(started, capsys) -> None:
    with pytest.raises(SystemExit) as exc:
        cli.main(["--port", "9000"])
    assert exc.value.code == 2
    assert "unrecognized arguments" in capsys.readouterr().err
    assert started == []


def test_no_arguments_starts_the_service_as_before(started) -> None:
    cli.main([])
    assert [c["event"] for c in started] == ["config", "run"]
    run = started[-1]
    assert (run["app"], run["host"], run["port"], run["reload"]) == ("app", "127.0.0.1", 8110, False)


def test_the_entry_point_reads_sys_argv(started, monkeypatch, capsys) -> None:
    """main() as the console script calls it: no argv, the real command line."""
    monkeypatch.setattr(cli.sys, "argv", ["visionrig", "--help"])
    with pytest.raises(SystemExit) as exc:
        cli.main()
    assert exc.value.code == 0
    assert "usage: visionrig" in capsys.readouterr().out
    assert started == []


def test_the_entry_point_refuses_unknown_sys_argv(started, monkeypatch) -> None:
    monkeypatch.setattr(cli.sys, "argv", ["visionrig", "--port", "9000"])
    with pytest.raises(SystemExit) as exc:
        cli.main()
    assert exc.value.code == 2
    assert started == []


def test_help_lists_exactly_the_variables_the_core_service_reads() -> None:
    read: set[str] = set()
    for name in ("service_config.py", "api.py"):
        source = (ROOT / "src" / "visionrig" / name).read_text(encoding="utf-8")
        found = set(re.findall(r'"(VISIONRIG_[A-Z0-9_]+)"', source))
        assert found, f"no VISIONRIG_* names found in {name}; the pattern no longer matches"
        read |= found
    assert set(cli.SERVICE_ENV_VARS) == read
