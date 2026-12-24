"""Deployment-level checks for Alembic's database history."""

from pathlib import Path

import pytest
from alembic import command
from alembic.config import Config
from sqlalchemy import create_engine, inspect


def test_family_migration_leaves_only_authorization_and_accounting(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    database_path = tmp_path / "missing" / "nested" / "migrated.db"
    monkeypatch.setenv("GUOJING_DATABASE_URL", f"sqlite:///{database_path}")
    config = Config("alembic.ini")

    command.upgrade(config, "head")

    engine = create_engine(f"sqlite:///{database_path}")
    tables = set(inspect(engine).get_table_names())
    assert tables == {
        "alembic_version",
        "devices",
        "device_invitations",
        "daily_usage",
        "run_reservations",
        "operations",
    }
    with engine.connect() as connection:
        assert connection.exec_driver_sql("PRAGMA journal_mode").scalar_one() == "wal"
    persisted_columns = {
        column["name"]
        for table in tables - {"alembic_version"}
        for column in inspect(engine).get_columns(table)
    }
    assert (
        not {
            "goal",
            "target_package",
            "instruction",
            "target_json",
            "image_sha256",
            "screenshot",
            "screenshot_base64",
            "model_messages",
            "internal_reasoning",
            "tool_output",
        }
        & persisted_columns
    )

    engine.dispose()


def test_family_upgrade_refuses_legacy_file_without_changing_it(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    path = tmp_path / "legacy.db"
    url = f"sqlite:///{path}"
    monkeypatch.setenv("GUOJING_DATABASE_URL", url)
    config = Config("alembic.ini")
    command.upgrade(config, "20260927_13")
    engine = create_engine(url)
    with engine.begin() as conn:
        conn.exec_driver_sql("INSERT INTO operations (key,value) VALUES ('paused','1')")
    engine.dispose()
    original = path.read_bytes()
    with pytest.raises(RuntimeError, match="fresh database"):
        command.upgrade(config, "head")
    assert path.read_bytes() == original
    assert "agent_sessions" in inspect(engine).get_table_names()
    engine.dispose()
