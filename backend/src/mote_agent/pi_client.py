"""Local Pi engine process management and HTTP client.

The Python shell owns the Android WebSocket, memory, approvals and scheduler.
The Node/Pi engine owns the generic agent loop. They talk over localhost HTTP
with a per-process random bearer token.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import os
import shutil
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

import httpx

from mote_agent.config import Settings

logger = logging.getLogger(__name__)


class PiEngineError(RuntimeError):
    pass


class PiEngineClient:
    def __init__(self, settings: Settings, token: str) -> None:
        self.settings = settings
        self.token = token
        self.base_url = settings.pi_engine_url.rstrip("/")
        self._client = httpx.AsyncClient(timeout=settings.pi_engine_request_timeout_s)
        self._process: asyncio.subprocess.Process | None = None
        self._log_tasks: list[asyncio.Task[None]] = []

    async def start(self) -> None:
        if await self.healthy():
            logger.info("Pi engine already running at %s", self.base_url)
            return
        if await self._public_health():
            raise PiEngineError(
                "a Pi engine is already listening with a different token; "
                "stop it before starting the Python shell"
            )
        if not self.settings.pi_engine_autostart:
            raise PiEngineError(
                f"Pi engine is not reachable at {self.base_url} and autostart is disabled"
            )

        engine_dir = Path(self.settings.pi_engine_dir).expanduser().resolve()
        script = (engine_dir / "dist" / "server.js").resolve()
        if not script.is_file():
            raise PiEngineError(
                f"Pi engine build missing: {script}. "
                f"Run `npm install && npm run build` in {engine_dir}"
            )
        node = shutil.which(self.settings.pi_engine_node)
        if node is None:
            raise PiEngineError(f"Node executable not found: {self.settings.pi_engine_node}")

        parsed = urlsplit(self.base_url)
        host = parsed.hostname or "127.0.0.1"
        port = parsed.port or 8788
        env = os.environ.copy()
        if self.settings.pi_engine_node_options:
            existing = env.get("NODE_OPTIONS", "").strip()
            env["NODE_OPTIONS"] = f"{existing} {self.settings.pi_engine_node_options}".strip()
        env.update(
            {
                "PI_ENGINE_HOST": host,
                "PI_ENGINE_PORT": str(port),
                "PI_ENGINE_TOKEN": self.token,
                "OPENCODE_API_KEY": self.settings.opencode_api_key,
                "OPENCODE_API_BASE": self.settings.opencode_api_base,
            }
        )
        logger.info("starting Pi engine: %s %s", node, script)
        self._process = await asyncio.create_subprocess_exec(
            node,
            str(script),
            cwd=str(engine_dir),
            env=env,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        if self._process.stdout is not None:
            self._log_tasks.append(
                asyncio.create_task(self._drain(self._process.stdout, logging.INFO))
            )
        if self._process.stderr is not None:
            self._log_tasks.append(
                asyncio.create_task(self._drain(self._process.stderr, logging.WARNING))
            )

        deadline = asyncio.get_running_loop().time() + self.settings.pi_engine_startup_timeout_s
        while asyncio.get_running_loop().time() < deadline:
            if self._process.returncode is not None:
                raise PiEngineError(
                    f"Pi engine exited during startup (code {self._process.returncode})"
                )
            if await self.healthy():
                logger.info("Pi engine ready at %s", self.base_url)
                return
            await asyncio.sleep(0.2)
        raise PiEngineError(
            f"Pi engine did not become healthy within {self.settings.pi_engine_startup_timeout_s}s"
        )

    async def run(self, payload: dict[str, Any]) -> dict[str, Any]:
        try:
            response = await self._client.post(
                f"{self.base_url}/v1/run",
                json=payload,
                headers={"Authorization": f"Bearer {self.token}"},
            )
        except httpx.HTTPError as exc:
            raise PiEngineError(f"Pi engine request failed: {exc}") from exc

        try:
            data = response.json()
        except ValueError as exc:
            raise PiEngineError(
                f"Pi engine returned non-JSON (HTTP {response.status_code})"
            ) from exc
        if response.status_code != 200 or not data.get("ok"):
            raise PiEngineError(
                f"Pi engine error (HTTP {response.status_code}): {data.get('error', data)}"
            )
        result = data.get("result")
        if not isinstance(result, dict):
            raise PiEngineError("Pi engine response missing result object")
        return result

    async def healthy(self) -> bool:
        try:
            response = await self._client.get(
                f"{self.base_url}/v1/ping",
                headers={"Authorization": f"Bearer {self.token}"},
                timeout=2.0,
            )
            return response.status_code == 200
        except httpx.HTTPError:
            return False

    async def _public_health(self) -> bool:
        try:
            response = await self._client.get(f"{self.base_url}/health", timeout=2.0)
            return response.status_code == 200
        except httpx.HTTPError:
            return False

    async def stop(self) -> None:
        await self._client.aclose()
        process = self._process
        self._process = None
        if process is not None and process.returncode is None:
            process.terminate()
            try:
                await asyncio.wait_for(process.wait(), timeout=5)
            except TimeoutError:
                process.kill()
                with contextlib.suppress(Exception):
                    await process.wait()
        for task in self._log_tasks:
            task.cancel()
        self._log_tasks.clear()

    async def _drain(self, stream: asyncio.StreamReader, level: int) -> None:
        while True:
            line = await stream.readline()
            if not line:
                return
            text = line.decode("utf-8", errors="replace").rstrip()
            if text:
                logger.log(level, "pi-engine: %s", text)
