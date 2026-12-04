from fastapi.testclient import TestClient

from mote_agent.config import Settings
from mote_agent.connection import DeviceState
from mote_agent.main import create_app
from mote_agent.protocol import (
    ActionResultData,
    ActionSpec,
    ForegroundApp,
    NodeCenter,
    ScreenContext,
    UINode,
)


class FakeConnection:
    def __init__(self) -> None:
        self.actions: list[ActionSpec] = []
        self.approvals: list[tuple[ActionSpec, str]] = []

    async def send_transient(self, _msg_type: str, _data: dict) -> None:
        return None

    async def close(self, code: int = 1000, reason: str = "") -> None:
        return None

    async def request_approval(
        self, action, risk, screen, summary: str = "", *, turn_id: str
    ) -> bool:
        self.approvals.append((action, turn_id))
        return True

    async def execute_action(self, action, reason: str = "", timeout_ms: int = 15_000):
        self.actions.append(action)
        return ActionResultData(action_id="act-bridge", status="ok", screen_changed=False)


def _screen() -> ScreenContext:
    return ScreenContext(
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


def _settings(tmp_path, *, mobile: bool) -> Settings:
    return Settings(
        _env_file=None,
        agent_engine="python",
        db_path=tmp_path / "bridge.db",
        pi_engine_token="bridge-token",
        enable_mobile_ui_control=mobile,
        screen_context_enabled=mobile,
        action_approval_enabled=True,
        scheduler_read_only=True,
    )


def _payload(tool: str, args: dict, *, turn_id: str = "turn-1", origin: str = "user_interactive"):
    return {
        "device_id": "dev",
        "turn_id": turn_id,
        "origin": origin,
        "tool": tool,
        "arguments": args,
        "user_text": "用户指令",
    }


def _post(client: TestClient, payload: dict, token: str = "bridge-token"):
    return client.post(
        "/internal/pi/tool",
        headers={"X-Pi-Engine-Token": token},
        json=payload,
    )


def test_pi_bridge_requires_token(tmp_path):
    app = create_app(_settings(tmp_path, mobile=False))
    with TestClient(app) as client:
        response = _post(client, _payload("list_tasks", {}), token="wrong")
        assert response.status_code == 403


def test_pi_bridge_blocks_mobile_when_disabled(tmp_path):
    app = create_app(_settings(tmp_path, mobile=False))
    with TestClient(app) as client:
        ctx = app.state.ctx
        state = DeviceState(
            device_id="dev",
            screen=_screen(),
            current_turn_id="turn-1",
            capabilities={"screen_context": True, "ui_actions": True},
        )
        connection = FakeConnection()
        state.connection = connection
        ctx.manager.devices["dev"] = state

        response = _post(client, _payload("tap", {"x": 975, "y": 2250}))
        assert response.status_code == 200
        assert response.json()["ok"] is False
        assert "disabled" in response.json()["error"]
        assert connection.actions == []


def test_pi_bridge_tap_node_resolves_center(tmp_path):
    app = create_app(_settings(tmp_path, mobile=True))
    with TestClient(app) as client:
        ctx = app.state.ctx
        state = DeviceState(
            device_id="dev",
            screen=_screen(),
            current_turn_id="turn-1",
            capabilities={"screen_context": True, "ui_actions": True},
        )
        connection = FakeConnection()
        state.connection = connection
        ctx.manager.devices["dev"] = state

        response = _post(client, _payload("tap_node", {"node_id": "n-send"}))
        assert response.status_code == 200
        assert response.json()["ok"] is True
        action = connection.actions[0]
        assert action.type == "tap"
        assert action.x == 975
        assert action.y == 2250
        assert action.node_id == "n-send"


def test_pi_bridge_executes_approved_action(tmp_path):
    app = create_app(_settings(tmp_path, mobile=True))
    with TestClient(app) as client:
        ctx = app.state.ctx
        state = DeviceState(
            device_id="dev",
            screen=_screen(),
            current_turn_id="turn-1",
            capabilities={"screen_context": True, "ui_actions": True},
        )
        connection = FakeConnection()
        state.connection = connection
        ctx.manager.devices["dev"] = state

        response = _post(
            client,
            _payload("tap", {"x": 975, "y": 2250, "target_text": "发送"}),
        )
        assert response.status_code == 200
        body = response.json()
        assert body["ok"] is True
        assert body["result"]["status"] == "ok"
        assert len(connection.approvals) == 1
        assert connection.approvals[0][1] == "turn-1"
        assert len(connection.actions) == 1


def test_pi_bridge_rejects_stale_turn(tmp_path):
    app = create_app(_settings(tmp_path, mobile=True))
    with TestClient(app) as client:
        ctx = app.state.ctx
        state = DeviceState(
            device_id="dev",
            screen=_screen(),
            current_turn_id="turn-2",
            capabilities={"screen_context": True, "ui_actions": True},
        )
        connection = FakeConnection()
        state.connection = connection
        ctx.manager.devices["dev"] = state

        response = _post(client, _payload("tap", {"x": 975, "y": 2250}))
        assert response.json()["ok"] is False
        assert "turn expired" in response.json()["error"]
        assert connection.actions == []


def test_pi_bridge_routine_is_read_only(tmp_path):
    app = create_app(_settings(tmp_path, mobile=True))
    with TestClient(app) as client:
        response = _post(
            client,
            _payload(
                "schedule_task",
                {"name": "x", "cron": "0 8 * * *", "prompt": "x"},
                origin="scheduled_routine",
            ),
        )
        assert response.json()["ok"] is False
        assert "read-only" in response.json()["error"]


def test_pi_bridge_memory_and_tasks(tmp_path):
    app = create_app(_settings(tmp_path, mobile=True))
    with TestClient(app) as client:
        remembered = _post(client, _payload("remember", {"key": "city", "value": "杭州"}))
        assert remembered.json()["ok"] is True

        recalled = _post(client, _payload("search_memory", {"query": "杭州"}))
        body = recalled.json()
        assert body["ok"] is True
        assert body["result"]["preferences"] == {"city": "杭州"}

        listed = _post(client, _payload("list_tasks", {}))
        assert listed.json()["ok"] is True
        assert listed.json()["result"]["tasks"] == []
