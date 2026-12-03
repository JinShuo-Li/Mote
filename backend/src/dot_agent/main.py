import logging

from fastapi import FastAPI

from dot_agent import __version__
from dot_agent.config import Settings, get_settings


def configure_logging(level: str) -> None:
    logging.basicConfig(
        level=getattr(logging, level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or get_settings()
    configure_logging(settings.log_level)

    app = FastAPI(title="Dot Agent", version=__version__)
    app.state.settings = settings

    @app.get("/health")
    async def health() -> dict[str, object]:
        return {
            "status": "ok",
            "version": __version__,
            "model_fast": settings.fast_model,
            "model_reasoning": settings.reasoning_model,
        }

    return app


app = create_app()
