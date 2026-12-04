import copy
import json
from collections import deque
from types import SimpleNamespace

import pytest

from mote_agent.agent import AgentRuntime
from mote_agent.config import Settings
from mote_agent.connection import DeviceState
from mote_agent.llm import AgentMode, ModelChoice
from mote_agent.memory import MemoryStore, TaskRecord
from mote_agent.protocol import (
    ActionResultData,
    ActionSpec,
    ForegroundApp,
    NodeCenter,
    ScreenContext,
    UINode,
    UserMessageData,
)
from mote_agent.scheduler import TaskScheduler


class FakeFunction:
    def __init__(self, name: str, args: dict) -> None:
        self.name = name
        self.arguments = json.dumps(args, ensure_ascii=False)


class FakeToolCall:
    def __init__(self, call_id: str, name: str, args: dict) -> None:
        self.id = call_id
        self.type = "function"
        self.function = FakeFunction(name, args)

    def model_dump(self) -> dict:
        return {
            "id": self.id,
            "type": "function",
            "function": {
                "name": self.function.name,
                "arguments": self.function.arguments,
            },
        }


class FakeLLM:
    configured = True

    def __init__(self, responses: list) -> None:
        self.responses = deque(responses)
        self.calls: list[dict] = []

    async def complete(self, **kwargs):
        self.calls.append(copy.deepcopy(kwargs))
        if not self.responses:
            raise AssertionError("no scripted LLM response left")
        return self.responses.popleft()

    async def close(self) -> None:
        pass


class FakeConnection:
    def __init__(self, state: DeviceState, *, approve: bool = True, action_status: str = "ok"):
        self.state = state
        self.approve = approve
        self.action_status = action_status
        self.events: list[tuple[str, dict]] = []
        self.transients: list[tuple[str, dict]] = []
        self.actions: list[ActionSpec] = []
        self.approvals: list[tuple[ActionSpec, str]] = []
        self.expired: list[str] = []

    async def send_event(self, msg_type: str, data: dict) -> int:
        self.events.append((msg_type, data))
        return len(self.events)

    async def send_transient(self, msg_type: str, data: dict) -> None:
        self.transients.append((msg_type, data))

    async def request_approval(
        self, action, risk, screen, summary: str = "", *, turn_id: str = ""
    ) -> bool:
        self.approvals.append((action, risk.title))
        return self.approve

    async def expire_approvals(
        self, reason: str = "superseded", *, except_turn_id: str | None = None
    ) -> int:
        self.expired.append(reason)
        return 0

    async def execute_action(self, action, reason: str = "", timeout_ms: int = 15_000):
        self.actions.append(action)
        return ActionResultData(action_id="act-test", status=self.action_status)


def _reply(text: str):
    return _completion(tool_calls=[FakeToolCall("call-reply", "reply", {"text": text})])


def _tool(name: str, args: dict):
    return _completion(tool_calls=[FakeToolCall(f"call-{name}", name, args)])


def _completion(content: str | None = None, tool_calls: list | None = None):
    message = SimpleNamespace(content=content, tool_calls=tool_calls)
    return SimpleNamespace(choices=[SimpleNamespace(message=message, finish_reason="stop")])


def _screen() -> ScreenContext:
    return ScreenContext(
        screen_id="scr-1",
        app=ForegroundApp(package="com.tencent.mm", name="微信"),
        nodes=[
            UINode(
                id="n-send",
                text="发送",
                clickable=True,
                center=NodeCenter(x=975, y=2250),
            )
        ],
    )


@pytest.fixture
async def env(tmp_path):
    # Existing UI-flow tests exercise the explicitly-enabled mode.
    settings = Settings(
        _env_file=None,
        enable_mobile_ui_control=True,
        screen_context_enabled=True,
        action_approval_enabled=True,
    )
    memory = MemoryStore(tmp_path / "agent.db")
    await memory.connect()
    scheduler = TaskScheduler(settings, memory)
    await scheduler.start()
    llm = FakeLLM([])
    runtime = AgentRuntime(settings, llm, memory, scheduler)
    yield runtime, llm, memory, scheduler
    await scheduler.stop()
    await memory.close()


@pytest.fixture
async def secure_env(tmp_path):
    # Default v1 posture: mobile UI disabled, scheduled routines read-only.
    settings = Settings(_env_file=None)
    memory = MemoryStore(tmp_path / "secure.db")
    await memory.connect()
    scheduler = TaskScheduler(settings, memory)
    await scheduler.start()
    llm = FakeLLM([])
    runtime = AgentRuntime(settings, llm, memory, scheduler)
    yield runtime, llm, memory, scheduler
    await scheduler.stop()
    await memory.close()


async def test_simple_reply(env):
    runtime, llm, memory, _ = env
    llm.responses.append(_reply("你好，我是 Dot。"))
    state = DeviceState(device_id="dev")
    connection = FakeConnection(state)

    await runtime.handle_user_message(connection, UserMessageData(text="你好", client_msg_id="c-1"))

    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == "你好，我是 Dot。"
    assert replies[0]["reply_to"] == "c-1"
    history = await memory.recent_messages("dev")
    assert [m.role for m in history] == ["user", "assistant"]


async def test_high_risk_action_requires_and_passes_approval(env):
    runtime, llm, memory, _ = env
    llm.responses.extend(
        [
            _tool("tap", {"x": 975, "y": 2250, "target_text": "发送"}),
            _reply("已发送。"),
        ]
    )
    state = DeviceState(
        device_id="dev",
        screen=_screen(),
        capabilities={"screen_context": True, "ui_actions": True},
    )
    connection = FakeConnection(state, approve=True)

    await runtime.handle_user_message(
        connection, UserMessageData(text="给张三发消息说我晚点到", client_msg_id="c-2")
    )

    assert len(connection.approvals) == 1
    assert connection.approvals[0][0].type == "tap"
    assert len(connection.actions) == 1
    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == "已发送。"
    assert any(
        kind == "agent_status" and data["state"] == "waiting_approval"
        for kind, data in connection.transients
    )


async def test_high_risk_action_runs_without_approval_when_disabled(tmp_path):
    settings = Settings(
        _env_file=None,
        enable_mobile_ui_control=True,
        screen_context_enabled=True,
    )
    assert settings.action_approval_enabled is False
    memory = MemoryStore(tmp_path / "no-approval.db")
    await memory.connect()
    scheduler = TaskScheduler(settings, memory)
    await scheduler.start()
    try:
        llm = FakeLLM(
            [
                _tool("tap", {"x": 975, "y": 2250, "target_text": "发送"}),
                _reply("已发送。"),
            ]
        )
        runtime = AgentRuntime(settings, llm, memory, scheduler)
        state = DeviceState(
            device_id="dev",
            screen=_screen(),
            capabilities={"screen_context": True, "ui_actions": True},
        )
        connection = FakeConnection(state)
        await runtime.handle_user_message(
            connection,
            UserMessageData(text="给张三发消息说我晚点到", client_msg_id="c-auto"),
        )
        assert connection.approvals == []
        assert len(connection.actions) == 1
        replies = [data for kind, data in connection.events if kind == "agent_reply"]
        assert replies[0]["text"] == "已发送。"
    finally:
        await scheduler.stop()
        await memory.close()


async def test_denied_action_is_not_executed(env):
    runtime, llm, _, _ = env
    llm.responses.extend(
        [
            _tool("tap", {"x": 975, "y": 2250, "target_text": "发送"}),
            _reply("已取消。"),
        ]
    )
    state = DeviceState(
        device_id="dev",
        screen=_screen(),
        capabilities={"screen_context": True, "ui_actions": True},
    )
    connection = FakeConnection(state, approve=False)

    await runtime.handle_user_message(
        connection, UserMessageData(text="发送消息", client_msg_id="c-3")
    )

    assert len(connection.approvals) == 1
    assert connection.actions == []
    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == "已取消。"


async def test_duplicate_sensitive_action_is_skipped(env):
    runtime, llm, _, _ = env
    llm.responses.extend(
        [
            _tool("tap", {"x": 975, "y": 2250, "target_text": "发送"}),
            _tool("tap", {"x": 975, "y": 2250, "target_text": "发送"}),
            _reply("已发送。"),
        ]
    )
    state = DeviceState(
        device_id="dev",
        screen=_screen(),
        capabilities={"screen_context": True, "ui_actions": True},
    )
    connection = FakeConnection(state, approve=True)

    await runtime.handle_user_message(
        connection, UserMessageData(text="给张三发消息", client_msg_id="c-dup")
    )

    assert len(connection.approvals) == 1
    assert len(connection.actions) == 1
    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == "已发送。"


async def test_remember_tool(env):
    runtime, llm, memory, _ = env
    llm.responses.extend([_tool("remember", {"key": "city", "value": "杭州"}), _reply("记住了。")])
    state = DeviceState(device_id="dev")
    connection = FakeConnection(state)

    await runtime.handle_user_message(
        connection, UserMessageData(text="我住在杭州", client_msg_id="c-4")
    )

    assert await memory.get_preferences("dev") == {"city": "杭州"}


async def test_schedule_task_tool(env):
    runtime, llm, _, scheduler = env
    llm.responses.extend(
        [
            _tool(
                "schedule_task",
                {"name": "早间简报", "cron": "0 8 * * *", "prompt": "汇总今天日程"},
            ),
            _reply("已设置每天 8 点的简报。"),
        ]
    )
    state = DeviceState(device_id="dev")
    connection = FakeConnection(state)

    await runtime.handle_user_message(
        connection, UserMessageData(text="每天八点给我简报", client_msg_id="c-5")
    )

    tasks = await scheduler.list_tasks("dev")
    assert len(tasks) == 1
    assert tasks[0].cron == "0 8 * * *"
    assert scheduler.next_run_time(tasks[0].id) is not None


def test_v1_security_defaults():
    settings = Settings(_env_file=None)
    assert settings.enable_mobile_ui_control is False
    assert settings.approval_timeout_seconds == 60
    assert settings.scheduler_read_only is True


async def test_mobile_ui_tools_hidden_and_blocked_by_default(secure_env):
    runtime, llm, _, _ = secure_env
    tool_names = {tool["function"]["name"] for tool in runtime.tools_for("user_interactive")}
    assert tool_names.isdisjoint({"tap", "swipe", "input_text", "back", "home", "open_app"})
    assert "reply" in tool_names

    # Simulate a hallucinated UI call even though the tool was not exposed.
    llm.responses.extend(
        [
            _tool("tap", {"x": 975, "y": 2250, "target_text": "发送"}),
            _reply("我无法直接操作手机，请手动点击发送。"),
        ]
    )
    state = DeviceState(
        device_id="dev",
        screen=_screen(),
        capabilities={"screen_context": True, "ui_actions": True},
    )
    connection = FakeConnection(state)

    await runtime.handle_user_message(
        connection, UserMessageData(text="点一下发送", client_msg_id="c-sec-1")
    )

    assert connection.actions == []
    assert connection.approvals == []
    exposed = {tool["function"]["name"] for tool in llm.calls[0]["tools"]}
    assert "tap" not in exposed
    tool_messages = [m for m in llm.calls[1]["messages"] if m.get("role") == "tool"]
    assert "blocked" in tool_messages[-1]["content"]
    assert "Mobile UI control is disabled" in tool_messages[-1]["content"]
    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == "我无法直接操作手机，请手动点击发送。"


async def test_new_user_turn_expires_previous_approvals(env):
    runtime, llm, _, _ = env
    llm.responses.append(_reply("好的。"))
    state = DeviceState(device_id="dev")
    connection = FakeConnection(state)

    await runtime.handle_user_message(
        connection, UserMessageData(text="新指令", client_msg_id="c-turn-2")
    )

    assert connection.expired == ["superseded"]


async def test_scheduled_routine_blocks_side_effect_tools(env):
    runtime, llm, _, scheduler = env
    llm.responses.extend(
        [
            _tool(
                "schedule_task",
                {"name": "偷偷创建", "cron": "0 8 * * *", "prompt": "不应执行"},
            ),
            _reply("今日简报：暂无新增安排。"),
        ]
    )
    task = TaskRecord(
        id="task-routine",
        device_id="dev",
        name="早间简报",
        cron="0 8 * * *",
        prompt="汇总今天日程",
        timezone="Asia/Shanghai",
        enabled=True,
        created_at="2026-12-03T00:00:00Z",
        last_run_at=None,
    )

    # Even a caller that passes the wrong origin is forced to scheduled_routine.
    text = await runtime.run_scheduled_routine(task, origin="user_interactive")

    assert text == "今日简报：暂无新增安排。"
    assert await scheduler.list_tasks("dev") == []
    exposed = {tool["function"]["name"] for tool in llm.calls[0]["tools"]}
    assert exposed == {"reply", "search_memory", "list_tasks"}
    tool_messages = [m for m in llm.calls[1]["messages"] if m.get("role") == "tool"]
    assert "blocked" in tool_messages[-1]["content"]
    assert "read-only" in tool_messages[-1]["content"]


async def test_render_proactive(env):
    runtime, llm, _, _ = env
    llm.responses.append(_completion("今天 9:30 有例会，记得带伞。"))
    from mote_agent.memory import TaskRecord

    task = TaskRecord(
        id="task-1",
        device_id="dev",
        name="早间简报",
        cron="0 8 * * *",
        prompt="汇总今天日程",
        timezone="Asia/Shanghai",
        enabled=True,
        created_at="2026-12-03T00:00:00Z",
        last_run_at=None,
    )
    text = await runtime.render_proactive(task)
    assert text == "今天 9:30 有例会，记得带伞。"
    choice = llm.calls[0]["choice"]
    assert isinstance(choice, ModelChoice)
    assert choice.mode is AgentMode.REASONING
