import logging
from contextlib import asynccontextmanager
from dataclasses import dataclass

from fastapi import FastAPI, WebSocket

from dot_agent import __version__
from dot_agent.agent import AgentOrigin, AgentRuntime
from dot_agent.config import Settings, get_settings
from dot_agent.connection import ConnectionManager
from dot_agent.gateway import WebSocketGateway
from dot_agent.llm import LLMClient
from dot_agent.memory import MemoryStore, TaskRecord
from dot_agent.scheduler import TaskScheduler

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


def configure_logging(level: str) -> None:
    logging.basicConfig(
        level=getattr(logging, level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or get_settings()
    configure_logging(settings.log_level)

    memory = MemoryStore(settings.db_path)
    llm = LLMClient(settings)
    manager = ConnectionManager(settings)
    scheduler = TaskScheduler(settings, memory)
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
    )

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

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        await memory.connect()
        if not settings.auth_token:
            logger.warning("DOT_AUTH_TOKEN is empty: WebSocket auth is disabled")
        if not llm.configured:
            logger.warning("OPENCODE_API_KEY is empty: LLM calls will fail")
        await manager.start()
        await scheduler.start()
        logger.info(
            "dot-agent %s ready on %s:%s%s",
            __version__,
            settings.host,
            settings.port,
            settings.ws_path,
        )
        try:
            yield
        finally:
            await scheduler.stop()
            await manager.stop()
            await llm.close()
            await memory.close()
            logger.info("dot-agent stopped")

    app = FastAPI(title="Dot Agent", version=__version__, lifespan=lifespan)
    app.state.ctx = context

    @app.get("/health")
    async def health() -> dict[str, object]:
        return {
            "status": "ok",
            "version": __version__,
            "model_fast": settings.fast_model,
            "model_reasoning": settings.reasoning_model,
            "llm_configured": llm.configured,
            "scheduler_running": scheduler.running,
            "mobile_ui_control": settings.enable_mobile_ui_control,
            "scheduler_read_only": settings.scheduler_read_only,
            "approval_timeout_seconds": settings.approval_timeout_seconds,
            "devices": manager.connected_devices(),
        }

    @app.get("/")
    async def root() -> dict[str, str]:
        return {"name": "dot-agent", "ws": settings.ws_path, "docs": "/docs"}

    @app.websocket(settings.ws_path)
    async def websocket_endpoint(websocket: WebSocket) -> None:
        await gateway.endpoint(websocket)

    return app


app = create_app()
