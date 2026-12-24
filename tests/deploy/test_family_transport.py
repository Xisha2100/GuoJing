"""Optional loopback exercise of Nginx, TLS, Uvicorn and the family schema together."""

import asyncio
import os
import secrets
import socket
import ssl
import subprocess
from datetime import UTC, datetime, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
from uuid import uuid4

import httpx
import pytest
import uvicorn
from alembic import command
from alembic.config import Config
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from pydantic import SecretStr

from deploy import family_ca
from guojing.api import middleware
from guojing.core.config import AppEnvironment, GuidanceEngine, Settings
from guojing.main import create_app
from guojing.operations.serve import listener
from tests.api.test_agent import FakeAgent, _png_base64

NGINX = os.getenv("GUOJING_TEST_NGINX")
PEM = serialization.Encoding.PEM


def _key(path: Path) -> ec.EllipticCurvePrivateKey:
    key = ec.generate_private_key(ec.SECP256R1())
    family_ca.write_new(
        path,
        key.private_bytes(PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()),
    )
    return key


def _certificate(path: Path) -> None:
    key = _key(path / "privkey.pem")
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "localhost")])
    now = datetime.now(UTC)
    certificate = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=1))
        .not_valid_after(now + timedelta(hours=1))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost")]), False)
        .sign(key, hashes.SHA256())
    )
    (path / "fullchain.pem").write_bytes(certificate.public_bytes(PEM))


def _render(path: Path, port: int) -> None:
    template = Path("deploy/nginx.conf.template").read_text()
    # Replace only production paths, listen addresses and the public DNS name.
    template = template.replace("API_DOMAIN", "localhost")
    for prefix in (
        "/etc/letsencrypt/live/localhost",
        "/etc/guojing",
        "/var/lib/nginx",
        "/run/guojing",
    ):
        template = template.replace(prefix, str(path))
    template = template.replace("listen 443 ssl", f"listen 127.0.0.1:{port} ssl")
    template = "\n".join(s for s in template.splitlines() if "listen [::]:" not in s)
    assert all("127.0.0.1:" in s for s in template.splitlines() if "listen " in s)
    (path / "logs").mkdir()
    (path / "nginx.conf").write_text(
        "daemon off; master_process off; events {} http {\n" + template + "\n}\n"
    )


@pytest.mark.integration
@pytest.mark.skipif(not NGINX, reason="set GUOJING_TEST_NGINX to a local Nginx executable")
@pytest.mark.asyncio
async def test_tls_to_unix_socket_and_confirmation(monkeypatch: pytest.MonkeyPatch) -> None:
    assert NGINX
    with TemporaryDirectory(dir="/tmp") as temp:
        path = Path(temp)
        path.chmod(0o700)
        if path.stat().st_gid != os.getegid():
            os.chown(path, -1, os.getegid())
        sock = path / "api.sock"
        monkeypatch.setattr(middleware, "API_SOCKET", sock)
        url = f"sqlite:///{path}/family.db"
        monkeypatch.setenv("GUOJING_DATABASE_URL", url)
        monkeypatch.setenv("GUOJING_ENVIRONMENT", "test")
        command.upgrade(Config("alembic.ini"), "head")
        settings = Settings(
            _env_file=None,
            environment=AppEnvironment.STAGING,
            database_url=url,
            deepseek_api_key=SecretStr("offline"),
            minimum_free_disk_bytes=0,
            guidance_engine=GuidanceEngine.BOUNDED,
        )
        app = create_app(settings, visual_agent=FakeAgent())
        server = uvicorn.Server(
            uvicorn.Config(
                app,
                ws="none",
                access_log=False,
                proxy_headers=False,
                log_config=None,
            )
        )
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        _render(path, port)
        _certificate(path)
        password = secrets.token_bytes(32).hex().encode()
        offline = path / "offline"
        family_ca.initialize(offline, password)
        entries: list[family_ca.Entry] = []
        contexts = [ssl.create_default_context(cafile=str(path / "fullchain.pem"))]
        ids = []
        for slot in ("A", "B"):
            installation = str(uuid4())
            ids.append(installation)
            key_file = path / f"{slot}.key"
            key = _key(key_file)
            csr = (
                x509.CertificateSigningRequestBuilder()
                .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, installation)]))
                .sign(key, hashes.SHA256())
            )
            leaf = family_ca.issue(
                offline,
                password,
                entries,
                slot,
                csr.public_bytes(PEM),
                installation,
                family_ca.fingerprint(key.public_key()),
                renew=False,
            )
            context = ssl.create_default_context(cafile=str(path / "fullchain.pem"))
            context.load_cert_chain(leaf, key_file)
            contexts.append(context)
        family_ca.revoke(offline, entries, "B")
        for name in ("client-ca.pem", "clients.map"):
            (path / name).write_bytes((offline / name).read_bytes())
        cmd = [NGINX, "-p", temp, "-c", str(path / "nginx.conf")]
        subprocess.run([*cmd, "-t"], check=True)
        with listener(sock) as bound:
            assert sock.stat().st_mode & 0o777 == 0o660
            task = asyncio.create_task(server.serve(sockets=[bound]))
            try:
                async with asyncio.timeout(8):
                    while not server.started:
                        if task.done():
                            await task
                            pytest.fail("API did not start")
                        await asyncio.sleep(0.02)
                async with httpx.AsyncClient(
                    transport=httpx.AsyncHTTPTransport(uds=str(sock)),
                    trust_env=False,
                ) as local:
                    status = await local.get("http://localhost/internal/status")
                    assert status.status_code == 200 and status.json()["dependencies_ready"]
                with subprocess.Popen(cmd) as proc:
                    try:
                        async with asyncio.timeout(5):
                            pid = path / "logs/nginx.pid"
                            while not pid.exists() or not pid.read_bytes().strip():
                                assert proc.poll() is None
                                await asyncio.sleep(0.02)
                        await _exercise(port, contexts, ids, app.state.device_access.invite("A"))
                    finally:
                        if proc.poll() is None:
                            proc.terminate()
                        proc.wait(timeout=5)
            finally:
                server.should_exit = True
                await asyncio.wait_for(task, timeout=10)


async def _exercise(port: int, contexts: list[ssl.SSLContext], ids: list[str], code: str) -> None:
    base = f"https://localhost:{port}"
    secret = secrets.token_urlsafe(32)
    body = {
        "schema_version": "1.0",
        "installation_id": ids[0],
        "invitation_code": code,
        "device_secret": secret,
    }
    activate = "/api/v1/devices/activate"
    for index in (0, 2, 1):  # no certificate, revoked certificate, current certificate
        async with httpx.AsyncClient(
            base_url=base,
            verify=contexts[index],
            trust_env=False,
            timeout=5,
        ) as client:
            # Even a supplied identity must be replaced by the independently verified one.
            result = await client.post(
                activate,
                json=body,
                headers={"X-Guojing-Installation": ids[1] if index == 1 else ids[0]},
            )
            if index != 1:
                assert result.status_code == 403
                assert result.headers["X-Guojing-Error"] == "installation_denied"
                continue
            assert result.status_code == 200
            assert (await client.get("/internal/status")).status_code == 404
            client.headers["Authorization"] = f"Bearer {result.json()['device_id']}.{secret}"
            session = await client.post(
                "/api/v1/agent/sessions",
                json={
                    "schema_version": "1.0",
                    "client_session_id": str(uuid4()),
                    "goal": "找到测试按钮",
                    "target_package": "test.synthetic",
                },
            )
            assert session.status_code == 201
            client.headers["X-Agent-Session-Token"] = session.json()["access_token"]
            url = f"/api/v1/agent/sessions/{session.json()['session_id']}"
            assert (await client.head(url)).status_code == 204
            run = await client.post(
                f"{url}/runs",
                json={
                    "schema_version": "1.0",
                    "client_turn_id": str(uuid4()),
                    "image_media_type": "image/png",
                    "screen_width": 8,
                    "screen_height": 12,
                    "screenshot_base64": _png_base64(8, 12),
                },
            )
            assert run.status_code == 202
            events = await client.get(run.json()["events_endpoint"])
            assert events.status_code == 200 and "event: completed" in events.text
            assert (await client.delete(url)).status_code == 204
            assert (await client.head(url)).status_code == 404
