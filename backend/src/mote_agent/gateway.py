"""FastAPI WebSocket gateway: authentication, handshake, dispatch, heartbeat."""

from __future__ import annotations

import asyncio
import contextlib
import logging
from collections.abc import Awaitable, Callable

from fastapi import WebSocket
from starlette.websockets import WebSocketDisconnect

from mote_agent.auth import auth_required, bearer_token, device_for_token
from mote_agent.config import Settings
from mote_agent.connection import Connection, ConnectionClosed, ConnectionManager
from mote_agent.protocol import (
    ActionResultData,
    ApprovalResponseData,
    CancelData,
    ClientAckData,
    HelloData,
    ProtocolError,
    UserMessageData,
    normalize_screen_context,
    parse_client_message,
)

logger = logging.getLogger(__name__)

UserMessageHandler = Callable[[Connection, UserMessageData], Awaitable[None]]


class WebSocketGateway:
    def __init__(
        self,
        manager: ConnectionManager,
        settings: Settings,
        on_user_message: UserMessageHandler | None = None,
    ) -> None:
        self.manager = manager
        self.settings = settings
        self.on_user_message = on_user_message

    def set_user_message_handler(self, handler: UserMessageHandler) -> None:
        self.on_user_message = handler

    async def endpoint(self, websocket: WebSocket) -> None:
        ok, bound_device = self._authenticate(websocket)
        if not ok:
            await websocket.accept()
            await websocket.close(code=4004, reason="unauthorized")
            logger.warning("rejected websocket connection: bad token")
            return

        await websocket.accept()
        connection = Connection(websocket, self.settings, self.manager)
        try:
            hello = await self._handshake(connection)
            if hello is None:
                return
            if bound_device and hello.device_id != bound_device:
                await connection.close(4004, "device does not match token")
                logger.warning(
                    "rejected device %s: token is bound to %s",
                    hello.device_id,
                    bound_device,
                )
                return
            await self.manager.bind(connection, hello)
            await self._receive_loop(connection)
        except WebSocketDisconnect:
            pass
        except ConnectionClosed:
            pass
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("websocket handler crashed")
            await self._send_error(connection, "INTERNAL", "Internal server error", retryable=True)
        finally:
            await self.manager.unbind(connection)

    def _authenticate(self, websocket: WebSocket) -> tuple[bool, str | None]:
        provided = bearer_token(websocket.headers.get("authorization", ""))
        if not auth_required(self.settings):
            return True, None
        device = device_for_token(self.settings, provided)
        if device is None:
            return False, None
        return True, device or None

    async def _handshake(self, connection: Connection) -> HelloData | None:
        try:
            raw = await asyncio.wait_for(connection.websocket.receive_text(), timeout=5.0)
        except TimeoutError:
            await connection.close(4003, "hello timeout")
            return None
        except WebSocketDisconnect:
            return None

        try:
            envelope = parse_client_message(raw, self.settings.ws_max_message_bytes)
            if envelope.type != "hello":
                raise ProtocolError("Handshake must start with hello")
            hello = HelloData.model_validate(envelope.data)
        except ProtocolError as exc:
            await self._send_error(connection, exc.code, str(exc))
            await connection.close(4400, "bad handshake")
            return None
        except Exception as exc:
            await self._send_error(connection, "BAD_MESSAGE", f"Invalid hello: {exc}")
            await connection.close(4400, "bad handshake")
            return None

        connection.touch()
        return hello

    async def _receive_loop(self, connection: Connection) -> None:
        while not connection.closed:
            raw = await connection.websocket.receive_text()
            connection.touch()
            if not connection.allow_message():
                await self._send_error(
                    connection, "RATE_LIMITED", "Rate limit exceeded", retryable=True
                )
                await connection.close(4429, "rate limited")
                return
            try:
                envelope = parse_client_message(raw, self.settings.ws_max_message_bytes)
            except ProtocolError as exc:
                await self._send_error(connection, exc.code, str(exc))
                continue
            await self._dispatch(connection, envelope.type, envelope.data)

    async def _dispatch(self, connection: Connection, msg_type: str, data: dict) -> None:
        try:
            if msg_type == "hello":
                await self._send_error(connection, "BAD_MESSAGE", "Handshake already completed")
            elif msg_type == "user_message":
                await self._dispatch_user_message(connection, data)
            elif msg_type == "cancel":
                CancelData.model_validate(data)
                await connection.cancel_agent()
            elif msg_type == "ui_tree":
                self._update_screen(connection, data)
            elif msg_type == "action_result":
                result = ActionResultData.model_validate(data)
                if result.status == "unsupported":
                    logger.info("client ignored unsupported action %s", result.action_id)
                connection.resolve_action(result)
            elif msg_type == "approval_response":
                response = ApprovalResponseData.model_validate(data)
                connection.resolve_approval(response.request_id, response.approved)
            elif msg_type == "client_ack":
                ack = ClientAckData.model_validate(data)
                state = connection.state
                if state is not None:
                    connection.ack(min(ack.seq, state.seq))
            elif msg_type == "ping":
                await connection.send_transient("pong", {"echo": data.get("ts")})
            elif msg_type == "pong":
                connection.touch()
            else:  # pragma: no cover - parse_client_message already filters
                await self._send_error(connection, "BAD_MESSAGE", f"Unhandled message: {msg_type}")
        except (ValueError, ProtocolError) as exc:
            logger.info("invalid %s payload: %s", msg_type, exc)
            await self._send_error(connection, "BAD_MESSAGE", f"Invalid {msg_type} payload: {exc}")
        except ConnectionClosed:
            raise

    async def _dispatch_user_message(self, connection: Connection, data: dict) -> None:
        message = UserMessageData.model_validate(data)
        # A new user instruction supersedes any approval card from the previous
        # turn, even if the previous agent run is still finishing.
        await connection.expire_approvals(reason="superseded")
        if self.on_user_message is None:
            await self._send_error(connection, "INTERNAL", "Agent is not ready yet", retryable=True)
            return
        task = asyncio.create_task(self._run_agent(connection, message))
        connection.tasks.add(task)
        task.add_done_callback(connection.tasks.discard)

    async def _run_agent(self, connection: Connection, message: UserMessageData) -> None:
        assert self.on_user_message is not None
        try:
            await self.on_user_message(connection, message)
        except ConnectionClosed:
            pass
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("agent handler failed")
            await self._send_error(
                connection,
                "INTERNAL",
                "Failed to process instruction. Please try again later.",
                retryable=True,
            )

    def _update_screen(self, connection: Connection, data: dict) -> None:
        state = connection.state
        if state is None:
            return
        if not self.settings.screen_context_enabled:
            return
        if not state.capabilities.get("screen_context"):
            logger.debug("ignoring ui_tree from a client without screen_context capability")
            return
        try:
            state.screen = normalize_screen_context(data, self.settings.ui_max_nodes)
        except ProtocolError as exc:
            logger.info("invalid ui_tree: %s", exc)

    async def _send_error(
        self,
        connection: Connection,
        code: str,
        message: str,
        *,
        retryable: bool = False,
    ) -> None:
        if connection.state is None or connection.closed:
            return
        with contextlib.suppress(ConnectionClosed):
            await connection.send_transient(
                "error",
                {"code": code, "message": message, "retryable": retryable},
            )
