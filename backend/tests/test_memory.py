from datetime import UTC, datetime

import aiosqlite
import pytest

from mote_agent.memory import MemoryStore, TaskRecord


@pytest.fixture
async def store(tmp_path):
    memory = MemoryStore(tmp_path / "test.db")
    await memory.connect()
    yield memory
    await memory.close()


async def test_messages_recent_order_and_dedup(store):
    first = await store.add_message("dev", "user", "第一个问题", client_msg_id="c-1")
    second = await store.add_message("dev", "assistant", "第一个回答")
    duplicate = await store.add_message("dev", "user", "第一个问题", client_msg_id="c-1")
    assert duplicate == first
    assert second > first

    messages = await store.recent_messages("dev")
    assert [m.content for m in messages] == ["第一个问题", "第一个回答"]
    assert await store.has_client_message("dev", "c-1")


async def test_fts_search_chinese(store):
    await store.add_message("dev", "user", "明天上午十点在会议室开项目评审会")
    await store.add_message("dev", "user", "帮我买一杯咖啡")

    hits = await store.search_messages("dev", "会议室")
    assert len(hits) == 1
    assert "会议室" in hits[0].content

    # 2-char queries fall back to LIKE for trigram tokenizers.
    short = await store.search_messages("dev", "咖啡")
    assert len(short) == 1


async def test_preferences(store):
    await store.set_preference("dev", "city", "杭州")
    await store.set_preference("dev", "city", "上海")
    prefs = await store.get_preferences("dev")
    assert prefs == {"city": "上海"}
    await store.delete_preference("dev", "city")
    assert await store.get_preferences("dev") == {}


async def test_app_habits(store):
    await store.record_app_action("dev", "com.tencent.mm", "微信", "open_app")
    await store.record_app_action("dev", "com.tencent.mm", "微信", "open_app")
    await store.record_app_action("dev", "com.eg.android.AlipayGphone", "支付宝", "open_app")
    habits = await store.top_app_habits("dev")
    assert habits[0]["package"] == "com.tencent.mm"
    assert habits[0]["count"] == 2


async def test_conversation_isolation_and_summary(store):
    await store.add_message("dev", "user", "第一段", conversation_id="conv-a")
    await store.add_message("dev", "assistant", "回答一段", conversation_id="conv-a")
    await store.add_message("dev", "user", "第二段", conversation_id="conv-b")

    recent_a = await store.recent_messages("dev", conversation_id="conv-a")
    assert [m.content for m in recent_a] == ["第一段", "回答一段"]
    recent_b = await store.recent_messages("dev", conversation_id="conv-b")
    assert [m.content for m in recent_b] == ["第二段"]

    conversations = await store.list_conversations("dev")
    assert {item["conversation_id"] for item in conversations} == {"conv-a", "conv-b"}

    await store.set_summary("dev", "conv-a", "用户问过第一段", covered_until_id=2)
    summary, covered = await store.get_summary("dev", "conv-a")
    assert summary == "用户问过第一段"
    assert covered == 2

    assert await store.delete_conversation("dev", "conv-a") == 2
    assert await store.recent_messages("dev", conversation_id="conv-a") == []


async def test_metrics_summary(store):
    for index in range(3):
        await store.record_turn_metric(
            "dev",
            conversation_id="conv-a",
            turn_id=f"turn-{index}",
            mode="fast",
            model="deepseek-v4.1-flash",
            outcome="stop" if index < 2 else "error",
            steps=2,
            tool_calls=1,
            action_calls=0,
            latency_ms=100 + index * 10,
            prompt_tokens=10,
            completion_tokens=5,
        )
    metrics = await store.metrics_summary("dev")
    assert metrics["turns"] == 3
    assert metrics["success_rate"] == pytest.approx(0.667)
    assert metrics["tokens"] == {"prompt": 30, "completion": 15}
    assert metrics["latency_ms_p95"] >= metrics["latency_ms_avg"]


async def test_migrates_old_conversations_table(tmp_path):
    """The first released schema had no conversation_id; deployment hits this."""
    path = tmp_path / "old.db"
    async with aiosqlite.connect(path) as db:
        await db.executescript(
            """
            CREATE TABLE conversations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                device_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                mode TEXT,
                client_msg_id TEXT,
                created_at TEXT NOT NULL
            );
            """
        )
        await db.execute(
            "INSERT INTO conversations (device_id, role, content, created_at) "
            "VALUES ('dev', 'user', '旧消息', '2026-01-01T00:00:00Z')"
        )
        await db.commit()

    store = MemoryStore(path)
    await store.connect()
    try:
        messages = await store.recent_messages("dev")
        assert [item.content for item in messages] == ["旧消息"]
        assert await store.conversation_message_count("dev", "default") == 1
    finally:
        await store.close()


async def test_tasks_crud(store):
    now = datetime.now(UTC).isoformat()
    task = TaskRecord(
        id="task-1",
        device_id="dev",
        name="早间简报",
        cron="0 8 * * *",
        prompt="汇总今天的日程和天气",
        timezone="Asia/Shanghai",
        enabled=True,
        created_at=now,
        last_run_at=None,
    )
    await store.add_task(task)
    assert [t.id for t in await store.list_tasks("dev")] == ["task-1"]
    assert [t.id for t in await store.enabled_tasks()] == ["task-1"]

    await store.mark_task_run("task-1")
    assert (await store.get_task("task-1")).last_run_at is not None

    assert await store.set_task_enabled("dev", "task-1", False)
    assert await store.enabled_tasks() == []
    assert await store.delete_task("dev", "task-1")
    assert await store.get_task("task-1") is None
