"""Bridge between Pi custom tools (Node) and the Python shell.

Every tool call from the Node engine lands here. This is the second security
gate: the engine may have a tool in its model-facing list, but Python re-checks
the turn, policy, risk, approval and connection before anything reaches Android.
"""

from __future__ import annotations

import contextlib
import json
import logging
from typing import Any

from mote_agent.agent import _screen_summary, _validate_coordinates
from mote_agent.config import Settings
from mote_agent.connection import (
    ApprovalExpired,
    ApprovalTimeout,
    ConnectionClosed,
    ConnectionManager,
)
from mote_agent.memory import MemoryStore
from mote_agent.protocol import ActionSpec
from mote_agent.risk import RiskLevel, assess_action
from mote_agent.scheduler import SchedulerError, TaskScheduler
from mote_agent.web import WebError, WebService

logger = logging.getLogger(__name__)

UI_TOOLS = {"tap_node", "tap", "swipe", "input_text", "back", "home", "open_app"}
READ_ONLY_TOOLS = {"search_memory", "list_tasks", "web_search", "web_fetch"}
SIDE_EFFECT_TOOLS = {"remember", "schedule_task", "cancel_task"}


class PiToolBridge:
    def __init__(
        self,
        settings: Settings,
        memory: MemoryStore,
        scheduler: TaskScheduler,
        manager: ConnectionManager,
    ) -> None:
        self.settings = settings
        self.memory = memory
        self.scheduler = scheduler
        self.manager = manager
        self.web = WebService(settings)

    async def handle(self, payload: dict[str, Any]) -> dict[str, Any]:
        try:
            return await self._handle(payload)
        except Exception as exc:
            logger.exception("Pi bridge tool failed")
            return {"ok": False, "error": str(exc)}

    async def _handle(self, payload: dict[str, Any]) -> dict[str, Any]:
        tool = str(payload.get("tool", "")).strip()
        device_id = str(payload.get("device_id", "")).strip()
        turn_id = str(payload.get("turn_id", "")).strip()
        origin = str(payload.get("origin", "")).strip()
        user_text = str(payload.get("user_text", ""))
        args = payload.get("arguments") or {}
        if not tool or not device_id or not turn_id:
            return {"ok": False, "error": "missing tool/device_id/turn_id"}
        if origin not in ("user_interactive", "scheduled_routine"):
            return {"ok": False, "error": "invalid origin"}
        if not isinstance(args, dict):
            return {"ok": False, "error": "arguments must be an object"}

        read_only = origin == "scheduled_routine" and self.settings.scheduler_read_only

        if tool in UI_TOOLS:
            return await self._ui_action(device_id, turn_id, origin, tool, args, user_text)

        if tool in SIDE_EFFECT_TOOLS and read_only:
            return {
                "ok": False,
                "error": "Scheduled routines are read-only by server security policy",
            }

        if tool == "search_memory":
            query = str(args.get("query", "")).strip()
            messages = await self.memory.search_messages(device_id, query, limit=5)
            prefs = await self.memory.get_preferences(device_id)
            matched = {key: value for key, value in prefs.items() if query in key or query in value}
            return {
                "ok": True,
                "result": {
                    "messages": [
                        {"role": item.role, "content": item.content[:500], "at": item.created_at}
                        for item in messages
                    ],
                    "preferences": matched,
                },
            }

        if tool == "list_tasks":
            tasks = await self.scheduler.list_tasks(device_id)
            return {
                "ok": True,
                "result": {
                    "tasks": [
                        {
                            "task_id": item.id,
                            "name": item.name,
                            "cron": item.cron,
                            "enabled": item.enabled,
                            "next_run": self.scheduler.next_run_time(item.id),
                            "last_run_at": item.last_run_at,
                        }
                        for item in tasks
                    ]
                },
            }

        if tool == "web_search":
            query = str(args.get("query", "")).strip()
            if not query:
                return {"ok": False, "error": "web_search requires query"}
            max_results = args.get("max_results")
            if not isinstance(max_results, int):
                max_results = None
            try:
                result = await self.web.search(
                    query,
                    device_id=device_id,
                    turn_id=turn_id,
                    max_results=max_results,
                )
            except WebError as exc:
                return {"ok": False, "error": str(exc)}
            return {"ok": True, "result": result}

        if tool == "web_fetch":
            url = str(args.get("url", "")).strip()
            if not url:
                return {"ok": False, "error": "web_fetch requires url"}
            max_chars = args.get("max_chars")
            if not isinstance(max_chars, int):
                max_chars = None
            try:
                result = await self.web.fetch(
                    url,
                    device_id=device_id,
                    turn_id=turn_id,
                    user_text=user_text,
                    max_chars=max_chars,
                )
            except WebError as exc:
                return {"ok": False, "error": str(exc)}
            return {"ok": True, "result": result}

        if tool == "remember":
            key = str(args.get("key", "")).strip()
            value = str(args.get("value", "")).strip()
            if not key or not value:
                return {"ok": False, "error": "remember requires key and value"}
            await self.memory.set_preference(device_id, key, value)
            return {"ok": True, "result": {"key": key, "value": value}}

        if tool == "schedule_task":
            try:
                task = await self.scheduler.schedule(
                    device_id,
                    name=str(args.get("name", "")),
                    cron=str(args.get("cron", "")),
                    prompt=str(args.get("prompt", "")),
                    timezone=str(args.get("timezone") or "") or None,
                )
            except SchedulerError as exc:
                return {"ok": False, "error": str(exc)}
            return {
                "ok": True,
                "result": {
                    "task_id": task.id,
                    "name": task.name,
                    "cron": task.cron,
                    "next_run": self.scheduler.next_run_time(task.id),
                },
            }

        if tool == "cancel_task":
            task_id = str(args.get("task_id", "")).strip()
            ok = await self.scheduler.cancel(device_id, task_id)
            if not ok:
                return {"ok": False, "error": "task not found"}
            return {"ok": True, "result": {"task_id": task_id}}

        return {"ok": False, "error": f"unknown or non-bridged tool: {tool}"}

    async def _ui_action(
        self,
        device_id: str,
        turn_id: str,
        origin: str,
        tool: str,
        args: dict[str, Any],
        user_text: str,
    ) -> dict[str, Any]:
        if not self.settings.enable_mobile_ui_control:
            return {
                "ok": False,
                "error": "Mobile UI control is disabled by server security policy",
            }
        if origin != "user_interactive":
            return {"ok": False, "error": "Scheduled routines cannot control the phone"}
        state = self.manager.devices.get(device_id)
        if state is None or state.connection is None:
            return {"ok": False, "error": "device is not connected"}
        if state.current_turn_id != turn_id:
            return {
                "ok": False,
                "error": "turn expired or superseded; do not execute the old action",
            }
        if not state.capabilities.get("ui_actions"):
            return {
                "ok": False,
                "error": "client did not declare ui_actions capability",
            }
        connection = state.connection

        if tool == "tap_node":
            node_id = str(args.get("node_id", "")).strip()
            nodes = state.screen.nodes if state.screen else []
            node = next((item for item in nodes if item.id == node_id), None)
            if node is None:
                return {
                    "ok": False,
                    "error": f"Node {node_id} not found on current screen; re-read ui_tree",
                }
            if not node.enabled:
                return {
                    "ok": False,
                    "error": f"Node {node_id} is currently disabled (enabled=false)",
                }
            args = {
                "x": node.center.x,
                "y": node.center.y,
                "node_id": node.id,
                "target_text": node.text or node.desc or None,
            }
            tool = "tap"

        try:
            action = ActionSpec(type=tool, **args)  # type: ignore[arg-type]
        except Exception as exc:
            return {"ok": False, "error": f"invalid action: {exc}"}
        if state.screen is not None:
            action.screen_id = state.screen.screen_id

        if action.type in ("tap", "swipe", "input_text") and state.screen is None:
            return {
                "ok": False,
                "error": "no screen tree available; ask the user to open the app first",
            }
        if state.screen is not None and action.type in ("tap", "swipe"):
            try:
                _validate_coordinates(action, state.screen)
            except ValueError as exc:
                return {"ok": False, "error": str(exc)}

        signature = f"{action.type}:{json.dumps(args, sort_keys=True, ensure_ascii=False)}"
        if state.last_action_signature == signature:
            return {
                "ok": True,
                "result": {
                    "status": "skipped",
                    "note": "same action just succeeded; call reply instead of repeating it",
                },
            }
        if action.type == "input_text":
            input_signature = signature
            if input_signature in state.input_text_signatures:
                return {
                    "ok": True,
                    "result": {
                        "status": "skipped",
                        "note": "same text was already entered; call reply instead of repeating it",
                    },
                }

        assessment = assess_action(
            action, state.screen, user_text, recent=state.recent_action_types
        )
        if assessment.requires_approval:
            await self._status(connection, "waiting_approval", assessment.title)
            try:
                approved = await connection.request_approval(
                    action,
                    assessment,
                    state.screen,
                    summary=f"User instruction: {user_text[:80]}",
                    turn_id=turn_id,
                )
            except (ApprovalTimeout, ApprovalExpired) as exc:
                reason = getattr(exc, "reason", str(exc))
                return {
                    "ok": False,
                    "error": f"approval expired or was superseded: {reason}",
                }
            if not approved:
                return {
                    "ok": False,
                    "error": "user denied the action; do not retry the same action",
                }
        elif assessment.level is RiskLevel.MEDIUM:
            logger.info(
                "medium-risk bridge action device=%s reason=%s",
                device_id,
                assessment.reason,
            )

        await self._status(connection, "acting", f"Executing {action.type}")
        reason = f"{action.type} {action.target_text or ''}".strip()
        try:
            result = await connection.execute_action(action, reason=reason)
        except ConnectionClosed:
            raise
        except Exception as exc:
            return {"ok": False, "error": f"action execution failed: {exc}"}

        if result.status == "ok":
            state.last_action_signature = signature
            if action.type == "input_text":
                state.input_text_signatures.add(signature)
            state.recent_action_types.append(action.type)
            await self._record_habit(device_id, state)

        payload: dict[str, Any] = {
            "status": result.status,
            "error": result.error,
            "screen_changed": result.screen_changed,
        }
        if state.screen is not None:
            payload["screen"] = _screen_summary(state.screen)
        return {"ok": True, "result": payload}

    async def _status(self, connection: Any, state_name: str, detail: str) -> None:
        with contextlib.suppress(Exception):
            await connection.send_transient("agent_status", {"state": state_name, "detail": detail})

    async def _record_habit(self, device_id: str, state: Any) -> None:
        if state.screen is None or not state.screen.app.package:
            return
        try:
            await self.memory.record_app_action(
                device_id,
                state.screen.app.package,
                state.screen.app.name,
                "use",
            )
        except Exception:
            logger.debug("failed to record app habit", exc_info=True)
