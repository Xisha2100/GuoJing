import asyncio
from collections.abc import Sequence
from pathlib import Path
from typing import cast
from uuid import UUID, uuid4

import pytest

from guojing.application.agent.coordinator import AgentQueueFull, AgentRunCoordinator
from guojing.application.agent.ports import SandboxHandle
from guojing.application.agent.service import AgentService
from guojing.domain.agent_guidance import (
    AgentRun,
    AgentRunStatus,
    AgentSession,
    AgentSessionStatus,
    GuidanceDecision,
    GuidanceStatus,
    GuidanceStep,
)
from guojing.domain.guidance_policy import safety_stop
from guojing.infrastructure.persistence.agent_repository import SqlAlchemyAgentRepository
from guojing.infrastructure.persistence.database import Database
from guojing.infrastructure.persistence.memory_agent_repository import MemoryAgentRepository
from guojing.infrastructure.persistence.models import Base, LegacyBase


class FakeSandbox:
    id = "sandbox-id"

    def delete(self, _path: str) -> None:
        return None


class FakeRegistry:
    def __init__(self) -> None:
        self.backend = cast(SandboxHandle, FakeSandbox())

    async def acquire(self, _session_id: UUID) -> SandboxHandle:
        return self.backend

    async def destroy(self, _session_id: UUID) -> None:
        return None

    async def cleanup_idle(self) -> None:
        return None

    async def close(self) -> None:
        return None


class UnavailableRegistry(FakeRegistry):
    async def acquire(self, _session_id: UUID) -> SandboxHandle:
        raise RuntimeError("docker details must not escape")


class BlockingAgent:
    def __init__(self, decision: GuidanceDecision | None = None) -> None:
        self.decision = decision
        self.started = asyncio.Event()
        self.release = asyncio.Event()
        self.calls = 0
        self.history_lengths: list[int] = []

    async def analyze(
        self,
        *,
        session: AgentSession,
        history: Sequence[GuidanceStep],
        screenshot: bytes,
        image_media_type: str,
        sandbox: SandboxHandle | None,
    ) -> GuidanceDecision:
        del session, image_media_type, sandbox
        assert screenshot == b"private-screen"
        self.calls += 1
        self.history_lengths.append(len(history))
        self.started.set()
        await self.release.wait()
        return self.decision or GuidanceDecision(
            status=GuidanceStatus.CANNOT_DETERMINE,
            instruction="请重试",
            target=None,
            confidence=0.4,
        )


@pytest.mark.asyncio
async def test_queue_is_bounded_while_worker_is_busy(tmp_path: Path) -> None:
    database = Database(f"sqlite:///{tmp_path / 'queue.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _token = service.create_session(
        client_session_id=uuid4(),
        goal="打开设置",
        target_package="com.android.settings",
    )
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(
        service,
        agent,
        FakeRegistry(),
        maximum_concurrency=1,
        queue_capacity=1,
    )
    await coordinator.start()
    try:
        first = _new_run(service, session)
        second = _new_run(service, session)
        overflow = _new_run(service, session)
        await coordinator.submit(run=first, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), timeout=1)
        await coordinator.submit(run=second, session=session, screenshot=b"private-screen")

        with pytest.raises(AgentQueueFull):
            await coordinator.submit(
                run=overflow,
                session=session,
                screenshot=b"private-screen",
            )
        agent.release.set()
        await asyncio.wait_for(coordinator._queue.join(), timeout=1)
    finally:
        agent.release.set()
        await coordinator.stop()
        database.dispose()


def _new_run(service: AgentService, session: AgentSession) -> AgentRun:
    run, created = service.create_or_get_run(
        session=session,
        client_turn_id=uuid4(),
        image_sha256="a" * 64,
        image_media_type="image/png",
        screen_width=100,
        screen_height=200,
        model_name="fake-model",
    )
    assert created is True
    return run


@pytest.mark.asyncio
async def test_safety_stop_is_final_without_saving_a_step_or_triggering_service_alerts(
    tmp_path: Path,
) -> None:
    database = Database(f"sqlite:///{tmp_path / 'safety-stop.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, token = service.create_session(
        client_session_id=uuid4(), goal="打开设置", target_package="com.android.settings"
    )
    agent = BlockingAgent(safety_stop())
    coordinator = AgentRunCoordinator(service, agent, FakeRegistry(), maximum_concurrency=2)
    await coordinator.start()
    try:
        coordinator.consecutive_failures = 2
        run = _new_run(service, session)
        await coordinator.submit(run=run, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        # One worker waits on the session lock, and one more turn is still in the queue.
        waiting = _new_run(service, session)
        queued = _new_run(service, session)
        await coordinator.submit(run=waiting, session=session, screenshot=b"private-screen")
        async with asyncio.timeout(1):
            while coordinator.active_count != 2:
                await asyncio.sleep(0)
        await coordinator.submit(run=queued, session=session, screenshot=b"private-screen")
        image = coordinator._queue.items[0].screenshot
        stream = coordinator.events(queued.run_id)
        assert (await anext(stream)).status is AgentRunStatus.QUEUED
        terminal = asyncio.create_task(anext(stream))
        await asyncio.sleep(0)
        agent.release.set()
        snapshots = [snapshot async for snapshot in coordinator.events(run.run_id)]
        await asyncio.wait_for(coordinator._queue.join(), timeout=2)
        assert (await asyncio.wait_for(terminal, 1)).status is AgentRunStatus.CANCELLED
        await stream.aclose()
        assert image == bytearray()
        assert coordinator.queue_depth == 0
        for sibling in (waiting, queued):
            cancelled = service.get_run(sibling.run_id)
            assert cancelled and cancelled.status is AgentRunStatus.CANCELLED
            assert cancelled.error_code == "cancelled" and not cancelled.retryable
            assert cancelled.started_at is None
        current, stopped = service.get_authorized_run(run.run_id, token)
        assert stopped == snapshots[-1]
        assert stopped.status is AgentRunStatus.FAILED
        assert stopped.error_code == "safety_stop"
        assert stopped.retryable is False
        assert stopped.result is None
        assert service.retry_run(stopped) == stopped
        assert current.status is AgentSessionStatus.CLOSED
        assert current.current_step == 0
        assert not service.get_history(session.session_id)
        assert agent.calls == 1
        assert coordinator.failed_count == 1
        assert coordinator.consecutive_failures == 0
        assert coordinator.ready
    finally:
        agent.release.set()
        await coordinator.stop()
        database.dispose()


@pytest.mark.asyncio
async def test_docker_failure_becomes_sanitized_retryable_run(tmp_path: Path) -> None:
    database = Database(f"sqlite:///{tmp_path / 'docker-failure.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _token = service.create_session(
        client_session_id=uuid4(),
        goal="打开设置",
        target_package="com.android.settings",
    )
    coordinator = AgentRunCoordinator(
        service,
        BlockingAgent(),
        UnavailableRegistry(),
        maximum_concurrency=1,
        queue_capacity=1,
    )
    await coordinator.start()
    try:
        run = _new_run(service, session)
        await coordinator.submit(run=run, session=session, screenshot=b"private-screen")
        snapshots = [snapshot async for snapshot in coordinator.events(run.run_id)]
    finally:
        await coordinator.stop()
        database.dispose()

    failed = snapshots[-1]
    assert failed.status.value == "failed"
    assert failed.error_code == "agent_unavailable"
    assert failed.retryable is True
    assert "docker details" not in repr(failed)


@pytest.mark.asyncio
async def test_closing_one_event_stream_keeps_other_stream_live(tmp_path: Path) -> None:
    database = Database(f"sqlite:///{tmp_path / 'event-listeners.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _ = service.create_session(
        client_session_id=uuid4(), goal="设置", target_package="com.test.app"
    )
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(service, agent, FakeRegistry(), maximum_concurrency=1)
    await coordinator.start()
    first_stream = None
    second_stream = None
    try:
        run = _new_run(service, session)
        await coordinator.submit(run=run, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        first_stream = coordinator.events(run.run_id)
        second_stream = coordinator.events(run.run_id)
        assert (await anext(first_stream)).status.value == "running"
        assert (await anext(second_stream)).status.value == "running"
        await first_stream.aclose()

        next_update = asyncio.create_task(anext(second_stream))
        await asyncio.sleep(0)
        agent.release.set()
        completed = await asyncio.wait_for(next_update, 1)
        assert completed.status.value == "completed"
    finally:
        agent.release.set()
        if first_stream is not None:
            await first_stream.aclose()
        if second_stream is not None:
            await second_stream.aclose()
        await coordinator.stop()
        database.dispose()


@pytest.mark.asyncio
async def test_runs_share_no_sandbox_state_concurrently_within_session(
    tmp_path: Path,
) -> None:
    database = Database(f"sqlite:///{tmp_path / 'serialized.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _token = service.create_session(
        client_session_id=uuid4(),
        goal="打开设置",
        target_package="com.android.settings",
    )
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(
        service,
        agent,
        FakeRegistry(),
        maximum_concurrency=2,
        queue_capacity=2,
    )
    await coordinator.start()
    try:
        first = _new_run(service, session)
        second = _new_run(service, session)
        await coordinator.submit(run=first, session=session, screenshot=b"private-screen")
        await coordinator.submit(run=second, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), timeout=1)
        await asyncio.sleep(0.02)
        assert agent.calls == 1
        agent.release.set()
        await asyncio.wait_for(coordinator._queue.join(), timeout=1)
    finally:
        agent.release.set()
        await coordinator.stop()
        database.dispose()

    assert agent.calls == 2
    assert agent.history_lengths == [0, 1]


@pytest.mark.asyncio
@pytest.mark.parametrize("use_sandbox", [True, False])
async def test_cancelled_run_does_not_kill_worker(tmp_path: Path, use_sandbox: bool) -> None:
    database = Database(f"sqlite:///{tmp_path / 'cancel-worker.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _ = service.create_session(
        client_session_id=uuid4(), goal="设置", target_package="com.test.app"
    )
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(
        service, agent, FakeRegistry() if use_sandbox else None, maximum_concurrency=1
    )
    await coordinator.start()
    try:
        first = _new_run(service, session)
        await coordinator.submit(run=first, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        await coordinator.cancel(first)
        await asyncio.wait_for(coordinator._queue.join(), 1)
        assert coordinator.ready
        agent.release.set()
        second = _new_run(service, session)
        await coordinator.submit(run=second, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(coordinator._queue.join(), 1)
        assert service.get_run(second.run_id).status.value == "completed"  # type: ignore[union-attr]
        assert agent.calls == 2
    finally:
        await coordinator.stop()
        database.dispose()


@pytest.mark.asyncio
@pytest.mark.parametrize("use_sandbox", [True, False])
async def test_queue_timeout_erases_image_and_frees_capacity_before_worker_finishes(
    tmp_path: Path,
    use_sandbox: bool,
) -> None:
    database = Database(f"sqlite:///{tmp_path / 'expire.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _ = service.create_session(
        client_session_id=uuid4(), goal="设置", target_package="com.test.app"
    )
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(
        service,
        agent,
        FakeRegistry() if use_sandbox else None,
        maximum_concurrency=1,
        queue_capacity=1,
        queue_timeout_seconds=0.03,
    )
    await coordinator.start()
    try:
        first = _new_run(service, session)
        second = _new_run(service, session)
        await coordinator.submit(run=first, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        await coordinator.submit(run=second, session=session, screenshot=b"private-screen")
        image = coordinator._queue.items[0].screenshot
        await asyncio.sleep(0.08)
        assert image == bytearray()
        assert coordinator.queue_depth == 0
        assert service.get_run(second.run_id).error_code == "queue_timeout"  # type: ignore[union-attr]
    finally:
        await coordinator.stop()
        database.dispose()


@pytest.mark.asyncio
async def test_failed_cleanup_stops_admission(tmp_path: Path) -> None:
    class BrokenCleanup(FakeRegistry):
        async def destroy(self, _session_id: UUID) -> None:
            raise RuntimeError("cleanup failed")

    database = Database(f"sqlite:///{tmp_path / 'cleanup.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _ = service.create_session(
        client_session_id=uuid4(), goal="设置", target_package="com.test.app"
    )
    agent = BlockingAgent()
    agent.release.set()
    coordinator = AgentRunCoordinator(service, agent, BrokenCleanup())
    await coordinator.start()
    try:
        run = _new_run(service, session)
        await coordinator.submit(run=run, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(coordinator._queue.join(), 1)
        assert not coordinator.ready
        with pytest.raises(AgentQueueFull):
            await coordinator.submit(
                run=_new_run(service, session), session=session, screenshot=b"private-screen"
            )
    finally:
        await coordinator.stop()
        database.dispose()


@pytest.mark.asyncio
async def test_revoked_device_cancels_running_task_and_worker_survives(tmp_path: Path) -> None:
    import secrets

    from guojing.application.device_access import DeviceAccessService
    from guojing.infrastructure.persistence.device_repository import SqlAlchemyDeviceRepository
    from guojing.infrastructure.persistence.models import DeviceRecord

    database = Database(f"sqlite:///{tmp_path / 'revoke-active.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    repository = SqlAlchemyDeviceRepository(database)
    access = DeviceAccessService(repository)
    device = access.activate(access.invite("A"), uuid4(), secrets.token_urlsafe(32))
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _ = service.create_session(
        client_session_id=uuid4(),
        goal="设置",
        target_package="synthetic.app",
        device_id=device.device_id,
    )
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(
        service, agent, FakeRegistry(), maximum_concurrency=1, access=access
    )
    await coordinator.start()
    try:
        run = _new_run(service, session)
        access.reserve(run.run_id, device.device_id)
        await coordinator.submit(run=run, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        with repository.transaction() as db:
            saved = db.get(DeviceRecord, str(device.device_id))
            assert saved
            saved.revoked = True
        await asyncio.wait_for(coordinator._queue.join(), 3)
        final = service.get_run(run.run_id)
        assert final and final.status.value == "cancelled"
        assert coordinator.ready
    finally:
        agent.release.set()
        await coordinator.stop()
        database.dispose()


@pytest.mark.asyncio
async def test_result_arrives_before_cleanup_but_closing_waits_for_cleanup(tmp_path: Path) -> None:
    cleaning = asyncio.Event()
    release = asyncio.Event()

    class SlowRegistry(FakeRegistry):
        async def destroy(self, _session_id: UUID) -> None:
            cleaning.set()
            await release.wait()

    database = Database(f"sqlite:///{tmp_path / 'delivery.db'}")
    Base.metadata.create_all(database.engine)
    LegacyBase.metadata.create_all(database.engine)
    service = AgentService(SqlAlchemyAgentRepository(database))
    session, _ = service.create_session(
        client_session_id=uuid4(), goal="设置", target_package="test.app"
    )
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(service, agent, SlowRegistry(), maximum_concurrency=1)
    await coordinator.start()
    try:
        run = _new_run(service, session)
        await coordinator.submit(run=run, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        stream = coordinator.events(run.run_id)
        assert (await anext(stream)).status.value == "running"
        terminal = asyncio.create_task(anext(stream))
        await asyncio.sleep(0)
        agent.release.set()
        await asyncio.wait_for(cleaning.wait(), 1)
        assert (await asyncio.wait_for(terminal, 1)).status.value == "completed"
        await stream.aclose()
        close = asyncio.create_task(coordinator.destroy_session(session.session_id))
        await asyncio.sleep(0)
        assert not close.done()
        assert coordinator.active_count == 1
        release.set()
        await asyncio.wait_for(close, 1)
        await asyncio.wait_for(coordinator._queue.join(), 1)
        assert coordinator.ready
        assert not coordinator._settled
    finally:
        agent.release.set()
        release.set()
        await coordinator.stop()
        database.dispose()


@pytest.mark.asyncio
@pytest.mark.parametrize("reason", ["expired", "closed", "stopped"])
async def test_volatile_session_end_erases_queued_work_and_invalidates_recovery(
    reason: str,
) -> None:
    from datetime import UTC, datetime, timedelta

    from guojing.application.agent.service import AgentSessionNotFound

    now = datetime(2026, 12, 19, tzinfo=UTC)
    service = AgentService(MemoryAgentRepository(clock=lambda: now))
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(service, agent, maximum_concurrency=1)
    await coordinator.start()
    try:
        session, token = service.create_session(
            client_session_id=uuid4(), goal="打开设置", target_package="test.target"
        )
        running = _new_run(service, session)
        await coordinator.submit(run=running, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        waiting = _new_run(service, session)
        await coordinator.submit(run=waiting, session=session, screenshot=b"private-screen")
        buffer = coordinator._queue.items[0].screenshot
        stream = coordinator.events(running.run_id)
        assert (await anext(stream)).status is AgentRunStatus.RUNNING
        reading = asyncio.create_task(anext(stream, None))
        await asyncio.sleep(0)
        if reason == "expired":
            now += timedelta(minutes=15)
            # Reading may erase expired metadata before the coordinator notices.
            assert service.get_run(running.run_id) is None
            await coordinator._check_inflight()
        elif reason == "closed":
            service.close_session(session)
            await coordinator.destroy_session(session.session_id)
        else:
            await coordinator.stop()
            await coordinator.start()
        await asyncio.wait_for(coordinator._queue.join(), 1)
        assert await asyncio.wait_for(reading, 1) is None
        await stream.aclose()
        assert buffer == bytearray()
        assert service.get_run(running.run_id) is None
        assert service.get_run(waiting.run_id) is None
        assert not coordinator._session_locks
        assert coordinator.ready
        assert agent.calls == 1
        with pytest.raises(AgentSessionNotFound):
            service.require_session(session.session_id, token)
    finally:
        agent.release.set()
        await coordinator.stop()


@pytest.mark.asyncio
@pytest.mark.parametrize("stop", [False, True])
async def test_volatile_final_result_survives_sse_but_sibling_and_history_do_not(
    stop: bool,
) -> None:
    service = AgentService(MemoryAgentRepository())
    decision = (
        safety_stop() if stop else GuidanceDecision(GuidanceStatus.COMPLETED, "已完成", None, 1)
    )
    agent = BlockingAgent(decision)
    coordinator = AgentRunCoordinator(service, agent, maximum_concurrency=1)
    await coordinator.start()
    try:
        session, token = service.create_session(
            client_session_id=uuid4(), goal="打开设置", target_package="test.target"
        )
        final = _new_run(service, session)
        await coordinator.submit(run=final, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        waiting = _new_run(service, session)
        await coordinator.submit(run=waiting, session=session, screenshot=b"private-screen")
        buffer = coordinator._queue.items[0].screenshot
        stream = coordinator.events(final.run_id)
        assert (await anext(stream)).status is AgentRunStatus.RUNNING
        agent.release.set()
        await asyncio.wait_for(coordinator._queue.join(), 1)
        terminal = await asyncio.wait_for(anext(stream), 1)
        assert terminal == service.get_authorized_run(final.run_id, token)[1]
        assert terminal.error_code == ("safety_stop" if stop else None)
        assert terminal.result == (None if stop else decision)
        assert await anext(stream, None) is None
        assert buffer == bytearray() and agent.calls == 1
        assert service.get_run(waiting.run_id) is None
        assert not service.get_history(session.session_id)
        assert coordinator.ready
    finally:
        agent.release.set()
        await coordinator.stop()


@pytest.mark.asyncio
async def test_installation_reassignment_cancels_work_and_releases_reservation(
    tmp_path: Path,
) -> None:
    import secrets

    from guojing.application.device_access import DeviceAccessService
    from guojing.infrastructure.persistence.device_repository import SqlAlchemyDeviceRepository
    from guojing.infrastructure.persistence.models import DeviceRecord, RunReservationRecord

    database = Database(f"sqlite:///{tmp_path / 'only-access.db'}")
    Base.metadata.create_all(database.engine)
    repository = SqlAlchemyDeviceRepository(database)
    access = DeviceAccessService(repository)
    device = access.activate(access.invite("A"), uuid4(), secrets.token_urlsafe(32))
    service = AgentService(MemoryAgentRepository())
    agent = BlockingAgent()
    coordinator = AgentRunCoordinator(service, agent, maximum_concurrency=1, access=access)
    await coordinator.start()
    try:
        session, _ = service.create_session(
            client_session_id=uuid4(),
            goal="打开设置",
            target_package="synthetic.app",
            device_id=device.device_id,
            installation_id=device.installation_id,
        )
        run = _new_run(service, session)
        access.reserve(run.run_id, device.device_id)
        await coordinator.submit(run=run, session=session, screenshot=b"private-screen")
        await asyncio.wait_for(agent.started.wait(), 1)
        with repository.transaction() as db:
            saved = db.get(DeviceRecord, str(device.device_id))
            assert saved
            saved.installation_id = str(uuid4())
        await coordinator._check_inflight()
        await asyncio.wait_for(coordinator._queue.join(), 1)
        final = service.get_run(run.run_id)
        assert final and final.status is AgentRunStatus.CANCELLED
        with database.new_session() as db:
            assert db.get(RunReservationRecord, str(run.run_id)) is None
        assert coordinator.ready
    finally:
        agent.release.set()
        await coordinator.stop()
        database.dispose()
