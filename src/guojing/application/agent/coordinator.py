"""Bounded, expiring in-process work with cancellation-safe workers."""

import asyncio
import json
import logging
from collections import deque
from collections.abc import AsyncGenerator
from dataclasses import dataclass
from time import monotonic
from uuid import UUID

from guojing.application.agent.io import run_db
from guojing.application.agent.ports import SandboxRegistry, VisualGuidanceAgent
from guojing.application.agent.service import AgentService, AgentSessionClosed
from guojing.application.agent.usage import ModelCallLimit, ModelUsage, current_usage
from guojing.application.device_access import DeviceAccessService
from guojing.domain.agent_guidance import (
    SAFETY_STOP_CODE,
    AgentRun,
    AgentRunStatus,
    AgentSession,
    GuidanceStatus,
)
from guojing.domain.device_access import AccessDenied
from guojing.domain.guidance_policy import prevent_unsupported_repeat

logger = logging.getLogger(__name__)
_TERMINAL = {AgentRunStatus.COMPLETED, AgentRunStatus.FAILED, AgentRunStatus.CANCELLED}


class AgentQueueFull(RuntimeError):
    pass


@dataclass(slots=True)
class PendingAgentRun:
    run: AgentRun
    screenshot: bytearray
    deadline: float
    expiry_handle: asyncio.TimerHandle | None = None

    def erase(self) -> None:
        self.screenshot[:] = b"\x00" * len(self.screenshot)
        self.screenshot.clear()


class _PendingQueue:
    """A removable queue: expired screenshots immediately release queue capacity."""

    def __init__(self, capacity: int) -> None:
        self.items: deque[PendingAgentRun] = deque()
        self.capacity = capacity
        self._available = asyncio.Event()
        self._joined = asyncio.Event()
        self._joined.set()
        self._unfinished = 0

    def full(self) -> bool:
        return len(self.items) >= self.capacity

    def put_nowait(self, item: PendingAgentRun) -> None:
        if self.full():
            raise AgentQueueFull("queue_full")
        self.items.append(item)
        self._unfinished += 1
        self._joined.clear()
        self._available.set()

    async def get(self) -> PendingAgentRun:
        while not self.items:
            await self._available.wait()
        item = self.items.popleft()
        if item.expiry_handle is not None:
            item.expiry_handle.cancel()
        if not self.items:
            self._available.clear()
        return item

    def discard(self, item: PendingAgentRun) -> None:
        self.items.remove(item)
        if item.expiry_handle is not None:
            item.expiry_handle.cancel()
        if not self.items:
            self._available.clear()
        item.erase()

    def task_done(self) -> None:
        self._unfinished -= 1
        if self._unfinished == 0:
            self._joined.set()

    async def join(self) -> None:
        await self._joined.wait()


class AgentRunCoordinator:
    def __init__(
        self,
        service: AgentService,
        agent: VisualGuidanceAgent,
        sandboxes: SandboxRegistry | None = None,
        *,
        maximum_concurrency: int = 2,
        queue_capacity: int = 8,
        run_timeout_seconds: float = 90,
        queue_timeout_seconds: float = 30,
        cleanup_timeout_seconds: float = 5,
        access: DeviceAccessService | None = None,
    ) -> None:
        self._service = service
        self._agent = agent
        self._sandboxes = sandboxes
        self._access = access
        self._queue = _PendingQueue(queue_capacity)
        self._maximum_concurrency = maximum_concurrency
        self._run_timeout_seconds = run_timeout_seconds
        self._queue_timeout_seconds = queue_timeout_seconds
        self._cleanup_timeout_seconds = cleanup_timeout_seconds
        self._workers: list[asyncio.Task[None]] = []
        self._active: dict[UUID, asyncio.Task[None]] = {}
        self._active_sessions: dict[UUID, UUID] = {}
        self._settled: set[UUID] = set()
        self._session_locks: dict[UUID, asyncio.Lock] = {}
        self._events: dict[UUID, set[asyncio.Event]] = {}
        self._maintenance: asyncio.Task[None] | None = None
        self._cleanup_tasks: set[asyncio.Task[None]] = set()
        self._expiry_tasks: set[asyncio.Task[None]] = set()
        self._stopping = False
        self._cleanup_failed = False
        self.completed_count = 0
        self.failed_count = 0
        self.consecutive_failures = 0
        self.model_calls = 0
        self.input_tokens = 0
        self.output_tokens = 0
        self.last_duration_ms = 0

    def bind_access(self, access: DeviceAccessService) -> None:
        if self._workers:
            raise RuntimeError("access must be bound before startup")
        self._access = access

    @property
    def ready(self) -> bool:
        return (
            not self._stopping
            and (not self._cleanup_failed)
            and (len(self._workers) == self._maximum_concurrency)
            and all(not task.done() for task in self._workers)
            and (self._maintenance is not None)
            and (not self._maintenance.done())
        )

    @property
    def queue_depth(self) -> int:
        return len(self._queue.items)

    @property
    def active_count(self) -> int:
        return len(self._active)

    async def start(self) -> None:
        if self._workers:
            return
        self._stopping = False
        if self._access:
            await run_db(self._access.recover)
            await run_db(self._access.purge_expired)
        await run_db(self._service.fail_incomplete_runs)
        self._workers = [
            asyncio.create_task(self._worker(), name=f"agent-worker-{index}")
            for index in range(self._maximum_concurrency)
        ]
        self._maintenance = asyncio.create_task(self._maintain())

    async def stop(self) -> None:
        self._stopping = True
        self._service.clear_sessions()
        for run_id in self._events:
            self._notify(run_id)
        for item in list(self._queue.items):
            if item not in self._queue.items:
                continue
            self._queue.discard(item)
            try:
                await self._fail(item.run.run_id, "server_restarted", retryable=True)
                await self._finish(item.run.run_id)
            except Exception:
                # A broken quota store must not prevent erasure of the remaining
                # screenshots. Startup recovery owns any unsettled reservations.
                self._cleanup_failed = True
                logger.error("shutdown_settlement_failed")
            finally:
                self._queue.task_done()
        tasks = list(self._active.values()) + self._workers
        if self._maintenance:
            tasks.append(self._maintenance)
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        await asyncio.gather(*self._expiry_tasks, return_exceptions=True)
        self._workers.clear()
        self._service.clear_sessions()
        self._events.clear()
        self._session_locks.clear()
        try:
            if self._sandboxes is not None:
                await asyncio.wait_for(self._sandboxes.close(), self._cleanup_timeout_seconds)
        except (TimeoutError, Exception):
            self._cleanup_failed = True

    async def submit(self, *, run: AgentRun, session: AgentSession, screenshot: bytes) -> None:
        if not self.ready or self._queue.full():
            raise AgentQueueFull("queue_full")
        if session.session_id != run.session_id:
            raise AgentSessionClosed("agent session is not active")
        self._service.accept_submission(run)
        item = PendingAgentRun(
            run, bytearray(screenshot), monotonic() + self._queue_timeout_seconds
        )
        try:
            self._queue.put_nowait(item)
            item.expiry_handle = asyncio.get_running_loop().call_at(
                item.deadline, self._schedule_expiry, item
            )
        except BaseException:
            item.erase()
            raise
        self._notify(run.run_id)

    def _schedule_expiry(self, item: PendingAgentRun) -> None:
        task = asyncio.create_task(self._expire_queued(item))
        self._expiry_tasks.add(task)
        task.add_done_callback(self._expiry_finished)

    def _expiry_finished(self, task: asyncio.Task[None]) -> None:
        self._expiry_tasks.discard(task)
        if task.cancelled() or task.exception() is not None:
            self._cleanup_failed = True

    async def _expire_queued(self, item: PendingAgentRun) -> None:
        if item in self._queue.items:
            self._queue.discard(item)
            try:
                await self._fail(item.run.run_id, "queue_timeout", retryable=True)
                await self._finish(item.run.run_id)
            finally:
                self._queue.task_done()

    async def cancel(self, run: AgentRun) -> AgentRun:
        updated = await run_db(self._service.cancel_run, run)
        for item in list(self._queue.items):
            if item.run.run_id == run.run_id:
                self._queue.discard(item)
                try:
                    await self._finish(run.run_id)
                finally:
                    self._queue.task_done()
        task = self._active.get(run.run_id)
        if task is not None and run.run_id not in self._settled and not task.cancelling():
            task.cancel()
        self._notify(run.run_id)
        return updated

    async def events(self, run_id: UUID) -> AsyncGenerator[AgentRun, None]:
        event = asyncio.Event()
        self._events.setdefault(run_id, set()).add(event)
        try:
            while True:
                event.clear()
                run = await run_db(self._service.get_run, run_id)
                if run is None:
                    return
                yield run
                if run.status in _TERMINAL:
                    return
                try:
                    await asyncio.wait_for(event.wait(), timeout=15)
                except TimeoutError:
                    pass
        finally:
            listeners = self._events.get(run_id)
            if listeners is not None:
                listeners.discard(event)
                if not listeners:
                    self._events.pop(run_id, None)

    async def destroy_session(self, session_id: UUID, *, keep_run: UUID | None = None) -> None:
        for item in list(self._queue.items):
            if item.run.session_id == session_id:
                await self.cancel(item.run)
        tasks = []
        for run_id, active_session in list(self._active_sessions.items()):
            if active_session == session_id and run_id != keep_run:
                task = self._active.get(run_id)
                if task:
                    if run_id not in self._settled and not task.cancelling():
                        task.cancel()
                    self._notify(run_id)
                    tasks.append(task)
        await asyncio.gather(*tasks, return_exceptions=True)
        if keep_run is None:
            self._session_locks.pop(session_id, None)

    async def _maintain(self) -> None:
        next_retention = monotonic() + 60
        while True:
            await asyncio.sleep(min(1, self._queue_timeout_seconds))
            await self._check_inflight()
            if monotonic() >= next_retention:
                for session_id in await run_db(self._service.purge_expired):
                    await self.destroy_session(session_id)
                if self._access:
                    await run_db(self._access.purge_expired)
                next_retention = monotonic() + 60

    async def _check_inflight(self) -> None:
        for item in list(self._queue.items):
            if item.deadline <= monotonic():
                await self._expire_queued(item)
                continue
            session = await run_db(self._service.get_session, item.run.session_id)
            if session is None or not await self._session_allowed(session):
                await self.cancel(item.run)
        for run_id, session_id in list(self._active_sessions.items()):
            if run_id in self._settled:
                continue
            session = await run_db(self._service.get_session, session_id)
            if session is None:
                # A read may already have discarded an expired session and all its runs.
                await self.destroy_session(session_id)
            elif not await self._session_allowed(session):
                run = await run_db(self._service.get_run, run_id)
                if run and run.status not in _TERMINAL:
                    await self.cancel(run)

    async def _session_allowed(self, session: AgentSession) -> bool:
        if not self._service.session_is_active(session):
            return False
        if self._access and session.device_id:
            try:
                await run_db(
                    self._access.require_active, session.device_id, session.installation_id
                )
            except AccessDenied:
                return False
        return True

    async def _worker(self) -> None:
        while not self._stopping:
            item = await self._queue.get()
            run_id = item.run.run_id
            try:
                task = asyncio.create_task(self._execute(item))
                self._active[run_id] = task
                self._active_sessions[run_id] = item.run.session_id
                try:
                    await task
                except asyncio.CancelledError:
                    if self._stopping:
                        raise
                except Exception:
                    await self._fail(run_id, "agent_unavailable", retryable=True)
                finally:
                    # A failed task can retain its traceback until the next request.
                    del task
            finally:
                self._active.pop(run_id, None)
                self._active_sessions.pop(run_id, None)
                # Cancellation can interrupt _execute before normal cleanup runs.
                # No later worker needs to share this lock once the session is idle.
                session_id = item.run.session_id
                if session_id not in self._active_sessions.values():
                    self._session_locks.pop(session_id, None)
                try:
                    # A task cancelled before it started never entered _execute's finally.
                    if run_id not in self._settled:
                        await self._finish(run_id)
                finally:
                    self._settled.discard(run_id)
                    item.erase()
                    self._queue.task_done()
                    del item

    async def _execute(self, item: PendingAgentRun) -> None:
        session_id = item.run.session_id
        run_id = item.run.run_id
        lock = self._session_locks.setdefault(session_id, asyncio.Lock())
        usage = ModelUsage(lambda: self._access.start(run_id) if self._access else None)
        token = current_usage.set(usage)
        started = monotonic()
        acquired = False
        queue_wait_ms = round((started - item.deadline + self._queue_timeout_seconds) * 1000)
        sandbox_prepare_ms = 0
        cleanup_ms = 0
        try:
            async with asyncio.timeout(self._run_timeout_seconds):
                await lock.acquire()
                acquired = True
                queue_wait_ms = round(
                    (monotonic() - item.deadline + self._queue_timeout_seconds) * 1000
                )
                run = await run_db(self._service.get_run, run_id)
                session = await run_db(self._service.get_session, session_id)
                if run is None or run.status is not AgentRunStatus.QUEUED:
                    return
                if session is None or not await self._session_allowed(session):
                    await run_db(self._service.cancel_run, run)
                    return
                if item.deadline <= monotonic():
                    await self._fail(run_id, "queue_timeout", retryable=True)
                    return
                run = await run_db(self._service.mark_running, run)
                self._notify(run_id)
                sandbox = None
                if self._sandboxes is not None:
                    preparing = monotonic()
                    try:
                        sandbox = await self._sandboxes.acquire(session_id)
                    finally:
                        sandbox_prepare_ms = round((monotonic() - preparing) * 1000)
                history = await run_db(self._service.get_history, session_id)
                # A slow sandbox startup can outlive a cancellation or the session.
                live = await run_db(self._service.get_run, run_id)
                if live is None or live.status is not AgentRunStatus.RUNNING:
                    return
                if not await self._session_allowed(session):
                    await run_db(self._service.cancel_run, live)
                    return
                decision = await self._agent.analyze(
                    session=session,
                    history=history,
                    screenshot=bytes(item.screenshot),
                    image_media_type=run.image_media_type,
                    sandbox=sandbox,
                )
                item.erase()
                if history:
                    previous = history[-1]
                    previous_run = await run_db(self._service.get_run, previous.run_id)
                    checked = prevent_unsupported_repeat(
                        decision,
                        previous.decision,
                        same_image=previous_run is not None
                        and previous_run.image_sha256 == run.image_sha256,
                    )
                    if checked != decision:
                        usage.rejection = "unchanged_guidance"
                    decision = checked
                latest = await run_db(self._service.get_run, run_id)
                current = await run_db(self._service.get_session, session_id)
                if latest and latest.status not in _TERMINAL and current:
                    if await self._session_allowed(current):
                        await run_db(
                            self._service.complete_run,
                            latest,
                            current,
                            decision,
                            round((monotonic() - started) * 1000),
                        )
                        if decision.safety_stop or decision.status is GuidanceStatus.COMPLETED:
                            # Concurrent cancellation can win. Only discard siblings
                            # after confirming the final result was committed.
                            saved = await run_db(self._service.get_run, run_id)
                            if saved and (
                                saved.error_code == SAFETY_STOP_CODE or saved.result == decision
                            ):
                                await self.destroy_session(session_id, keep_run=run_id)
                    else:
                        await run_db(self._service.cancel_run, latest)
        except asyncio.CancelledError:
            run = await run_db(self._service.get_run, run_id)
            if run:
                await run_db(self._service.cancel_run, run)
            raise
        except TimeoutError:
            await self._fail(run_id, "agent_timeout", retryable=True)
        except ModelCallLimit:
            await self._fail(run_id, "model_call_limit", retryable=True)
        except AccessDenied as error:
            await self._fail(run_id, error.code, retryable=False)
        except Exception:
            await self._fail(run_id, "agent_unavailable", retryable=True)
        finally:
            usage.closed = True
            current_usage.reset(token)
            item.erase()
            try:
                # Let the client see the committed result without waiting for Docker.
                # Keep the worker and session lock until cleanup has actually finished.
                await self._finish(run_id)
                self._settled.add(run_id)
                self._notify(run_id)
            finally:
                if acquired and self._sandboxes is not None:
                    cleaning = monotonic()
                    cleanup = asyncio.create_task(self._sandboxes.destroy(session_id))
                    self._cleanup_tasks.add(cleanup)
                    cleanup.add_done_callback(self._cleanup_finished)
                    try:
                        await asyncio.wait_for(
                            asyncio.shield(cleanup), self._cleanup_timeout_seconds
                        )
                    except (asyncio.CancelledError, Exception):
                        self._cleanup_failed = True
                    finally:
                        cleanup_ms = round((monotonic() - cleaning) * 1000)
                if acquired:
                    lock.release()
            final_run = await run_db(self._service.get_run, run_id)
            self.model_calls += usage.calls
            self.input_tokens += usage.input_tokens
            self.output_tokens += usage.output_tokens
            self.last_duration_ms = round((monotonic() - started) * 1000)
            if final_run and final_run.status is AgentRunStatus.COMPLETED:
                self.completed_count += 1
                self.consecutive_failures = 0
            elif final_run and final_run.status is AgentRunStatus.FAILED:
                self.failed_count += 1
                # A deliberate safety stop is a healthy response for service monitoring.
                if final_run.error_code == SAFETY_STOP_CODE:
                    self.consecutive_failures = 0
                else:
                    self.consecutive_failures += 1
            logger.info(
                "agent_run %s",
                json.dumps(
                    {
                        "status": final_run.status.value if final_run else "expired",
                        "error_code": final_run.error_code if final_run else None,
                        "model_calls": usage.calls,
                        "input_tokens": usage.input_tokens,
                        "output_tokens": usage.output_tokens,
                        "duration_ms": round((monotonic() - started) * 1000),
                        "queue_wait_ms": queue_wait_ms,
                        "sandbox_prepare_ms": sandbox_prepare_ms,
                        "cleanup_ms": cleanup_ms,
                        "engine": usage.engine,
                        "prompt_version": usage.prompt_version,
                        "revisions": usage.revisions,
                        "rejection": usage.rejection,
                        "stages": usage.stages,
                    }
                ),
            )

    def _cleanup_finished(self, task: asyncio.Task[None]) -> None:
        self._cleanup_tasks.discard(task)
        if task.cancelled() or task.exception() is not None:
            self._cleanup_failed = True

    async def _finish(self, run_id: UUID) -> None:
        if self._access:
            await run_db(self._access.finish, run_id)

    async def _fail(self, run_id: UUID, code: str, *, retryable: bool) -> None:
        latest = await run_db(self._service.get_run, run_id)
        if latest and latest.status not in _TERMINAL:
            await run_db(self._service.fail_run, latest, code, retryable=retryable)
        self._notify(run_id)

    def _notify(self, run_id: UUID) -> None:
        listeners = self._events.get(run_id)
        if listeners is not None:
            for event in listeners:
                event.set()
