"""Authenticate before consuming images and bound actual streamed body bytes."""

import logging
from collections import OrderedDict, deque
from time import monotonic
from typing import cast
from uuid import UUID

from starlette.datastructures import MutableHeaders
from starlette.responses import JSONResponse
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from guojing.application.agent.io import run_db
from guojing.application.device_access import DeviceAccessService
from guojing.domain.device_access import AccessDenied
from guojing.infrastructure.runtime import API_SOCKET

logger = logging.getLogger(__name__)

AGENT_PATH_PREFIX = "/api/v1/agent/"
DEVICE_PATH_PREFIX = "/api/v1/devices/"
MAX_AGENT_REQUEST_BYTES = 12 * 1024 * 1024


class _BodyTooLarge(Exception):
    pass


class SlidingRateLimit:
    def __init__(self) -> None:
        # Ordered by the last accepted request. Rejections never extend a window.
        self._entries: OrderedDict[str, deque[float]] = OrderedDict()

    def check(self, key: str, limit: int) -> None:
        now = monotonic()
        cutoff = now - 60
        while self._entries and next(iter(self._entries.values()))[-1] <= cutoff:
            self._entries.popitem(last=False)
        values = self._entries.get(key)
        if values is None:
            if len(self._entries) >= 10_000:
                raise AccessDenied("rate_limited", 429, 60)
            values = self._entries[key] = deque()
        while values and values[0] <= cutoff:
            values.popleft()
        if len(values) >= limit:
            raise AccessDenied("rate_limited", 429, max(1, int(60 - now + values[0])))
        values.append(now)
        self._entries.move_to_end(key)


def access_response(error: AccessDenied) -> JSONResponse:
    headers = {"Cache-Control": "no-store", "Pragma": "no-cache"}
    headers["X-Guojing-Error"] = error.code
    if error.retry_after is not None:
        headers["Retry-After"] = str(error.retry_after)
    return JSONResponse(
        status_code=error.status,
        content={"detail": {"code": error.code, "message": "request cannot be accepted"}},
        headers=headers,
    )


def _verified_installation(headers: MutableHeaders) -> UUID:
    values = headers.getlist("x-guojing-installation")
    if len(values) != 1:
        raise AccessDenied("installation_denied")
    try:
        installation = UUID(values[0])
    except ValueError:
        raise AccessDenied("installation_denied") from None
    if str(installation) != values[0] or installation.version != 4:
        raise AccessDenied("installation_denied")
    return installation


class AgentSecurityMiddleware:
    def __init__(self, app: ASGIApp, *, deployed: bool = False) -> None:
        self._app = app
        self._deployed = deployed
        self._rates = SlidingRateLimit()
        self._body_readers = 0

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self._app(scope, receive, send)
            return
        if not self._deployed:
            await self._dispatch(scope, receive, send)
            return
        started = False
        complete = False

        async def respond(message: Message) -> None:
            nonlocal started, complete
            if message["type"] == "http.response.start":
                started = True
            if message["type"] == "http.response.body" and not message.get("more_body", False):
                complete = True
            await send(message)

        try:
            await self._dispatch(scope, receive, respond)
        except Exception:
            # Never hand a traceback containing request data to the server error logger.
            logger.error("family_request_failed")
            if not started:
                await access_response(AccessDenied("service_unavailable", 503))(
                    scope, receive, send
                )
            elif not complete:
                await send({"type": "http.response.body", "body": b"", "more_body": False})

    async def _dispatch(self, scope: Scope, receive: Receive, send: Send) -> None:
        path = str(scope.get("path", ""))
        if self._deployed:
            # The ASGI server address comes from the listening socket, not HTTP Host.
            if scope.get("server") != (str(API_SOCKET), None):
                await access_response(AccessDenied("installation_denied"))(scope, receive, send)
                return
            scope.setdefault("state", {})["local_socket"] = True
        if not path.startswith((AGENT_PATH_PREFIX, DEVICE_PATH_PREFIX)):
            if self._deployed and path not in {"/health", "/ready", "/internal/status"}:
                await access_response(AccessDenied("installation_denied"))(scope, receive, send)
                return
            await self._app(scope, receive, send)
            return
        headers = MutableHeaders(scope=scope)
        is_agent = path.startswith(AGENT_PATH_PREFIX)
        maximum = MAX_AGENT_REQUEST_BYTES if is_agent else 16 * 1024
        try:
            installation = _verified_installation(headers) if self._deployed else None
            scope.setdefault("state", {})["verified_installation"] = installation
            if is_agent:
                access = cast(DeviceAccessService, scope["app"].state.device_access)
                identity = await run_db(access.authenticate, headers.get("authorization", ""))
                if installation is not None and identity.installation_id != installation:
                    raise AccessDenied("installation_denied")
                scope["state"]["device"] = identity
                if scope["method"] == "POST" and path.endswith("/runs"):
                    self._rates.check(f"run:{identity.device_id}", 6)
                if scope["method"] == "POST" and path.rstrip("/").endswith("/sessions"):
                    self._rates.check(f"session:{identity.device_id}", 6)
            else:
                client = scope.get("client")
                source = str(installation) if installation else (client[0] if client else "unknown")
                self._rates.check(f"activate:{source}", 5)
            raw_length = headers.get("content-length")
            if raw_length is not None:
                try:
                    length = int(raw_length)
                except ValueError as error:
                    raise AccessDenied("invalid_content_length", 400) from error
                if length < 0:
                    raise AccessDenied("invalid_content_length", 400)
                if length > maximum:
                    raise AccessDenied("request_too_large", 413)
            if self._body_readers >= 4 and scope["method"] == "POST":
                raise AccessDenied("service_busy", 503, 5)
        except AccessDenied as error:
            await access_response(error)(scope, receive, send)
            return
        size = 0
        too_large = False
        response_started = False

        async def bounded_receive() -> Message:
            nonlocal size, too_large
            message = await receive()
            if message["type"] == "http.request":
                size += len(message.get("body", b""))
                if size > maximum:
                    too_large = True
                    raise _BodyTooLarge
            return message

        async def secure_send(message: Message) -> None:
            nonlocal response_started
            # FastAPI may translate a receive exception to 400. Replace it with 413.
            if too_large:
                return
            if message["type"] == "http.response.start":
                response_started = True
                response_headers = MutableHeaders(scope=message)
                response_headers["Cache-Control"] = "no-store"
                response_headers["Pragma"] = "no-cache"
                response_headers["X-Content-Type-Options"] = "nosniff"
            await send(message)

        counted = scope["method"] == "POST"
        if counted:
            self._body_readers += 1
        try:
            try:
                await self._app(scope, bounded_receive, secure_send)
            except _BodyTooLarge:
                pass
            if too_large and not response_started:
                await access_response(AccessDenied("request_too_large", 413))(scope, receive, send)
        finally:
            if counted:
                self._body_readers -= 1
