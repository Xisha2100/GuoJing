"""Behavior tests for typed agent configuration."""

from pathlib import Path

import pytest
from pydantic import ValidationError

from guojing.core.config import AppEnvironment, GuidanceEngine, Settings


def test_settings_have_safe_local_defaults(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("GUOJING_DEEPSEEK_API_KEY", raising=False)
    settings = Settings(_env_file=None)

    assert settings.app_name == "老牌子视觉指引 Agent API"
    assert settings.environment is AppEnvironment.LOCAL
    assert settings.deepseek_vision_model == "deepseek-flash"
    assert settings.agent_max_concurrency == 2
    assert settings.agent_confidence_threshold == 0.70
    assert settings.sandbox_image == "python:3.12-slim"
    assert settings.guidance_engine is GuidanceEngine.LEGACY_HARDENED


def test_settings_read_agent_environment_variables(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("GUOJING_ENVIRONMENT", "test")
    monkeypatch.setenv("GUOJING_AGENT_MAX_CONCURRENCY", "2")
    monkeypatch.setenv("GUOJING_AGENT_CONFIDENCE_THRESHOLD", "0.8")
    monkeypatch.setenv("GUOJING_SANDBOX_IDLE_TTL_SECONDS", "300")
    settings = Settings(_env_file=None)

    assert settings.environment is AppEnvironment.TEST
    assert settings.agent_max_concurrency == 2
    assert settings.agent_confidence_threshold == 0.8
    assert settings.sandbox_idle_ttl_seconds == 300


def test_settings_reject_unknown_environment() -> None:
    with pytest.raises(ValidationError):
        Settings(environment="qa", _env_file=None)


def test_settings_reject_unknown_engine() -> None:
    with pytest.raises(ValidationError):
        Settings(guidance_engine="automatic-fallback", _env_file=None)


def test_bounded_production_does_not_require_docker_but_still_requires_model_key() -> None:
    settings = Settings(
        environment="production",
        guidance_engine="bounded",
        deepseek_api_key="offline",
        _env_file=None,
    )
    assert settings.guidance_engine is GuidanceEngine.BOUNDED
    with pytest.raises(ValidationError, match="deepseek_api_key"):
        Settings(
            environment="production",
            guidance_engine="bounded",
            deepseek_api_key=None,
            _env_file=None,
        )
    with pytest.raises(ValidationError, match="pinned by digest"):
        Settings(environment="production", deepseek_api_key="offline", _env_file=None)


def test_settings_require_deepseek_key_in_production() -> None:
    with pytest.raises(ValidationError):
        Settings(environment=AppEnvironment.PRODUCTION, _env_file=None)


def test_settings_load_local_file_but_environment_wins(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.chdir(tmp_path)
    monkeypatch.delenv("GUOJING_DEEPSEEK_API_KEY", raising=False)
    monkeypatch.setenv("GUOJING_AGENT_MAX_CONCURRENCY", "3")
    (tmp_path / ".env.local").write_text(
        "GUOJING_DEEPSEEK_API_KEY=sk-from-local-file\nGUOJING_AGENT_MAX_CONCURRENCY=2\n",
        encoding="utf-8",
    )

    settings = Settings()

    assert settings.deepseek_api_key is not None
    assert settings.deepseek_api_key.get_secret_value() == "sk-from-local-file"
    assert settings.agent_max_concurrency == 3


def test_legacy_ttl_is_capped_and_deployed_capacity_cannot_exceed_two() -> None:
    assert Settings(_env_file=None, agent_session_ttl_hours=24).agent_session_ttl_hours == 1
    with pytest.raises(ValidationError, match="two devices"):
        Settings(_env_file=None, environment="production", device_maximum=3)
