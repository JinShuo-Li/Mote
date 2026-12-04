"""APScheduler-backed proactive task scheduler.

Tasks are persisted in SQLite and re-registered on startup. Firing a task calls
an async callback (wired to the agent + WebSocket manager) with
``origin="scheduled_routine"``, so the agent can enforce read-only tool policy
and the result can be pushed to the phone as a ``proactive_push``.
"""

from __future__ import annotations

import logging
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from apscheduler.schedulers.asyncio import AsyncIOScheduler
from apscheduler.triggers.cron import CronTrigger

from mote_agent.config import Settings
from mote_agent.memory import MemoryStore, TaskRecord
from mote_agent.protocol import new_message_id

logger = logging.getLogger(__name__)

MAX_TASKS_PER_DEVICE = 20

TaskFireHandler = Callable[[TaskRecord, str], Awaitable[None]]


class SchedulerError(ValueError):
    pass


class TaskScheduler:
    def __init__(self, settings: Settings, memory: MemoryStore) -> None:
        self.settings = settings
        self.memory = memory
        try:
            self.timezone = ZoneInfo(settings.scheduler_timezone)
        except ZoneInfoNotFoundError as exc:
            raise SchedulerError(f"Unknown timezone: {settings.scheduler_timezone}") from exc
        self._scheduler = AsyncIOScheduler(timezone=self.timezone)
        self.on_fire: TaskFireHandler | None = None
        self._started = False

    @property
    def running(self) -> bool:
        return self._started and self._scheduler.running

    async def start(self) -> None:
        if self._started:
            return
        self._scheduler.start()
        self._started = True
        for task in await self.memory.enabled_tasks():
            try:
                self._add_job(task)
            except Exception:
                logger.exception("failed to restore scheduled task %s", task.id)
        logger.info("scheduler started (%s tasks)", len(self._scheduler.get_jobs()))

    async def stop(self) -> None:
        if self._started:
            self._scheduler.shutdown(wait=False)
            self._started = False
            logger.info("scheduler stopped")

    def _add_job(self, task: TaskRecord) -> None:
        timezone = ZoneInfo(task.timezone) if task.timezone else self.timezone
        trigger = CronTrigger.from_crontab(task.cron, timezone=timezone)
        self._scheduler.add_job(
            self._fire,
            trigger=trigger,
            args=[task.id],
            id=task.id,
            name=task.name,
            replace_existing=True,
            coalesce=True,
            max_instances=1,
            misfire_grace_time=120,
        )

    async def schedule(
        self,
        device_id: str,
        *,
        name: str,
        cron: str,
        prompt: str,
        timezone: str | None = None,
    ) -> TaskRecord:
        cron = cron.strip()
        prompt = prompt.strip()
        name = name.strip() or prompt[:30]
        if not prompt:
            raise SchedulerError("Task prompt cannot be empty")
        timezone = timezone or self.settings.scheduler_timezone
        try:
            ZoneInfo(timezone)
            CronTrigger.from_crontab(cron, timezone=ZoneInfo(timezone))
        except (ValueError, ZoneInfoNotFoundError) as exc:
            raise SchedulerError(f"Invalid cron expression or timezone: {exc}") from exc

        existing = await self.memory.list_tasks(device_id)
        if len(existing) >= MAX_TASKS_PER_DEVICE:
            raise SchedulerError(f"Maximum {MAX_TASKS_PER_DEVICE} scheduled tasks per device")

        task = TaskRecord(
            id=new_message_id("task"),
            device_id=device_id,
            name=name[:100],
            cron=cron,
            prompt=prompt[:2000],
            timezone=timezone,
            enabled=True,
            created_at=datetime.now(UTC).isoformat(timespec="seconds").replace("+00:00", "Z"),
            last_run_at=None,
        )
        await self.memory.add_task(task)
        self._add_job(task)
        logger.info("scheduled task %s (%s) for device %s", task.id, task.cron, device_id)
        return task

    async def cancel(self, device_id: str, task_id: str) -> bool:
        task = await self.memory.get_task(task_id)
        if task is None or task.device_id != device_id:
            return False
        if self._scheduler.get_job(task_id):
            self._scheduler.remove_job(task_id)
        return await self.memory.delete_task(device_id, task_id)

    async def list_tasks(self, device_id: str) -> list[TaskRecord]:
        return await self.memory.list_tasks(device_id)

    def next_run_time(self, task_id: str) -> str | None:
        job = self._scheduler.get_job(task_id) if self._started else None
        if job is None or job.next_run_time is None:
            return None
        return job.next_run_time.isoformat()

    async def _fire(self, task_id: str) -> None:
        task = await self.memory.get_task(task_id)
        if task is None or not task.enabled:
            return
        logger.info("firing scheduled task %s (%s)", task.id, task.name)
        await self.memory.mark_task_run(task_id)
        if self.on_fire is None:
            logger.warning("no on_fire handler configured; task %s skipped", task_id)
            return
        try:
            await self.on_fire(task, "scheduled_routine")
        except Exception:
            logger.exception("scheduled task %s handler failed", task_id)
