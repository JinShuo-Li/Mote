"""Agent runtime backed by the Node/Pi engine, driven by the Python shell."""

from __future__ import annotations

import logging

from mote_agent.agent import AgentOrigin, AgentRuntime, TurnStats, _add_usage
from mote_agent.config import Settings
from mote_agent.connection import Connection, DeviceState
from mote_agent.llm import (
    AgentMode,
    LLMClient,
    LLMError,
    LLMNetworkError,
    LLMTimeoutError,
    ModelChoice,
)
from mote_agent.memory import MemoryStore, TaskRecord
from mote_agent.pi_client import PiEngineClient, PiEngineError
from mote_agent.protocol import UserMessageData, new_message_id
from mote_agent.scheduler import TaskScheduler

logger = logging.getLogger(__name__)

_NETWORK_ERROR_HINTS = (
    "connect timeout",
    "und_err_connect_timeout",
    "fetch failed",
    "econnreset",
    "etimedout",
    "socket hang up",
)


def _is_network_error(message: str) -> bool:
    lowered = message.lower()
    return any(hint in lowered for hint in _NETWORK_ERROR_HINTS)


class PiAgentRuntime(AgentRuntime):
    """Reuse the Python shell's context/approval plumbing, delegate the loop to Pi."""

    def __init__(
        self,
        settings: Settings,
        llm: LLMClient,
        memory: MemoryStore,
        scheduler: TaskScheduler,
        pi_engine: PiEngineClient,
    ) -> None:
        super().__init__(settings, llm, memory, scheduler)
        self.pi = pi_engine

    async def _react_loop(
        self,
        connection: Connection,
        state: DeviceState,
        message: UserMessageData,
        turn_id: str,
        origin: AgentOrigin,
        conversation_id: str,
        stats: TurnStats,
    ) -> tuple[ModelChoice, str]:
        state.last_action_signature = None
        state.input_text_signatures.clear()

        choice = self.router.choose(message.text, has_ui=state.screen is not None)
        logger.info(
            "pi agent mode=%s model=%s reason=%s device=%s origin=%s conv=%s",
            choice.mode,
            choice.model,
            choice.reason,
            state.device_id,
            origin,
            conversation_id,
        )
        system_prompt = await self._pi_system_prompt(state, message, origin, conversation_id)
        tools = self.tools_for(origin)
        payload = {
            "request_id": new_message_id("pi"),
            "device_id": state.device_id,
            "turn_id": turn_id,
            "conversation_id": conversation_id,
            "mode": choice.mode.value,
            "model": choice.model,
            "thinking_level": (
                message.thinking_effort
                or (
                    self.settings.fast_reasoning_effort
                    if choice.mode is AgentMode.FAST
                    else self.settings.reasoning_effort
                )
            ),
            "system_prompt": system_prompt,
            "user_text": message.text,
            # Python owns the tool schema; the Node engine only executes it.
            "tools": [tool["function"] for tool in tools],
            "policy": {
                "mobile_ui": self.settings.enable_mobile_ui_control,
                "read_only": origin == "scheduled_routine" and self.settings.scheduler_read_only,
                "web": self.settings.web_enabled,
                "origin": origin,
            },
            "bridge_url": self.settings.pi_bridge_url,
            "bridge_token": self.pi.token,
            "status_url": self.settings.pi_bridge_url.rsplit("/", 1)[0] + "/status",
            "delta_url": self.settings.pi_bridge_url.rsplit("/", 1)[0] + "/delta",
            "reply_to": message.client_msg_id,
            "timeout_ms": int(self.settings.pi_engine_request_timeout_s * 1000),
        }
        try:
            result = await self.pi.run(payload)
        except PiEngineError as exc:
            detail = str(exc)
            if _is_network_error(detail):
                raise LLMNetworkError(f"Could not reach model service: {detail}") from exc
            # An empty httpx read timeout means the whole run exceeded the
            # Python-side budget; that is a timeout, not a provider 5xx.
            if detail.rstrip().endswith("Pi engine request failed:"):
                raise LLMTimeoutError("Pi engine request timed out") from exc
            raise LLMError(f"Pi engine unavailable: {detail}", retryable=True) from exc

        tool_calls = int(result.get("tool_calls") or 0)
        stats.tool_calls = tool_calls
        stats.steps = tool_calls + 1
        _add_usage(stats, result)

        text = str(result.get("text") or "").strip()
        if not text:
            text = "I couldn't generate a response just now. Please try rephrasing."
        await self._safe_reply(
            connection,
            state.device_id,
            text,
            choice.mode,
            message.client_msg_id,
            "stop",
            conversation_id=conversation_id,
        )
        return choice, "stop"

    async def _pi_system_prompt(
        self,
        state: DeviceState,
        message: UserMessageData,
        origin: AgentOrigin,
        conversation_id: str,
    ) -> str:
        base = await self._build_system_prompt(state, origin)
        summary, _covered = await self.memory.get_summary(state.device_id, conversation_id)
        if summary:
            base += (
                "\n\nSummary of earlier messages in this conversation (for context only):\n"
                f"{summary}\n"
            )
        recent = await self.memory.recent_messages(
            state.device_id, limit=12, conversation_id=conversation_id
        )
        if (
            recent
            and recent[-1].role == "user"
            and recent[-1].content.strip() == message.text.strip()
        ):
            recent = recent[:-1]
        if recent:
            history = "\n".join(f"{item.role}: {item.content[:1000]}" for item in recent[-10:])
            base += f"\n\nRecent conversation (for context only, do not repeat):\n{history}"
        return base

    async def run_scheduled_routine(
        self, task: TaskRecord, origin: AgentOrigin = "scheduled_routine"
    ) -> str:
        if origin != "scheduled_routine":
            logger.warning(
                "Pi run_scheduled_routine origin=%s overridden to scheduled_routine",
                origin,
            )
        origin = "scheduled_routine"
        fallback = f"⏰ {task.name}: {task.prompt}"
        choice = ModelChoice(
            AgentMode.REASONING, self.settings.reasoning_model, "Scheduled briefing"
        )
        system_prompt = await self._routine_system_prompt(task)
        payload = {
            "request_id": new_message_id("pi-routine"),
            "device_id": task.device_id,
            "turn_id": new_message_id("routine"),
            "conversation_id": "briefings",
            "mode": choice.mode.value,
            "model": choice.model,
            "thinking_level": self.settings.reasoning_effort,
            "system_prompt": system_prompt,
            "user_text": (
                "Please generate a concise briefing based on the task above, "
                "in the same language as the task."
            ),
            "tools": [tool["function"] for tool in self.tools_for("scheduled_routine")],
            "policy": {
                "mobile_ui": False,
                "read_only": self.settings.scheduler_read_only,
                "web": self.settings.web_enabled,
                "origin": origin,
            },
            "bridge_url": self.settings.pi_bridge_url,
            "bridge_token": self.pi.token,
            "status_url": self.settings.pi_bridge_url.rsplit("/", 1)[0] + "/status",
            "timeout_ms": int(self.settings.pi_engine_request_timeout_s * 1000),
        }
        try:
            result = await self.pi.run(payload)
        except PiEngineError:
            logger.warning("Pi routine generation failed; using fallback", exc_info=True)
            return await self._persist_briefing(task, fallback)
        text = str(result.get("text") or "").strip()
        return await self._persist_briefing(task, text or fallback)
