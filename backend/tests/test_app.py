import pytest
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from dot_agent.config import Settings
from dot_agent.main import create_app


def _settings(tmp_path) -> Settings:
    return Settings(
        _env_file=None,
        db_path=tmp_path / "app.db",
        auth_token="secret-token",
        opencode_api_key="",
    )


def test_health(tmp_path):
    app = create_app(_settings(tmp_path))
    with TestClient(app) as client:
        response = client.get("/health")
        assert response.status_code == 200
        body = response.json()
        assert body["status"] == "ok"
        assert body["llm_configured"] is False
        assert body["scheduler_running"] is True
        assert body["devices"] == []


def test_websocket_handshake_and_ping(tmp_path):
    app = create_app(_settings(tmp_path))
    with (
        TestClient(app) as client,
        client.websocket_connect("/ws?token=secret-token") as ws,
    ):
        ws.send_json(
            {
                "v": 1,
                "type": "hello",
                "id": "c-hello",
                "ts": "2026-12-03T00:00:00Z",
                "data": {"device_id": "android-test", "last_received_seq": 0},
            }
        )
        hello = ws.receive_json()
        assert hello["type"] == "server_hello"
        assert hello["data"]["heartbeat_interval_s"] > 0

        ws.send_json(
            {
                "v": 1,
                "type": "ping",
                "id": "c-ping",
                "ts": "2026-12-03T00:00:01Z",
                "data": {"ts": 123},
            }
        )
        pong = ws.receive_json()
        assert pong["type"] == "pong"
        assert pong["data"]["echo"] == 123


def test_websocket_rejects_bad_token(tmp_path):
    app = create_app(_settings(tmp_path))
    with (
        TestClient(app) as client,
        pytest.raises(WebSocketDisconnect) as excinfo,
        client.websocket_connect("/ws?token=wrong") as ws,
    ):
        ws.receive_json()
    assert excinfo.value.code == 4004


def test_user_message_without_api_key_returns_error_reply(tmp_path):
    app = create_app(_settings(tmp_path))
    with (
        TestClient(app) as client,
        client.websocket_connect("/ws?token=secret-token") as ws,
    ):
        ws.send_json(
            {
                "v": 1,
                "type": "hello",
                "id": "c-hello",
                "ts": "2026-12-03T00:00:00Z",
                "data": {"device_id": "android-test"},
            }
        )
        assert ws.receive_json()["type"] == "server_hello"

        ws.send_json(
            {
                "v": 1,
                "type": "user_message",
                "id": "c-msg",
                "ts": "2026-12-03T00:00:01Z",
                "data": {
                    "text": "帮我打开微信",
                    "input_mode": "text",
                    "client_msg_id": "local-1",
                },
            }
        )
        types: list[str] = []
        reply = None
        for _ in range(10):
            frame = ws.receive_json()
            types.append(frame["type"])
            if frame["type"] == "agent_reply":
                reply = frame
                break
        assert reply is not None
        assert "模型服务暂时不可用" in reply["data"]["text"]
        assert "agent_status" in types
