# Mote Agent WebSocket Protocol (v1)

This document defines the WebSocket JSON communication protocol between Mote clients (`android`, `windows`) and the Python backend. It is the single source of truth across all platforms. Any change to fields, action enums, or event types must update this document and align all clients and the backend in the same task.

- Transport: WebSocket (in production, over a private Tailscale network; `wss://` recommended)
- Encoding: UTF-8 JSON text frames
- Path: `/ws`
- Authentication: `Authorization: Bearer <token>` header. **URL query parameters are not accepted** (tokens would leak into access logs).
  - When `MOTE_DEVICE_TOKENS` is configured, each device has an independent token; the token determines the device identity, and deleting an entry revokes that device.
  - Otherwise, the shared `MOTE_AUTH_TOKEN` is used, and HTTP helper endpoints also require the `X-Mote-Device` header to identify the device.
- Single active connection: Only one active connection per `device_id` is kept at a time; a new connection replaces the old one with close code `4001`.

---

## 1. Message Envelope

All messages use a unified envelope:

```json
{
  "v": 1,
  "type": "user_message",
  "id": "c-2f1d9c0e",
  "ts": "2026-12-03T14:00:00.000Z",
  "seq": 42,
  "data": { }
}
```

| Field | Type | Required | Description |
|---|---|---|---|
| `v` | int | Yes | Protocol version, currently fixed at `1` |
| `type` | string | Yes | Message type, see below |
| `id` | string | Yes | Unique message ID. Client messages use `c-` prefix; server messages use `s-` prefix |
| `ts` | string | Yes | ISO-8601 UTC timestamp (millisecond precision) |
| `seq` | int | No | **Server persistent messages only**, monotonically increasing from 1, used for ACK and reconnect recovery |
| `data` | object | Yes | Type-specific payload |

Persistent server messages (`agent_reply`, `action`, `approval_request`, `approval_expired`, `proactive_push`) carry `seq`; clients must reply with `client_ack` after processing them. `server_hello`, `ping`, `pong`, `error`, and `agent_status` are transient messages, carry no `seq`, and require no ACK.

Client messages do not need `seq`; the server correlates them via message `id` or business fields (`action_id`, `request_id`, `client_msg_id`).

---

## 2. Connection Lifecycle

### 2.1 Handshake

1. Client establishes a WebSocket connection (with bearer token).
2. Within 5 seconds, the client sends `hello` with `device_id` and its highest locally received `seq`.
3. Server validates and replies with `server_hello` (transient), carrying session and recovery metadata.
4. Server replays un-ACKed persistent messages (`seq > last_received_seq`), then normal bidirectional traffic begins.
5. If `hello` is not received within 5 seconds, the server closes with code `4003`.

### 2.2 Heartbeat

- Server sends `ping` every `heartbeat_interval_s` (default 25s).
- Client replies with `pong` on `ping`; client may also send `ping` proactively and server replies with `pong`.
- Any inbound message refreshes `last_seen` on the server.
- After `heartbeat_timeout_s` (default 70s) without any message, the server closes with code `4002`.
- Client performs exponential backoff reconnect (recommended: 1s, 2s, 4s, 8s, capped at 30s).

### 2.3 Reconnect Recovery

- Server retains the most recent `outbox_limit` (default 50) persistent messages per device.
- On reconnect, client reports its highest processed sequence in `hello.data.last_received_seq`.
- Server replays messages with `seq > last_received_seq`.
- If the reported sequence is older than the server's oldest cached message, `server_hello.data.resume_required` is `true`, indicating missed messages; the client should notify the user or refresh conversation history.
- If the reported sequence is greater than the server's current `last_seq` (e.g., server sequence reset after a Pi restart), `resume_required` is also `true`, and the client must reset its local sequence baseline.
- Client should store `server_hello.data.session_id`; whenever `session_id` changes, even if `resume_required` is `false`, reset the local sequence baseline and discard stale pending ACK state.
- After processing persistent messages and rendering UI, client sends `client_ack`; server prunes its outbox accordingly.

### 2.4 Close Codes

| Code | Meaning |
|---|---|
| `4001` | A new connection for the same device replaced the old connection |
| `4002` | Heartbeat timeout |
| `4003` | `hello` handshake not completed in time |
| `4004` | Authentication failed |
| `4400` | Malformed message |
| `4408` | Message handling timeout |
| `4429` | Rate limit exceeded |

---

## 3. Client → Server Messages

### 3.1 `hello`

```json
{
  "v": 1,
  "type": "hello",
  "id": "c-hello-1",
  "ts": "2026-12-03T14:00:00.000Z",
  "data": {
    "device_id": "android-pixel-8",
    "platform": "android",
    "app_version": "0.3.1",
    "last_received_seq": 41,
    "capabilities": { "screen_context": true, "ui_actions": false },
    "conversation_id": "conv-1733a1b2"
  }
}
```

| Field | Type | Required | Description |
|---|---|---|---|
| `device_id` | string | Yes | Stable device identifier generated and persisted on first launch |
| `platform` | string | Yes | Client platform: `"android"` or `"windows"` |
| `app_version` | string | Yes | Client version |
| `last_received_seq` | int | No | Highest server `seq` processed locally (`0` on first connect) |
| `capabilities.screen_context` | bool | No | Whether screen reading is enabled; if false/omitted, server ignores `ui_tree` |
| `capabilities.ui_actions` | bool | No | Whether UI automation is enabled; if false/omitted (always `false` on Windows), server never sends `action` |
| `conversation_id` | string | No | Active conversation ID (≤128 chars); defaults to `default` |

### 3.2 `user_message`

User text instruction or client-side speech transcription.

```json
{
  "v": 1,
  "type": "user_message",
  "id": "c-msg-1001",
  "ts": "2026-12-03T14:01:00.000Z",
  "data": {
    "text": "Send a message to Alice on Slack saying I'll be late",
    "input_mode": "text",
    "client_msg_id": "local-1001",
    "foreground_app": { "package": "com.slack", "name": "Slack" },
    "conversation_id": "conv-1733a1b2"
  }
}
```

| Field | Type | Required | Description |
|---|---|---|---|
| `text` | string | Yes | Instruction text, 1–4000 characters |
| `input_mode` | string | Yes | `text` or `voice` (STT already performed on client) |
| `client_msg_id` | string | Yes | Client-local message ID for echo & deduplication |
| `foreground_app` | object | No | Current foreground app `{package, name}` |
| `conversation_id` | string | No | Target conversation ID; defaults to the value from `hello`. Server isolates context and summaries per conversation |
| `thinking_effort` | string | No | Optional reasoning effort override: `off`, `low`, `medium`, or `high` |

### 3.3 `ui_tree`

Compact UI node tree of the current screen reported by the client. Should be re-captured and sent when the screen changes or after executing an action; the server caches the latest tree per device.

```json
{
  "v": 1,
  "type": "ui_tree",
  "id": "c-ui-2001",
  "ts": "2026-12-03T14:01:00.100Z",
  "data": {
    "screen_id": "scr-9f2c1a7b3d4e5f60",
    "captured_at": "2026-12-03T14:01:00.050Z",
    "app": { "package": "com.slack", "name": "Slack" },
    "screen": { "width": 1080, "height": 2400, "rotation": 0 },
    "nodes": [
      {
        "id": "n-17",
        "text": "Send",
        "desc": "Send message",
        "class": "android.widget.Button",
        "clickable": true,
        "enabled": true,
        "editable": false,
        "focused": false,
        "password": false,
        "bounds": { "left": 900, "top": 2200, "right": 1050, "bottom": 2300 },
        "center": { "x": 975, "y": 2250 }
      }
    ],
    "truncated": false,
    "node_count": 1,
    "secure_window": false
  }
}
```

| Field | Type | Required | Description |
|---|---|---|---|
| `screen_id` | string | Yes | Screen snapshot ID. Recommended: hash of `app + node contents` (e.g. `scr-9f2c1a7b3d4e5f60`), stable when content is unchanged; used by client for dedup and server for action binding |
| `captured_at` | string | Yes | Capture timestamp |
| `app` | object | Yes | `{package, name}` (e.g., process name & window title on Windows) |
| `screen` | object | Yes | `{width, height, rotation}` in physical pixels |
| `nodes` | array | Yes | Compact node list, recommended ≤ 120 nodes |
| `nodes[].id` | string | Yes | Stable node ID within this snapshot |
| `nodes[].text` | string | No | Control text |
| `nodes[].desc` | string | No | Content description / accessible name |
| `nodes[].class` | string | No | Control class / automation control type |
| `nodes[].clickable` | bool | Yes | Whether clickable |
| `nodes[].enabled` | bool | Yes | Whether enabled |
| `nodes[].editable` | bool | No | Whether editable |
| `nodes[].focused` | bool | No | Whether focused |
| `nodes[].password` | bool | No | Whether password field; when `true`, `text` and `desc` must be empty |
| `nodes[].bounds` | object | Yes | `{left, top, right, bottom}` screen pixel coordinates |
| `nodes[].center` | object | Yes | `{x, y}` clickable center point |
| `truncated` | bool | Yes | Whether truncated due to count/size limits |
| `node_count` | int | No | Original node count before truncation |
| `secure_window` | bool | No | Sensitive/secure window active; when `true`, `nodes` must be empty |

Collection guidelines: Filter out invisible, empty, non-clickable container nodes; truncate per-node text to 200 chars; keep total frame < 256 KB.

### 3.4 `action_result`

Receipt sent after the client handles a server `action`.

```json
{
  "v": 1,
  "type": "action_result",
  "id": "c-ar-3001",
  "ts": "2026-12-03T14:01:02.000Z",
  "data": {
    "action_id": "act-7f3a",
    "status": "ok",
    "error": null,
    "screen_changed": true,
    "ui_tree": { }
  }
}
```

| Field | Type | Required | Description |
|---|---|---|---|
| `action_id` | string | Yes | Matches `action.data.action_id` |
| `status` | string | Yes | `ok`, `failed`, `cancelled`, `timeout`, `unsupported` |
| `error` | string/null | No | Failure reason |
| `screen_changed` | bool | No | Whether screen changed after execution |
| `ui_tree` | object | No | Updated screen tree after execution (same schema as `ui_tree.data`) |

When `MOTE_ENABLE_MOBILE_UI_CONTROL` is disabled or the client has `ui_actions: false` (always true on Windows), any received `action` must be safely ignored and answered with `status: "unsupported"`.

### 3.5 `approval_response`

User decision for a high-risk action approval request.

```json
{
  "v": 1,
  "type": "approval_response",
  "id": "c-ap-4001",
  "ts": "2026-12-03T14:02:00.000Z",
  "data": {
    "request_id": "apr-9c2e",
    "approved": false,
    "remember": false
  }
}
```

| Field | Type | Required | Description |
|---|---|---|---|
| `request_id` | string | Yes | Matches `approval_request.data.request_id` |
| `approved` | bool | Yes | Whether approved |
| `remember` | bool | No | Remember for this session; server may ignore for payment actions |

Once an approval expires or is superseded by a new turn, the server sends `approval_expired`; any subsequent `approval_response` is ignored.

### 3.6 `client_ack`

```json
{
  "v": 1,
  "type": "client_ack",
  "id": "c-ack-5001",
  "ts": "2026-12-03T14:02:01.000Z",
  "data": { "seq": 42 }
}
```

Indicates the client has processed all persistent messages with `seq <= 42`, allowing the server to prune the outbox.

### 3.7 `ping` / `pong`

```json
{ "v": 1, "type": "ping", "id": "c-ping-1", "ts": "...", "data": { "ts": 1764770400000 } }
```

`data.ts` is the client millisecond timestamp; server echoes it in `pong.data.echo`.

### 3.8 `cancel`

Requests stopping the active agent task on the current connection and invalidating any pending approvals. Transient message (no `seq`, no ACK).

```json
{
  "v": 1,
  "type": "cancel",
  "id": "c-cancel-6001",
  "ts": "2026-12-03T14:02:00.500Z",
  "data": { "reason": "user_stop" }
}
```

| Field | Type | Required | Description |
|---|---|---|---|
| `reason` | string | Yes | Currently fixed at `user_stop` |

Server cancels the active task for the current connection, expires pending approvals with `reason: "superseded"`, and sends `agent_status {state:"idle"}`. Disconnecting is not treated as cancel; clients must send `cancel` to stop a task.

---

## 4. Server → Client Messages

### 4.1 `server_hello` (Transient)

Sent in response to `hello`.

```json
{
  "v": 1,
  "type": "server_hello",
  "id": "s-hello-1",
  "ts": "2026-12-03T14:00:00.000Z",
  "data": {
    "session_id": "sess-1a2b",
    "server_version": "0.1.0",
    "server_time": "2026-12-03T14:00:00.000Z",
    "heartbeat_interval_s": 25,
    "last_seq": 42,
    "oldest_seq": 3,
    "resume_required": false
  }
}
```

`last_seq` is the server's current maximum sequence; `oldest_seq` is the oldest sequence in the outbox; if client `last_received_seq < oldest_seq - 1`, `resume_required` is `true`.

### 4.2 `agent_reply` (Persistent)

Final text reply from the agent.

### 4.2b `agent_reply_delta` (Transient)

Optional incremental text chunk streamed while the agent is generating a reply. Clients append `delta` to a temporary draft bubble until the final persistent `agent_reply` arrives.

```json
{
  "v": 1,
  "type": "agent_reply_delta",
  "id": "s-delta-1",
  "ts": "2026-12-03T14:01:04.200Z",
  "data": {
    "conversation_id": "conv-1733a1b2",
    "reply_to": "local-1001",
    "delta": "Hello",
    "reset": false
  }
}
```

```json
{
  "v": 1,
  "type": "agent_reply",
  "id": "s-reply-6001",
  "ts": "2026-12-03T14:01:05.000Z",
  "seq": 43,
  "data": {
    "message_id": "msg-6001",
    "conversation_id": "conv-1733a1b2",
    "reply_to": "local-1001",
    "text": "I've drafted the message. Please review before sending.",
    "mode": "fast",
    "finish_reason": "stop"
  }
}
```

| Field | Type | Description |
|---|---|---|
| `message_id` | string | Server message ID |
| `conversation_id` | string | Target conversation; clients must file under this ID rather than the currently open tab |
| `reply_to` | string/null | Matching client `client_msg_id`, or `null` for proactive replies |
| `text` | string | Plain text or Markdown reply |
| `mode` | string | `fast` or `reasoning` |
| `finish_reason` | string | `stop`, `max_steps`, `error`, `busy` |

### 4.3 `action` (Persistent, Gated)

Requests the client to perform a UI automation action. Only sent when both `MOTE_ENABLE_MOBILE_UI_CONTROL=true` on the server and `capabilities.ui_actions=true` on the client.

```json
{
  "v": 1,
  "type": "action",
  "id": "s-act-7001",
  "ts": "2026-12-03T14:01:03.000Z",
  "seq": 44,
  "data": {
    "action_id": "act-7f3a",
    "timeout_ms": 15000,
    "reason": "Tap message input box",
    "action": {
      "type": "tap",
      "screen_id": "scr-20261203-140100",
      "x": 540,
      "y": 2200,
      "target_text": "Message",
      "node_id": "n-12"
    }
  }
}
```

Action types & parameters:

| `action.type` | Parameters | Description |
|---|---|---|
| Common | `screen_id?:string` | Latest screen snapshot bound to the action; client must reject if screen changed |
| `tap` | `x:int, y:int, target_text?:string, node_id?:string` | Tap coordinates `(x, y)` |
| `swipe` | `start_x:int, start_y:int, end_x:int, end_y:int, duration_ms?:int` | Swipe gesture, default 300ms |
| `input_text` | `text:string, submit?:bool` | Input text into focused field; press Enter/submit if `submit=true` |
| `back` | None | System back |
| `home` | None | Return to home screen |
| `open_app` | `package?:string, app_name:string` | Launch app; prefer `package` |

Client must reply with `action_result`. If the client does not support UI automation (e.g., Windows or disabled on Android), it must ignore the action and return `action_result {status:"unsupported"}`.

### 4.4 `approval_request` (Persistent)

Human approval prompt for a high-risk action. Only sent when `MOTE_ACTION_APPROVAL_ENABLED=true` (disabled by default).

```json
{
  "v": 1,
  "type": "approval_request",
  "id": "s-apr-8001",
  "ts": "2026-12-03T14:01:04.000Z",
  "seq": 45,
  "data": {
    "request_id": "apr-9c2e",
    "turn_id": "turn-3f2a9c1e",
    "risk_level": "high",
    "title": "Confirm Sending Message",
    "reason": "Detected action to send a message to a contact",
    "action": {
      "type": "tap",
      "x": 975,
      "y": 2250,
      "target_text": "Send"
    },
    "expires_at": "2026-12-03T14:02:04.000Z",
    "timeout_s": 60
  }
}
```

| Field | Type | Description |
|---|---|---|
| `request_id` | string | Approval request ID |
| `turn_id` | string | Turn ID bound to this approval; a new turn supersedes pending approvals |
| `risk_level` | string | `medium` or `high`; `high` requires confirmation when approval is enabled |
| `title` | string | Dialog title |
| `reason` | string | Reason approval was triggered |
| `action` | object | Full action payload, same schema as `action.data.action` |
| `expires_at` | string | Expiration timestamp; treated as denied on timeout |
| `timeout_s` | int | Timeout in seconds (default 60) |

### 4.5 `approval_expired` (Persistent)

Notifies the client that an approval card has expired or been superseded and must be dismissed.

```json
{
  "v": 1,
  "type": "approval_expired",
  "id": "s-apx-8101",
  "ts": "2026-12-03T14:02:04.000Z",
  "seq": 46,
  "data": {
    "request_id": "apr-9c2e",
    "turn_id": "turn-3f2a9c1e",
    "reason": "timeout",
    "message": "Approval expired; action cancelled."
  }
}
```

| Field | Type | Description |
|---|---|---|
| `request_id` | string | Expired approval request ID |
| `turn_id` | string | Bound turn ID |
| `reason` | string | `timeout` or `superseded` |
| `message` | string | User-facing status message |

Client must send `client_ack` after handling.

### 4.6 `proactive_push` (Persistent)

Scheduled task briefing or proactive reminder pushed independently of a user turn.

```json
{
  "v": 1,
  "type": "proactive_push",
  "id": "s-push-9001",
  "ts": "2026-12-03T09:00:00.000Z",
  "seq": 46,
  "data": {
    "message_id": "push-9001",
    "conversation_id": "briefings",
    "task_id": "task-3b7c",
    "kind": "briefing",
    "title": "Morning Briefing",
    "text": "You have a project sync at 9:30 AM. Rain is expected this afternoon."
  }
}
```

`kind`: `briefing`, `reminder`, `alert`. Proactive briefings are filed under the dedicated `briefings` conversation.

### 4.7 `agent_status` (Transient)

Live thinking/acting status displayed by the floating orb or chat UI.

```json
{
  "v": 1,
  "type": "agent_status",
  "id": "s-status-1",
  "ts": "...",
  "data": { "state": "thinking", "detail": "Analyzing screen" }
}
```

`state`: `thinking`, `acting`, `waiting_approval`, `idle`.

### 4.8 `error` (Transient)

```json
{
  "v": 1,
  "type": "error",
  "id": "s-err-1",
  "ts": "...",
  "data": {
    "code": "LLM_UNAVAILABLE",
    "message": "Model service is temporarily unavailable. Please try again later.",
    "retryable": true
  }
}
```

Error codes:

| code | Meaning |
|---|---|
| `BAD_MESSAGE` | Invalid message format or fields |
| `AUTH_FAILED` | Authentication failed |
| `RATE_LIMITED` | Rate limit exceeded |
| `LLM_UNAVAILABLE` | Model service unavailable |
| `LLM_TIMEOUT` | Model request timed out |
| `ACTION_TIMEOUT` | Client UI action timed out |
| `APPROVAL_TIMEOUT` | Approval timed out |
| `INTERNAL` | Internal server error |

### 4.9 `ping` / `pong` (Transient)

Server heartbeat:

```json
{ "v": 1, "type": "ping", "id": "s-ping-1", "ts": "...", "data": { "ts": 1764770400000 } }
```

Client response:

```json
{ "v": 1, "type": "pong", "id": "c-pong-1", "ts": "...", "data": { "echo": 1764770400000 } }
```

---

## 5. High-Risk Actions & Approval

The following categories are classified as `high` risk on the server:

1. **Payments / Finance**: pay, transfer, checkout, withdraw, purchase, confirm order.
2. **Sending / Publishing**: send message, email, post, comment, submit form, place call, send SMS (`input_text` with `submit=true` except in search fields).
3. **Destructive Actions**: delete, clear, uninstall, deactivate account, sign out, format, factory reset.
4. **Privacy / Permissions**: reading OTP/verification codes, passwords, contacts, photos, location, microphone, camera, granting permissions.
5. **Install / System Changes**: install app, change system settings, enable accessibility/device admin.

In addition to keywords, two structural rules apply:
- Tapping confirm/pay buttons inside financial apps is classified as `high` risk even without payment keywords in the user prompt.
- Entering numeric amounts (≥ 1, up to 2 decimal places) into non-search fields in financial apps is classified as `high` risk.

Approval cards expire after 60 seconds (`MOTE_APPROVAL_TIMEOUT_SECONDS`). Pending approvals are bound to `turn_id` and superseded on new user turns. Payment `remember` flags are ignored.

By default, `MOTE_ENABLE_MOBILE_UI_CONTROL=false` and `MOTE_ACTION_APPROVAL_ENABLED=false`.

---

## 6. HTTP Helper Endpoints

All HTTP endpoints (except `/health`) require `Authorization: Bearer <token>`. When using the shared token, `X-Mote-Device: <device_id>` is required; when using per-device tokens (`MOTE_DEVICE_TOKENS`), the token identifies the device.

| Method | Path | Description |
|---|---|---|
| GET | `/health` | Liveness probe: `{status, version}` |
| GET | `/status` | Authenticated diagnostics: engine, models, security flags, connected devices, 7-day metrics |
| GET | `/history/conversations?limit=50` | Conversation list (id, count, last_ts, preview) |
| GET | `/history?conversation_id=<id>&limit=200&before_id=<id>` | Messages in a conversation (ascending order; `before_id` for pagination) |
| GET | `/history/export` | Export all messages for the device (JSON) |
| DELETE | `/history?conversation_id=<id>` | Delete a conversation, or clear all device history when omitted |

History is strictly isolated by `conversation_id`, with `briefings` reserved for proactive pushes. When `MOTE_HISTORY_RETENTION_DAYS > 0`, expired conversations and metrics are pruned every 6 hours.

---

## 7. Constraints & Security

- Single message size should be < 256 KB; `ui_tree.nodes` recommended ≤ 120; oversized frames are rejected with `BAD_MESSAGE`.
- Clients must not send passwords or OTPs in `user_message`; server does not log full `input_text` payloads.
- Server never trusts raw coordinates blindly; action coordinates come from the latest `ui_tree` node centers or explicit model outputs.
- Under default configuration, the server never sends UI actions; clients with `ui_actions=false` (including Windows) must ignore any `action` frame and reply with `unsupported`.
- Screen context is gated by both `hello.capabilities.screen_context=true` and server `MOTE_SCREEN_CONTEXT_ENABLED=true`.
- Password fields must clear `text`/`desc` and set `password:true`; sensitive windows must set `secure_window:true` and `nodes:[]`.
- Clients should deduplicate `ui_tree` uploads using a content hash `screen_id`.
- Persistent messages carry `seq` and must be processed idempotently.
- New fields must be backwards-compatible additions; breaking removals/renames require incrementing `v`.
