"""Single-process session storage. No image bytes or database connection enter this store."""

from collections import deque
from collections.abc import Callable
from dataclasses import dataclass, field, replace
from datetime import UTC, datetime, timedelta
from threading import Lock
from uuid import UUID

from guojing.application.agent.context import MAX_HISTORY_STEPS
from guojing.application.agent.ports import TurnUnavailable
from guojing.domain.agent_guidance import (
    SAFETY_STOP_CODE,
    AgentRun,
    AgentRunStatus,
    AgentSession,
    AgentSessionStatus,
    GuidanceStatus,
    GuidanceStep,
)
from guojing.domain.device_access import AccessDenied

_IDLE = timedelta(minutes=15)
_LIFETIME = timedelta(hours=1)
_FINAL_RETENTION = timedelta(minutes=5)
_MAX_SESSIONS = 64
_MAX_TURNS = 100
_INCOMPLETE = (AgentRunStatus.QUEUED, AgentRunStatus.RUNNING)


@dataclass(slots=True)
class _Entry:
    session: AgentSession
    # Keep the ID of every accepted turn, including those whose result was discarded.
    turns: dict[UUID, UUID] = field(default_factory=dict)
    runs: dict[UUID, AgentRun] = field(default_factory=dict)
    steps: deque[GuidanceStep] = field(default_factory=deque)

    def expired(self, now: datetime) -> bool:
        return self.session.expires_at <= now or (
            self.session.status is AgentSessionStatus.ACTIVE
            and self.session.updated_at + _IDLE <= now
        )


class MemoryAgentRepository:
    """Serialize index updates and terminal transitions without locking any external work."""

    def __init__(self, *, clock: Callable[[], datetime] | None = None) -> None:
        self.clock = clock or (lambda: datetime.now(UTC))
        self._lock = Lock()
        self._entries: dict[UUID, _Entry] = {}
        self._owners: dict[UUID, UUID] = {}

    def _drop(self, session_id: UUID) -> None:
        entry = self._entries.pop(session_id)
        for run_id in entry.runs:
            self._owners.pop(run_id, None)

    def _live(self, session_id: UUID) -> _Entry | None:
        entry = self._entries.get(session_id)
        if entry is not None and entry.expired(self.clock()):
            self._drop(session_id)
            return None
        return entry

    def _purge(self, now: datetime) -> list[UUID]:
        expired = [key for key, entry in self._entries.items() if entry.expired(now)]
        for key in expired:
            self._drop(key)
        return expired

    def purge_expired(self, now: datetime) -> list[UUID]:
        with self._lock:
            return self._purge(now)

    def clear(self) -> None:
        with self._lock:
            self._entries.clear()
            self._owners.clear()

    def create_session(self, session: AgentSession) -> bool:
        with self._lock:
            now = self.clock()
            self._purge(now)
            if session.session_id in self._entries:
                return False
            previous: UUID | None = None
            for current in self._entries.values():
                old = current.session
                if old.client_session_id == session.client_session_id:
                    return False
                if old.status is not AgentSessionStatus.ACTIVE:
                    continue
                if (session.device_id is not None and old.device_id == session.device_id) or (
                    session.installation_id is not None
                    and old.installation_id == session.installation_id
                ):
                    if (
                        old.device_id != session.device_id
                        or old.installation_id != session.installation_id
                        or any(run.status in _INCOMPLETE for run in current.runs.values())
                    ):
                        raise AccessDenied("session_capacity_reached", 429, 5)
                    previous = old.session_id

            entry = _Entry(
                replace(session, expires_at=min(session.expires_at, session.created_at + _LIFETIME))
            )
            if entry.expired(now) or session.status is not AgentSessionStatus.ACTIVE:
                return False
            if previous is not None:
                self._drop(previous)
            if len(self._entries) >= _MAX_SESSIONS:
                raise AccessDenied("session_capacity_reached", 429, 60)
            self._entries[session.session_id] = entry
            return True

    def get_session(self, session_id: UUID) -> AgentSession | None:
        with self._lock:
            entry = self._live(session_id)
            return entry.session if entry is not None else None

    def get_session_by_client_id(self, client_session_id: UUID) -> AgentSession | None:
        with self._lock:
            self._purge(self.clock())
            return next(
                (
                    entry.session
                    for entry in self._entries.values()
                    if entry.session.client_session_id == client_session_id
                ),
                None,
            )

    def update_session(self, session: AgentSession) -> None:
        with self._lock:
            entry = self._live(session.session_id)
            if entry is None:
                return
            if session.status is AgentSessionStatus.CLOSED:
                # An explicit close also clears a recoverable safety stop or final result.
                self._drop(session.session_id)
            elif entry.session.status is AgentSessionStatus.ACTIVE:
                # Never restore identity, progress or a deadline from a stale snapshot.
                entry.session = replace(entry.session, sandbox_id=session.sandbox_id)

    def create_run(self, run: AgentRun) -> bool:
        with self._lock:
            entry = self._live(run.session_id)
            if (
                entry is None
                or entry.session.status is not AgentSessionStatus.ACTIVE
                or run.status is not AgentRunStatus.QUEUED
                or run.client_turn_id in entry.turns
                or run.run_id in self._owners
            ):
                return False
            if len(entry.turns) >= _MAX_TURNS:
                raise AccessDenied("turn_capacity_reached", 409)
            entry.turns[run.client_turn_id] = run.run_id
            entry.runs[run.run_id] = run
            self._owners[run.run_id] = run.session_id
            return True

    def accept_submission(self, run: AgentRun) -> bool:
        with self._lock:
            entry = self._live(run.session_id)
            if (
                entry is None
                or entry.session.status is not AgentSessionStatus.ACTIVE
                or run.status is not AgentRunStatus.QUEUED
                or entry.runs.get(run.run_id) != run
            ):
                return False
            entry.session = replace(
                entry.session, updated_at=max(entry.session.updated_at, run.created_at)
            )
            return True

    def get_run(self, run_id: UUID) -> AgentRun | None:
        with self._lock:
            owner = self._owners.get(run_id)
            entry = self._live(owner) if owner is not None else None
            return entry.runs.get(run_id) if entry is not None else None

    def get_run_by_turn(self, session_id: UUID, client_turn_id: UUID) -> AgentRun | None:
        with self._lock:
            entry = self._live(session_id)
            if entry is None:
                return None
            run_id = entry.turns.get(client_turn_id)
            if run_id is None:
                return None
            if run_id not in entry.runs:
                raise TurnUnavailable
            return entry.runs[run_id]

    def update_run(self, run: AgentRun) -> None:
        with self._lock:
            entry = self._live(run.session_id)
            if entry is None or entry.session.status is not AgentSessionStatus.ACTIVE:
                return
            old = entry.runs.get(run.run_id)
            if old is None or old.status not in _INCOMPLETE:
                return
            if run.status is AgentRunStatus.RUNNING and old.status is AgentRunStatus.QUEUED:
                entry.runs[run.run_id] = replace(
                    old, status=AgentRunStatus.RUNNING, started_at=run.started_at
                )
            elif run.status in (AgentRunStatus.CANCELLED, AgentRunStatus.FAILED):
                entry.runs[run.run_id] = replace(
                    old,
                    status=run.status,
                    completed_at=run.completed_at,
                    error_code=run.error_code,
                    retryable=run.retryable,
                )

    def list_steps(self, session_id: UUID, *, limit: int) -> list[GuidanceStep]:
        if limit < 1:
            raise ValueError("step limit must be positive")
        with self._lock:
            entry = self._live(session_id)
            return list(entry.steps)[-limit:] if entry is not None else []

    def _append(self, entry: _Entry, step: GuidanceStep) -> None:
        if len(entry.steps) == MAX_HISTORY_STEPS:
            retired = entry.steps.popleft()
            entry.runs.pop(retired.run_id, None)
            self._owners.pop(retired.run_id, None)
        entry.steps.append(step)
        entry.session = replace(entry.session, current_step=step.step_number, sandbox_id=None)

    def add_step(self, step: GuidanceStep) -> None:
        with self._lock:
            entry = self._live(step.session_id)
            if (
                entry is not None
                and entry.session.status is AgentSessionStatus.ACTIVE
                and step.step_number == entry.session.current_step + 1
                and (run := entry.runs.get(step.run_id)) is not None
                and run.status is AgentRunStatus.COMPLETED
                and run.result == step.decision
            ):
                self._append(entry, step)

    def complete_run(self, run: AgentRun, step: GuidanceStep | None, session: AgentSession) -> None:
        if step is None and not (
            run.status is AgentRunStatus.FAILED
            and run.error_code == SAFETY_STOP_CODE
            and not run.retryable
            and run.result is None
            and session.status is AgentSessionStatus.CLOSED
        ):
            raise ValueError("only a safety stop can omit a guidance step")
        with self._lock:
            entry = self._live(session.session_id)
            if entry is None or entry.session.status is not AgentSessionStatus.ACTIVE:
                return
            old = entry.runs.get(run.run_id)
            if (
                old is None
                or old.status not in _INCOMPLETE
                or run.session_id != session.session_id
                or old.client_turn_id != run.client_turn_id
            ):
                return
            if step is not None:
                if (
                    step.run_id != run.run_id
                    or step.session_id != run.session_id
                    or step.decision != run.result
                    or run.status is not AgentRunStatus.COMPLETED
                ):
                    raise ValueError("guidance step and run must agree")
                step = replace(step, step_number=entry.session.current_step + 1)
                if step.decision.status is not GuidanceStatus.COMPLETED:
                    entry.runs[run.run_id] = run
                    self._append(entry, step)
                    return

            # Replace the entire entry so stale turns, prior instructions and image
            # digests cannot survive the terminal transition, even for later lookups.
            now = self.clock()
            terminal = replace(
                entry.session,
                status=AgentSessionStatus.CLOSED if step is None else AgentSessionStatus.COMPLETED,
                current_step=0,
                goal="",
                target_package="",
                sandbox_id=None,
                updated_at=now,
                expires_at=min(entry.session.expires_at, now + _FINAL_RETENTION),
            )
            last = replace(
                run,
                image_sha256="",
                image_media_type="",
                screen_width=0,
                screen_height=0,
                model_name="",
                duration_ms=None,
                started_at=None,
            )
            self._drop(run.session_id)
            self._entries[run.session_id] = _Entry(
                terminal, {run.client_turn_id: run.run_id}, {run.run_id: last}
            )
            self._owners[run.run_id] = run.session_id

    def fail_incomplete_runs(self, *, completed_at: datetime) -> int:
        # Volatile work is never reconstructed. A fresh process has no runs to fail.
        with self._lock:
            count = 0
            for entry in self._entries.values():
                for key, run in entry.runs.items():
                    if run.status in _INCOMPLETE:
                        entry.runs[key] = replace(
                            run,
                            status=AgentRunStatus.FAILED,
                            error_code="server_restarted",
                            completed_at=completed_at,
                            retryable=False,
                        )
                        count += 1
            return count

    def cancel_incomplete_runs(self, session_id: UUID, *, completed_at: datetime) -> int:
        with self._lock:
            entry = self._live(session_id)
            if entry is None:
                return 0
            count = 0
            for key, run in entry.runs.items():
                if run.status in _INCOMPLETE:
                    entry.runs[key] = replace(
                        run,
                        status=AgentRunStatus.CANCELLED,
                        error_code="cancelled",
                        completed_at=completed_at,
                        retryable=False,
                    )
                    count += 1
            return count
