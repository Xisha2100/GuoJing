"""Session and run use cases for the visual guidance agent."""

import hmac
import secrets
from collections.abc import Callable, Sequence
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from uuid import UUID, uuid4

from guojing.application.agent.context import MAX_HISTORY_STEPS
from guojing.application.agent.ports import AgentRepository, SessionCache, TurnUnavailable
from guojing.domain.agent_guidance import (
    SAFETY_STOP_CODE,
    AgentRun,
    AgentRunStatus,
    AgentSession,
    AgentSessionStatus,
    GuidanceDecision,
    GuidanceStep,
)
from guojing.domain.guidance_policy import goal_requires_stop


class AgentSessionNotFound(LookupError):
    """The session is absent, expired, or inaccessible."""


class AgentRunNotFound(LookupError):
    """The run is absent or inaccessible."""


class SensitiveGoal(ValueError):
    """A goal must be declined without storing or echoing the input."""


class AgentSessionConflict(ValueError):
    """A client session identifier was already consumed."""


class AgentSessionClosed(ValueError):
    """The requested session no longer accepts runs."""


class AgentService:
    """Persist safe metadata while keeping screenshots outside repositories."""

    def __init__(
        self,
        repository: AgentRepository,
        *,
        session_ttl: timedelta = timedelta(hours=1),
        clock: Callable[[], datetime] | None = None,
    ) -> None:
        self._repository = repository
        self._session_ttl = min(session_ttl, timedelta(hours=1))
        self._cache = repository if isinstance(repository, SessionCache) else None
        if self._cache is not None:
            if clock is not None:
                self._cache.clock = clock
            clock = self._cache.clock
        self._clock = clock or (lambda: datetime.now(UTC))

    def create_session(
        self,
        *,
        client_session_id: UUID,
        goal: str,
        target_package: str,
        device_id: UUID | None = None,
        installation_id: UUID | None = None,
    ) -> tuple[AgentSession, str]:
        if goal_requires_stop(goal):
            raise SensitiveGoal(SAFETY_STOP_CODE)
        if self._repository.get_session_by_client_id(client_session_id) is not None:
            raise AgentSessionConflict("client_session_id already exists")
        now = self._now()
        token = secrets.token_urlsafe(32)
        session = AgentSession(
            session_id=uuid4(),
            client_session_id=client_session_id,
            access_token_digest=_token_digest(token),
            goal=goal,
            target_package=target_package,
            status=AgentSessionStatus.ACTIVE,
            current_step=0,
            sandbox_id=None,
            created_at=now,
            updated_at=now,
            expires_at=now + self._session_ttl,
            device_id=device_id,
            installation_id=installation_id,
        )
        if not self._repository.create_session(session):
            raise AgentSessionConflict("client_session_id already exists")
        return session, token

    def require_session(self, session_id: UUID, token: str) -> AgentSession:
        session = self._repository.get_session(session_id)
        if session is None or not hmac.compare_digest(
            session.access_token_digest,
            _token_digest(token),
        ):
            raise AgentSessionNotFound("agent session was not found")
        if session.expires_at <= self._now():
            raise AgentSessionNotFound("agent session was not found")
        return session

    def create_or_get_run(
        self,
        *,
        session: AgentSession,
        client_turn_id: UUID,
        image_sha256: str,
        image_media_type: str,
        screen_width: int,
        screen_height: int,
        model_name: str,
    ) -> tuple[AgentRun, bool]:
        if not self.session_is_active(session):
            raise AgentSessionClosed("agent session is not active")
        # The repository checks admission and the unique turn ID in the same transaction.
        # A stale active snapshot must not admit even a duplicate POST after a safety stop.
        run = AgentRun(
            run_id=uuid4(),
            session_id=session.session_id,
            client_turn_id=client_turn_id,
            status=AgentRunStatus.QUEUED,
            image_sha256=image_sha256,
            image_media_type=image_media_type,
            screen_width=screen_width,
            screen_height=screen_height,
            result=None,
            error_code=None,
            retryable=False,
            model_name=model_name,
            duration_ms=None,
            created_at=self._now(),
            started_at=None,
            completed_at=None,
        )
        if not self._repository.create_run(run):
            # A previous turn can close the session while this screenshot is being decoded.
            current = self._repository.get_session(session.session_id)
            if current is None or not self.session_is_active(current):
                raise AgentSessionClosed("agent session is not active")
            try:
                existing = self._repository.get_run_by_turn(session.session_id, client_turn_id)
            except TurnUnavailable as error:
                raise AgentSessionClosed("agent turn is no longer available") from error
            if existing is None:
                raise AgentSessionConflict("agent run could not be created")
            return existing, False
        return run, True

    def get_authorized_run(self, run_id: UUID, token: str) -> tuple[AgentSession, AgentRun]:
        run = self._repository.get_run(run_id)
        if run is None:
            raise AgentRunNotFound("agent run was not found")
        try:
            session = self.require_session(run.session_id, token)
        except AgentSessionNotFound as error:
            raise AgentRunNotFound("agent run was not found") from error
        # A terminal transition may have retired this result during the token check.
        if self._cache is not None:
            latest = self._repository.get_run(run_id)
            if latest is None:
                raise AgentRunNotFound("agent run was not found")
            run = latest
        return session, run

    def get_run(self, run_id: UUID) -> AgentRun | None:
        return self._repository.get_run(run_id)

    def get_session(self, session_id: UUID) -> AgentSession | None:
        return self._repository.get_session(session_id)

    def get_run_by_turn(self, session_id: UUID, client_turn_id: UUID) -> AgentRun | None:
        try:
            run = self._repository.get_run_by_turn(session_id, client_turn_id)
        except TurnUnavailable as error:
            raise AgentRunNotFound("agent run was not found") from error
        if run is None:
            current = self._repository.get_session(session_id)
            if current is None or not self.session_is_active(current):
                raise AgentRunNotFound("agent run was not found")
        return run

    def accept_submission(self, run: AgentRun) -> None:
        """Only queue admission, after quota checks, counts as new user activity."""
        if self._cache is not None and not self._cache.accept_submission(run):
            raise AgentSessionClosed("agent session is not active")

    def clear_sessions(self) -> None:
        if self._cache is not None:
            self._cache.clear()

    def purge_expired(self) -> list[UUID]:
        return self._repository.purge_expired(self._now())

    def session_is_active(self, session: AgentSession) -> bool:
        if self._cache is not None:
            # A snapshot may predate another user's action, expiry or a terminal result.
            live = self._repository.get_session(session.session_id)
            if live is None:
                return False
            session = live
        return session.status is AgentSessionStatus.ACTIVE and session.expires_at > self._now()

    def get_history(self, session_id: UUID) -> Sequence[GuidanceStep]:
        return self._repository.list_steps(session_id, limit=MAX_HISTORY_STEPS)

    def attach_sandbox(self, session: AgentSession, sandbox_id: str) -> AgentSession:
        updated = replace(session, sandbox_id=sandbox_id, updated_at=self._now())
        self._repository.update_session(updated)
        return updated

    def mark_running(self, run: AgentRun) -> AgentRun:
        updated = replace(run, status=AgentRunStatus.RUNNING, started_at=self._now())
        self._repository.update_run(updated)
        return updated

    def retry_run(self, run: AgentRun) -> AgentRun:
        if self._cache is not None or run.status is not AgentRunStatus.FAILED or not run.retryable:
            return run
        session = self._repository.get_session(run.session_id)
        if session is None or not self.session_is_active(session):
            return run
        updated = replace(
            run,
            status=AgentRunStatus.QUEUED,
            result=None,
            error_code=None,
            retryable=False,
            duration_ms=None,
            started_at=None,
            completed_at=None,
        )
        self._repository.update_run(updated)
        return updated

    def complete_run(
        self,
        run: AgentRun,
        session: AgentSession,
        decision: GuidanceDecision,
        duration_ms: int,
    ) -> AgentRun:
        now = self._now()
        if decision.safety_stop:
            stopped = replace(
                run,
                status=AgentRunStatus.FAILED,
                result=None,
                error_code=SAFETY_STOP_CODE,
                retryable=False,
                duration_ms=duration_ms,
                completed_at=now,
            )
            closed = replace(
                session, status=AgentSessionStatus.CLOSED, sandbox_id=None, updated_at=now
            )
            self._repository.complete_run(stopped, None, closed)
            return stopped
        updated = replace(
            run,
            status=AgentRunStatus.COMPLETED,
            result=decision,
            retryable=False,
            duration_ms=duration_ms,
            completed_at=now,
        )
        step_number = session.current_step + 1
        step = GuidanceStep(
            session_id=session.session_id,
            run_id=run.run_id,
            step_number=step_number,
            decision=decision,
            created_at=now,
        )
        session_status = (
            AgentSessionStatus.COMPLETED
            if decision.status.value == "completed"
            else AgentSessionStatus.ACTIVE
        )
        self._repository.complete_run(
            updated,
            step,
            replace(
                session,
                sandbox_id=None,
                status=session_status,
                current_step=step_number,
                updated_at=now,
            ),
        )
        return updated

    def fail_run(self, run: AgentRun, error_code: str, *, retryable: bool) -> AgentRun:
        updated = replace(
            run,
            status=AgentRunStatus.FAILED,
            error_code=error_code,
            retryable=retryable,
            completed_at=self._now(),
        )
        self._repository.update_run(updated)
        return updated

    def cancel_run(self, run: AgentRun) -> AgentRun:
        if run.status in {
            AgentRunStatus.COMPLETED,
            AgentRunStatus.FAILED,
            AgentRunStatus.CANCELLED,
        }:
            return run
        updated = replace(
            run,
            status=AgentRunStatus.CANCELLED,
            error_code="cancelled",
            retryable=False,
            completed_at=self._now(),
        )
        self._repository.update_run(updated)
        return updated

    def close_session(self, session: AgentSession) -> AgentSession:
        updated = replace(
            session,
            status=AgentSessionStatus.CLOSED,
            sandbox_id=None,
            updated_at=self._now(),
        )
        self._repository.update_session(updated)
        self._repository.cancel_incomplete_runs(
            session.session_id,
            completed_at=self._now(),
        )
        return updated

    def fail_incomplete_runs(self) -> int:
        return self._repository.fail_incomplete_runs(completed_at=self._now())

    def _now(self) -> datetime:
        return self._clock().astimezone(UTC)


def _token_digest(token: str) -> str:
    return sha256(token.encode("utf-8")).hexdigest()
