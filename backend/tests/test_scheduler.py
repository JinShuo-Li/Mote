import pytest

from mote_agent.config import Settings
from mote_agent.memory import MemoryStore
from mote_agent.scheduler import SchedulerError, TaskScheduler


@pytest.fixture
async def env(tmp_path):
    memory = MemoryStore(tmp_path / "sched.db")
    await memory.connect()
    scheduler = TaskScheduler(Settings(_env_file=None), memory)
    await scheduler.start()
    yield scheduler, memory
    await scheduler.stop()
    await memory.close()


async def test_schedule_list_and_cancel(env):
    scheduler, _ = env
    task = await scheduler.schedule(
        "dev",
        name="早间简报",
        cron="0 8 * * *",
        prompt="汇总今天的日程和天气",
    )
    assert task.id.startswith("task-")
    assert scheduler.next_run_time(task.id) is not None
    assert [t.id for t in await scheduler.list_tasks("dev")] == [task.id]

    assert await scheduler.cancel("other", task.id) is False
    assert await scheduler.cancel("dev", task.id) is True
    assert await scheduler.list_tasks("dev") == []


async def test_invalid_cron(env):
    scheduler, _ = env
    with pytest.raises(SchedulerError):
        await scheduler.schedule("dev", name="bad", cron="every minute", prompt="x")
    with pytest.raises(SchedulerError):
        await scheduler.schedule(
            "dev", name="bad", cron="0 8 * * *", prompt="x", timezone="Mars/Base"
        )


async def test_fire_updates_last_run(env):
    scheduler, memory = env
    fired = []

    async def on_fire(task, origin):
        fired.append((task.id, origin))

    scheduler.on_fire = on_fire
    task = await scheduler.schedule("dev", name="t", cron="*/5 * * * *", prompt="ping")
    await scheduler._fire(task.id)
    assert fired == [(task.id, "scheduled_routine")]
    stored = await memory.get_task(task.id)
    assert stored is not None and stored.last_run_at is not None
