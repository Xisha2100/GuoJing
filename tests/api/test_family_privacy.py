"""Synthetic deployment exercise with a trusted ASGI socket boundary and no network."""

import base64
import secrets
import sqlite3
from hashlib import sha256
from pathlib import Path
from uuid import uuid4

import pytest
from alembic import command
from alembic.config import Config
from fastapi import FastAPI
from fastapi.testclient import TestClient
from pydantic import SecretStr
from starlette.types import Receive, Scope, Send
from tests.api.test_agent import FakeAgent, _png_base64, _wait_for_terminal

from guojing.core.config import AppEnvironment, GuidanceEngine, Settings
from guojing.infrastructure.runtime import API_SOCKET
from guojing.main import create_app

ACTIVATE = "/api/v1/devices/activate"
SESSIONS = "/api/v1/agent/sessions"
IDENTITY = "X-Guojing-Installation"


@pytest.fixture
def deployed(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Settings:
    url = f"sqlite:///{tmp_path / 'family.db'}"
    monkeypatch.setenv("GUOJING_DATABASE_URL", url)
    command.upgrade(Config("alembic.ini"), "head")
    return Settings(
        environment=AppEnvironment.PRODUCTION,
        guidance_engine=GuidanceEngine.BOUNDED,
        deepseek_api_key=SecretStr("offline"),
        minimum_free_disk_bytes=0,
        database_url=url,
    )


def socket_client(app: FastAPI) -> TestClient:
    async def gateway(scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] == "http":
            scope["server"] = (str(API_SOCKET), None)
            scope["client"] = None
        await app(scope, receive, send)

    return TestClient(gateway)


def test_gateway_boundary_required_even_for_activation(deployed: Settings) -> None:
    app = create_app(deployed, visual_agent=FakeAgent())
    installation = str(uuid4())
    headers = {IDENTITY: installation}
    with TestClient(app) as tcp:
        for path in (ACTIVATE, SESSIONS, "/internal/status"):
            assert tcp.post(path, headers=headers, content=b"invalid").status_code == 403
    with socket_client(app) as client:
        assert client.get("/internal/status").status_code == 200
        for bad in ([], [(IDENTITY, "invalid")], [(IDENTITY, installation)] * 2):
            for path in (ACTIVATE, SESSIONS):
                denied = client.post(path, headers=bad, content=b"invalid")
                assert denied.status_code == 403
                assert denied.headers["X-Guojing-Error"] == "installation_denied"
        body = {
            "schema_version": "1.0",
            "invitation_code": app.state.device_access.invite("A"),
            "installation_id": installation,
            "device_secret": secrets.token_urlsafe(32),
        }
        denied = client.post(ACTIVATE, headers={IDENTITY: str(uuid4())}, json=body)
        assert denied.status_code == 403
        assert client.post(ACTIVATE, headers=headers, json=body).status_code == 200


def test_family_content_is_volatile_and_db_edits_cannot_rebind_session(
    deployed: Settings, tmp_path: Path
) -> None:
    app = create_app(deployed, visual_agent=FakeAgent())
    secret = secrets.token_urlsafe(32)
    goal = "找到紫色的示例菜单"
    target = "com.synthetic.volatile"
    screenshot = _png_base64(8, 12)
    turn = str(uuid4())
    db_file = tmp_path / "family.db"

    def inspect_files() -> None:
        for path in tmp_path.glob("family.db*"):
            data = path.read_bytes()
            for marker in (
                goal,
                target,
                FakeAgent.decision.instruction,
                secret,
                token,
                turn,
                screenshot,
                sha256(base64.b64decode(screenshot)).hexdigest(),
            ):
                assert marker and marker.encode() not in data
            assert base64.b64decode(screenshot) not in data

    with socket_client(app) as client:
        access = app.state.device_access
        device = access.activate(access.invite("A"), uuid4(), secret)
        installation = str(device.installation_id)
        credentials = {
            "Authorization": f"Bearer {device.device_id}.{secret}",
            IDENTITY: installation,
        }
        session = client.post(
            SESSIONS,
            headers=credentials,
            json={
                "schema_version": "1.0",
                "client_session_id": str(uuid4()),
                "goal": goal,
                "target_package": target,
            },
        )
        assert session.status_code == 201
        token = session.json()["access_token"]
        headers = {**credentials, "X-Agent-Session-Token": token}
        path = f"{SESSIONS}/{session.json()['session_id']}"
        assert client.head(path, headers=headers).status_code == 204
        assert client.head(path, headers=credentials).status_code == 404
        missing = client.get(f"{path}/turns/{turn}", headers=headers)
        assert missing.status_code == 404
        assert missing.json()["detail"]["code"] == "turn_not_found"
        inspect_files()
        payload = {
            "schema_version": "1.0",
            "image_media_type": "image/png",
            "screen_width": 8,
            "screen_height": 12,
            "screenshot_base64": screenshot,
            "client_turn_id": turn,
        }
        accepted = client.post(f"{path}/runs", headers=headers, json=payload)
        assert accepted.status_code == 202
        run = accepted.json()["run_id"]
        assert _wait_for_terminal(client, run, headers)["status"] == "completed"
        inspect_files()
        other = str(uuid4())
        wrong = {**headers, IDENTITY: other}
        assert client.post(f"{path}/runs", headers=wrong, content=b"bad").status_code == 403
        # A compromised database can change credentials, but cannot change a live
        # session's in-memory binding to the original verified installation.
        connection = sqlite3.connect(db_file)
        try:
            for value in (other, installation):
                connection.execute("UPDATE devices SET installation_id=?", (value,))
                connection.commit()
                if value == other:
                    assert client.head(path, headers=wrong).status_code == 404
                    assert client.get(f"{path}/turns/{turn}", headers=wrong).status_code == 404
                    assert (
                        client.get(f"/api/v1/agent/runs/{run}/events", headers=wrong).status_code
                        == 404
                    )
                    assert client.delete(path, headers=wrong).status_code == 404
            assert client.head(path, headers=headers).status_code == 204
        finally:
            connection.close()
    inspect_files()
    with socket_client(create_app(deployed, visual_agent=FakeAgent())) as restarted:
        assert restarted.head(path, headers=headers).status_code == 404
        lost = restarted.get(f"{path}/turns/{turn}", headers=headers)
        assert lost.status_code == 404
        assert lost.json()["detail"]["code"] == "session_not_found"
        assert restarted.get(f"/api/v1/agent/runs/{run}", headers=headers).status_code == 404
        assert (
            restarted.post(
                SESSIONS,
                headers=credentials,
                json={
                    "schema_version": "1.0",
                    "client_session_id": str(uuid4()),
                    "goal": goal,
                    "target_package": target,
                },
            ).status_code
            == 201
        )
    inspect_files()


def test_unexpected_production_error_exposes_only_fixed_code(
    deployed: Settings, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    app = create_app(deployed, visual_agent=FakeAgent())
    marker = "private-data-from-adapter"

    def broken_auth(_value: str) -> None:
        raise RuntimeError(marker)

    with socket_client(app) as client:
        monkeypatch.setattr(app.state.device_access, "authenticate", broken_auth)
        denied = client.post(SESSIONS, headers={IDENTITY: str(uuid4())}, content=b"test")
        assert denied.status_code == 503
        assert denied.json()["detail"]["code"] == "service_unavailable"
        assert marker not in denied.text and marker not in caplog.text
        assert "family_request_failed" in caplog.text


@pytest.mark.parametrize("kind", ["JPEG", "PNG"])
def test_image_reader_is_limited_to_the_declared_format(kind: str) -> None:
    import io
    from unittest.mock import patch

    from fastapi import HTTPException
    from PIL import Image

    from guojing.api.agent import RunCreateRequest, _decode_and_validate_image

    buffer = io.BytesIO()
    Image.new("RGB", (8, 12)).save(buffer, format=kind)
    request = RunCreateRequest.model_validate(
        {
            "schema_version": "1.0",
            "client_turn_id": str(uuid4()),
            "image_media_type": f"image/{kind.lower()}",
            "screen_width": 8,
            "screen_height": 12,
            "screenshot_base64": base64.b64encode(buffer.getvalue()).decode("ascii"),
        }
    )
    with patch.object(Image, "open", wraps=Image.open) as opened:
        assert _decode_and_validate_image(request) == buffer.getvalue()
        assert opened.call_args.kwargs["formats"] == (kind,)
    other_type = "image/png" if kind == "JPEG" else "image/jpeg"
    with pytest.raises(HTTPException) as denied:
        _decode_and_validate_image(request.model_copy(update={"image_media_type": other_type}))
    assert denied.value.status_code == 422
