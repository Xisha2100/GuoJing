"""Read-only check of the same independently managed device map as the TLS gateway."""

import re
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import UUID

from sqlalchemy import delete

from guojing.infrastructure.persistence.device_repository import SqlAlchemyDeviceRepository
from guojing.infrastructure.persistence.models import DeviceRecord, InvitationRecord
from guojing.infrastructure.runtime import CLIENT_MAP


def enrolled_installations(path: Path) -> set[UUID]:
    installations: set[UUID] = set()
    serials: set[str] = set()
    data = path.read_bytes()
    if len(data) > 158 or (data and not data.endswith(b"\n")):
        raise ValueError("malformed client certificate map")
    for line in data.decode("ascii").split("\n")[:-1]:
        entry = re.fullmatch(r"([1-7][0-9A-F]{39}) ([0-9a-f-]{36});", line)
        if not entry:
            raise ValueError("malformed client certificate map")
        serial, value = entry.groups()
        installation = UUID(value)
        if (
            installation.version != 4
            or str(installation) != value
            or serial in serials
            or installation in installations
            or len(installations) >= 2
        ):
            raise ValueError("invalid or ambiguous client certificate map")
        installations.add(installation)
        serials.add(serial)
    return installations


def renew(
    repository: SqlAlchemyDeviceRepository, device_id: UUID, now: datetime, path: Path = CLIENT_MAP
) -> None:
    """Renew only an active, still paired device in the final fourteen days."""
    allowed = enrolled_installations(path)
    with repository.transaction() as db:
        device = db.get(DeviceRecord, str(device_id))
        if device is None or device.revoked or UUID(device.installation_id) not in allowed:
            raise ValueError("device must be active and paired")
        expires = device.expires_at.replace(tzinfo=UTC)
        if not now < expires <= now + timedelta(days=14):
            raise ValueError("renew only within 14 days before expiry")
        device.expires_at = expires + timedelta(days=90)


def revoke(repository: SqlAlchemyDeviceRepository, device_id: UUID) -> None:
    with repository.transaction() as db:
        device = db.get(DeviceRecord, str(device_id))
        if device is None:
            raise ValueError("device not found")
        device.revoked = True
        # At most two phones. Invalidate all outstanding, not-yet-bound invitations.
        db.execute(
            delete(InvitationRecord).where(
                (InvitationRecord.device_id == device.device_id)
                | InvitationRecord.device_id.is_(None)
            )
        )
