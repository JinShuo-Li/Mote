# Dot Agent Backend

Personal always-on mobile AI agent backend: FastAPI + WebSocket + DeepSeek (OpenCode Go) + SQLite + APScheduler.

Designed to run on a Raspberry Pi 5 (ARM64, 4 GB RAM) behind Tailscale. All reasoning happens remotely; no local ML models or embeddings are used.

## Architecture

```text
Android Dot (overlay + AccessibilityService)
        │  WebSocket JSON (protocol/schema.md)
        ▼
FastAPI Python shell (gateway, approvals, memory, scheduler)
        │  localhost HTTP /v1/run
        ▼
Node/Pi engine (pi-agent-core + pi-ai)
        │  OpenCode Go → deepseek-v4.1-flash / deepseek-v4-pro
        │
        └── custom tools ──HTTP──▶ Python /internal/pi/tool
                                      │
                                      └── risk gate → approval_request → Android action
```

## Security posture (v1)

The first release deliberately shrinks the execution boundary to the Raspberry Pi (the "cloud brain"):

- **Screen context is off by default.** `DOT_SCREEN_CONTEXT_ENABLED=false` makes the server ignore `ui_tree`. The Android client also has its own local switch and only advertises `screen_context` in `hello` when enabled. Password fields are redacted and sensitive windows report `secure_window:true` with no nodes.
- **Mobile UI control is off by default.** `DOT_ENABLE_MOBILE_UI_CONTROL=false` removes every UI tool (`tap_node`, `tap`, `swipe`, `input_text`, `back`, `home`, `open_app`) from the LLM tool list. Even if the model hallucinates one, the dispatcher blocks it and no WebSocket `action` frame is sent. The Android client must also enable its local switch and advertise `ui_actions`. Actions carry a `screen_id`; the client rejects stale actions.
- **Scheduled routines are read-only by default.** `DOT_SCHEDULER_READ_ONLY=true` restricts `scheduled_routine` runs to `search_memory`, `list_tasks` and `reply`. Side-effect tools (`remember`, `schedule_task`, `cancel_task`) and all UI control are blocked, so a prompt injection in fetched content cannot mutate state. Results are only delivered as a `proactive_push` briefing.
- **Approvals are optional and off by default.** `DOT_ACTION_APPROVAL_ENABLED=false` lets high-risk actions run immediately and logs the classification; this is the owner's preference because a per-action prompt made UI automation unusably slow. When enabled, `DOT_APPROVAL_TIMEOUT_SECONDS=60` is the card lifetime, expired approvals are denied, and every approval carries a `turn_id`; a new user instruction expires pending approvals and the server emits `approval_expired`.
- **Auth is header-only.** The WebSocket and HTTP endpoints accept `Authorization: Bearer <token>` and reject query-string tokens. `DOT_DEVICE_TOKENS` binds one token to one device id and supports instant revocation by deleting the entry.
- **Legacy actions are safe to ignore.** A client that receives an `action`/ui_action while UI control is disabled should ignore it and return `action_result` with `status:"unsupported"`.

The Python side remains the source of truth for the Android protocol, approvals, memory (SQLite + FTS5), tool schemas and APScheduler. The Node side owns the generic agent loop, model calls, tool calling and event handling, and receives the tool list from Python with each run. `DOT_AGENT_ENGINE=auto` uses Pi when its build and Node exist, otherwise the in-process Python loop.

## Requirements

- Python >= 3.11
- [uv](https://docs.astral.sh/uv/)
- Node.js >= 22.19 + npm (for the Pi engine)
- An OpenCode Go API key (OpenCode Zen console)

## Local development (WSL / x86_64)

```bash
cd backend/pi_engine
npm install
npm run build

cd ..
cp .env.example .env          # then fill OPENCODE_API_KEY and DOT_AUTH_TOKEN
uv sync
uv run uvicorn dot_agent.main:app --reload --host 0.0.0.0 --port 8787
```

With `DOT_AGENT_ENGINE=auto` (the `.env.example` default), the Python shell starts the Node engine as a child process on `127.0.0.1:8788` when `pi_engine/dist` and `node` are available, then waits for its health check. Otherwise it falls back to the in-process loop.

Health check (liveness only):

```bash
curl http://127.0.0.1:8787/health
```

Authenticated diagnostics, history and metrics:

```bash
TOKEN=<DOT_AUTH_TOKEN>
curl -H "Authorization: Bearer $TOKEN" -H "X-Dot-Device: dev" \
     http://127.0.0.1:8787/status
curl -H "Authorization: Bearer $TOKEN" -H "X-Dot-Device: dev" \
     'http://127.0.0.1:8787/history/conversations'
curl -H "Authorization: Bearer $TOKEN" -H "X-Dot-Device: dev" \
     'http://127.0.0.1:8787/history?conversation_id=default'
# With DOT_DEVICE_TOKENS configured, the token identifies the device and
# X-Dot-Device is not needed.
curl -X DELETE -H "Authorization: Bearer $TOKEN" \
     'http://127.0.0.1:8787/history?conversation_id=default'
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
| `DOT_AUTH_TOKEN` | empty | Legacy shared secret; empty disables auth (dev only) |
| `DOT_DEVICE_TOKENS` | empty | JSON map `{"android-abc":"token"}`; token binds the device |
| `DOT_DB_PATH` | `data/dot_agent.db` | SQLite database path |
| `DOT_HISTORY_RETENTION_DAYS` | `0` | Delete conversations/metrics older than N days (0 = keep) |
| `OPENCODE_API_BASE` | `https://opencode.ai/zen/go/v1` | OpenAI-compatible gateway |
| `OPENCODE_API_KEY` | — | API key (never commit) |
| `DEEPSEEK_FAST_MODEL` | `deepseek-v4.1-flash` | Fast screen-decision model |
| `DEEPSEEK_REASONING_MODEL` | `deepseek-v4-pro` | Reasoning / planning model |
| `DOT_AGENT_ENGINE` | `auto` | `auto` = Pi when available, else Python; `pi` / `python` force one |
| `DOT_PI_ENGINE_URL` | `http://127.0.0.1:8788` | Local Pi engine HTTP endpoint |
| `DOT_PI_ENGINE_AUTOSTART` | `true` | Start the Node engine from the Python shell |
| `DOT_PI_ENGINE_DIR` | `pi_engine` | Node engine directory (relative to backend cwd) |
| `DOT_PI_ENGINE_NODE` | `node` | Node executable name/path |
| `DOT_PI_ENGINE_NODE_OPTIONS` | empty | Extra `NODE_OPTIONS`; use `--dns-result-order=ipv6first` when the model host's IPv4 path is broken |
| `DOT_PI_ENGINE_TOKEN` | random at startup | Shared token for the localhost engine + bridge |
| `DOT_PI_ENGINE_STARTUP_TIMEOUT_S` | `30` | Max wait for the engine to become healthy |
| `DOT_PI_ENGINE_REQUEST_TIMEOUT_S` | `150` | Per-run timeout for the Pi engine |
| `DOT_PI_BRIDGE_URL` | `http://127.0.0.1:8787/internal/pi/tool` | Python tool-bridge endpoint used by Pi custom tools |
| `DOT_MAX_REACT_STEPS` | `6` | Max tool-calling iterations per request (legacy loop) |
| `DOT_FAST_REASONING_EFFORT` | `low` | DeepSeek reasoning effort for the fast model |
| `DOT_REASONING_EFFORT` | `high` | DeepSeek reasoning effort for the reasoning model |
| `DOT_HEARTBEAT_INTERVAL_S` | `25` | Server ping interval |
| `DOT_HEARTBEAT_TIMEOUT_S` | `70` | Idle disconnect threshold |
| `DOT_ENABLE_MOBILE_UI_CONTROL` | `false` | Expose mobile UI tools to the LLM and executor |
| `DOT_SCREEN_CONTEXT_ENABLED` | `false` | Accept and use read-only `ui_tree` screen context |
| `DOT_APPROVAL_TIMEOUT_SECONDS` | `60` | High-risk approval lifetime (deny on expiry) |
| `DOT_ACTION_APPROVAL_ENABLED` | `false` | Require a phone prompt before high-risk UI actions |
| `DOT_SCHEDULER_READ_ONLY` | `true` | Restrict scheduled routines to read-only tools |
| `DOT_OUTBOX_LIMIT` | `50` | Reconnect replay buffer per device |
| `DOT_SCHEDULER_TIMEZONE` | `Asia/Shanghai` | Cron timezone |
| `DOT_WEB_ENABLED` | `false` | Enable backend-only `web_search` / `web_fetch` |
| `DOT_SEARCH_PROVIDER` | `searxng` | Search adapter; currently self-hosted SearXNG |
| `DOT_SEARCH_BASE_URL` | `http://127.0.0.1:8888` | Local SearXNG endpoint |
| `DOT_SEARCH_FALLBACK` | `bing_rss` | Fallback when SearXNG returns nothing; `none` disables |
| `DOT_BING_BASE_URL` | `https://cn.bing.com` | Bing RSS host used by the fallback |
| `DOT_WEB_PROXY` | empty | Optional proxy used only by web tools |
| `DOT_WEB_TIMEOUT_S` | `12` | Search/fetch timeout |
| `DOT_WEB_MAX_BYTES` | `1048576` | Max download size |
| `DOT_WEB_MAX_CHARS` | `8000` | Max extracted text returned to the model |
| `DOT_WEB_MAX_RESULTS` | `5` | Search results per query |
| `DOT_WEB_CACHE_TTL_S` | `900` | In-memory search/fetch cache TTL |
| `DOT_WEB_ALLOW_PRIVATE` | `false` | Allow private targets; keep false |

## Web tools (self-hosted SearXNG)

`web_search` and `web_fetch` run **only on the Pi**. The phone never performs a
search or fetches a page; it only receives the final Markdown reply.

1. Run SearXNG on the Pi (default `127.0.0.1:8888`) and enable JSON output in
   its `settings.yml`:

   ```yaml
   search:
     formats:
       - html
       - json
   ```

   On the Pi, `./scripts/setup_searxng.sh` creates a local Docker instance on
   `127.0.0.1:8888` with 360 Search/Sogou enabled (useful on networks where
   Google/Bing/DuckDuckGo are blocked). Override the image if Docker Hub is
   unreachable:

   ```bash
   SEARXNG_IMAGE=docker.m.daocloud.io/searxng/searxng:latest \
       ./scripts/setup_searxng.sh
   ```

2. Set `DOT_SEARCH_BASE_URL` to that instance. If outbound access needs a
   proxy, set `DOT_WEB_PROXY`; this proxy applies only to web tools, not to
   DeepSeek or the Android WebSocket.

3. Set `DOT_WEB_ENABLED=true` and restart the service. Health output exposes
   `web_enabled` and `web_proxy_configured`.

Security controls:

- SSRF guard rejects loopback, RFC1918, link-local, cloud metadata and the
  Tailscale `100.64.0.0/10` range; redirects are validated and capped.
- `web_fetch` only accepts URLs that appeared in the current user message or in
  the current turn's search results.
- Search/fetch results are capped, cached and treated as untrusted content in
  the system prompt.
- Scheduled routines may use web tools because they are read-only; they still
  cannot control the phone or mutate memory/tasks.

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
2. installs `uv` and Node.js 22 (ARM64 tarball under `~/.local/node`) if missing;
3. rsyncs `backend/` (excluding `.venv`, `data`, `.env`, `node_modules`, `dist`);
4. copies the local `.env` with `--with-env`, otherwise creates `.env` from `.env.example` (then **fill in the API key and token**);
5. runs `uv sync --frozen --no-dev` (ARM64 wheels only, no local ML);
6. runs `npm ci`, `npm run build`, and prunes dev dependencies in `pi_engine/`;
7. enables `linger` and installs a **user-level** systemd service (`~/.config/systemd/user/do-agent.service`) with `Restart=always`, so no `sudo` is required;
8. starts the service and checks `/health`; verify the authenticated `/status` for `engine`/metrics.

Manage it on the Pi:

```bash
export XDG_RUNTIME_DIR=/run/user/$(id -u)
systemctl --user status do-agent
systemctl --user restart do-agent
journalctl --user-unit do-agent -f
```

If `loginctl show-user "$USER" -p Linger` is not `yes`, run `loginctl enable-linger "$USER"` once so the service starts at boot.

Android connects to (Bearer token in the header; query tokens are rejected):

```text
ws://<pi-tailscale-ip>:8787/ws
```

Restrict port `8787` to the tailnet (Tailscale ACLs / Pi firewall). Do not expose it to the public internet.

## HTTP endpoints

All of these require `Authorization: Bearer <token>`; with the legacy shared token they also need `X-Dot-Device: <device_id>`.

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | Liveness only: `{status, version}` |
| GET | `/status` | Engine, models, security flags, devices, 7-day metrics |
| GET | `/history/conversations` | Conversation list with counts and previews |
| GET | `/history?conversation_id=&limit=&before_id=` | One conversation, ascending, pageable |
| GET | `/history/export` | Export the device transcript |
| DELETE | `/history?conversation_id=` | Delete one conversation, or all for the device |

Conversations are isolated by `conversation_id`; scheduled briefings live in the fixed `briefings` conversation.

## Layout

```text
backend/
├── pyproject.toml
├── .env.example
├── src/dot_agent/
│   ├── main.py            # FastAPI app + lifespan + HTTP history/status
│   ├── config.py          # pydantic-settings
│   ├── auth.py            # shared / per-device token resolution
│   ├── protocol.py        # inbound/outbound message models
│   ├── gateway.py         # WebSocket auth, handshake, dispatch
│   ├── connection.py      # per-device connection, seq, outbox, heartbeat
│   ├── agent.py           # legacy ReAct loop + shared prompt helpers
│   ├── pi_runtime.py      # PiAgentRuntime: delegates the loop to Node
│   ├── pi_client.py       # Node subprocess lifecycle + localhost HTTP client
│   ├── pi_bridge.py       # Pi custom-tool bridge → approvals/actions/memory
│   ├── risk.py            # high-risk classifier / approval policy
│   ├── llm.py             # OpenCode Go client + model router
│   ├── web.py             # SearXNG search + guarded page fetch
│   ├── memory.py          # aiosqlite + FTS5 store
│   └── scheduler.py       # APScheduler cron jobs + proactive push
├── pi_engine/             # Node/Pi agent engine (pi-agent-core + pi-ai)
├── systemd/do-agent.service  # user-level unit, Restart=always
├── scripts/deploy.sh         # Tailscale SSH one-shot deploy
└── tests/
```
