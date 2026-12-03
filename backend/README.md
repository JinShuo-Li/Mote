# Dot Agent Backend

Personal always-on mobile AI agent backend: FastAPI + WebSocket + DeepSeek (OpenCode Go) + SQLite + APScheduler.

Designed to run on a Raspberry Pi 5 (ARM64, 4 GB RAM) behind Tailscale. All reasoning happens remotely; no local ML models or embeddings are used.

## Architecture

```text
Android Dot (overlay + AccessibilityService)
        │  WebSocket JSON (protocol/schema.md)
        ▼
FastAPI WebSocket gateway
        │
        ├── Agent runtime (ReAct tool-calling loop)
        │      ├── fast model    deepseek-v4.1-flash   (screen-aware quick actions)
        │      └── reasoning     deepseek-v4-pro       (multi-step planning)
        │      └── policy gates:
        │             • mobile UI tools disabled by default
        │             • read-only scheduled routines
        │             • high-risk interceptor → approval_request → Android UI
        │
        ├── SQLite (aiosqlite + FTS5)  conversations / preferences / app habits / tasks
        └── APScheduler              cron jobs → proactive_push
```

## Security posture (v1)

The first release deliberately shrinks the execution boundary to the Raspberry Pi (the "cloud brain"):

- **Mobile UI control is off by default.** `DOT_ENABLE_MOBILE_UI_CONTROL=false` removes every UI tool (`tap`, `swipe`, `input_text`, `back`, `home`, `open_app`) from the LLM tool list. Even if the model hallucinates one, the dispatcher blocks it with `{"status":"blocked","reason":"Mobile UI control is disabled by server security policy"}` and no WebSocket `action` frame is sent. The model is instructed to give natural-language steps instead.
- **Scheduled routines are read-only by default.** `DOT_SCHEDULER_READ_ONLY=true` restricts `scheduled_routine` runs to `search_memory`, `list_tasks` and `reply`. Side-effect tools (`remember`, `schedule_task`, `cancel_task`) and all UI control are blocked, so a prompt injection in fetched content cannot mutate state. Results are only delivered as a `proactive_push` briefing.
- **Approvals are short-lived and turn-bound.** `DOT_APPROVAL_TIMEOUT_SECONDS=60` is the default card lifetime; expired approvals are denied automatically. Every approval carries a `turn_id`; a new user instruction expires any pending approval from the previous turn and the server emits `approval_expired`.
- **Legacy actions are safe to ignore.** A client that receives an `action`/ui_action while UI control is disabled should ignore it and return `action_result` with `status:"unsupported"`.

## Requirements

- Python >= 3.11
- [uv](https://docs.astral.sh/uv/)
- An OpenCode Go API key (OpenCode Zen console)

## Local development (WSL / x86_64)

```bash
cd backend
cp .env.example .env          # then fill OPENCODE_API_KEY and DOT_AUTH_TOKEN
uv sync
uv run uvicorn dot_agent.main:app --reload --host 0.0.0.0 --port 8787
```

Health check:

```bash
curl http://127.0.0.1:8787/health
```

Run tests and lint:

```bash
uv run pytest -q
uv run ruff check .
```

## Configuration

All app settings use the `DOT_` prefix; OpenCode/DeepSeek settings use their canonical names.

| Variable | Default | Description |
|---|---|---|
| `DOT_HOST` / `DOT_PORT` | `0.0.0.0` / `8787` | HTTP/WebSocket bind address |
| `DOT_WS_PATH` | `/ws` | WebSocket endpoint |
| `DOT_AUTH_TOKEN` | empty | Shared secret; empty disables auth (dev only) |
| `DOT_DB_PATH` | `data/dot_agent.db` | SQLite database path |
| `OPENCODE_API_BASE` | `https://opencode.ai/zen/go/v1` | OpenAI-compatible gateway |
| `OPENCODE_API_KEY` | — | API key (never commit) |
| `DEEPSEEK_FAST_MODEL` | `deepseek-v4.1-flash` | Fast screen-decision model |
| `DEEPSEEK_REASONING_MODEL` | `deepseek-v4-pro` | Reasoning / planning model |
| `DOT_MAX_REACT_STEPS` | `6` | Max tool-calling iterations per request |
| `DOT_FAST_REASONING_EFFORT` | `low` | DeepSeek reasoning effort for the fast model |
| `DOT_REASONING_EFFORT` | `high` | DeepSeek reasoning effort for the reasoning model |
| `DOT_HEARTBEAT_INTERVAL_S` | `25` | Server ping interval |
| `DOT_HEARTBEAT_TIMEOUT_S` | `70` | Idle disconnect threshold |
| `DOT_ENABLE_MOBILE_UI_CONTROL` | `false` | Expose mobile UI tools to the LLM and executor |
| `DOT_APPROVAL_TIMEOUT_SECONDS` | `60` | High-risk approval lifetime (deny on expiry) |
| `DOT_SCHEDULER_READ_ONLY` | `true` | Restrict scheduled routines to read-only tools |
| `DOT_OUTBOX_LIMIT` | `50` | Reconnect replay buffer per device |
| `DOT_SCHEDULER_TIMEZONE` | `Asia/Shanghai` | Cron timezone |

## Protocol

The single source of truth is [`../protocol/schema.md`](../protocol/schema.md). Both the Android client and this backend must be updated together when message fields, action enums, or event types change.

## Raspberry Pi 5 deployment

Prerequisites: Pi reachable over Tailscale and SSH key login works. The deploy uses a user-level systemd service, so `sudo` is not required.

```bash
cd backend
./scripts/deploy.sh --with-env   # or omit --with-env to create .env from the template
```

The script:

1. verifies SSH connectivity over Tailscale;
2. installs `uv` on the Pi if missing;
3. rsyncs `backend/` (excluding `.venv`, `data`, `.env`);
4. copies the local `.env` with `--with-env`, otherwise creates `.env` from `.env.example` (then **fill in the API key and token**);
5. runs `uv sync --frozen --no-dev` (ARM64 wheels only, no local ML);
6. enables `linger` and installs a **user-level** systemd service (`~/.config/systemd/user/do-agent.service`) with `Restart=always`, so no `sudo` is required;
7. starts the service and checks `/health`.

Manage it on the Pi:

```bash
export XDG_RUNTIME_DIR=/run/user/$(id -u)
systemctl --user status do-agent
systemctl --user restart do-agent
journalctl --user-unit do-agent -f
```

If `loginctl show-user "$USER" -p Linger` is not `yes`, run `loginctl enable-linger "$USER"` once so the service starts at boot.

Android connects to:

```text
ws://<pi-tailscale-ip>:8787/ws?token=<DOT_AUTH_TOKEN>
```

Restrict port `8787` to the tailnet (Tailscale ACLs / Pi firewall). Do not expose it to the public internet.

## Layout

```text
backend/
├── pyproject.toml
├── .env.example
├── src/dot_agent/
│   ├── main.py            # FastAPI app + lifespan
│   ├── config.py          # pydantic-settings
│   ├── protocol.py        # inbound/outbound message models
│   ├── gateway.py         # WebSocket auth, handshake, dispatch
│   ├── connection.py      # per-device connection, seq, outbox, heartbeat
│   ├── agent.py           # ReAct loop + tools
│   ├── risk.py            # high-risk classifier / approval policy
│   ├── llm.py             # OpenCode Go client + model router
│   ├── memory.py          # aiosqlite + FTS5 store
│   └── scheduler.py       # APScheduler cron jobs + proactive push
├── systemd/do-agent.service  # user-level unit, Restart=always
├── scripts/deploy.sh         # Tailscale SSH one-shot deploy
└── tests/
```
