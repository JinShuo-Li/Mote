# Dot Agent Pi Engine

Node.js agent engine for Dot, built on **Pi agent-core** (`@earendil-works/pi-agent-core`) and **Pi AI** (`@earendil-works/pi-ai`).

It is not a standalone product: the Python backend starts it as a local child process, sends prompts over localhost HTTP, and exposes a bridge endpoint that the Pi custom tools call to execute mobile actions, memory lookups, and scheduler operations.

## Why this exists

The Python shell keeps the parts that are specific to Dot:

- Android WebSocket protocol, device connection, outbox/replay
- high-risk approval and turn binding
- SQLite memory and app habits
- APScheduler proactive routines

The Node engine owns the generic agent loop:

- Pi `Agent` loop and tool execution
- OpenCode Go model access (`opencode-go` provider)
- streaming events, steering, retries (future)
- tool policy enforcement at the model boundary

## Policy

The Python shell sends a per-run policy:

```json
{
  "mobile_ui": false,
  "read_only": true,
  "origin": "user_interactive"
}
```

- `mobile_ui=false` disables `tap`, `swipe`, `input_text`, `back`, `home`, `open_app`.
- `scheduled_routine` never receives UI tools.
- `read_only=true` removes `remember`, `schedule_task`, `cancel_task`.
- `beforeToolCall` blocks any tool not in the allowed set.

Python enforces the same policy again at `/internal/pi/tool`, so a bug or prompt injection in the engine cannot execute a disallowed phone action.

## Development

```bash
cd backend/pi_engine
npm install
npm run build
PI_ENGINE_TOKEN=dev-token OPENCODE_API_KEY=sk-... node dist/server.js
```

Health:

```bash
curl http://127.0.0.1:8788/health
```

The Python backend normally starts it automatically with `DOT_PI_ENGINE_AUTOSTART=true`.
