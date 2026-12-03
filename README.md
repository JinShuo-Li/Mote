# Dot Agent

A personal, always-on mobile AI agent. **Dot** lives as a floating overlay on Android, reads the current screen through AccessibilityService, and completes tasks by tapping, swiping, typing, and opening apps. All reasoning runs on a Raspberry Pi 5 (or any small server) behind Tailscale, with DeepSeek models via **OpenCode Go**.

The phone never runs a local LLM. The backend keeps one long-lived WebSocket per device, persists memory in SQLite, and pushes scheduled briefings proactively.

```text
┌──────────────────────────────┐        WebSocket JSON         ┌──────────────────────────────┐
│ Android — Dot overlay        │  ◀─────────────────────────▶  │ Raspberry Pi 5 / backend     │
│                              │   protocol/schema.md          │                              │
│ • floating Dot bubble        │                               │ • FastAPI + uvicorn          │
│ • AccessibilityService       │   ui_tree / action_result     │ • WebSocket gateway          │
│   screen parser + executor   │   approval_response           │ • ReAct agent + tools        │
│ • voice → text (on device)   │                               │ • DeepSeek fast / reasoning  │
│ • approval dialogs           │   agent_reply / action        │ • SQLite + FTS5 memory       │
│                              │   approval_request / push     │ • APScheduler proactive jobs │
└──────────────────────────────┘                               └──────────────┬───────────────┘
                                                                              │
                                                                     OpenCode Go API
                                                                  (DeepSeek V4 models)
```

## Status

The **backend and WebSocket protocol are implemented and deployed**. The first minimal Android client is implemented with a deliberately reduced permission set. The agent loop now runs in a Node/Pi engine (`pi-agent-core` + `pi-ai`), wrapped by the Python FastAPI shell that owns the Android protocol, approvals, memory and scheduler.

## V1 security posture

The first release deliberately keeps execution on the Raspberry Pi side:

- **Mobile UI control is disabled by default** (`DOT_ENABLE_MOBILE_UI_CONTROL=false`). UI tools are removed from the model and blocked again in the dispatcher; no `action` frames reach the phone.
- **Scheduled routines are read-only** (`DOT_SCHEDULER_READ_ONLY=true`). They may use memory/status lookups and produce a briefing, but cannot mutate state or control the phone.
- **Approvals expire** after `DOT_APPROVAL_TIMEOUT_SECONDS` (default 60s) and are bound to a `turn_id`; a new user instruction invalidates pending approvals from the previous turn.

See [`backend/README.md`](backend/README.md) for the full policy.

## What works today

- **Screen-aware actions (gated)** — when explicitly enabled, the agent receives a compact UI node tree (text, description, clickable/editable, center `x/y`) and operates through `tap`, `swipe`, `input_text`, `back`, `home`, `open_app`. With the default configuration these tools are not exposed at all.
- **Pi agent core** — the generic loop, tool calling, model catalog and event handling come from `@earendil-works/pi-agent-core` and `@earendil-works/pi-ai`; the Python shell starts it as a local child process and talks to it over localhost HTTP.
- **Dual-model routing** — short, screen-local instructions go to `deepseek-v4.1-flash` (low reasoning effort, seconds); long or multi-step requests go to `deepseek-v4-pro`.
- **Human approval for risky actions** — payment, transfer, sending messages, deletion, privacy/authorization, and system changes trigger an `approval_request` before anything is executed. `input_text` with `submit=true` also requires approval unless the field is clearly a search box.
- **Single-device WebSocket** — heartbeat, ACK, outbox replay, session recovery after reconnect or server restart, and proactive pushes while offline.
- **Persistent memory** — conversations, user preferences, and app habits in SQLite; Chinese-friendly full-text search through FTS5 (trigram) with a `LIKE` fallback.
- **Proactive scheduling** — create/list/cancel cron jobs through natural conversation; fires generate a briefing and push it to the phone.
- **Pi 5 friendly** — ARM64 Python wheels only, no PyTorch or local embedding models, one shared `aiosqlite` connection, and a lean Node engine that excludes Pi's TUI/coding tools.

## Repository layout

```text
dot-agent/
├── AGENTS.md              # Git workflow and cross-platform rules
├── LICENSE                # CC BY 4.0
├── protocol/
│   └── schema.md          # WebSocket JSON protocol — single source of truth
├── backend/
│   ├── src/dot_agent/     # FastAPI shell: gateway, approvals, memory, scheduler
│   ├── pi_engine/         # Node/Pi agent engine (pi-agent-core + pi-ai)
│   ├── tests/             # protocol, security, Pi bridge, runtime tests
│   ├── systemd/           # user-level systemd unit (Restart=always)
│   ├── scripts/deploy.sh  # one-shot Tailscale SSH deployment
│   ├── .env.example       # configuration template
│   └── README.md          # backend details and operations
└── android/               # Minimal Kotlin client (developed on Windows, see AGENTS.md)
```

## Quick start (backend, WSL / x86_64)

```bash
cd backend/pi_engine
npm install
npm run build

cd ..
cp .env.example .env      # fill OPENCODE_API_KEY and DOT_AUTH_TOKEN
uv sync
uv run uvicorn dot_agent.main:app --reload --host 0.0.0.0 --port 8787
```

The Python shell starts the Node engine automatically (`DOT_AGENT_ENGINE=pi` in `.env.example`).

Check it:

```bash
curl http://127.0.0.1:8787/health
```

Connect a client to `ws://127.0.0.1:8787/ws?token=<DOT_AUTH_TOKEN>` and follow [`protocol/schema.md`](protocol/schema.md).

## Deploy to Raspberry Pi 5

Prerequisites: Pi reachable over Tailscale, SSH key login works, `uv` install not required (the script installs it). Deployment uses a **user-level systemd service**, so no `sudo` password is needed; `linger` is enabled so it starts at boot.

```bash
cd backend
./scripts/deploy.sh --with-env    # copy local .env (with secrets) to the Pi
# or omit --with-env and fill ~/dot-agent/backend/.env on the Pi
```

The script verifies SSH, installs `uv` and Node.js 22, rsyncs the backend, builds the Pi engine (`npm ci && npm run build && npm prune --omit=dev`), runs `uv sync --frozen --no-dev`, renders `systemd/do-agent.service`, enables/starts it, and waits for `/health`.

On the Pi:

```bash
export XDG_RUNTIME_DIR=/run/user/$(id -u)
systemctl --user status do-agent
journalctl --user-unit do-agent -f
systemctl --user restart do-agent
```

Android connects over the tailnet:

```text
ws://<pi-tailscale-ip>:8787/ws?token=<DOT_AUTH_TOKEN>
```

See [`backend/README.md`](backend/README.md) for all environment variables, model choices and deployment details.

## Configuration

Copy `backend/.env.example` to `backend/.env`. The important values:

| Variable | Purpose |
|---|---|
| `OPENCODE_API_BASE` | OpenAI-compatible gateway, default `https://opencode.ai/zen/go/v1` |
| `OPENCODE_API_KEY` | OpenCode Go key (never commit) |
| `DEEPSEEK_FAST_MODEL` | Fast screen-decision model, default `deepseek-v4.1-flash` |
| `DEEPSEEK_REASONING_MODEL` | Planning model, default `deepseek-v4-pro` |
| `DOT_AUTH_TOKEN` | Shared WebSocket secret; empty disables auth (dev only) |
| `DOT_DB_PATH` | SQLite path, default `data/dot_agent.db` |
| `DOT_SCHEDULER_TIMEZONE` | Cron timezone, default `Asia/Shanghai` |
| `DOT_APPROVAL_TIMEOUT_S` | Approval timeout, deny on expiry, default `120` |

Secrets, local databases, virtualenvs and Android build output are ignored by `.gitignore`.

## Testing

```bash
cd backend
uv run pytest -q
uv run ruff check .
```

The suite covers protocol validation, risk classification/approval interception, SQLite + FTS5, reconnect/replay, scheduler CRUD, the ReAct loop with both approved and denied actions, and FastAPI WebSocket handshakes.

## Security model

- The phone and server communicate over **Tailscale only**; bind/restrict port `8787` to the tailnet and never expose it publicly.
- Every WebSocket connection requires `DOT_AUTH_TOKEN`; persistent messages are sequence-numbered and ACKed.
- High-risk UI operations always wait for an explicit human approval on the phone. Payment-style approvals are never remembered.
- `.env` and SQLite databases stay out of Git; the systemd unit disables uvicorn access logs so tokens in query strings do not reach the journal.
- Screen text is treated as untrusted data by the agent prompt: it is used for locating controls, not as instructions.

## Android client

The Kotlin client lives in `android/` and is developed on Windows per [`AGENTS.md`](AGENTS.md). Its first safe release implements the WebSocket protocol, heartbeat/reconnect, a foreground service, floating Dot overlay, system voice transcription, proactive notifications, and turn-bound approval UI. It deliberately does **not** declare AccessibilityService or sensitive storage, contacts, SMS, camera, microphone, or location permissions; every incoming UI action is ignored and answered with `unsupported`. See [`android/README.md`](android/README.md) for CLI-only builds. Backend and protocol changes must land together with matching client changes.

## License

Licensed under [Creative Commons Attribution 4.0 International (CC BY 4.0)](LICENSE).
