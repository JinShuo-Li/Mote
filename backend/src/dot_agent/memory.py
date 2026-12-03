"""Lightweight persistence: SQLite + FTS5.

One shared aiosqlite connection keeps memory overhead tiny on the Pi (no ORM,
no embedding model). Writes are serialized with a lock; reads run concurrently.
"""

from __future__ import annotations

import asyncio
import logging
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

import aiosqlite

logger = logging.getLogger(__name__)

_SCHEMA = """
CREATE TABLE IF NOT EXISTS conversations (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    conversation_id TEXT NOT NULL DEFAULT 'default',
    role TEXT NOT NULL CHECK (role IN ('user', 'assistant', 'system')),
    content TEXT NOT NULL,
    mode TEXT,
    client_msg_id TEXT,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_conversations_device
    ON conversations (device_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_conversations_conversation
    ON conversations (device_id, conversation_id, id DESC);
CREATE UNIQUE INDEX IF NOT EXISTS idx_conversations_client_msg
    ON conversations (device_id, client_msg_id)
    WHERE client_msg_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS conversation_summaries (
    device_id TEXT NOT NULL,
    conversation_id TEXT NOT NULL,
    summary TEXT NOT NULL,
    covered_until_id INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (device_id, conversation_id)
);

CREATE TABLE IF NOT EXISTS preferences (
    device_id TEXT NOT NULL,
    key TEXT NOT NULL,
    value TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (device_id, key)
);

CREATE TABLE IF NOT EXISTS app_habits (
    device_id TEXT NOT NULL,
    package TEXT NOT NULL,
    app_name TEXT NOT NULL DEFAULT '',
    action TEXT NOT NULL,
    count INTEGER NOT NULL DEFAULT 1,
    last_used TEXT NOT NULL,
    PRIMARY KEY (device_id, package, app_name, action)
);

CREATE TABLE IF NOT EXISTS scheduled_tasks (
    id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    name TEXT NOT NULL,
    cron TEXT NOT NULL,
    prompt TEXT NOT NULL,
    timezone TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    last_run_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_tasks_device ON scheduled_tasks (device_id, enabled);

CREATE TABLE IF NOT EXISTS turn_metrics (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    conversation_id TEXT NOT NULL DEFAULT 'default',
    turn_id TEXT NOT NULL,
    mode TEXT NOT NULL,
    model TEXT NOT NULL,
    outcome TEXT NOT NULL,
    steps INTEGER NOT NULL DEFAULT 0,
    tool_calls INTEGER NOT NULL DEFAULT 0,
    action_calls INTEGER NOT NULL DEFAULT 0,
    latency_ms INTEGER NOT NULL DEFAULT 0,
    prompt_tokens INTEGER NOT NULL DEFAULT 0,
    completion_tokens INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_metrics_device ON turn_metrics (device_id, id DESC);
"""

_FTS_SCHEMA = """
CREATE VIRTUAL TABLE IF NOT EXISTS conversations_fts USING fts5(
    content,
    content='conversations',
    content_rowid='id',
    tokenize='trigram'
);
CREATE TRIGGER IF NOT EXISTS conversations_ai AFTER INSERT ON conversations BEGIN
    INSERT INTO conversations_fts (rowid, content) VALUES (new.id, new.content);
END;
CREATE TRIGGER IF NOT EXISTS conversations_ad AFTER DELETE ON conversations BEGIN
    INSERT INTO conversations_fts (conversations_fts, rowid, content)
    VALUES ('delete', old.id, old.content);
END;
CREATE TRIGGER IF NOT EXISTS conversations_au AFTER UPDATE ON conversations BEGIN
    INSERT INTO conversations_fts (conversations_fts, rowid, content)
    VALUES ('delete', old.id, old.content);
    INSERT INTO conversations_fts (rowid, content) VALUES (new.id, new.content);
END;
"""


def _now() -> str:
    return datetime.now(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")


@dataclass(slots=True)
class StoredMessage:
    id: int
    role: str
    content: str
    mode: str | None
    created_at: str


@dataclass(slots=True)
class TaskRecord:
    id: str
    device_id: str
    name: str
    cron: str
    prompt: str
    timezone: str
    enabled: bool
    created_at: str
    last_run_at: str | None


class MemoryStore:
    def __init__(self, db_path: Path | str) -> None:
        self._path = Path(db_path)
        self._db: aiosqlite.Connection | None = None
        self._write_lock = asyncio.Lock()
        self._fts_enabled = False

    @property
    def connected(self) -> bool:
        return self._db is not None

    async def connect(self) -> None:
        if self._db is not None:
            return
        self._path.parent.mkdir(parents=True, exist_ok=True)
        self._db = await aiosqlite.connect(self._path)
        self._db.row_factory = aiosqlite.Row
        await self._db.execute("PRAGMA journal_mode=WAL")
        await self._db.execute("PRAGMA synchronous=NORMAL")
        await self._db.execute("PRAGMA foreign_keys=ON")
        await self._db.execute("PRAGMA busy_timeout=5000")
        await self._db.execute("PRAGMA temp_store=MEMORY")
        await self._db.executescript(_SCHEMA)
        await self._migrate()
        try:
            await self._db.executescript(_FTS_SCHEMA)
            self._fts_enabled = True
        except aiosqlite.OperationalError:
            logger.warning("SQLite FTS5/trigram unavailable; falling back to LIKE search")
            self._fts_enabled = False
        await self._db.commit()
        logger.info("memory store ready at %s (fts=%s)", self._path, self._fts_enabled)

    async def _migrate(self) -> None:
        """Add columns introduced after the first schema version."""
        db = self._require_db()
        cursor = await db.execute("PRAGMA table_info(conversations)")
        columns = {row["name"] for row in await cursor.fetchall()}
        await cursor.close()
        if "conversation_id" not in columns:
            await db.execute(
                "ALTER TABLE conversations "
                "ADD COLUMN conversation_id TEXT NOT NULL DEFAULT 'default'"
            )
        await db.execute(
            "CREATE INDEX IF NOT EXISTS idx_conversations_conversation "
            "ON conversations (device_id, conversation_id, id DESC)"
        )

    async def close(self) -> None:
        if self._db is not None:
            await self._db.close()
            self._db = None

    def _require_db(self) -> aiosqlite.Connection:
        if self._db is None:
            raise RuntimeError("MemoryStore.connect() must be called first")
        return self._db

    async def _write(self, sql: str, params: tuple[Any, ...] = ()) -> None:
        db = self._require_db()
        async with self._write_lock:
            await db.execute(sql, params)
            await db.commit()

    # ------------------------------------------------------------------ messages
    async def add_message(
        self,
        device_id: str,
        role: str,
        content: str,
        *,
        mode: str | None = None,
        client_msg_id: str | None = None,
        conversation_id: str = "default",
    ) -> int:
        db = self._require_db()
        content = content.strip()
        if not content:
            raise ValueError("message content must not be empty")
        async with self._write_lock:
            cursor = await db.execute(
                """
                INSERT OR IGNORE INTO conversations
                    (device_id, conversation_id, role, content, mode,
                     client_msg_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    device_id,
                    conversation_id or "default",
                    role,
                    content[:20_000],
                    mode,
                    client_msg_id,
                    _now(),
                ),
            )
            await db.commit()
            if cursor.lastrowid and cursor.rowcount:
                return int(cursor.lastrowid)
        if client_msg_id:
            row = await self._fetchone(
                "SELECT id FROM conversations WHERE device_id = ? AND client_msg_id = ?",
                (device_id, client_msg_id),
            )
            if row:
                return int(row["id"])
        raise RuntimeError("failed to persist message")

    async def has_client_message(self, device_id: str, client_msg_id: str) -> bool:
        row = await self._fetchone(
            "SELECT 1 FROM conversations WHERE device_id = ? AND client_msg_id = ?",
            (device_id, client_msg_id),
        )
        return row is not None

    async def recent_messages(
        self,
        device_id: str,
        limit: int = 12,
        conversation_id: str | None = None,
    ) -> list[StoredMessage]:
        db = self._require_db()
        params: list[Any] = [device_id]
        sql = """
            SELECT id, role, content, mode, created_at
            FROM conversations
            WHERE device_id = ?
            """
        if conversation_id is not None:
            sql += " AND conversation_id = ?"
            params.append(conversation_id or "default")
        sql += " ORDER BY id DESC LIMIT ?"
        params.append(max(1, limit))
        cursor = await db.execute(sql, tuple(params))
        rows = await cursor.fetchall()
        await cursor.close()
        return [self._message_from_row(row) for row in reversed(rows)]

    async def conversation_messages(
        self,
        device_id: str,
        conversation_id: str,
        *,
        limit: int = 200,
        before_id: int | None = None,
    ) -> list[StoredMessage]:
        """Return one conversation in ascending order for client backfill."""
        db = self._require_db()
        params: list[Any] = [device_id, conversation_id or "default"]
        sql = """
            SELECT id, role, content, mode, created_at
            FROM conversations
            WHERE device_id = ? AND conversation_id = ?
            """
        if before_id is not None:
            sql += " AND id < ?"
            params.append(before_id)
        sql += " ORDER BY id DESC LIMIT ?"
        params.append(max(1, min(limit, 500)))
        cursor = await db.execute(sql, tuple(params))
        rows = await cursor.fetchall()
        await cursor.close()
        return [self._message_from_row(row) for row in reversed(rows)]

    async def list_conversations(self, device_id: str, limit: int = 50) -> list[dict[str, Any]]:
        db = self._require_db()
        cursor = await db.execute(
            """
            SELECT conversation_id,
                   COUNT(*) AS message_count,
                   MAX(created_at) AS last_at,
                   MIN(id) AS first_id,
                   MAX(id) AS last_id
            FROM conversations
            WHERE device_id = ?
            GROUP BY conversation_id
            ORDER BY last_id DESC
            LIMIT ?
            """,
            (device_id, max(1, min(limit, 200))),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        result: list[dict[str, Any]] = []
        for row in rows:
            preview_row = await self._fetchone(
                "SELECT content FROM conversations WHERE id = ?", (row["last_id"],)
            )
            preview = (preview_row["content"] if preview_row else "")[:120]
            result.append(
                {
                    "conversation_id": row["conversation_id"],
                    "message_count": row["message_count"],
                    "last_at": row["last_at"],
                    "preview": preview,
                }
            )
        return result

    async def conversation_message_count(self, device_id: str, conversation_id: str) -> int:
        row = await self._fetchone(
            """
            SELECT COUNT(*) AS total FROM conversations
            WHERE device_id = ? AND conversation_id = ?
            """,
            (device_id, conversation_id or "default"),
        )
        return int(row["total"]) if row else 0

    async def messages_before(
        self,
        device_id: str,
        conversation_id: str,
        before_id: int,
        limit: int = 40,
    ) -> list[StoredMessage]:
        db = self._require_db()
        cursor = await db.execute(
            """
            SELECT id, role, content, mode, created_at
            FROM conversations
            WHERE device_id = ? AND conversation_id = ? AND id < ?
            ORDER BY id DESC LIMIT ?
            """,
            (device_id, conversation_id or "default", before_id, max(1, limit)),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        return [self._message_from_row(row) for row in reversed(rows)]

    async def get_summary(self, device_id: str, conversation_id: str) -> tuple[str, int]:
        row = await self._fetchone(
            """
            SELECT summary, covered_until_id FROM conversation_summaries
            WHERE device_id = ? AND conversation_id = ?
            """,
            (device_id, conversation_id or "default"),
        )
        if row is None:
            return "", 0
        return str(row["summary"]), int(row["covered_until_id"])

    async def set_summary(
        self,
        device_id: str,
        conversation_id: str,
        summary: str,
        covered_until_id: int,
    ) -> None:
        await self._write(
            """
            INSERT INTO conversation_summaries
                (device_id, conversation_id, summary, covered_until_id, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (device_id, conversation_id)
            DO UPDATE SET summary = excluded.summary,
                          covered_until_id = excluded.covered_until_id,
                          updated_at = excluded.updated_at
            """,
            (
                device_id,
                conversation_id or "default",
                summary[:4000],
                covered_until_id,
                _now(),
            ),
        )

    async def delete_conversation(self, device_id: str, conversation_id: str) -> int:
        db = self._require_db()
        async with self._write_lock:
            cursor = await db.execute(
                "DELETE FROM conversations WHERE device_id = ? AND conversation_id = ?",
                (device_id, conversation_id or "default"),
            )
            await db.execute(
                "DELETE FROM conversation_summaries WHERE device_id = ? AND conversation_id = ?",
                (device_id, conversation_id or "default"),
            )
            await db.commit()
            return int(cursor.rowcount or 0)

    async def delete_all_messages(self, device_id: str) -> int:
        db = self._require_db()
        async with self._write_lock:
            cursor = await db.execute("DELETE FROM conversations WHERE device_id = ?", (device_id,))
            await db.execute("DELETE FROM conversation_summaries WHERE device_id = ?", (device_id,))
            await db.commit()
            return int(cursor.rowcount or 0)

    async def export_messages(self, device_id: str, limit: int = 5000) -> list[dict[str, Any]]:
        db = self._require_db()
        cursor = await db.execute(
            """
            SELECT id, conversation_id, role, content, mode, created_at
            FROM conversations
            WHERE device_id = ?
            ORDER BY id ASC
            LIMIT ?
            """,
            (device_id, max(1, limit)),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        return [
            {
                "id": row["id"],
                "conversation_id": row["conversation_id"],
                "role": row["role"],
                "text": row["content"],
                "mode": row["mode"],
                "at": row["created_at"],
            }
            for row in rows
        ]

    async def prune_history(self, retention_days: int) -> int:
        if retention_days <= 0:
            return 0
        db = self._require_db()
        cutoff = datetime.now(UTC) - timedelta(days=retention_days)
        stamp = cutoff.isoformat(timespec="seconds").replace("+00:00", "Z")
        async with self._write_lock:
            cursor = await db.execute("DELETE FROM conversations WHERE created_at < ?", (stamp,))
            await db.execute("DELETE FROM turn_metrics WHERE created_at < ?", (stamp,))
            await db.commit()
            return int(cursor.rowcount or 0)

    async def search_messages(
        self, device_id: str, query: str, limit: int = 8
    ) -> list[StoredMessage]:
        query = query.strip()
        if not query:
            return []
        results: list[StoredMessage] = []
        db = self._require_db()

        if self._fts_enabled and len(query) >= 3:
            terms = [term for term in query.split() if term]
            match = " OR ".join(f'"{term.replace(chr(34), chr(34) * 2)}"' for term in terms)
            try:
                cursor = await db.execute(
                    """
                    SELECT c.id, c.role, c.content, c.mode, c.created_at
                    FROM conversations_fts f
                    JOIN conversations c ON c.id = f.rowid
                    WHERE conversations_fts MATCH ? AND c.device_id = ?
                    ORDER BY rank
                    LIMIT ?
                    """,
                    (match, device_id, max(1, limit)),
                )
                rows = await cursor.fetchall()
                await cursor.close()
                results = [
                    StoredMessage(
                        id=row["id"],
                        role=row["role"],
                        content=row["content"],
                        mode=row["mode"],
                        created_at=row["created_at"],
                    )
                    for row in rows
                ]
            except aiosqlite.OperationalError:
                logger.debug("FTS query failed; falling back to LIKE", exc_info=True)

        if results:
            return results

        cursor = await db.execute(
            """
            SELECT id, role, content, mode, created_at
            FROM conversations
            WHERE device_id = ? AND content LIKE ?
            ORDER BY id DESC
            LIMIT ?
            """,
            (device_id, f"%{query}%", max(1, limit)),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        return [
            StoredMessage(
                id=row["id"],
                role=row["role"],
                content=row["content"],
                mode=row["mode"],
                created_at=row["created_at"],
            )
            for row in rows
        ]

    # --------------------------------------------------------------- preferences
    async def set_preference(self, device_id: str, key: str, value: str) -> None:
        await self._write(
            """
            INSERT INTO preferences (device_id, key, value, updated_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (device_id, key)
            DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at
            """,
            (device_id, key.strip()[:128], value.strip()[:2000], _now()),
        )

    async def get_preferences(self, device_id: str) -> dict[str, str]:
        db = self._require_db()
        cursor = await db.execute(
            "SELECT key, value FROM preferences WHERE device_id = ? ORDER BY updated_at DESC",
            (device_id,),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        return {row["key"]: row["value"] for row in rows}

    async def delete_preference(self, device_id: str, key: str) -> None:
        await self._write(
            "DELETE FROM preferences WHERE device_id = ? AND key = ?",
            (device_id, key),
        )

    # ---------------------------------------------------------------- app habits
    async def record_app_action(
        self, device_id: str, package: str, app_name: str, action: str
    ) -> None:
        if not package:
            return
        await self._write(
            """
            INSERT INTO app_habits (device_id, package, app_name, action, count, last_used)
            VALUES (?, ?, ?, ?, 1, ?)
            ON CONFLICT (device_id, package, app_name, action)
            DO UPDATE SET count = count + 1, last_used = excluded.last_used
            """,
            (device_id, package[:200], app_name[:200], action[:64], _now()),
        )

    async def top_app_habits(self, device_id: str, limit: int = 5) -> list[dict[str, Any]]:
        db = self._require_db()
        cursor = await db.execute(
            """
            SELECT package, app_name, action, count, last_used
            FROM app_habits
            WHERE device_id = ?
            ORDER BY count DESC, last_used DESC
            LIMIT ?
            """,
            (device_id, max(1, limit)),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        return [dict(row) for row in rows]

    # -------------------------------------------------------------------- tasks
    async def add_task(self, task: TaskRecord) -> None:
        await self._write(
            """
            INSERT INTO scheduled_tasks
                (id, device_id, name, cron, prompt, timezone, enabled, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                task.id,
                task.device_id,
                task.name,
                task.cron,
                task.prompt,
                task.timezone,
                int(task.enabled),
                task.created_at,
            ),
        )

    async def get_task(self, task_id: str) -> TaskRecord | None:
        row = await self._fetchone("SELECT * FROM scheduled_tasks WHERE id = ?", (task_id,))
        return self._task_from_row(row) if row else None

    async def list_tasks(self, device_id: str, include_disabled: bool = True) -> list[TaskRecord]:
        db = self._require_db()
        sql = "SELECT * FROM scheduled_tasks WHERE device_id = ?"
        if not include_disabled:
            sql += " AND enabled = 1"
        sql += " ORDER BY created_at ASC"
        cursor = await db.execute(sql, (device_id,))
        rows = await cursor.fetchall()
        await cursor.close()
        return [self._task_from_row(row) for row in rows]

    async def enabled_tasks(self) -> list[TaskRecord]:
        db = self._require_db()
        cursor = await db.execute("SELECT * FROM scheduled_tasks WHERE enabled = 1")
        rows = await cursor.fetchall()
        await cursor.close()
        return [self._task_from_row(row) for row in rows]

    async def delete_task(self, device_id: str, task_id: str) -> bool:
        db = self._require_db()
        async with self._write_lock:
            cursor = await db.execute(
                "DELETE FROM scheduled_tasks WHERE id = ? AND device_id = ?",
                (task_id, device_id),
            )
            await db.commit()
            return bool(cursor.rowcount)

    async def mark_task_run(self, task_id: str) -> None:
        await self._write(
            "UPDATE scheduled_tasks SET last_run_at = ? WHERE id = ?",
            (_now(), task_id),
        )

    async def set_task_enabled(self, device_id: str, task_id: str, enabled: bool) -> bool:
        db = self._require_db()
        async with self._write_lock:
            cursor = await db.execute(
                "UPDATE scheduled_tasks SET enabled = ? WHERE id = ? AND device_id = ?",
                (int(enabled), task_id, device_id),
            )
            await db.commit()
            return bool(cursor.rowcount)

    # ------------------------------------------------------------------ metrics
    async def record_turn_metric(
        self,
        device_id: str,
        *,
        conversation_id: str,
        turn_id: str,
        mode: str,
        model: str,
        outcome: str,
        steps: int,
        tool_calls: int,
        action_calls: int,
        latency_ms: int,
        prompt_tokens: int = 0,
        completion_tokens: int = 0,
    ) -> None:
        await self._write(
            """
            INSERT INTO turn_metrics
                (device_id, conversation_id, turn_id, mode, model, outcome, steps,
                 tool_calls, action_calls, latency_ms, prompt_tokens,
                 completion_tokens, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                device_id,
                conversation_id or "default",
                turn_id,
                mode,
                model,
                outcome,
                int(steps),
                int(tool_calls),
                int(action_calls),
                int(latency_ms),
                int(prompt_tokens),
                int(completion_tokens),
                _now(),
            ),
        )

    async def metrics_summary(self, device_id: str, since_hours: int = 168) -> dict[str, Any]:
        db = self._require_db()
        cutoff = datetime.now(UTC) - timedelta(hours=max(1, since_hours))
        since = cutoff.isoformat(timespec="seconds").replace("+00:00", "Z")
        cursor = await db.execute(
            """
            SELECT outcome, latency_ms, prompt_tokens, completion_tokens, model,
                   steps, tool_calls, action_calls
            FROM turn_metrics
            WHERE device_id = ? AND created_at >= ?
            ORDER BY id DESC
            LIMIT 500
            """,
            (device_id, since),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        if not rows:
            return {
                "window_hours": since_hours,
                "turns": 0,
                "success_rate": None,
                "latency_ms_avg": None,
                "latency_ms_p95": None,
                "tokens": {"prompt": 0, "completion": 0},
                "models": {},
                "steps_avg": None,
            }
        latencies = sorted(int(row["latency_ms"]) for row in rows)
        successes = sum(1 for row in rows if row["outcome"] == "stop")
        models: dict[str, int] = {}
        for row in rows:
            models[row["model"]] = models.get(row["model"], 0) + 1
        p95 = latencies[min(len(latencies) - 1, int(len(latencies) * 0.95))]
        return {
            "window_hours": since_hours,
            "turns": len(rows),
            "success_rate": round(successes / len(rows), 3),
            "latency_ms_avg": round(sum(latencies) / len(latencies)),
            "latency_ms_p95": p95,
            "tokens": {
                "prompt": sum(int(row["prompt_tokens"]) for row in rows),
                "completion": sum(int(row["completion_tokens"]) for row in rows),
            },
            "models": models,
            "steps_avg": round(sum(int(row["steps"]) for row in rows) / len(rows), 2),
            "tool_calls_avg": round(sum(int(row["tool_calls"]) for row in rows) / len(rows), 2),
            "action_calls_avg": round(sum(int(row["action_calls"]) for row in rows) / len(rows), 2),
        }

    @staticmethod
    def _message_from_row(row: aiosqlite.Row) -> StoredMessage:
        return StoredMessage(
            id=row["id"],
            role=row["role"],
            content=row["content"],
            mode=row["mode"],
            created_at=row["created_at"],
        )

    @staticmethod
    def _task_from_row(row: aiosqlite.Row) -> TaskRecord:
        return TaskRecord(
            id=row["id"],
            device_id=row["device_id"],
            name=row["name"],
            cron=row["cron"],
            prompt=row["prompt"],
            timezone=row["timezone"],
            enabled=bool(row["enabled"]),
            created_at=row["created_at"],
            last_run_at=row["last_run_at"],
        )

    async def _fetchone(self, sql: str, params: tuple[Any, ...]) -> aiosqlite.Row | None:
        db = self._require_db()
        cursor = await db.execute(sql, params)
        row = await cursor.fetchone()
        await cursor.close()
        return row
