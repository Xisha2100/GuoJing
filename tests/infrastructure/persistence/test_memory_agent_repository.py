"""Regression coverage for volatile session ownership, erasure and recovery."""

from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from threading import Barrier
from uuid import UUID, uuid4

import pytest

from guojing.application.agent.service import (
    AgentRunNotFound,
    AgentService,
    AgentSessionClosed,
    AgentSessionConflict,
    AgentSessionNotFound,
)
from guojing.domain.agent_guidance import (
    AgentRun,
    AgentRunStatus,
    AgentSession,
    AgentSessionStatus,
    GuidanceDecision,
    GuidanceStatus,
    NormalizedTarget,
)
from guojing.domain.device_access import AccessDenied
from guojing.domain.guidance_policy import safety_stop
from guojing.infrastructure.persistence.memory_agent_repository import MemoryAgentRepository

_NEXT = GuidanceDecision(
    GuidanceStatus.CONTINUE, "点击测试页面的搜索按钮", NormalizedTarget(0.1, 0.2, 0.3, 0.4), 0.95
)
_DONE = GuidanceDecision(GuidanceStatus.COMPLETED, "已打开", None, 0.91)


def _session(
    service: AgentService,
    device: UUID | None = None,
    installation: UUID | None = None,
    client: UUID | None = None,
) -> tuple[AgentSession, str]:
    return service.create_session(
        client_session_id=client or uuid4(),
        goal="找到测试页面的搜索框",
        target_package="test.marker.application",
        device_id=device or uuid4(),
        installation_id=installation or uuid4(),
    )


def _turn(
    service: AgentService, session: AgentSession, turn_id: UUID | None = None
) -> tuple[AgentRun, bool]:
    return service.create_or_get_run(
        session=session,
        client_turn_id=turn_id or uuid4(),
        image_sha256="a" * 64,
        image_media_type="image/png",
        screen_width=100,
        screen_height=200,
        model_name="fake-model",
    )


def test_polling_duplicates_and_rejected_admissions_do_not_extend_idle_deadline() -> None:
    now = datetime(2026, 12, 19, tzinfo=UTC)
    repository = MemoryAgentRepository()
    service = AgentService(repository, clock=lambda: now)
    session, token = _session(service)
    run, _ = _turn(service, session)
    service.accept_submission(run)
    service.complete_run(run, session, _NEXT, 1)

    now += timedelta(minutes=14, seconds=59)
    assert service.get_authorized_run(run.run_id, token)[1].result == _NEXT
    assert service.get_run_by_turn(session.session_id, run.client_turn_id)
    assert service.get_run_by_turn(session.session_id, uuid4()) is None
    assert not _turn(service, session, run.client_turn_id)[1]
    rejected, _ = _turn(service, session)
    service.fail_run(rejected, "service_busy", retryable=True)
    service.attach_sandbox(session, "sandbox")
    with pytest.raises(AgentRunNotFound):
        service.get_authorized_run(run.run_id, "wrong-token")

    now += timedelta(seconds=1)
    assert not service.session_is_active(session)
    assert service.get_run(run.run_id) is None
    assert service.get_history(session.session_id) == []
    assert repository.get_session_by_client_id(session.client_session_id) is None
    with pytest.raises(AgentSessionNotFound):
        service.require_session(session.session_id, token)
    with pytest.raises(AgentRunNotFound):
        service.get_run_by_turn(session.session_id, uuid4())
    with pytest.raises(AgentSessionClosed):
        service.accept_submission(rejected)


def test_successful_actions_renew_idle_time_but_never_extend_the_absolute_limit() -> None:
    now = datetime(2026, 12, 19, tzinfo=UTC)
    service = AgentService(
        MemoryAgentRepository(clock=lambda: now), session_ttl=timedelta(hours=24)
    )
    session, token = _session(service)
    for minute in (14, 28, 42, 56, 59):
        now = session.created_at + timedelta(minutes=minute)
        run, _ = _turn(service, session)
        service.accept_submission(run)
        service.complete_run(run, session, _NEXT if minute < 59 else _DONE, 1)
        assert service.require_session(session.session_id, token).expires_at == (
            session.created_at + timedelta(hours=1)
        )
    now += timedelta(minutes=1)
    assert service.purge_expired() == [session.session_id]
    assert service.purge_expired() == []
    with pytest.raises(AgentRunNotFound):
        service.get_authorized_run(run.run_id, token)


@pytest.mark.parametrize("decision", [_DONE, safety_stop()])
@pytest.mark.parametrize("explicit_close", [True, False])
def test_terminal_transition_discards_content_and_retains_only_the_bound_result(
    decision: GuidanceDecision, explicit_close: bool
) -> None:
    now = datetime(2026, 12, 19, tzinfo=UTC)
    repository = MemoryAgentRepository(clock=lambda: now)
    service = AgentService(repository)
    session, token = _session(service)
    first, _ = _turn(service, session)
    service.complete_run(first, session, _NEXT, 1)
    final, _ = _turn(service, session)
    sibling, _ = _turn(service, session)
    service.complete_run(final, session, decision, 2)
    service.complete_run(sibling, session, _NEXT, 1)
    service.mark_running(sibling)
    service.attach_sandbox(session, "stale-sandbox")
    assert not service.session_is_active(session)
    assert not service.get_history(session.session_id)
    for discarded in (first, sibling):
        assert service.get_run(discarded.run_id) is None
        with pytest.raises(AgentRunNotFound):
            service.get_run_by_turn(session.session_id, discarded.client_turn_id)
    with pytest.raises(AgentSessionClosed):
        _turn(service, session)
    with pytest.raises(AgentSessionClosed):
        _turn(service, session, final.client_turn_id)
    with pytest.raises(AgentRunNotFound):
        service.get_authorized_run(final.run_id, "other")
    now += timedelta(minutes=4, seconds=59)
    terminal, saved = service.get_authorized_run(final.run_id, token)
    assert terminal.device_id == session.device_id
    assert terminal.installation_id == session.installation_id
    assert token not in terminal.access_token_digest
    assert terminal.goal == terminal.target_package == ""
    assert terminal.sandbox_id is None
    assert service.get_run_by_turn(session.session_id, final.client_turn_id) == saved
    assert saved.image_sha256 == saved.image_media_type == saved.model_name == ""
    assert saved.screen_width == saved.screen_height == 0
    assert not saved.retryable
    if decision.safety_stop:
        assert terminal.status is AgentSessionStatus.CLOSED
        assert saved.status is AgentRunStatus.FAILED
        assert saved.error_code == "safety_stop" and saved.result is None
    else:
        assert terminal.status is AgentSessionStatus.COMPLETED
        assert saved.status is AgentRunStatus.COMPLETED and saved.result == _DONE
    if explicit_close:
        service.close_session(terminal)
    else:
        now += timedelta(seconds=1)
    assert service.get_session(session.session_id) is None
    assert service.get_run(final.run_id) is None
    assert not repository._entries and not repository._owners


def test_only_recent_results_are_recoverable_but_earlier_turn_ids_stay_consumed() -> None:
    repository = MemoryAgentRepository()
    service = AgentService(repository)
    session, _ = _session(service)
    runs = []
    for _ in range(100):
        run, created = _turn(service, session)
        assert created
        runs.append(run)
        service.complete_run(run, session, _NEXT, 5)
    assert [step.step_number for step in repository.list_steps(session.session_id, limit=100)] == [
        95,
        96,
        97,
        98,
        99,
        100,
    ]
    assert len(repository._owners) == 6
    with pytest.raises(ValueError):
        repository.list_steps(session.session_id, limit=0)
    assert service.get_run(runs[0].run_id) is None
    with pytest.raises(AgentRunNotFound):
        service.get_run_by_turn(session.session_id, runs[0].client_turn_id)
    with pytest.raises(AgentSessionClosed):
        _turn(service, session, runs[0].client_turn_id)
    assert not _turn(service, session, runs[-1].client_turn_id)[1]
    with pytest.raises(AccessDenied) as caught:
        _turn(service, session)
    assert caught.value.code == "turn_capacity_reached"
    service.close_session(session)
    assert not repository._entries and not repository._owners


def test_only_idle_same_owner_session_can_be_replaced() -> None:
    service = AgentService(MemoryAgentRepository())
    original, token = _session(service)
    other, other_token = _session(service)
    with pytest.raises(AgentSessionConflict):
        _session(service, client=original.client_session_id)
    with pytest.raises(AccessDenied):
        _session(service, original.device_id, uuid4())
    with pytest.raises(AccessDenied):
        _session(service, uuid4(), original.installation_id)
    first, _ = _turn(service, original)
    with pytest.raises(AccessDenied, match="session_capacity_reached"):
        _session(service, original.device_id, original.installation_id)
    service.complete_run(first, original, _NEXT, 1)
    replacement, _ = _session(service, original.device_id, original.installation_id)
    assert service.get_session(replacement.session_id) == replacement
    assert service.get_run(first.run_id) is None
    assert service.require_session(other.session_id, other_token) == other
    with pytest.raises(AgentSessionNotFound):
        service.require_session(original.session_id, token)


def test_global_storage_is_bounded_and_reclaimed_on_expiry() -> None:
    now = datetime(2026, 12, 19, tzinfo=UTC)
    service = AgentService(MemoryAgentRepository(clock=lambda: now))
    sessions = [_session(service)[0] for _ in range(64)]
    with pytest.raises(AccessDenied, match="session_capacity_reached"):
        _session(service)
    now += timedelta(minutes=15)
    assert set(service.purge_expired()) == {s.session_id for s in sessions}
    _session(service)


def test_same_turn_from_concurrent_threads_is_accepted_once() -> None:
    service = AgentService(MemoryAgentRepository())
    session, _ = _session(service)
    turn_id = uuid4()
    barrier = Barrier(8)

    def submit(_: int) -> tuple[AgentRun, bool]:
        barrier.wait(timeout=5)
        return _turn(service, session, turn_id)

    with ThreadPoolExecutor(max_workers=8) as pool:
        results = list(pool.map(submit, range(8)))
    assert sum(created for _, created in results) == 1
    assert len({run.run_id for run, _ in results}) == 1


@pytest.mark.parametrize("decision", [_NEXT, _DONE, safety_stop()])
def test_close_and_late_worker_race_cannot_restore_the_session(decision: GuidanceDecision) -> None:
    service = AgentService(MemoryAgentRepository())
    session, token = _session(service)
    run, _ = _turn(service, session)
    barrier = Barrier(2)

    def finish() -> None:
        barrier.wait(timeout=5)
        service.complete_run(run, session, decision, 2)

    with ThreadPoolExecutor() as pool:
        result = pool.submit(finish)
        barrier.wait(timeout=5)
        service.close_session(session)
        result.result()
    service.mark_running(run)
    service.fail_run(run, "agent_unavailable", retryable=True)
    service.complete_run(run, session, decision, 3)
    assert service.get_run(run.run_id) is None
    assert not service.get_history(session.session_id)
    with pytest.raises(AgentSessionNotFound):
        service.require_session(session.session_id, token)


def test_cancellation_cannot_be_overwritten_by_a_stale_worker_or_retry() -> None:
    repository = MemoryAgentRepository()
    service = AgentService(repository)
    session, token = _session(service)
    run, _ = _turn(service, session)
    running = service.mark_running(run)
    service.cancel_run(run)
    service.complete_run(running, session, safety_stop(), 1)
    service.mark_running(run)
    archived = service.get_authorized_run(run.run_id, token)[1]
    assert archived.status is AgentRunStatus.CANCELLED
    assert service.session_is_active(session) and not service.get_history(session.session_id)
    failed, _ = _turn(service, session)
    service.fail_run(failed, "queue_full", retryable=True)
    repository.update_run(replace(failed, status=AgentRunStatus.QUEUED))
    assert service.get_authorized_run(failed.run_id, token)[1].status is AgentRunStatus.FAILED
