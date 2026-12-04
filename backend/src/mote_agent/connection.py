"""Per-device WebSocket connection state: sequence, outbox, heartbeat, actions."""

from __future__ import annotations

import asyncio
import contextlib
import logging
import time
from collections import OrderedDict, deque
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any

from fastapi import WebSocket

from mote_agent import __version__
from mote_agent.config import Settings
from mote_agent.protocol import (
    BRIEFING_CONVERSATION_ID,
    ActionResultData,
    ActionSpec,
    ApprovalExpiryReason,
    HelloData,
    ScreenContext,
    build_persistent,
    build_transient,
    new_message_id,
    normalize_conversation_id,
    normalize_screen_context,
    utc_now,
)
from mote_agent.risk import RiskAssessment, approval_expires_at, display_action

logger = logging.getLogger(__name__)


class ConnectionClosed(RuntimeError):
    pass


class ActionTimeout(RuntimeError):
    pass


class ApprovalTimeout(RuntimeError):
    pass


class ApprovalExpired(RuntimeError):
    """Pending approval was invalidated (timeout or a newer user turn)."""

    def __init__(self, reason: str = "superseded") -> None:
        super().__init__(f"approval expired: {reason}")
        self.reason = reason


@dataclass
class PendingApproval:
    request_id: str
    turn_id: str
    future: asyncio.Future[bool]
    expires_at: datetime


@dataclass
class DeviceState:
    device_id: str
    seq: int = 0
    outbox: OrderedDict[int, dict[str, Any]] = field(default_factory=OrderedDict)
    last_ack_seq: int = 0
    screen: ScreenContext | None = None
    capabilities: dict[str, bool] = field(default_factory=dict)
    connection: Connection | None = None
    last_action_signature: str | None = None
    input_text_signatures: set[str] = field(default_factory=set)
    current_turn_id: str | None = None
    turn_active: bool = False
    conversation_id: str = "default"
    recent_action_types: deque[str] = field(default_factory=lambda: deque(maxlen=6))
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    agent_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    session_id: str = field(default_factory=lambda: new_message_id("sess"))
    created_at: float = field(default_factory=time.monotonic)

    @property
    def oldest_seq(self) -> int:
        return next(iter(self.outbox), self.seq + 1)


class Connection:
    def __init__(
        self, websocket: WebSocket, settings: Settings, manager: ConnectionManager
    ) -> None:
        self.websocket = websocket
        self.settings = settings
        self.manager = manager
        self.state: DeviceState | None = None
        self.session_id = new_message_id("sess")
        self.last_seen = time.monotonic()
        self.closed = False
        self.tasks: set[asyncio.Task[Any]] = set()
        self._pending_actions: dict[str, asyncio.Future[ActionResultData]] = {}
        self._pending_approvals: dict[str, PendingApproval] = {}
        self._message_times: deque[float] = deque()

    # ------------------------------------------------------------------ lifecycle
    def attach(self, state: DeviceState) -> None:
        self.state = state

    @property
    def device_id(self) -> str | None:
        return self.state.device_id if self.state else None

    def touch(self) -> None:
        self.last_seen = time.monotonic()

    def allow_message(self, limit: int = 40, window_s: float = 10.0) -> bool:
        now = time.monotonic()
        while self._message_times and now - self._message_times[0] > window_s:
            self._message_times.popleft()
        if len(self._message_times) >= limit:
            return False
        self._message_times.append(now)
        return True

    async def close(self, code: int = 1000, reason: str = "") -> None:
        already_closed = self.closed
        self.closed = True
        self._fail_pending(ConnectionClosed(f"connection closed: {reason}"))
        for task in list(self.tasks):
            if task is not asyncio.current_task() and not task.done():
                task.cancel()
        if already_closed:
            return
        try:
            await self.websocket.close(code=code, reason=reason)
        except Exception:  # already closed / disconnected
            logger.debug("websocket close failed", exc_info=True)

    def _fail_pending(self, exc: Exception) -> None:
        futures = [*self._pending_actions.values()]
        futures.extend(pending.future for pending in self._pending_approvals.values())
        for future in futures:
            if not future.done():
                future.set_exception(exc)
        self._pending_actions.clear()
        self._pending_approvals.clear()

    def _require_state(self) -> DeviceState:
        if self.state is None:
            raise ConnectionClosed("device not bound")
        return self.state

    def _ensure_current(self) -> DeviceState:
        state = self._require_state()
        if state.connection is not self or self.closed:
            raise ConnectionClosed("connection replaced or closed")
        return state

    # --------------------------------------------------------------------- sending
    async def send_raw(self, frame: dict[str, Any]) -> None:
        self._ensure_current()
        try:
            await self.websocket.send_json(frame)
        except Exception as exc:
            self.closed = True
            raise ConnectionClosed("websocket send failed") from exc

    async def send_transient(self, msg_type: str, data: dict[str, Any]) -> None:
        await self.send_raw(build_transient(msg_type, data))

    async def send_event(self, msg_type: str, data: dict[str, Any]) -> int:
        """Send a persistent message (seq + outbox) and return its sequence."""
        state = self._ensure_current()
        async with state.send_lock:
            self._ensure_current()
            state.seq += 1
            seq = state.seq
            frame = build_persistent(msg_type, data, seq)
            state.outbox[seq] = frame
            while len(state.outbox) > self.settings.outbox_limit:
                state.outbox.popitem(last=False)
            await self.send_raw(frame)
            return seq

    # -------------------------------------------------------------------- actions
    async def execute_action(
        self, action: ActionSpec, reason: str = "", timeout_ms: int = 15_000
    ) -> ActionResultData:
        self._ensure_current()
        action_id = new_message_id("act")
        future: asyncio.Future[ActionResultData] = asyncio.get_running_loop().create_future()
        self._pending_actions[action_id] = future
        try:
            await self.send_event(
                "action",
                {
                    "action_id": action_id,
                    "timeout_ms": timeout_ms,
                    "reason": reason,
                    "action": action.to_wire(),
                },
            )
            try:
                return await asyncio.wait_for(future, timeout_ms / 1000 + 3)
            except TimeoutError as exc:
                raise ActionTimeout(f"Action timed out: {action.type}") from exc
        finally:
            self._pending_actions.pop(action_id, None)

    async def request_approval(
        self,
        action: ActionSpec,
        risk: RiskAssessment,
        screen: ScreenContext | None,
        summary: str = "",
        *,
        turn_id: str,
    ) -> bool:
        timeout = self.settings.approval_timeout_seconds
        request_id = new_message_id("apr")
        future: asyncio.Future[bool] = asyncio.get_running_loop().create_future()
        expires_at = approval_expires_at(timeout)
        self._pending_approvals[request_id] = PendingApproval(
            request_id=request_id,
            turn_id=turn_id,
            future=future,
            expires_at=expires_at,
        )
        try:
            await self.send_event(
                "approval_request",
                {
                    "request_id": request_id,
                    "turn_id": turn_id,
                    "risk_level": risk.level.value,
                    "title": risk.title,
                    "reason": risk.reason,
                    "action": display_action(action, screen),
                    "summary": summary,
                    "expires_at": expires_at.isoformat(timespec="seconds").replace("+00:00", "Z"),
                    "timeout_s": timeout,
                },
            )
            try:
                return await asyncio.wait_for(future, timeout)
            except TimeoutError as exc:
                await self._notify_approval_expired(request_id, turn_id, "timeout")
                raise ApprovalTimeout("Approval timed out and was treated as denied.") from exc
        finally:
            self._pending_approvals.pop(request_id, None)

    async def _notify_approval_expired(
        self, request_id: str, turn_id: str, reason: ApprovalExpiryReason
    ) -> None:
        messages = {
            "timeout": "Approval expired; action cancelled.",
            "superseded": "Superseded by a new instruction; action cancelled.",
            "disconnected": "Connection lost; approval invalidated.",
        }
        with contextlib.suppress(ConnectionClosed):
            await self.send_event(
                "approval_expired",
                {
                    "request_id": request_id,
                    "turn_id": turn_id,
                    "reason": reason,
                    "message": messages.get(reason, "Approval invalidated; action cancelled."),
                },
            )

    async def expire_approvals(
        self,
        reason: ApprovalExpiryReason = "superseded",
        *,
        except_turn_id: str | None = None,
    ) -> int:
        """Invalidate pending approvals and notify the client.

        A new user turn calls this with ``reason="superseded"`` so an old
        approval card can never be applied to a later instruction.
        """
        expired: list[PendingApproval] = []
        for request_id, pending in list(self._pending_approvals.items()):
            if except_turn_id is not None and pending.turn_id == except_turn_id:
                continue
            self._pending_approvals.pop(request_id, None)
            expired.append(pending)

        for pending in expired:
            await self._notify_approval_expired(pending.request_id, pending.turn_id, reason)
            if not pending.future.done():
                pending.future.set_exception(ApprovalExpired(reason))
        return len(expired)

    async def cancel_agent(self) -> int:
        """Cancel this connection's active agent runs and invalidate approvals."""
        await self.expire_approvals(reason="superseded")
        current = asyncio.current_task()
        tasks = [task for task in self.tasks if task is not current and not task.done()]
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)
        await self.send_transient(
            "agent_status", {"state": "idle", "detail": "Stopped current task"}
        )
        return len(tasks)

    def resolve_action(self, result: ActionResultData) -> bool:
        if result.ui_tree:
            try:
                self._require_state().screen = normalize_screen_context(
                    result.ui_tree, self.settings.ui_max_nodes
                )
            except Exception:
                logger.debug("invalid ui_tree in action_result", exc_info=True)
        future = self._pending_actions.pop(result.action_id, None)
        if future is None or future.done():
            logger.info("ignoring action_result for unknown/expired action %s", result.action_id)
            return False
        future.set_result(result)
        return True

    def resolve_approval(self, request_id: str, approved: bool) -> bool:
        pending = self._pending_approvals.pop(request_id, None)
        if pending is None or pending.future.done():
            logger.info("ignoring approval_response for unknown/expired request %s", request_id)
            return False
        pending.future.set_result(approved)
        return True

    def ack(self, seq: int) -> None:
        state = self._require_state()
        state.last_ack_seq = max(state.last_ack_seq, seq)
        for item_seq in list(state.outbox):
            if item_seq <= state.last_ack_seq:
                state.outbox.pop(item_seq, None)


class ConnectionManager:
    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self._devices: dict[str, DeviceState] = {}
        self._lock = asyncio.Lock()
        self._heartbeat_task: asyncio.Task[None] | None = None

    @property
    def devices(self) -> dict[str, DeviceState]:
        return self._devices

    async def start(self) -> None:
        if self._heartbeat_task is None:
            self._heartbeat_task = asyncio.create_task(self._heartbeat_loop())

    async def stop(self) -> None:
        if self._heartbeat_task is not None:
            self._heartbeat_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._heartbeat_task
            self._heartbeat_task = None
        for state in list(self._devices.values()):
            if state.connection is not None:
                await state.connection.close(1001, "server shutdown")

    async def bind(self, connection: Connection, hello: HelloData) -> DeviceState:
        old: Connection | None = None
        async with self._lock:
            state = self._devices.get(hello.device_id)
            if state is None:
                state = DeviceState(hello.device_id)
                self._devices[hello.device_id] = state
            old = state.connection
            state.connection = connection
            state.capabilities = dict(hello.capabilities)
            state.last_ack_seq = max(state.last_ack_seq, hello.last_received_seq)
            state.conversation_id = normalize_conversation_id(hello.conversation_id)
            connection.attach(state)

        if old is not None and old is not connection and not old.closed:
            asyncio.create_task(old.close(4001, "replaced by a new connection"))

        resume_required = (
            hello.last_received_seq > state.seq or hello.last_received_seq < state.oldest_seq - 1
        )
        hello_data = {
            "session_id": state.session_id,
            "server_version": __version__,
            "server_time": utc_now(),
            "heartbeat_interval_s": self.settings.heartbeat_interval_s,
            "last_seq": state.seq,
            "oldest_seq": state.oldest_seq,
            "resume_required": resume_required,
        }
        async with state.send_lock:
            if state.connection is not connection:
                return state
            try:
                await connection.send_transient("server_hello", hello_data)
                for seq, frame in list(state.outbox.items()):
                    if seq > hello.last_received_seq:
                        await connection.send_raw(frame)
            except ConnectionClosed:
                logger.info("device %s disconnected during handshake", hello.device_id)
        logger.info(
            "device %s connected (new=%s, resume=%s, last_seq=%s)",
            hello.device_id,
            old is None,
            resume_required,
            state.seq,
        )
        return state

    async def unbind(self, connection: Connection) -> None:
        state = connection.state
        if state is not None and state.connection is connection:
            state.connection = None
        await connection.close(1000, "bye")
        if state is not None:
            logger.info("device %s disconnected", state.device_id)

    async def _get_or_create_state(self, device_id: str) -> DeviceState:
        async with self._lock:
            state = self._devices.get(device_id)
            if state is None:
                state = DeviceState(device_id)
                self._devices[device_id] = state
            return state

    async def push_proactive(
        self,
        device_id: str,
        *,
        text: str,
        task_id: str | None = None,
        kind: str = "briefing",
        title: str = "",
    ) -> int:
        data = {
            "message_id": new_message_id("push"),
            "conversation_id": BRIEFING_CONVERSATION_ID,
            "task_id": task_id,
            "kind": kind,
            "title": title,
            "text": text,
        }
        state = await self._get_or_create_state(device_id)
        async with state.send_lock:
            state.seq += 1
            seq = state.seq
            frame = build_persistent("proactive_push", data, seq)
            state.outbox[seq] = frame
            while len(state.outbox) > self.settings.outbox_limit:
                state.outbox.popitem(last=False)
            connection = state.connection
            if connection is not None and not connection.closed:
                try:
                    await connection.send_raw(frame)
                except ConnectionClosed:
                    logger.info("device %s offline; proactive push queued", device_id)
            return seq

    def connected_devices(self) -> list[dict[str, Any]]:
        result: list[dict[str, Any]] = []
        for state in self._devices.values():
            connection = state.connection
            if connection is None or connection.closed:
                continue
            result.append(
                {
                    "device_id": state.device_id,
                    "session_id": state.session_id,
                    "last_seq": state.seq,
                    "last_ack_seq": state.last_ack_seq,
                    "ui_screen_id": state.screen.screen_id if state.screen else None,
                }
            )
        return result

    async def _heartbeat_loop(self) -> None:
        interval = max(5.0, self.settings.heartbeat_interval_s)
        while True:
            await asyncio.sleep(interval)
            now = time.monotonic()
            for state in list(self._devices.values()):
                connection = state.connection
                if connection is None or connection.closed:
                    continue
                try:
                    if now - connection.last_seen > self.settings.heartbeat_timeout_s:
                        logger.warning("device %s heartbeat timeout", state.device_id)
                        if state.connection is connection:
                            state.connection = None
                        await connection.close(4002, "heartbeat timeout")
                    else:
                        await connection.send_transient("ping", {"ts": int(time.time() * 1000)})
                except ConnectionClosed:
                    pass
                except Exception:
                    logger.exception("heartbeat error for device %s", state.device_id)
