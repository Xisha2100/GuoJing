"""SQLAlchemy repository for visual guidance sessions and runs."""

import json
from datetime import UTC, datetime
from typing import Any, cast, overload
from uuid import UUID, uuid4

from sqlalchemy import bindparam, delete, func, select, text, update
from sqlalchemy.engine import CursorResult
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from guojing.domain.agent_guidance import (
    SAFETY_STOP_CODE,
    AgentRun,
    AgentRunStatus,
    AgentSession,
    AgentSessionStatus,
    GuidanceDecision,
    GuidanceStatus,
    GuidanceStep,
    NormalizedTarget,
)
from guojing.domain.device_access import AccessDenied
from guojing.infrastructure.persistence.database import Database
from guojing.infrastructure.persistence.models import (
    AgentRunRecord,
    AgentSessionRecord,
    GuidanceStepRecord,
    RunReservationRecord,
)

_RECENT_STEPS = (
    select(GuidanceStepRecord)
    .where(GuidanceStepRecord.session_id == bindparam("session_id"))
    .order_by(GuidanceStepRecord.step_number.desc())
    .limit(bindparam("step_limit"))
)


class SqlAlchemyAgentRepository:
    def __init__(self, database: Database) -> None:
        self._database = database

    def create_session(self, session: AgentSession) -> bool:
        with self._database.new_session() as db:
            if self._database.engine.dialect.name == "sqlite":
                db.execute(text("BEGIN IMMEDIATE"))
            if session.device_id is not None:
                count = (
                    db.scalar(
                        select(func.count())
                        .select_from(AgentSessionRecord)
                        .where(
                            AgentSessionRecord.device_id == str(session.device_id),
                            AgentSessionRecord.expires_at > session.created_at,
                        )
                    )
                    or 0
                )
                if count >= 100:
                    raise AccessDenied("session_capacity_reached", 429, 3600)
            db.add(_session_record(session))
            try:
                db.commit()
            except IntegrityError:
                db.rollback()
                return False
            return True

    def get_session(self, session_id: UUID) -> AgentSession | None:
        with self._database.new_session() as db:
            record = db.get(AgentSessionRecord, str(session_id))
            return _to_session(record) if record is not None else None

    def get_session_by_client_id(self, client_session_id: UUID) -> AgentSession | None:
        with self._database.new_session() as db:
            record = db.scalar(
                select(AgentSessionRecord).where(
                    AgentSessionRecord.client_session_id == str(client_session_id)
                )
            )
            return _to_session(record) if record is not None else None

    def update_session(self, session: AgentSession) -> None:
        with self._database.new_session() as db:
            if self._database.engine.dialect.name == "sqlite":
                db.execute(text("BEGIN IMMEDIATE"))
            current = db.get(AgentSessionRecord, str(session.session_id))
            if current is None or current.status == "closed":
                return
            db.merge(_session_record(session))
            db.commit()

    def create_run(self, run: AgentRun) -> bool:
        with self._database.new_session() as db:
            if self._database.engine.dialect.name == "sqlite":
                db.execute(text("BEGIN IMMEDIATE"))
            if not _accepting_runs(db, run.session_id):
                return False
            db.add(_run_record(run))
            try:
                db.commit()
            except IntegrityError:
                db.rollback()
                return False
            return True

    def get_run(self, run_id: UUID) -> AgentRun | None:
        with self._database.new_session() as db:
            record = db.get(AgentRunRecord, str(run_id))
            return _to_run(record) if record is not None else None

    def get_run_by_turn(self, session_id: UUID, client_turn_id: UUID) -> AgentRun | None:
        with self._database.new_session() as db:
            record = db.scalar(
                select(AgentRunRecord).where(
                    AgentRunRecord.session_id == str(session_id),
                    AgentRunRecord.client_turn_id == str(client_turn_id),
                )
            )
            return _to_run(record) if record is not None else None

    def update_run(self, run: AgentRun) -> None:
        with self._database.new_session() as db:
            if self._database.engine.dialect.name == "sqlite":
                db.execute(text("BEGIN IMMEDIATE"))
            current = db.get(AgentRunRecord, str(run.run_id))
            if current is None:
                return
            retry = (
                current.status == "failed"
                and current.retryable
                and run.status is AgentRunStatus.QUEUED
            )
            if current.status in {"completed", "failed", "cancelled"} and not retry:
                return
            if retry and not _accepting_runs(db, run.session_id):
                return
            db.merge(_run_record(run))
            db.commit()

    def list_steps(self, session_id: UUID, *, limit: int) -> list[GuidanceStep]:
        if limit < 1:
            raise ValueError("step limit must be positive")
        with self._database.new_session() as db:
            records = db.scalars(
                _RECENT_STEPS, {"session_id": str(session_id), "step_limit": limit}
            ).all()
            return [_to_step(record) for record in reversed(records)]

    def add_step(self, step: GuidanceStep) -> None:
        with self._database.new_session() as db:
            db.add(_step_record(step))
            db.commit()

    def complete_run(self, run: AgentRun, step: GuidanceStep | None, session: AgentSession) -> None:
        if step is None and not (
            run.status is AgentRunStatus.FAILED
            and run.error_code == SAFETY_STOP_CODE
            and not run.retryable
            and run.result is None
            and session.status is AgentSessionStatus.CLOSED
        ):
            raise ValueError("only a safety stop can omit a guidance step")
        with self._database.new_session() as db, db.begin():
            if self._database.engine.dialect.name == "sqlite":
                db.execute(text("BEGIN IMMEDIATE"))
            current_session = db.get(
                AgentSessionRecord, str(session.session_id), with_for_update=True
            )
            current_run = db.get(AgentRunRecord, str(run.run_id), with_for_update=True)
            if (
                current_run is None
                or current_run.status in {"completed", "failed", "cancelled"}
                or current_session is None
                or current_session.status != "active"
                or current_run.session_id != current_session.session_id
                or run.session_id != session.session_id
            ):
                return
            db.merge(_run_record(run))
            if step is None:
                # Preserve the authoritative step counter, even with a stale caller snapshot.
                current_session.status = session.status.value
                current_session.sandbox_id = None
                current_session.updated_at = session.updated_at
                # Flush the failed turn before cancelling all remaining unfinished turns.
                db.flush()
                _cancel_incomplete_runs(db, session.session_id, session.updated_at)
                return
            db.add(_step_record(step))
            db.merge(_session_record(session))

    def purge_expired(self, now: datetime) -> list[UUID]:
        with self._database.new_session() as db, db.begin():
            ids = list(
                db.scalars(
                    select(AgentSessionRecord.session_id).where(
                        AgentSessionRecord.expires_at <= now,
                    )
                )
            )
            if ids:
                runs = select(AgentRunRecord.run_id).where(AgentRunRecord.session_id.in_(ids))
                db.execute(
                    delete(RunReservationRecord).where(RunReservationRecord.run_id.in_(runs))
                )
                db.execute(delete(AgentSessionRecord).where(AgentSessionRecord.session_id.in_(ids)))
        if ids and self._database.engine.dialect.name == "sqlite":
            with self._database.engine.connect() as connection:
                connection.exec_driver_sql("PRAGMA wal_checkpoint(TRUNCATE)")
        return [UUID(value) for value in ids]

    def fail_incomplete_runs(self, *, completed_at: datetime) -> int:
        with self._database.new_session() as db:
            result = db.execute(
                update(AgentRunRecord)
                .where(AgentRunRecord.status.in_(["queued", "running"]))
                .values(
                    status=AgentRunStatus.FAILED.value,
                    error_code="server_restarted",
                    retryable=True,
                    completed_at=completed_at,
                )
            )
            db.commit()
            return int(cast(CursorResult[Any], result).rowcount or 0)

    def cancel_incomplete_runs(self, session_id: UUID, *, completed_at: datetime) -> int:
        with self._database.new_session() as db, db.begin():
            return _cancel_incomplete_runs(db, session_id, completed_at)


def _accepting_runs(db: Session, session_id: UUID) -> bool:
    """Serialize admission with the transaction that may be closing this session."""
    status = db.scalar(
        select(AgentSessionRecord.status)
        .where(AgentSessionRecord.session_id == str(session_id))
        .with_for_update()
    )
    return status == AgentSessionStatus.ACTIVE.value


def _cancel_incomplete_runs(db: Session, session_id: UUID, completed_at: datetime) -> int:
    result = db.execute(
        update(AgentRunRecord)
        .where(
            AgentRunRecord.session_id == str(session_id),
            AgentRunRecord.status.in_(["queued", "running"]),
        )
        .values(
            status=AgentRunStatus.CANCELLED.value,
            error_code="cancelled",
            retryable=False,
            completed_at=completed_at,
        )
    )
    return int(cast(CursorResult[Any], result).rowcount or 0)


def _session_record(value: AgentSession) -> AgentSessionRecord:
    return AgentSessionRecord(
        session_id=str(value.session_id),
        client_session_id=str(value.client_session_id),
        access_token_digest=value.access_token_digest,
        goal=value.goal,
        target_package=value.target_package,
        status=value.status.value,
        current_step=value.current_step,
        sandbox_id=value.sandbox_id,
        created_at=value.created_at,
        updated_at=value.updated_at,
        expires_at=value.expires_at,
        device_id=str(value.device_id) if value.device_id else None,
    )


def _run_record(value: AgentRun) -> AgentRunRecord:
    target = value.result.target if value.result is not None else None
    return AgentRunRecord(
        run_id=str(value.run_id),
        session_id=str(value.session_id),
        client_turn_id=str(value.client_turn_id),
        status=value.status.value,
        image_sha256=value.image_sha256,
        image_media_type=value.image_media_type,
        screen_width=value.screen_width,
        screen_height=value.screen_height,
        result_status=value.result.status.value if value.result is not None else None,
        instruction=value.result.instruction if value.result is not None else None,
        target_left=target.left if target is not None else None,
        target_top=target.top if target is not None else None,
        target_right=target.right if target is not None else None,
        target_bottom=target.bottom if target is not None else None,
        confidence=value.result.confidence if value.result is not None else None,
        error_code=value.error_code,
        retryable=value.retryable,
        model_name=value.model_name,
        duration_ms=value.duration_ms,
        created_at=value.created_at,
        started_at=value.started_at,
        completed_at=value.completed_at,
    )


def _to_session(record: AgentSessionRecord) -> AgentSession:
    return AgentSession(
        session_id=UUID(record.session_id),
        client_session_id=UUID(record.client_session_id),
        access_token_digest=record.access_token_digest,
        goal=record.goal,
        target_package=record.target_package,
        status=AgentSessionStatus(record.status),
        current_step=record.current_step,
        sandbox_id=record.sandbox_id,
        created_at=_as_utc(record.created_at),
        updated_at=_as_utc(record.updated_at),
        expires_at=_as_utc(record.expires_at),
        device_id=UUID(record.device_id) if record.device_id else None,
    )


def _to_run(record: AgentRunRecord) -> AgentRun:
    result = None
    if record.result_status is not None and record.confidence is not None:
        target = None
        if record.target_left is not None:
            assert record.target_top is not None
            assert record.target_right is not None
            assert record.target_bottom is not None
            target = NormalizedTarget(
                left=record.target_left,
                top=record.target_top,
                right=record.target_right,
                bottom=record.target_bottom,
            )
        result = GuidanceDecision(
            status=GuidanceStatus(record.result_status),
            instruction=record.instruction,
            target=target,
            confidence=record.confidence,
        )
    return AgentRun(
        run_id=UUID(record.run_id),
        session_id=UUID(record.session_id),
        client_turn_id=UUID(record.client_turn_id),
        status=AgentRunStatus(record.status),
        image_sha256=record.image_sha256,
        image_media_type=record.image_media_type,
        screen_width=record.screen_width,
        screen_height=record.screen_height,
        result=result,
        error_code=record.error_code,
        retryable=record.retryable,
        model_name=record.model_name,
        duration_ms=record.duration_ms,
        created_at=_as_utc(record.created_at),
        started_at=_as_utc(record.started_at),
        completed_at=_as_utc(record.completed_at),
    )


def _to_step(record: GuidanceStepRecord) -> GuidanceStep:
    target = None
    if record.target_json is not None:
        target = NormalizedTarget(**json.loads(record.target_json))
    return GuidanceStep(
        session_id=UUID(record.session_id),
        run_id=UUID(record.run_id),
        step_number=record.step_number,
        decision=GuidanceDecision(
            status=GuidanceStatus(record.status),
            instruction=record.instruction,
            target=target,
            confidence=record.confidence,
        ),
        created_at=_as_utc(record.created_at),
    )


@overload
def _as_utc(value: datetime) -> datetime: ...


@overload
def _as_utc(value: None) -> None: ...


def _as_utc(value: datetime | None) -> datetime | None:
    if value is None:
        return None
    if value.tzinfo is None:
        return value.replace(tzinfo=UTC)
    return value.astimezone(UTC)


def _step_record(step: GuidanceStep) -> GuidanceStepRecord:
    from dataclasses import asdict

    target = json.dumps(asdict(step.decision.target)) if step.decision.target else None
    return GuidanceStepRecord(
        step_id=str(uuid4()),
        session_id=str(step.session_id),
        run_id=str(step.run_id),
        step_number=step.step_number,
        status=step.decision.status.value,
        instruction=step.decision.instruction,
        target_json=target,
        confidence=step.decision.confidence,
        created_at=step.created_at,
    )
