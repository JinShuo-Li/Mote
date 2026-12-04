import pytest

from mote_agent.config import Settings
from mote_agent.connection import DeviceState
from mote_agent.memory import MemoryStore, TaskRecord
from mote_agent.pi_client import PiEngineError
from mote_agent.pi_runtime import PiAgentRuntime
from mote_agent.protocol import UserMessageData
from mote_agent.scheduler import TaskScheduler


class DummyLLM:
    configured = True


class FakePi:
    token = "bridge-token"

    def __init__(self, result: dict | None = None, error: Exception | None = None) -> None:
        self.result = result or {"text": "你好，我是 Pi。"}
        self.error = error
        self.payloads: list[dict] = []

    async def run(self, payload: dict) -> dict:
        self.payloads.append(payload)
        if self.error is not None:
            raise self.error
        return self.result


class FakeConnection:
    def __init__(self, state: DeviceState) -> None:
        self.state = state
        self.events: list[tuple[str, dict]] = []
        self.transients: list[tuple[str, dict]] = []

    async def send_event(self, msg_type: str, data: dict) -> int:
        self.events.append((msg_type, data))
        return len(self.events)

    async def send_transient(self, msg_type: str, data: dict) -> None:
        self.transients.append((msg_type, data))

    async def expire_approvals(self, reason: str = "superseded", *, except_turn_id=None) -> int:
        return 0


@pytest.fixture
async def env(tmp_path):
    settings = Settings(
        _env_file=None,
        agent_engine="pi",
        enable_mobile_ui_control=True,
        scheduler_read_only=True,
        pi_bridge_url="http://127.0.0.1:8787/internal/pi/tool",
    )
    memory = MemoryStore(tmp_path / "pi.db")
    await memory.connect()
    scheduler = TaskScheduler(settings, memory)
    await scheduler.start()
    pi = FakePi()
    runtime = PiAgentRuntime(settings, DummyLLM(), memory, scheduler, pi)
    yield runtime, pi, memory, scheduler
    await scheduler.stop()
    await memory.close()


async def test_pi_runtime_sends_policy_and_reply(env):
    runtime, pi, _, _ = env
    state = DeviceState(device_id="dev", capabilities={"ui_actions": True})
    connection = FakeConnection(state)

    await runtime.handle_user_message(
        connection, UserMessageData(text="你好", client_msg_id="c-pi-1")
    )

    payload = pi.payloads[0]
    assert payload["device_id"] == "dev"
    assert payload["turn_id"] == state.current_turn_id
    assert payload["model"] == "deepseek-v4.1-flash"
    assert payload["policy"] == {
        "mobile_ui": True,
        "read_only": False,
        "web": False,
        "origin": "user_interactive",
    }
    assert payload["bridge_token"] == "bridge-token"
    assert "UI automation control is disabled" not in payload["system_prompt"]
    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == "你好，我是 Pi。"


async def test_pi_runtime_routine_is_read_only(env):
    runtime, pi, _, _ = env
    task = TaskRecord(
        id="task-pi",
        device_id="dev",
        name="Morning Briefing",
        cron="0 8 * * *",
        prompt="Summarize today's schedule",
        timezone="Asia/Shanghai",
        enabled=True,
        created_at="2026-12-03T00:00:00Z",
        last_run_at=None,
    )
    text = await runtime.run_scheduled_routine(task, origin="user_interactive")

    assert text == "你好，我是 Pi。"
    payload = pi.payloads[0]
    assert payload["policy"] == {
        "mobile_ui": False,
        "read_only": True,
        "web": False,
        "origin": "scheduled_routine",
    }
    assert "Read-only mode" in payload["system_prompt"]


async def test_pi_runtime_maps_engine_failure(env):
    runtime, pi, _, _ = env
    pi.error = PiEngineError("down")
    state = DeviceState(device_id="dev")
    connection = FakeConnection(state)

    await runtime.handle_user_message(
        connection, UserMessageData(text="Hello", client_msg_id="c-pi-2")
    )

    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == "Model service is temporarily unavailable. Please try again later."


async def test_pi_runtime_reports_network_timeout(env):
    runtime, pi, _, _ = env
    pi.error = PiEngineError(
        "Pi engine error (HTTP 500): Pi agent error: Request timed out.: "
        "Connect Timeout Error (UND_ERR_CONNECT_TIMEOUT)"
    )
    state = DeviceState(device_id="dev")
    connection = FakeConnection(state)

    await runtime.handle_user_message(
        connection, UserMessageData(text="Hello", client_msg_id="c-pi-net")
    )

    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == (
        "Connection to the model service timed out. "
        "Please check the Raspberry Pi network and retry."
    )


async def test_pi_runtime_reports_engine_timeout(env):
    runtime, pi, _, _ = env
    pi.error = PiEngineError("Pi engine request failed: ")
    state = DeviceState(device_id="dev")
    connection = FakeConnection(state)

    await runtime.handle_user_message(
        connection, UserMessageData(text="Hello", client_msg_id="c-pi-timeout")
    )

    replies = [data for kind, data in connection.events if kind == "agent_reply"]
    assert replies[0]["text"] == "The model response timed out. Please try again in a moment."
