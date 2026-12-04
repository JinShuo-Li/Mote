import asyncio

import pytest
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from mote_agent import __version__
from mote_agent.config import Settings
from mote_agent.main import create_app
from mote_agent.memory import MemoryStore

AUTH = {"Authorization": "Bearer secret-token"}


def _settings(tmp_path, **overrides) -> Settings:
    return Settings(
        _env_file=None,
        db_path=tmp_path / "app.db",
        auth_token="secret-token",
        opencode_api_key="",
        **overrides,
    )


def test_health_is_liveness_only(tmp_path):
    app = create_app(_settings(tmp_path))
    with TestClient(app) as client:
        response = client.get("/health")
        assert response.status_code == 200
        assert response.json() == {"status": "ok", "version": __version__}


def test_status_requires_auth_and_reports_metrics(tmp_path):
    app = create_app(_settings(tmp_path))
    with TestClient(app) as client:
        assert client.get("/status").status_code == 401
        response = client.get("/status", headers={**AUTH, "X-Mote-Device": "android-test"})
        assert response.status_code == 200
        body = response.json()
        assert body["llm_configured"] is False
        assert body["scheduler_running"] is True
        assert body["devices"] == []
        assert body["metrics"]["turns"] == 0


def test_websocket_handshake_and_ping(tmp_path):
    app = create_app(_settings(tmp_path))
    with (
        TestClient(app) as client,
        client.websocket_connect("/ws", headers=AUTH) as ws,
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
        client.websocket_connect("/ws", headers={"Authorization": "Bearer wrong"}) as ws,
    ):
        ws.receive_json()
    assert excinfo.value.code == 4004


def test_websocket_rejects_query_token(tmp_path):
    """The token must never travel in the URL (it leaks into access logs)."""
    app = create_app(_settings(tmp_path))
    with (
        TestClient(app) as client,
        pytest.raises(WebSocketDisconnect) as excinfo,
        client.websocket_connect("/ws?token=secret-token") as ws,
    ):
        ws.receive_json()
    assert excinfo.value.code == 4004


def test_device_token_binds_identity(tmp_path):
    settings = _settings(
        tmp_path,
        device_tokens={"android-a": "token-a", "android-b": "token-b"},
    )
    app = create_app(settings)
    with (
        TestClient(app) as client,
        pytest.raises(WebSocketDisconnect) as excinfo,
        client.websocket_connect("/ws", headers={"Authorization": "Bearer token-a"}) as ws,
    ):
        ws.send_json(
            {
                "v": 1,
                "type": "hello",
                "id": "c-hello",
                "ts": "2026-12-03T00:00:00Z",
                "data": {"device_id": "android-b"},
            }
        )
        ws.receive_json()
    assert excinfo.value.code == 4004


def test_history_is_scoped_to_conversation(tmp_path):
    async def seed() -> None:
        store = MemoryStore(tmp_path / "app.db")
        await store.connect()
        await store.add_message("android-a", "user", "旧对话", conversation_id="conv-old")
        await store.add_message("android-a", "user", "新对话", conversation_id="conv-new")
        await store.add_message("android-b", "user", "别的设备")
        await store.close()

    asyncio.run(seed())
    app = create_app(_settings(tmp_path))
    with TestClient(app) as client:
        headers = {**AUTH, "X-Mote-Device": "android-a"}
        response = client.get("/history?conversation_id=conv-new", headers=headers)
        assert response.status_code == 200
        body = response.json()
        assert [item["text"] for item in body["messages"]] == ["新对话"]

        conversations = client.get("/history/conversations", headers=headers).json()
        ids = {item["conversation_id"] for item in conversations["conversations"]}
        assert ids == {"conv-old", "conv-new"}

        removed = client.delete("/history?conversation_id=conv-old", headers=headers).json()
        assert removed["removed"] == 1
        assert (
            client.get("/history?conversation_id=conv-old", headers=headers).json()["messages"]
            == []
        )


def test_user_message_without_api_key_returns_error_reply(tmp_path):
    app = create_app(_settings(tmp_path))
    with (
        TestClient(app) as client,
        client.websocket_connect("/ws", headers=AUTH) as ws,
    ):
        ws.send_json(
            {
                "v": 1,
                "type": "hello",
                "id": "c-hello",
                "ts": "2026-12-03T00:00:00Z",
                "data": {"device_id": "android-test", "conversation_id": "conv-1"},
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
        assert "Model service is temporarily unavailable" in reply["data"]["text"]
        assert reply["data"]["conversation_id"] == "conv-1"
        assert "agent_status" in types
