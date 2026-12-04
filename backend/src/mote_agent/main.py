import asyncio
import logging
import secrets
import shutil
import time
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import Any

from fastapi import FastAPI, HTTPException, Request, WebSocket

from mote_agent import __version__
from mote_agent.agent import AgentOrigin, AgentRuntime, tool_status_text
from mote_agent.auth import auth_required, bearer_token, device_for_token
from mote_agent.config import Settings, get_settings
from mote_agent.connection import ConnectionManager
from mote_agent.gateway import WebSocketGateway
from mote_agent.llm import LLMClient
from mote_agent.memory import MemoryStore, StoredMessage, TaskRecord
from mote_agent.pi_bridge import PiToolBridge
from mote_agent.pi_client import PiEngineClient
from mote_agent.pi_runtime import PiAgentRuntime
from mote_agent.protocol import normalize_conversation_id
from mote_agent.scheduler import TaskScheduler

logger = logging.getLogger(__name__)


@dataclass
class AppContext:
    settings: Settings
    memory: MemoryStore
    llm: LLMClient
    manager: ConnectionManager
    scheduler: TaskScheduler
    agent: AgentRuntime
    gateway: WebSocketGateway
    pi_engine: PiEngineClient
    pi_bridge: PiToolBridge
    pi_token: str
    engine: str
    started_at: float


def configure_logging(level: str) -> None:
    logging.basicConfig(
        level=getattr(logging, level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )


def resolve_engine(settings: Settings) -> str:
    """Turn ``auto`` into a concrete engine based on the local build output."""
    if settings.agent_engine != "auto":
        return settings.agent_engine
    server = settings.pi_engine_dir / "dist" / "server.js"
    if not server.is_file():
        return "python"
    if shutil.which(settings.pi_engine_node) is None:
        logger.warning(
            "Pi engine build exists but %r is missing; using Python",
            settings.pi_engine_node,
        )
        return "python"
    return "pi"


def _message_payload(item: StoredMessage) -> dict[str, Any]:
    return {
        "id": item.id,
        "role": item.role,
        "text": item.content,
        "mode": item.mode,
        "at": item.created_at,
    }


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or get_settings()
    configure_logging(settings.log_level)

    engine = resolve_engine(settings)
    memory = MemoryStore(settings.db_path)
    llm = LLMClient(settings)
    manager = ConnectionManager(settings)
    scheduler = TaskScheduler(settings, memory)
    pi_token = settings.pi_engine_token or secrets.token_hex(24)
    pi_engine = PiEngineClient(settings, pi_token)
    pi_bridge = PiToolBridge(settings, memory, scheduler, manager)
    if engine == "pi":
        agent: AgentRuntime = PiAgentRuntime(settings, llm, memory, scheduler, pi_engine)
    else:
        agent = AgentRuntime(settings, llm, memory, scheduler)
    gateway = WebSocketGateway(manager, settings, on_user_message=agent.handle_user_message)
    context = AppContext(
        settings=settings,
        memory=memory,
        llm=llm,
        manager=manager,
        scheduler=scheduler,
        agent=agent,
        gateway=gateway,
        pi_engine=pi_engine,
        pi_bridge=pi_bridge,
        pi_token=pi_token,
        engine=engine,
        started_at=time.time(),
    )

    def device_from_request(request: Request) -> str:
        """Resolve the caller's device id from the token.

        Device tokens bind the identity. The legacy shared token only proves
        "a trusted client", so those callers must name the device explicitly
        with ``X-Mote-Device``.
        """

        if not auth_required(settings):
            device = request.headers.get("x-mote-device", "").strip()
            if not device:
                raise HTTPException(status_code=400, detail="missing X-Mote-Device")
            return device
        token = bearer_token(request.headers.get("authorization", ""))
        bound = device_for_token(settings, token)
        if bound is None:
            raise HTTPException(status_code=401, detail="unauthorized")
        if bound:
            return bound
        device = request.headers.get("x-mote-device", "").strip()
        if not device:
            raise HTTPException(status_code=400, detail="shared token requires X-Mote-Device")
        return device

    async def on_task_fire(task: TaskRecord, origin: AgentOrigin) -> None:
        text = await agent.run_scheduled_routine(task, origin=origin)
        await manager.push_proactive(
            task.device_id,
            text=text,
            task_id=task.id,
            kind="briefing",
            title=task.name,
        )

    scheduler.on_fire = on_task_fire

    async def retention_loop() -> None:
        while True:
            try:
                removed = await memory.prune_history(settings.history_retention_days)
                if removed:
                    logger.info("history retention removed %s rows", removed)
            except Exception:
                logger.exception("history retention failed")
            await asyncio.sleep(6 * 3600)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        await memory.connect()
        if engine == "pi":
            await pi_engine.start()
            logger.info("agent engine: pi (Node/Pi core)")
        else:
            logger.info("agent engine: python (in-process loop)")
        if not auth_required(settings):
            logger.warning("no auth token configured: WebSocket/HTTP auth is disabled")
        elif settings.device_tokens:
            logger.info("auth: %s device tokens", len(settings.device_tokens))
        if not llm.configured:
            logger.warning("OPENCODE_API_KEY is empty: LLM calls will fail")
        await manager.start()
        await scheduler.start()
        retention_task: asyncio.Task[None] | None = None
        if settings.history_retention_days > 0:
            retention_task = asyncio.create_task(retention_loop())
        logger.info(
            "mote-agent %s ready on %s:%s%s",
            __version__,
            settings.host,
            settings.port,
            settings.ws_path,
        )
        try:
            yield
        finally:
            if retention_task is not None:
                retention_task.cancel()
            await pi_engine.stop()
            await scheduler.stop()
            await manager.stop()
            await llm.close()
            await memory.close()
            logger.info("mote-agent stopped")

    app = FastAPI(title="Mote Agent", version=__version__, lifespan=lifespan)
    app.state.ctx = context

    @app.get("/health")
    async def health() -> dict[str, str]:
        """Liveness probe only: no configuration or device details."""
        return {"status": "ok", "version": __version__}

    @app.get("/status")
    async def status(request: Request) -> dict[str, object]:
        device = device_from_request(request)
        return {
            "version": __version__,
            "engine": engine,
            "uptime_s": int(time.time() - context.started_at),
            "model_fast": settings.fast_model,
            "model_reasoning": settings.reasoning_model,
            "llm_configured": llm.configured,
            "scheduler_running": scheduler.running,
            "pi_engine_ready": await pi_engine.healthy() if engine == "pi" else False,
            "mobile_ui_control": settings.enable_mobile_ui_control,
            "screen_context_enabled": settings.screen_context_enabled,
            "web_enabled": settings.web_enabled,
            "web_proxy_configured": bool(settings.web_proxy),
            "scheduler_read_only": settings.scheduler_read_only,
            "approval_timeout_seconds": settings.approval_timeout_seconds,
            "action_approval_enabled": settings.action_approval_enabled,
            "history_retention_days": settings.history_retention_days,
            "auth": {
                "device_tokens": len(settings.device_tokens),
                "shared_token": bool(settings.auth_token),
            },
            "device_id": device,
            "devices": manager.connected_devices(),
            "metrics": await memory.metrics_summary(device),
        }

    @app.get("/history/conversations")
    async def history_conversations(request: Request, limit: int = 50) -> dict[str, object]:
        device = device_from_request(request)
        return {
            "device_id": device,
            "conversations": await memory.list_conversations(device, limit=limit),
        }

    @app.get("/history")
    async def history(
        request: Request,
        conversation_id: str = "default",
        limit: int = 200,
        before_id: int | None = None,
    ) -> dict[str, object]:
        device = device_from_request(request)
        conversation = normalize_conversation_id(conversation_id)
        messages = await memory.conversation_messages(
            device, conversation, limit=limit, before_id=before_id
        )
        return {
            "device_id": device,
            "conversation_id": conversation,
            "messages": [_message_payload(item) for item in messages],
        }

    @app.get("/history/export")
    async def history_export(request: Request) -> dict[str, object]:
        device = device_from_request(request)
        return {
            "device_id": device,
            "messages": await memory.export_messages(device),
        }

    @app.delete("/history")
    async def history_delete(
        request: Request, conversation_id: str | None = None
    ) -> dict[str, object]:
        device = device_from_request(request)
        if conversation_id is None:
            return {"removed": await memory.delete_all_messages(device)}
        conversation = normalize_conversation_id(conversation_id)
        return {
            "conversation_id": conversation,
            "removed": await memory.delete_conversation(device, conversation),
        }

    @app.get("/")
    async def root() -> dict[str, str]:
        return {"name": "mote-agent", "ws": settings.ws_path, "docs": "/docs"}

    @app.post("/internal/pi/tool")
    async def pi_tool(payload: dict[str, Any], request: Request) -> dict[str, Any]:
        token = request.headers.get("x-pi-engine-token", "")
        if not pi_token or not secrets.compare_digest(token, pi_token):
            raise HTTPException(status_code=403, detail="forbidden")
        return await pi_bridge.handle(payload)

    @app.post("/internal/pi/status")
    async def pi_status(payload: dict[str, Any], request: Request) -> dict[str, Any]:
        """Progress pings from the Node engine (tool start), shown on the phone."""
        token = request.headers.get("x-pi-engine-token", "")
        if not pi_token or not secrets.compare_digest(token, pi_token):
            raise HTTPException(status_code=403, detail="forbidden")
        device_id = str(payload.get("device_id", ""))
        turn_id = str(payload.get("turn_id", ""))
        tool = str(payload.get("tool", ""))
        state = manager.devices.get(device_id)
        if (
            state is not None
            and state.connection is not None
            and state.turn_active
            and state.current_turn_id == turn_id
        ):
            try:
                await state.connection.send_transient(
                    "agent_status",
                    {"state": "thinking", "detail": tool_status_text(tool)},
                )
            except Exception:
                logger.debug("pi status forward failed", exc_info=True)
        return {"ok": True}

    @app.post("/internal/pi/delta")
    async def pi_delta(payload: dict[str, Any], request: Request) -> dict[str, Any]:
        """Streaming text delta from the Node engine, forwarded as transient WS frame."""
        token = request.headers.get("x-pi-engine-token", "")
        if not pi_token or not secrets.compare_digest(token, pi_token):
            raise HTTPException(status_code=403, detail="forbidden")
        device_id = str(payload.get("device_id", ""))
        turn_id = str(payload.get("turn_id", ""))
        delta = str(payload.get("delta", ""))
        if not delta:
            return {"ok": True}
        state = manager.devices.get(device_id)
        if (
            state is not None
            and state.connection is not None
            and state.turn_active
            and state.current_turn_id == turn_id
        ):
            try:
                await state.connection.send_transient(
                    "agent_reply_delta",
                    {
                        "conversation_id": str(payload.get("conversation_id") or "default"),
                        "reply_to": payload.get("reply_to"),
                        "delta": delta,
                        "reset": bool(payload.get("reset", False)),
                    },
                )
            except Exception:
                logger.debug("pi delta forward failed", exc_info=True)
        return {"ok": True}

    @app.websocket(settings.ws_path)
    async def websocket_endpoint(websocket: WebSocket) -> None:
        await gateway.endpoint(websocket)

    return app


app = create_app()
