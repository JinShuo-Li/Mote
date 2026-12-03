# Dot Agent 开发状态

> 最近核实：2026-12-03
> 本文记录当前已实现、已验证和已部署的功能，以及明确存在的限制。协议字段仍以 [`protocol/schema.md`](protocol/schema.md) 为唯一事实来源；规划事项不得写成已完成。

## 1. 当前里程碑

**第一版极简、纯净、安全 Android 客户端与 Raspberry Pi 后端闭环已完成，并通过用户手动验收。**

当前链路为：Android 悬浮球 / 主界面 → Tailscale 私网 WebSocket → Raspberry Pi 5 → Pi Agent Engine / DeepSeek → Android 回复与状态展示。

## 2. 已实现功能

### 协议与后端

- FastAPI WebSocket `/ws`，支持令牌认证、单设备连接替换和连接关闭码。
- 统一 JSON 信封、协议版本校验、ISO-8601 UTC 时间戳和 256 KB 消息上限。
- `hello` / `server_hello` 握手、应用层 `ping` / `pong` 心跳和心跳超时处理。
- 持久消息 `seq`、客户端 ACK、outbox 重放、会话变化检测和断线恢复提示。
- `user_message`、`agent_reply`、`agent_status`、`proactive_push` 和 `error` 消息。
- `cancel {reason:"user_stop"}`：取消当前连接上的 Agent 任务，并作废旧轮次的挂起审批。
- 高危操作审批：`approval_request` / `approval_response` / `approval_expired`，绑定 `request_id`、`turn_id` 和 `expires_at`。
- UI 动作及结果模型完整；默认禁用移动端 UI 控制。
- Pi Agent Engine、双模型路由、SQLite/FTS 记忆、APScheduler 定时任务和主动简报。
- 定时任务默认只读，审批默认 60 秒超时并按拒绝处理。

### Android 客户端

- 零 IDE 的 Gradle/Kotlin 工程：Min SDK 26、Target SDK 35、Jetpack Compose、Material 3。
- 使用 Kotlinx Serialization 实现全部上行/下行协议模型。
- OkHttp WebSocket：Bearer 认证、自动心跳、1–30 秒指数退避重连、消息大小校验和持久消息去重。
- 后端地址配置：模拟器 `:8000` 快捷预设、后端默认 `:8787` 预设及 Pi Tailscale 自定义地址。
- 常驻前台服务与低优先级连接通知；主动简报使用可展开的高优先级通知。
- 可拖动、松手自动贴边的悬浮球，支持待命、执行中和简报提醒状态。
- 半屏悬浮面板：文本输入、最近对话、Agent 状态、最终回复和停止当前任务。
- 通过系统 `RecognizerIntent` 完成语音转写并发送，不直接申请麦克风权限。
- 全局审批悬浮卡：风险说明、动作内容、轮次信息、绝对过期时间和倒计时；无悬浮窗权限时可从主界面审批。
- 主界面提供权限检测与授权跳转、连接状态、主动简报、最近对话和脱敏调试日志。
- 所有收到的 UI `action`（包括未知类型）都安全忽略并回传 `unsupported`，没有执行入口。

### 安全边界

最终 APK 反查仅包含以下六项权限：

- `INTERNET`
- `ACCESS_NETWORK_STATE`
- `FOREGROUND_SERVICE`
- `FOREGROUND_SERVICE_DATA_SYNC`
- `POST_NOTIFICATIONS`
- `SYSTEM_ALERT_WINDOW`

不包含 AccessibilityService、存储、通讯录、短信、相机、定位或录音权限。API 密钥、认证令牌、`.env`、数据库、SDK、AVD 和 APK 不进入 Git。

## 3. 已完成验证

- 后端：66 项测试通过，Ruff 检查通过。
- Android：13 项 JVM 测试通过，`assembleDebug` 成功。
- 审批边界测试覆盖到期前 1ms、到期时刻、非法时间戳和轮次不匹配。
- WebSocket 地址回归测试覆盖 `ws://`、`wss://`、默认路径、非法路径及 URL 中携带令牌等情况。
- 使用 Pixel 7 / Android 35 Google APIs x86_64 AVD 完成 APK 安装和主 Activity 冷启动验证。
- 已实际显示前台服务、悬浮球、半屏面板和系统键盘；模拟器内可发现系统语音识别 Activity。
- 已分别通过 WSL 临时后端和 Raspberry Pi 后端完成真实认证握手。
- Pi 端持久消息已处理并 ACK，用户已确认端到端闭环可用。

## 4. 当前部署状态

- Raspberry Pi 5 已于 2026-12-03 部署最新功能代码。
- `do-agent.service` 为用户级 systemd 服务，状态为 `active` 和 `enabled`，linger 已开启。
- Pi Agent Engine 已构建并就绪，`mobile_ui_control=false`、`scheduler_read_only=true` 保持不变。
- 部署保留远端 `.env`，未在仓库或日志文档中记录认证令牌。
- `dot_phone` AVD 用于开发验收，已安装 Debug APK；不用时可关闭，不影响 Pi 服务。

## 5. 已知限制

- 第一版不读取屏幕、不执行手机 UI 动作；即使后续服务端误发动作，客户端仍回传 `unsupported`。
- 当前协议没有文本分片消息。Android 实时展示 `agent_status`，回复正文以最终 `agent_reply` 呈现，不伪造流式输出。
- 语音功能依赖设备上可用的系统识别服务及宿主机麦克风转发；Google APIs 镜像不保证所有识别能力均可用。
- Android 当前以 JVM 测试和人工模拟器验收为主，悬浮窗拖拽、通知、语音及审批尚无完整自动化 UI 测试矩阵。
- 从 Windows 工作区经 WSL 执行 Bash 部署脚本时，需要确保脚本使用 LF 行尾。
- 真机兼容性、不同 Android 版本的后台限制及长期断网重连仍需进一步验证。

## 6. 后续候选工作

1. 增加 Android Instrumented Test，自动覆盖悬浮球、审批过期、通知和语音异常分支。
2. 在真实 Android 设备上验证后台存活、开机后的手动恢复、网络切换和长时间重连。
3. 增加可控的审批/主动简报联调注入工具，避免依赖高风险真实操作进行测试。
4. 如需文本流式回复，先同步升级 `protocol/schema.md`、后端和 Android，再实现分片与幂等处理。
5. AccessibilityService 只能在独立、明确授权的任务中设计和评审，不得因后续开发默认开启。
