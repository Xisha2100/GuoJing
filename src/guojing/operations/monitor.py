"""Small-host alarms with numeric payloads and a 15-minute repeat interval."""

import json
import os
import shutil
from datetime import UTC, datetime, timedelta
from pathlib import Path

import httpx
from sqlalchemy import select

from guojing.infrastructure.persistence.database import Database
from guojing.infrastructure.persistence.device_repository import SqlAlchemyDeviceRepository
from guojing.infrastructure.persistence.models import DeviceRecord, OperationsRecord
from guojing.infrastructure.runtime import API_SOCKET, ProcessLease


def monitor(database: Database, *, deployed: bool = False) -> None:
    issues: list[str] = []
    accepting: bool | None = None
    try:
        transport = httpx.HTTPTransport(uds=str(API_SOCKET)) if deployed else None
        with httpx.Client(timeout=8, trust_env=False, transport=transport) as client:
            host = "http://localhost" if deployed else "http://127.0.0.1:8000"
            response = client.get(f"{host}/internal/status")
            response.raise_for_status()
            metrics = response.json()
        accepting = metrics["accepting"]
        if not metrics["dependencies_ready"]:
            issues.append("service_unavailable")
        if metrics["consecutive_failures"] >= 3:
            issues.append("consecutive_analysis_failures")
        print(json.dumps({"metrics": metrics}))
    except Exception:
        issues.append("service_unavailable")
    disk = shutil.disk_usage(ProcessLease(str(database.engine.url)).directory)
    if disk.used / disk.total >= 0.8:
        issues.append("disk_above_80_percent")
    memory = {
        line.split(":")[0]: int(line.split()[1])
        for line in Path("/proc/meminfo").read_text().splitlines()
    }
    if 1 - memory["MemAvailable"] / memory["MemTotal"] >= 0.8:
        issues.append("memory_above_80_percent")
    now = datetime.now(UTC)
    with SqlAlchemyDeviceRepository(database).transaction() as db:
        paused = db.get(OperationsRecord, "pause_observed_at")
        if accepting is True:
            if paused is not None:
                db.delete(paused)
        elif accepting is False and paused is None:
            db.add(OperationsRecord(key="pause_observed_at", value=now.isoformat()))
        elif (
            accepting is False
            and paused is not None
            and now - datetime.fromisoformat(paused.value) >= timedelta(minutes=10)
        ):
            issues.append("admission_paused_too_long")
        if db.scalar(
            select(DeviceRecord.device_id)
            .where(
                DeviceRecord.revoked.is_(False),
                DeviceRecord.expires_at > now,
                DeviceRecord.expires_at <= now + timedelta(days=14),
            )
            .limit(1)
        ):
            issues.append("device_renewal_due")
        previous = db.get(OperationsRecord, "last_alarm_at")
        previous_time = datetime.fromisoformat(previous.value) if previous else None
        previous_codes = db.get(OperationsRecord, "last_alarm_codes")
        same_codes = previous_codes is not None and previous_codes.value == ",".join(issues)
    if issues:
        print(json.dumps({"alarm": issues}))
        webhook = os.environ.get("GUOJING_ALERT_WEBHOOK")
        if webhook and (
            not same_codes or previous_time is None or now - previous_time >= timedelta(minutes=15)
        ):
            if not webhook.startswith("https://"):
                raise ValueError("alert webhook requires HTTPS")
            try:
                with httpx.Client(timeout=10, trust_env=False) as client:
                    result = client.post(webhook, json={"service": "guojing", "issues": issues})
                    result.raise_for_status()
            except (httpx.HTTPError, httpx.InvalidURL):
                raise RuntimeError("monitor alert delivery failed") from None
            with SqlAlchemyDeviceRepository(database).transaction() as db:
                db.merge(OperationsRecord(key="last_alarm_at", value=now.isoformat()))
                # Keep the bounded status field independent of message contents.
                db.merge(OperationsRecord(key="last_alarm_codes", value=",".join(issues)))
        raise RuntimeError("monitor detected an actionable condition")
