"""A disconnected upload must release quota until the queue takes ownership."""

import asyncio
import secrets
import threading
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from fastapi import Request
from sqlalchemy import select
from tests.api.test_agent import FakeAgent, _png_base64

from guojing.api.agent import RunCreateRequest, create_run
from guojing.application.agent.coordinator import AgentRunCoordinator
from guojing.application.agent.service import AgentService
from guojing.application.device_access import DeviceAccessService
from guojing.core.config import AppEnvironment, GuidanceEngine, Settings
from guojing.domain.agent_guidance import AgentRunStatus
from guojing.infrastructure.persistence.database import Database
from guojing.infrastructure.persistence.models import Base, DailyUsageRecord, RunReservationRecord
from guojing.main import create_app


@pytest.mark.asyncio
@pytest.mark.parametrize("phase", ["reserve", "submit"])
async def test_cancel_before_queue_handoff_cancels_turn_and_refunds_quota(
    phase: str, monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    settings = Settings(
        _env_file=None,
        environment=AppEnvironment.TEST,
        database_url=f"sqlite:///{tmp_path / 'admission.db'}",
        guidance_engine=GuidanceEngine.BOUNDED,
    )
    database = Database(settings.database_url)
    Base.metadata.create_all(database.engine)
    app = create_app(settings, visual_agent=FakeAgent())
    service: AgentService = app.state.agent_service
    access: DeviceAccessService = app.state.device_access
    coordinator: AgentRunCoordinator = app.state.agent_coordinator
    entered = asyncio.Event()
    release = threading.Event()
    loop = asyncio.get_running_loop()
    reserve = access.reserve

    def wait_after_commit(run_id: UUID, device_id: UUID) -> None:
        reserve(run_id, device_id)
        loop.call_soon_threadsafe(entered.set)
        assert release.wait(timeout=5)

    async def wait_before_enqueue(**kwargs: object) -> None:
        entered.set()
        await asyncio.Event().wait()

    if phase == "reserve":
        monkeypatch.setattr(access, "reserve", wait_after_commit)
    else:
        monkeypatch.setattr(coordinator, "submit", wait_before_enqueue)

    try:
        async with app.router.lifespan_context(app):
            device = access.activate(access.invite("A"), uuid4(), secrets.token_urlsafe(32))
            session, token = service.create_session(
                client_session_id=uuid4(),
                goal="打开设置",
                target_package="test.target",
                device_id=device.device_id,
                installation_id=device.installation_id,
            )
            payload = RunCreateRequest(
                schema_version="1.0",
                client_turn_id=uuid4(),
                image_media_type="image/png",
                screen_width=8,
                screen_height=12,
                screenshot_base64=_png_base64(8, 12),
            )
            request = Request({"type": "http", "app": app, "state": {"device": device}})
            task = asyncio.create_task(create_run(session.session_id, payload, request, token))
            await asyncio.wait_for(entered.wait(), 2)
            with database.new_session() as db:
                reservation = db.scalars(select(RunReservationRecord)).one()
                assert reservation.status == "reserved"
                run_id = UUID(reservation.run_id)
            task.cancel()
            release.set()
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(task, 2)
            assert coordinator.queue_depth == coordinator.active_count == 0
            run = service.get_run_by_turn(session.session_id, payload.client_turn_id)
            assert run and run.run_id == run_id
            assert run.status is AgentRunStatus.CANCELLED and run.result is None
            with database.new_session() as db:
                assert db.get(RunReservationRecord, str(run_id)) is None
                assert list(db.scalars(select(DailyUsageRecord.count))) == [0, 0]
    finally:
        release.set()
        database.dispose()
