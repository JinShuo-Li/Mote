import json

import httpx
import pytest

from mote_agent.config import Settings
from mote_agent.pi_client import PiEngineClient, PiEngineError


def _settings() -> Settings:
    return Settings(_env_file=None, pi_engine_token="test-token")


async def test_client_run_returns_result():
    settings = _settings()
    client = PiEngineClient(settings, "test-token")

    async def handler(request: httpx.Request) -> httpx.Response:
        assert request.headers["authorization"] == "Bearer test-token"
        body = json.loads(request.content)
        assert body["request_id"] == "req-1"
        return httpx.Response(200, json={"ok": True, "result": {"text": "hi"}})

    await client._client.aclose()
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    try:
        result = await client.run({"request_id": "req-1"})
        assert result["text"] == "hi"
    finally:
        await client.stop()


async def test_client_run_raises_on_engine_error():
    settings = _settings()
    client = PiEngineClient(settings, "test-token")

    async def handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(500, json={"ok": False, "error": "boom"})

    await client._client.aclose()
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    try:
        with pytest.raises(PiEngineError, match="boom"):
            await client.run({"request_id": "req-2"})
    finally:
        await client.stop()


async def test_client_health():
    settings = _settings()
    client = PiEngineClient(settings, "test-token")

    async def handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"status": "ok"})

    await client._client.aclose()
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    try:
        assert await client.healthy() is True
    finally:
        await client.stop()
