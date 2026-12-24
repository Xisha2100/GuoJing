import secrets
import sys
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import uuid4

import pytest
from sqlalchemy import select
from tests.infrastructure.persistence.test_device_repository import setup

from guojing.application.device_access import DeviceAccessService
from guojing.domain.device_access import AccessDenied
from guojing.infrastructure.persistence.models import DeviceRecord, InvitationRecord
from guojing.operations.cli import main
from guojing.operations.enrollment import renew, revoke


def test_renewal_requires_current_pairing_and_revocation_is_final(tmp_path: Path) -> None:
    db, repo, _ = setup(tmp_path)
    now = datetime(2026, 12, 19, tzinfo=UTC)
    access = DeviceAccessService(repo, clock=lambda: now)
    phone = uuid4()
    secret = secrets.token_urlsafe(32)
    identity = access.activate(access.invite("A"), phone, secret)
    device = identity.device_id
    mapping = tmp_path / "clients.map"
    row = f"{'1' * 40} {phone};\n"
    try:
        mapping.write_text(row)
        with pytest.raises(ValueError, match="14 days"):
            renew(repo, device, now, mapping)
        now += timedelta(days=78)
        mapping.write_text("")
        with pytest.raises(ValueError, match="active and paired"):
            renew(repo, device, now, mapping)
        mapping.write_text(row * 2)
        with pytest.raises(ValueError, match="ambiguous"):
            renew(repo, device, now, mapping)
        mapping.write_text(row)
        with pytest.raises(ValueError, match="14 days"):
            renew(repo, device, identity.expires_at, mapping)
        renew(repo, device, now, mapping)
        with db.new_session() as session:
            renewed = session.get(DeviceRecord, str(device))
            assert renewed and renewed.expires_at.replace(
                tzinfo=UTC
            ) == identity.expires_at + timedelta(days=90)
        access.invite("B")
        revoke(repo, device)
        with db.new_session() as session:
            assert session.scalar(select(InvitationRecord)) is None
        with pytest.raises(AccessDenied, match="device_revoked"):
            access.authenticate(f"Bearer {device}.{secret}")
        with pytest.raises(ValueError, match="active and paired"):
            renew(repo, device, now + timedelta(days=90), mapping)
    finally:
        db.dispose()


@pytest.mark.parametrize("operation", ["backup", "prune-backups", "export", "restore"])
def test_no_production_export_or_restore(
    operation: str, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    target = tmp_path / "snapshot.json"
    monkeypatch.setenv("GUOJING_ENVIRONMENT", "production")
    monkeypatch.setenv("GUOJING_GUIDANCE_ENGINE", "bounded")
    monkeypatch.setenv("GUOJING_DEEPSEEK_API_KEY", "offline")
    monkeypatch.setenv("GUOJING_DATABASE_URL", f"sqlite:///{tmp_path}/unused.db")
    args = {"export": [str(target)], "restore": ["--file", str(target)]}.get(operation, [])
    monkeypatch.setattr(sys, "argv", ["guojing-admin", operation, *args])
    with pytest.raises(ValueError, match="disables authorization"):
        main()
    assert not target.exists()
    assert not (tmp_path / "unused.db").exists()
