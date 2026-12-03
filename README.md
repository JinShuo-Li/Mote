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

The **backend and WebSocket protocol are implemented and deployed**. The Android client now supports full Markdown/LaTeX rendering, docked unread notifications, optional read-only screen context, and a guarded accessibility executor (both default off). The agent loop runs in a Node/Pi engine (`pi-agent-core` + `pi-ai`), wrapped by the Python FastAPI shell that owns the Android protocol, approvals, memory, scheduler and backend-only web tools.

## V1 security posture

The first release deliberately keeps execution on the Raspberry Pi side:

- **Mobile UI control is disabled by default** (`DOT_ENABLE_MOBILE_UI_CONTROL=false`). UI tools are removed from the model and blocked again in the dispatcher; no `action` frames reach the phone.
- **Scheduled routines are read-only** (`DOT_SCHEDULER_READ_ONLY=true`). They may use memory/status lookups and produce a briefing, but cannot mutate state or control the phone.
- **Approvals expire** after `DOT_APPROVAL_TIMEOUT_SECONDS` (default 60s) and are bound to a `turn_id`; a new user instruction invalidates pending approvals from the previous turn.

See [`backend/README.md`](backend/README.md) for the full policy.

## What works today

- **Markdown + LaTeX rendering** — headings, emphasis, lists, quotes, tables, code blocks, links, `$...$` and `$$...$$` math; notifications fall back to plain text.
- **Product-style Android shell** — Chat / Settings tabs, a top-right menu for “new chat” and “history”, WeChat-style composer, and a local persistent transcript grouped by conversation with one-tap restore.
- **Real conversations** — `conversation_id` travels with `hello`, `user_message` and every reply; the backend isolates context per conversation, compacts old turns into a summary, and serves `/history` so a fresh install can backfill past chats.
- **Encrypted at rest** — the auth token and local transcript are sealed with an AES-256-GCM key held in the Android Keystore.
- **Quiet hours & snooze** — configurable silent window (supports crossing midnight) plus “open” and “remind me in an hour” notification actions.
- **Docked Dot** — idle state is a slim vertical 12 dp edge tab; a new reply or briefing morphs it into the full circular Dot, turns it red and pulses, then returns to the tab. While executing a UI action, a soft amber glow surrounds the screen edge and each tap/swipe leaves a fading pale-yellow light mark.
- **Screen-aware actions (gated)** — when explicitly enabled on both server and phone, the agent receives a compact UI node tree (text, description, class, clickable/editable/enabled, bounds, center `x/y`) and prefers `tap_node(node_id)` over guessed coordinates. Tools: `tap_node`, `tap`, `swipe`, `input_text`, `back`, `home`, `open_app`. Defaults are off; password fields and sensitive windows are redacted.
- **Backend-only web tools** — `web_search` against a self-hosted SearXNG, with an automatic Bing RSS fallback when SearXNG is down or its engines return nothing; `web_fetch` goes through a Pi-side HTTP client with optional `DOT_WEB_PROXY`. The phone never fetches pages and has no proxy settings.
- **Pi agent core** — the generic loop, tool calling, model catalog and event handling come from `@earendil-works/pi-agent-core` and `@earendil-works/pi-ai`; the Python shell starts it as a local child process and talks to it over localhost HTTP. Python remains the single source of truth for tool names and JSON schemas.
- **Observability** — every turn records latency, steps, tool/action counts, tokens and outcome; the authenticated `/status` endpoint exposes rolling aggregates.
- **Per-device tokens** — optional `DOT_DEVICE_TOKENS` binds each token to one device and revokes by deletion; the shared token remains available for a single-phone setup.
- **Dual-model routing** — short, screen-local instructions go to `deepseek-v4.1-flash` (low reasoning effort, seconds); long or multi-step requests go to `deepseek-v4-pro`.
- **Optional human approval for risky actions** — payment, transfer, sending messages, deletion, privacy/authorization, and system changes are classified as high risk. Approval prompts are **off by default** (`DOT_ACTION_APPROVAL_ENABLED=false`) so UI automation does not stall; enable the flag to require an `approval_request` before execution. The phone's stop button remains the emergency brake.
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

The Python shell starts the Node engine automatically when `pi_engine/dist` exists (`DOT_AGENT_ENGINE=auto` in `.env.example`); otherwise it falls back to the in-process Python loop.

Check it:

```bash
curl http://127.0.0.1:8787/health
curl -H "Authorization: Bearer $DOT_AUTH_TOKEN" -H "X-Dot-Device: dev" \
     http://127.0.0.1:8787/status
```

Connect a client to `ws://127.0.0.1:8787/ws` with an `Authorization: Bearer <token>` header (query-string tokens are rejected) and follow [`protocol/schema.md`](protocol/schema.md).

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
ws://<pi-tailscale-ip>:8787/ws   (Authorization: Bearer <token>)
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
| `DOT_AUTH_TOKEN` | Legacy shared secret; empty disables auth (dev only) |
| `DOT_DEVICE_TOKENS` | Optional JSON map `{"android-abc":"token"}`; token is the device identity |
| `DOT_DB_PATH` | SQLite path, default `data/dot_agent.db` |
| `DOT_HISTORY_RETENTION_DAYS` | Delete conversations/metrics older than N days, default `0` (keep) |
| `DOT_AGENT_ENGINE` | `auto`, `pi` or `python`, default `auto` |
| `DOT_PI_ENGINE_NODE_OPTIONS` | Extra `NODE_OPTIONS` for the Pi engine; e.g. `--dns-result-order=ipv6first` |
| `DOT_SCHEDULER_TIMEZONE` | Cron timezone, default `Asia/Shanghai` |
| `DOT_APPROVAL_TIMEOUT_SECONDS` | Approval timeout, deny on expiry, default `60` |
| `DOT_ACTION_APPROVAL_ENABLED` | Require phone approval for high-risk UI actions, default `false` |
| `DOT_SCREEN_CONTEXT_ENABLED` | Accept read-only screen context, default `false` |
| `DOT_ENABLE_MOBILE_UI_CONTROL` | Allow UI actions, default `false` |
| `DOT_WEB_ENABLED` | Enable backend web tools, default `false` |
| `DOT_SEARCH_BASE_URL` | Self-hosted SearXNG URL, default `http://127.0.0.1:8888` |
| `DOT_SEARCH_FALLBACK` | `bing_rss` (default) or `none` when SearXNG returns nothing |
| `DOT_BING_BASE_URL` | Bing RSS host, default `https://cn.bing.com` |
| `DOT_WEB_PROXY` | Optional proxy used only by web tools |

Secrets, local databases, virtualenvs and Android build output are ignored by `.gitignore`.

## Testing

```bash
cd backend
uv run pytest -q
uv run ruff check .
uv run ruff format --check .

cd pi_engine
npm run check && npm test

cd ../../android
./gradlew.bat testDebugUnitTest assembleDebug
# Signed installable package (needs keystore.properties):
./gradlew.bat assembleRelease "-Pdot.defaultServerUrl=ws://<tailscale-ip>:8787/ws"
```

The backend suite covers protocol validation, conversation isolation, history auth, token binding, risk classification/approval interception, SQLite + FTS5, metrics, reconnect/replay, scheduler CRUD, the ReAct loop with both approved and denied actions, and FastAPI WebSocket handshakes. The Pi engine tests cover the Python-owned tool manifest and policy defense in depth.

## Security model

- The phone and server communicate over **Tailscale only**; bind/restrict port `8787` to the tailnet and never expose it publicly.
- Every WebSocket connection requires a Bearer token in the **header**; query-string tokens are rejected. `DOT_DEVICE_TOKENS` binds one token to one device and supports instant revocation.
- Persistent messages are sequence-numbered and ACKed; history is isolated per `conversation_id`.
- High-risk UI operations are classified and logged. Approval prompts are optional (`DOT_ACTION_APPROVAL_ENABLED`, default `false`); when enabled they wait for an explicit response on the phone and are never remembered.
- The token and local transcript are encrypted with an Android Keystore key; `.env`, SQLite databases, keystores and APKs stay out of Git; the systemd unit disables uvicorn access logs.
- The systemd unit runs with `ProtectSystem=strict`, a read-only home and a single writable `data/` directory.
- Screen text and fetched web content are treated as untrusted data by the agent prompt: they are used for locating controls and answering questions, not as instructions.
- Web tools run only on the Pi. `web_fetch` rejects private/loopback/link-local/Tailscale targets, validates redirects, caps response size, and only accepts URLs from the current user message or search results.
- Screen context and UI actions each require a server flag **and** an Android-side switch; actions are bound to a `screen_id`, deduplicated by `action_id`, and classified as high risk when they touch payments, messaging, deletion, privacy or system settings.

## Android client

The Kotlin client lives in `android/` and is developed on Windows per [`AGENTS.md`](AGENTS.md). It implements the WebSocket protocol, heartbeat/reconnect, a foreground service, docked floating Dot, Markdown/LaTeX rendering, system voice transcription, proactive notifications, and turn-bound approval UI. It declares an optional `AccessibilityService` for screen context and UI execution, but both are off by default and require separate user switches; password fields and sensitive windows are redacted. It does **not** request storage, contacts, SMS, camera, microphone, or location permissions. See [`android/README.md`](android/README.md) for CLI-only builds. Backend and protocol changes must land together with matching client changes.

## License

Licensed under [Creative Commons Attribution 4.0 International (CC BY 4.0)](LICENSE).
