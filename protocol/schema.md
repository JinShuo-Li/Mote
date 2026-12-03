# Dot Agent WebSocket 通信协议（v1）

本文档定义 Android 客户端（Dot）与 Python 后端之间的 WebSocket JSON 通信协议，是双端唯一事实来源。任何字段、动作枚举或事件类型的变更都必须同步更新本文档，并在同一个任务中完成双端对齐。

- 传输层：WebSocket（生产环境经 Tailscale 私网访问，建议 `wss://`）
- 编码：UTF-8 JSON 文本帧
- 路径：`/ws`
- 认证：请求头 `Authorization: Bearer <token>`。**不接受 URL 查询参数**（令牌会进入访问日志）。
  - `DOT_DEVICE_TOKENS` 配置后为每设备独立令牌，令牌即设备身份，删除条目即可吊销；
  - 未配置时使用共享 `DOT_AUTH_TOKEN`，此时 HTTP 辅助接口还需 `X-Dot-Device` 头指明设备。
- 单设备：同一 `device_id` 同时只保留一条活跃连接，新连接会以关闭码 `4001` 替换旧连接

---

## 1. 消息信封

所有消息使用统一信封：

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

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `v` | int | 是 | 协议版本，当前固定为 `1` |
| `type` | string | 是 | 消息类型，见下文 |
| `id` | string | 是 | 消息唯一 ID。客户端消息用 `c-` 前缀，服务端消息用 `s-` 前缀 |
| `ts` | string | 是 | ISO-8601 UTC 时间戳（毫秒精度） |
| `seq` | int | 否 | **仅服务端持久消息**携带，单调递增，从 1 开始，用于 ACK 与断线恢复 |
| `data` | object | 是 | 类型相关的负载 |

服务端下发的持久消息（`agent_reply`、`action`、`approval_request`、`approval_expired`、`proactive_push`）携带 `seq`，客户端处理完后必须回 `client_ack`。`server_hello`、`ping`、`pong`、`error`、`agent_status` 为瞬态消息，不携带 `seq`，不需要 ACK。

客户端消息不需要 `seq`；服务端通过消息 `id` 或业务字段（`action_id`、`request_id`、`client_msg_id`）关联。

---

## 2. 连接生命周期

### 2.1 握手

1. 客户端建立 WebSocket 连接（携带 token）。
2. 客户端在 5 秒内发送 `hello`，携带 `device_id` 与本地已收到的最大 `seq`。
3. 服务端校验后回复 `server_hello`（瞬态），携带会话与恢复信息。
4. 服务端补发未 ACK 的持久消息（`seq > last_received_seq`），随后开始正常收发。
5. 5 秒内未收到 `hello`，服务端以关闭码 `4003` 断开。

### 2.2 心跳

- 服务端每 `heartbeat_interval_s`（默认 25 秒）发送一次 `ping`。
- 客户端收到 `ping` 后回 `pong`；客户端也可主动发 `ping`，服务端回 `pong`。
- 任意消息都会刷新服务端侧的 `last_seen`。
- 超过 `heartbeat_timeout_s`（默认 70 秒）无任何消息，服务端以关闭码 `4002` 断开。
- 客户端负责指数退避重连（建议 1s、2s、4s、8s，上限 30s）。

### 2.3 断线恢复

- 服务端为每个设备保留最近 `outbox_limit`（默认 50）条持久消息。
- 客户端重连后在 `hello.data.last_received_seq` 上报已处理的最大序号。
- 服务端补发 `seq > last_received_seq` 的消息。
- 若客户端上报的序号早于服务端最旧缓存，`server_hello.data.resume_required` 为 `true`，表示中间消息已丢失；客户端应提示用户或重新拉取会话摘要。
- 若客户端上报的序号大于服务端当前 `last_seq`（例如 Pi 重启后服务端序号重置），`resume_required` 同样为 `true`，客户端必须重置本地序号基线。
- 客户端应保存 `server_hello.data.session_id`；会话 ID 变化时，即使 `resume_required` 为 `false`，也应重置本地序号基线并丢弃旧的待 ACK 状态。
- 客户端处理持久消息并完成 UI 呈现后，发送 `client_ack`；服务端据此清理 outbox。

### 2.4 关闭码

| 关闭码 | 含义 |
|---|---|
| `4001` | 同一设备的新连接替换了旧连接 |
| `4002` | 心跳超时 |
| `4003` | 未在规定时间内完成 `hello` 握手 |
| `4004` | 认证失败 |
| `4400` | 消息格式错误 |
| `4408` | 消息处理超时 |
| `4429` | 消息频率超限 |

---

## 3. 客户端 → 服务端消息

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
    "app_version": "0.2.0",
    "last_received_seq": 41,
    "capabilities": { "screen_context": true, "ui_actions": false },
    "conversation_id": "conv-1733a1b2"
  }
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `device_id` | string | 是 | 稳定设备标识，客户端首次启动生成并持久化 |
| `platform` | string | 是 | 当前固定 `android` |
| `app_version` | string | 是 | 客户端版本 |
| `last_received_seq` | int | 否 | 本地已处理的最大服务端 `seq`，首次连接为 0 |
| `capabilities.screen_context` | bool | 否 | 客户端是否已开启屏幕感知；未声明时服务端忽略 `ui_tree` |
| `capabilities.ui_actions` | bool | 否 | 客户端是否已开启手机操作；未声明时服务端拒绝下发 `action` |
| `conversation_id` | string | 否 | 当前打开的对话 ID（≤128）；缺省为 `default` |

### 3.2 `user_message`

用户文本指令或语音转写结果。

```json
{
  "v": 1,
  "type": "user_message",
  "id": "c-msg-1001",
  "ts": "2026-12-03T14:01:00.000Z",
  "data": {
    "text": "帮我在微信里给张三发一句：我晚点到",
    "input_mode": "text",
    "client_msg_id": "local-1001",
    "foreground_app": { "package": "com.tencent.mm", "name": "微信" },
    "conversation_id": "conv-1733a1b2"
  }
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `text` | string | 是 | 指令文本，1–4000 字符 |
| `input_mode` | string | 是 | `text` 或 `voice`（语音已在客户端完成 STT） |
| `client_msg_id` | string | 是 | 客户端本地消息 ID，用于回显与去重 |
| `foreground_app` | object | 否 | 当前前台应用 `{package, name}` |
| `conversation_id` | string | 否 | 本消息所属对话；缺省沿用 `hello` 中的值。服务端按对话隔离上下文与摘要 |

### 3.3 `ui_tree`

客户端上报当前屏幕的**精简** UI 节点树。每次屏幕变化或收到服务端动作后都应重新采集并上报；服务端始终缓存每个设备最新的一棵树。

```json
{
  "v": 1,
  "type": "ui_tree",
  "id": "c-ui-2001",
  "ts": "2026-12-03T14:01:00.100Z",
  "data": {
    "screen_id": "scr-9f2c1a7b3d4e5f60",
    "captured_at": "2026-12-03T14:01:00.050Z",
    "app": { "package": "com.tencent.mm", "name": "微信" },
    "screen": { "width": 1080, "height": 2400, "rotation": 0 },
    "nodes": [
      {
        "id": "n-17",
        "text": "发送",
        "desc": "发送消息",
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

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `screen_id` | string | 是 | 屏幕快照 ID。推荐使用“包名 + 节点内容”的哈希（如 `scr-9f2c1a7b3d4e5f60`），内容不变时应保持不变；客户端据此去重，服务端据此绑定动作 |
| `captured_at` | string | 是 | 采集时间 |
| `app` | object | 是 | `{package, name}` |
| `screen` | object | 是 | `{width, height, rotation}`，坐标单位为物理像素 |
| `nodes` | array | 是 | 精简节点列表，建议 ≤ 120 个 |
| `nodes[].id` | string | 是 | 节点稳定 ID（同一次快照内唯一） |
| `nodes[].text` | string | 否 | 控件文本 |
| `nodes[].desc` | string | 否 | 内容描述 / contentDescription |
| `nodes[].class` | string | 否 | 控件类名 |
| `nodes[].clickable` | bool | 是 | 是否可点击 |
| `nodes[].enabled` | bool | 是 | 是否可用 |
| `nodes[].editable` | bool | 否 | 是否可输入 |
| `nodes[].focused` | bool | 否 | 是否获得焦点 |
| `nodes[].password` | bool | 否 | 是否为密码框；为 `true` 时 `text` 与 `desc` 必须为空 |
| `nodes[].bounds` | object | 是 | `{left, top, right, bottom}` 屏幕像素坐标 |
| `nodes[].center` | object | 是 | `{x, y}` 可点击中心点，服务端动作坐标即用此值 |
| `truncated` | bool | 是 | 是否因数量/长度限制被截断 |
| `node_count` | int | 否 | 截断前的原始节点数量 |
| `secure_window` | bool | 否 | 当前为敏感/安全窗口；为 `true` 时 `nodes` 必须为空 |

采集建议：过滤不可见、无文本且不可点击的容器节点；单节点文本截断到 200 字符；整条消息建议 < 256 KB。

### 3.4 `action_result`

客户端执行完服务端 `action` 后的回执。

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

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `action_id` | string | 是 | 对应服务端 `action.data.action_id` |
| `status` | string | 是 | `ok`、`failed`、`cancelled`、`timeout`、`unsupported` |
| `error` | string/null | 否 | 失败原因 |
| `screen_changed` | bool | 否 | 执行后屏幕是否变化 |
| `ui_tree` | object | 否 | 执行后附带的最新屏幕树（结构同 `ui_tree.data`） |

当服务端关闭 `DOT_ENABLE_MOBILE_UI_CONTROL` 时，不应再收到新的 `action`。若客户端仍收到遗留的 `action`/ui_action，必须安全忽略，并回传 `status: "unsupported"`，不得执行。

### 3.5 `approval_response`

用户对高危操作的审批结果。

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

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `request_id` | string | 是 | 对应服务端 `approval_request.data.request_id` |
| `approved` | bool | 是 | 是否批准 |
| `remember` | bool | 否 | 本次会话内是否记住同类操作；支付类操作服务端可忽略该字段 |

审批被超时或新轮次作废后，服务端会下发 `approval_expired`；此后到达的 `approval_response` 必须被忽略。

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

表示客户端已处理完 `seq <= 42` 的所有持久消息，服务端可清理 outbox。

### 3.7 `ping` / `pong`

```json
{ "v": 1, "type": "ping", "id": "c-ping-1", "ts": "...", "data": { "ts": 1764770400000 } }
```

`data.ts` 为客户端毫秒时间戳，服务端在 `pong.data.echo` 中原样返回。

### 3.8 `cancel`

请求停止当前连接上正在执行的 Agent 任务，并作废所有挂起审批。该消息为瞬态消息，不携带 `seq`，不需要 ACK。

```json
{
  "v": 1,
  "type": "cancel",
  "id": "c-cancel-6001",
  "ts": "2026-12-03T14:02:00.500Z",
  "data": { "reason": "user_stop" }
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `reason` | string | 是 | 当前固定为 `user_stop` |

服务端取消当前连接创建的 Agent 任务，以 `superseded` 原因作废旧审批，并下发 `agent_status {state:"idle"}`。断开连接不属于取消指令；客户端需要主动停止时应发送 `cancel`。

---

## 4. 服务端 → 客户端消息

### 4.1 `server_hello`（瞬态）

服务端收到 `hello` 后回复。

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

`last_seq` 为服务端当前最大序号；`oldest_seq` 为 outbox 最旧序号；若客户端 `last_received_seq < oldest_seq - 1`，`resume_required` 为 `true`。

### 4.2 `agent_reply`（持久）

Agent 的最终文本回复。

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
    "text": "好的，已为你打开微信并填写消息，请在发送前确认。",
    "mode": "fast",
    "finish_reason": "stop"
  }
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `message_id` | string | 服务端消息 ID |
| `conversation_id` | string | 所属对话；客户端必须按它归档，而不是按当前打开的对话 |
| `reply_to` | string/null | 对应的客户端 `client_msg_id`，主动推送时为 `null` |
| `text` | string | Markdown 可选的纯文本回复 |
| `mode` | string | `fast` 或 `reasoning` |
| `finish_reason` | string | `stop`、`max_steps`、`error`、`busy` |

### 4.3 `action`（持久，受安全开关控制）

要求客户端执行一个 UI 自动化动作。仅当服务端 `DOT_ENABLE_MOBILE_UI_CONTROL=true` 时才可能下发；默认关闭时服务端不会发送任何 `action` 帧。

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
    "reason": "点击微信输入框",
    "action": {
      "type": "tap",
      "screen_id": "scr-20261203-140100",
      "x": 540,
      "y": 2200,
      "target_text": "输入框",
      "node_id": "n-12"
    }
  }
}
```

动作类型与参数：

| `action.type` | 参数 | 说明 |
|---|---|---|
| 公共字段 | `screen_id?:string` | 动作绑定的最新屏幕快照；客户端在屏幕已变化时必须拒绝执行 |
| `tap` | `x:int, y:int, target_text?:string, node_id?:string` | 点击坐标 `(x, y)` |
| `swipe` | `start_x:int, start_y:int, end_x:int, end_y:int, duration_ms?:int` | 滑动，默认 300ms |
| `input_text` | `text:string, submit?:bool` | 向当前焦点输入框输入文本；`submit=true` 时输入后回车 |
| `back` | 无 | 系统返回 |
| `home` | 无 | 回到桌面 |
| `open_app` | `package?:string, app_name:string` | 打开应用；优先使用 `package` |

客户端执行后必须回 `action_result`。服务端等待超时（`timeout_ms`）后判定失败并继续 ReAct 循环。若客户端不支持 UI 自动化或服务端已关闭 `DOT_ENABLE_MOBILE_UI_CONTROL`，收到遗留 `action` 时应忽略并回 `action_result {status:"unsupported"}`。

### 4.4 `approval_request`（持久）

高危操作的人类审批请求。**仅当服务端启用审批时**（`DOT_ACTION_APPROVAL_ENABLED=true`，默认关闭）才会下发；服务端在收到 `approval_response` 前不会下发对应 `action`。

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
    "title": "确认发送消息",
    "reason": "检测到向联系人发送消息的操作",
    "action": {
      "type": "tap",
      "x": 975,
      "y": 2250,
      "target_text": "发送"
    },
    "expires_at": "2026-12-03T14:02:04.000Z",
    "timeout_s": 60
  }
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `request_id` | string | 审批请求 ID |
| `turn_id` | string | 该审批绑定的对话轮次 ID；新轮次会作废旧轮次审批 |
| `risk_level` | string | `medium` 或 `high`；`high` 在启用审批时必须确认，关闭审批时直接执行 |
| `title` | string | 手机端弹窗标题 |
| `reason` | string | 触发审批的原因 |
| `action` | object | 待执行的完整动作，结构同 `action.data.action` |
| `expires_at` | string | 过期时间；超时按拒绝处理 |
| `timeout_s` | int | 等待秒数（默认 60） |

### 4.5 `approval_expired`（持久）

服务端主动通知客户端：某张审批卡已失效，必须关闭对应弹窗，后续 `approval_response` 会被忽略。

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
    "message": "审批已过期，操作已取消"
  }
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `request_id` | string | 失效的审批请求 ID |
| `turn_id` | string | 该审批绑定的轮次 |
| `reason` | string | `timeout`（超时）或 `superseded`（被新指令覆盖） |
| `message` | string | 可直接展示给用户的中文提示 |

客户端处理完后需 `client_ack`。

### 4.6 `proactive_push`（持久）

后台定时任务或主动提醒推送，不依赖用户当前提问。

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
    "title": "早间简报",
    "text": "今天 9:30 有项目例会；杭州午后有雨，出门记得带伞。"
  }
}
```

`kind`：`briefing`（简报）、`reminder`（提醒）、`alert`（异常告警）。主动简报统一归档到 `briefings` 对话，不与用户对话混在一起；服务端同时把它写入该对话，供历史回填。

### 4.7 `agent_status`（瞬态）

可选的思考/执行状态，用于手机端 Dot 气泡显示。

```json
{
  "v": 1,
  "type": "agent_status",
  "id": "s-status-1",
  "ts": "...",
  "data": { "state": "thinking", "detail": "正在分析屏幕" }
}
```

`state`：`thinking`、`acting`、`waiting_approval`、`idle`。

### 4.8 `error`（瞬态）

```json
{
  "v": 1,
  "type": "error",
  "id": "s-err-1",
  "ts": "...",
  "data": {
    "code": "LLM_UNAVAILABLE",
    "message": "模型服务暂时不可用，请稍后重试",
    "retryable": true
  }
}
```

错误码：

| code | 含义 |
|---|---|
| `BAD_MESSAGE` | 消息格式或字段非法 |
| `AUTH_FAILED` | 认证失败 |
| `RATE_LIMITED` | 频率超限 |
| `LLM_UNAVAILABLE` | 模型服务不可用 |
| `LLM_TIMEOUT` | 模型调用超时 |
| `ACTION_TIMEOUT` | 手机端动作执行超时 |
| `APPROVAL_TIMEOUT` | 审批超时 |
| `INTERNAL` | 服务端内部错误 |

### 4.9 `ping` / `pong`（瞬态）

服务端心跳：

```json
{ "v": 1, "type": "ping", "id": "s-ping-1", "ts": "...", "data": { "ts": 1764770400000 } }
```

客户端回：

```json
{ "v": 1, "type": "pong", "id": "c-pong-1", "ts": "...", "data": { "echo": 1764770400000 } }
```

---

## 5. 高危操作与审批

以下类别在服务端被判定为 `high` 风险，必须先下发 `approval_request`：

1. **支付/资金**：支付、付款、转账、红包、充值、提现、下单、购买、确认订单、免密支付、扫码付款。
2. **发送/发布**：发送消息、发送邮件、发朋友圈、发微博、评论、提交表单、拨打电话、发送短信。`input_text` 且 `submit=true` 视为提交/发送（焦点明确为搜索框时除外）。
3. **删除/破坏**：删除、清空、卸载、注销账号、退出登录、格式化、恢复出厂。
4. **隐私/授权**：读取验证码、密码、通讯录、相册、位置、录音、摄像头，授予权限。
5. **安装/变更系统**：安装应用、修改系统设置、开启无障碍/设备管理员。

服务端综合动作类型、目标控件文本、当前应用和用户指令判定风险。除关键词外，还有两条结构化规则：

- 在资金类应用（支付宝、银行、云闪付等）中点击“确定/确认/立即支付”等按钮，即使用户指令没有支付关键词，也直接判为 `high`；
- 在资金类应用中输入纯数字金额（≥1，最多两位小数）且当前不是搜索框，判为 `high`。

审批卡默认 60 秒失效（`DOT_APPROVAL_TIMEOUT_SECONDS`），超时按拒绝处理并下发 `approval_expired`。每次审批绑定当前 `turn_id`；用户发送新指令时，上一轮所有挂起审批立即作废（`reason: "superseded"`）。支付类操作的 `remember` 请求会被忽略，每次都必须确认。

第一版默认 `DOT_ENABLE_MOBILE_UI_CONTROL=false`，因此以上审批流程仅在显式开启移动端 UI 控制后才会实际发生。

---

## 6. 完整交互示例

```text
客户端 → 连接 /ws（Authorization: Bearer ***）
客户端 → hello {last_received_seq: 41, conversation_id: "conv-1733a1b2"}
服务端 → server_hello {last_seq, resume_required}
服务端 → (补发 seq 42..N 的未 ACK 消息)
客户端 → ui_tree
客户端 → user_message "给张三发消息说我晚点到"
服务端 → agent_status {state:"thinking"}
服务端 → action {tap 微信输入框}
客户端 → client_ack {seq:42}
客户端 → action_result {action_id, status:"ok"}
客户端 → ui_tree (输入框已聚焦)
服务端 → action {input_text "我晚点到"}
客户端 → action_result {status:"ok"}
服务端 → approval_request {action: tap "发送", risk:"high"}
客户端 → approval_response {request_id, approved:true}
服务端 → action {tap "发送"}
客户端 → action_result {status:"ok"}
服务端 → agent_reply "已发送给张三。"
客户端 → client_ack {seq:46}
```

---

## 7. HTTP 辅助接口

除 WebSocket 外，后端在同一端口提供历史与状态接口。全部要求 `Authorization: Bearer <token>`；使用设备令牌时身份由令牌决定，使用共享令牌时必须附加 `X-Dot-Device: <device_id>`。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 仅存活探测：`{status, version}`，不返回配置或设备信息 |
| GET | `/status` | 鉴权诊断：引擎、模型、安全开关、连接设备、近 7 天指标（turns、成功率、平均/P95 延迟、token 用量） |
| GET | `/history/conversations?limit=50` | 对话列表（id、条数、最后时间、最后一条预览） |
| GET | `/history?conversation_id=<id>&limit=200&before_id=<id>` | 单个对话历史，按时间升序；`before_id` 用于向前翻页 |
| GET | `/history/export` | 导出该设备全部消息（JSON） |
| DELETE | `/history?conversation_id=<id>` | 删除一个对话；省略参数则清空该设备全部历史 |

历史严格按 `conversation_id` 隔离，`briefings` 是主动简报的固定对话。客户端冷启动或换机后可用这些接口回填，不需要伪造 WebSocket 消息。`DOT_HISTORY_RETENTION_DAYS>0` 时服务端每 6 小时清理一次过期对话和指标。

---

## 8. 约束与安全

- 单条消息建议 < 256 KB；`ui_tree.nodes` 建议 ≤ 120 个；超限服务端会拒绝并回 `BAD_MESSAGE`。
- 客户端不得在 `user_message` 中发送密码、验证码等敏感明文；服务端不会在日志中记录 `input_text` 的完整内容。
- 服务端不信任客户端上报的坐标，但动作坐标必须来自最近一次 `ui_tree` 的节点中心点或模型明确给出的屏幕坐标。
- 默认配置下服务端不会下发任何移动端 UI 动作；客户端收到遗留动作应回 `unsupported` 且不执行。
- 屏幕感知默认关闭；客户端必须在 `hello.capabilities.screen_context=true` 且本地开关开启时才上报 `ui_tree`，服务端也需开启 `DOT_SCREEN_CONTEXT_ENABLED`。
- 手机操作默认关闭；客户端必须在 `hello.capabilities.ui_actions=true` 且本地开关开启时才执行动作，服务端也需开启 `DOT_ENABLE_MOBILE_UI_CONTROL`。
- 密码框的 `text`/`desc` 必须清空并标记 `password:true`；敏感窗口上报 `secure_window:true` 且 `nodes:[]`，不得上报旧屏幕内容。
- 服务端动作坐标应优先来自节点 `center`；推荐使用节点 ID 绑定目标，客户端必须校验 `screen_id` 与当前屏幕一致。
- 客户端应在 UI 内容未变化时跳过上报；`screen_id` 使用内容哈希，避免“每次采集都是新屏幕”造成的重复流量和动作误拒。
- 服务端将执行后等待无障碍事件（带超时兜底）而不是固定 sleep，并在 `action_result.ui_tree` 中返回稳定后的树。
- 所有持久消息都有 `seq`；客户端必须幂等处理重复补发（按 `seq`/`message_id` 去重）。
- 新字段只做向后兼容的增量添加；删除或重命名字段必须提升 `v`。
