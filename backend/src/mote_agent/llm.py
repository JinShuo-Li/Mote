"""OpenCode Go (OpenAI-compatible) client and dual-model routing."""

from __future__ import annotations

import logging
from dataclasses import dataclass
from enum import StrEnum
from typing import Any

import openai
from openai import AsyncOpenAI
from openai.types.chat import ChatCompletion

from mote_agent import __version__
from mote_agent.config import Settings

logger = logging.getLogger(__name__)


class AgentMode(StrEnum):
    FAST = "fast"
    REASONING = "reasoning"


@dataclass(frozen=True, slots=True)
class ModelChoice:
    mode: AgentMode
    model: str
    reason: str


class LLMError(RuntimeError):
    def __init__(self, message: str, *, retryable: bool = True) -> None:
        super().__init__(message)
        self.retryable = retryable


class LLMTimeoutError(LLMError):
    pass


class LLMNetworkError(LLMError):
    """DNS/TCP/TLS failure: the model endpoint could not be reached."""


class ModelRouter:
    """Pick a fast screen-decision model or the reasoning model.

    The fast path is for short, concrete UI instructions with a fresh screen
    tree. Anything long, multi-step, or analytical goes to the reasoning model.
    """

    COMPLEX_HINTS = (
        "分析",
        "规划",
        "计划",
        "安排",
        "对比",
        "比较",
        "总结",
        "整理",
        "排查",
        "诊断",
        "为什么",
        "原因",
        "方案",
        "步骤",
        "流程",
        "写一份",
        "生成",
        "调研",
        "搜索",
        "查一下",
        "多个",
        "分别",
        "优化",
        "设计",
        "策略",
        "评估",
        "计算",
        "推理",
        "plan",
        "analy",
        "compare",
        "research",
        "debug",
        "why",
        "step by step",
        "design",
        "evaluate",
    )
    MULTI_STEP_HINTS = (
        "然后",
        "接着",
        "之后",
        "最后",
        "并且",
        "同时",
        "先",
        "第一步",
        "第二步",
        "再帮我",
    )
    UI_HINTS = (
        "点击",
        "点一下",
        "点开",
        "点按",
        "打开",
        "输入",
        "滑动",
        "滚动",
        "返回",
        "回桌面",
        "搜索",
        "发送",
        "关闭",
        "切到",
        "切换到",
        "tap",
        "click",
        "open",
        "type",
        "swipe",
        "scroll",
        "press",
    )

    def __init__(self, fast_model: str, reasoning_model: str) -> None:
        self.fast_model = fast_model
        self.reasoning_model = reasoning_model

    def choose(
        self,
        text: str,
        *,
        explicit: AgentMode | str | None = None,
        has_ui: bool = False,
    ) -> ModelChoice:
        if explicit is not None:
            mode = AgentMode(explicit)
            return ModelChoice(mode, self._model_for(mode), "Specified by client/caller")

        text = text.strip()
        score = 0
        hints: list[str] = []

        length = len(text)
        if length >= 160:
            score += 2
            hints.append("Long instruction")
        elif length >= 80:
            score += 1
            hints.append("Moderate instruction")

        lowered = text.lower()
        matched = [hint for hint in self.COMPLEX_HINTS if hint in lowered]
        if matched:
            score += 2
            hints.append(f"Complex intent ({matched[0]})")

        multi = [hint for hint in self.MULTI_STEP_HINTS if hint in lowered]
        if multi:
            score += 1
            hints.append("Multi-step")

        # Screen-local actions should use the fast model even when the
        # request is phrased as a longer sentence; waiting for the reasoning
        # model is the main source of "Mote is slow" feedback.
        ui_intent = any(hint in lowered for hint in self.UI_HINTS)
        if has_ui and ui_intent and not multi and length <= 100:
            return ModelChoice(
                AgentMode.FAST,
                self.fast_model,
                "On-screen action",
            )

        if has_ui and length <= 60 and score == 0:
            score -= 1
            hints.append("Has screen context")

        if score >= 1:
            return ModelChoice(
                AgentMode.REASONING,
                self.reasoning_model,
                ", ".join(hints) or "Complex instruction",
            )
        return ModelChoice(
            AgentMode.FAST,
            self.fast_model,
            ", ".join(hints) or "Simple / on-screen instruction",
        )

    def _model_for(self, mode: AgentMode) -> str:
        return self.fast_model if mode is AgentMode.FAST else self.reasoning_model


class LLMClient:
    def __init__(self, settings: Settings) -> None:
        self._settings = settings
        self._client = AsyncOpenAI(
            api_key=settings.opencode_api_key or "missing",
            base_url=settings.opencode_api_base.rstrip("/"),
            timeout=settings.llm_timeout_s,
            max_retries=1,
            default_headers={"User-Agent": f"mote-agent/{__version__}"},
        )

    @property
    def configured(self) -> bool:
        return bool(self._settings.opencode_api_key)

    async def complete(
        self,
        *,
        choice: ModelChoice,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None = None,
        session_id: str | None = None,
        max_tokens: int | None = None,
    ) -> ChatCompletion:
        if not self.configured:
            raise LLMError("OPENCODE_API_KEY is not configured", retryable=False)

        kwargs: dict[str, Any] = {
            "model": choice.model,
            "messages": messages,
            "max_tokens": max_tokens or self._settings.llm_max_tokens,
            "extra_headers": {
                "x-opencode-session": session_id or "mote-agent",
            },
        }
        if choice.mode is AgentMode.FAST:
            kwargs["temperature"] = 0.2
            kwargs["reasoning_effort"] = self._settings.fast_reasoning_effort
        else:
            kwargs["reasoning_effort"] = self._settings.reasoning_effort
        if tools:
            kwargs["tools"] = tools
            kwargs["tool_choice"] = "auto"

        try:
            return await self._client.chat.completions.create(**kwargs)
        except openai.APITimeoutError as exc:
            raise LLMTimeoutError("Model request timed out") from exc
        except openai.APIConnectionError as exc:
            raise LLMNetworkError("Could not reach model service") from exc
        except openai.APIStatusError as exc:
            retryable = exc.status_code >= 500 or exc.status_code == 429
            logger.warning("LLM HTTP %s: %s", exc.status_code, exc.message)
            raise LLMError(
                f"Model service returned HTTP {exc.status_code}", retryable=retryable
            ) from exc
        except openai.OpenAIError as exc:
            raise LLMError(f"Model request failed: {exc}") from exc

    async def close(self) -> None:
        await self._client.close()
