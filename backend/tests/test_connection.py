import asyncio
from typing import Any

import pytest

from mote_agent.config import Settings
from mote_agent.connection import (
    ApprovalExpired,
    ApprovalTimeout,
    Connection,
    ConnectionClosed,
    ConnectionManager,
)
from mote_agent.protocol import ActionResultData, ActionSpec, HelloData
from mote_agent.risk import RiskAssessment, RiskLevel


class FakeWebSocket:
    def __init__(self) -> None:
        self.sent: list[dict[str, Any]] = []
        self.closed = False
        self.close_code: int | None = None

    async def send_json(self, frame: dict[str, Any]) -> None:
        if self.closed:
            raise RuntimeError("closed")
        self.sent.append(frame)

    async def close(self, code: int = 1000, reason: str = "") -> None:
        self.closed = True
        self.close_code = code


@pytest.fixture
def settings() -> Settings:
    return Settings(_env_file=None)


async def _wait_for_type(ws: FakeWebSocket, msg_type: str) -> dict[str, Any]:
    for _ in range(100):
        for frame in ws.sent:
            if frame["type"] == msg_type:
                return frame
        await asyncio.sleep(0.01)
    raise AssertionError(f"{msg_type} not sent; got {[f['type'] for f in ws.sent]}")


async def test_offline_proactive_push_replays_on_connect(settings):
    manager = ConnectionManager(settings)
    seq = await manager.push_proactive("dev", text="早间简报", task_id="t1")
    assert seq == 1

    ws = FakeWebSocket()
    conn = Connection(ws, settings, manager)
    state = await manager.bind(conn, HelloData(device_id="dev", last_received_seq=0))
    assert [f["type"] for f in ws.sent] == ["server_hello", "proactive_push"]
    assert ws.sent[0]["data"]["resume_required"] is False
    assert ws.sent[1]["seq"] == 1
    conn.ack(1)
    assert 1 not in state.outbox
    await manager.unbind(conn)


async def test_resume_required_after_server_restart(settings):
    manager = ConnectionManager(settings)
    ws = FakeWebSocket()
    conn = Connection(ws, settings, manager)
    await manager.bind(conn, HelloData(device_id="dev", last_received_seq=42))
    hello = ws.sent[0]
    assert hello["type"] == "server_hello"
    assert hello["data"]["resume_required"] is True
    await manager.unbind(conn)


async def test_action_roundtrip(settings):
    manager = ConnectionManager(settings)
    ws = FakeWebSocket()
    conn = Connection(ws, settings, manager)
    await manager.bind(conn, HelloData(device_id="dev"))

    task = asyncio.create_task(
        conn.execute_action(ActionSpec(type="tap", x=10, y=20, target_text="发送"), "tap send")
    )
    frame = await _wait_for_type(ws, "action")
    assert frame["data"]["action"]["type"] == "tap"
    action_id = frame["data"]["action_id"]

    conn.resolve_action(ActionResultData(action_id=action_id, status="ok"))
    result = await task
    assert result.status == "ok"
    await manager.unbind(conn)


async def test_approval_roundtrip(settings):
    manager = ConnectionManager(settings)
    ws = FakeWebSocket()
    conn = Connection(ws, settings, manager)
    await manager.bind(conn, HelloData(device_id="dev"))

    risk = RiskAssessment(RiskLevel.HIGH, "确认发送", "敏感操作")
    task = asyncio.create_task(
        conn.request_approval(
            ActionSpec(type="tap", x=1, y=2, target_text="发送"),
            risk,
            None,
            turn_id="turn-1",
        )
    )
    frame = await _wait_for_type(ws, "approval_request")
    request_id = frame["data"]["request_id"]
    conn.resolve_approval(request_id, True)
    assert await task is True
    await manager.unbind(conn)


async def test_approval_timeout_expires_and_notifies():
    settings = Settings(_env_file=None, approval_timeout_seconds=1)
    manager = ConnectionManager(settings)
    ws = FakeWebSocket()
    conn = Connection(ws, settings, manager)
    await manager.bind(conn, HelloData(device_id="dev"))

    risk = RiskAssessment(RiskLevel.HIGH, "确认发送", "敏感操作")
    task = asyncio.create_task(
        conn.request_approval(
            ActionSpec(type="tap", x=1, y=2, target_text="发送"),
            risk,
            None,
            turn_id="turn-timeout",
        )
    )
    request = await _wait_for_type(ws, "approval_request")
    assert request["data"]["turn_id"] == "turn-timeout"
    assert request["data"]["timeout_s"] == 1

    with pytest.raises(ApprovalTimeout):
        await task
    expired = [frame for frame in ws.sent if frame["type"] == "approval_expired"]
    assert expired
    assert expired[-1]["data"]["request_id"] == request["data"]["request_id"]
    assert expired[-1]["data"]["turn_id"] == "turn-timeout"
    assert expired[-1]["data"]["reason"] == "timeout"
    assert expired[-1]["seq"] > request["seq"]
    await manager.unbind(conn)


async def test_new_turn_expires_pending_approval(settings):
    manager = ConnectionManager(settings)
    ws = FakeWebSocket()
    conn = Connection(ws, settings, manager)
    await manager.bind(conn, HelloData(device_id="dev"))

    risk = RiskAssessment(RiskLevel.HIGH, "确认发送", "敏感操作")
    task = asyncio.create_task(
        conn.request_approval(
            ActionSpec(type="tap", x=1, y=2, target_text="发送"),
            risk,
            None,
            turn_id="turn-old",
        )
    )
    request = await _wait_for_type(ws, "approval_request")

    assert await conn.expire_approvals(reason="superseded") == 1
    with pytest.raises(ApprovalExpired) as excinfo:
        await task
    assert excinfo.value.reason == "superseded"

    expired = [frame for frame in ws.sent if frame["type"] == "approval_expired"]
    assert expired[-1]["data"]["request_id"] == request["data"]["request_id"]
    assert expired[-1]["data"]["turn_id"] == "turn-old"
    assert expired[-1]["data"]["reason"] == "superseded"
    assert conn.resolve_approval(request["data"]["request_id"], True) is False
    await manager.unbind(conn)


async def test_cancel_agent_cancels_active_task(settings):
    manager = ConnectionManager(settings)
    ws = FakeWebSocket()
    conn = Connection(ws, settings, manager)
    await manager.bind(conn, HelloData(device_id="dev"))

    started = asyncio.Event()

    async def run_agent() -> None:
        started.set()
        await asyncio.Event().wait()

    task = asyncio.create_task(run_agent())
    conn.tasks.add(task)
    task.add_done_callback(conn.tasks.discard)
    await started.wait()

    assert await conn.cancel_agent() == 1
    assert task.cancelled()
    status = [frame for frame in ws.sent if frame["type"] == "agent_status"]
    assert status[-1]["data"] == {"state": "idle", "detail": "Stopped current task"}
    await manager.unbind(conn)


async def test_reconnect_replays_only_unacked(settings):
    manager = ConnectionManager(settings)
    ws1 = FakeWebSocket()
    conn1 = Connection(ws1, settings, manager)
    state = await manager.bind(conn1, HelloData(device_id="dev"))
    await conn1.send_event("agent_reply", {"text": "one"})
    await conn1.send_event("agent_reply", {"text": "two"})
    conn1.ack(1)
    await manager.unbind(conn1)

    ws2 = FakeWebSocket()
    conn2 = Connection(ws2, settings, manager)
    await manager.bind(conn2, HelloData(device_id="dev", last_received_seq=1))
    replies = [f for f in ws2.sent if f["type"] == "agent_reply"]
    assert [f["data"]["text"] for f in replies] == ["two"]
    assert ws2.sent[0]["data"]["resume_required"] is False
    assert state.outbox
    await manager.unbind(conn2)


async def test_new_connection_replaces_old(settings):
    manager = ConnectionManager(settings)
    ws1 = FakeWebSocket()
    conn1 = Connection(ws1, settings, manager)
    await manager.bind(conn1, HelloData(device_id="dev"))

    ws2 = FakeWebSocket()
    conn2 = Connection(ws2, settings, manager)
    await manager.bind(conn2, HelloData(device_id="dev"))
    await asyncio.sleep(0.02)

    assert ws1.closed
    assert ws1.close_code == 4001
    with pytest.raises(ConnectionClosed):
        await conn1.send_event("agent_reply", {"text": "stale"})
    await manager.unbind(conn2)
