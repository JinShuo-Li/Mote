# Dot Agent 开发状态

> 最近核实：2026-12-03
> 本文记录当前已实现、已验证和已部署的功能，以及明确存在的限制。协议字段仍以 [`protocol/schema.md`](protocol/schema.md) 为唯一事实来源；规划事项不得写成已完成。

## 1. 当前里程碑

**第一版安全闭环已完成并部署；本轮完成 Markdown 渲染、悬浮球交互、后端联网工具，以及 P0 的可选屏幕感知与受控 UI 执行器。新增能力默认关闭，P0 尚未在真机完成长期稳定性验收。**

当前链路为：

```text
Android 悬浮球 / 主界面
  → Tailscale 私网 WebSocket
  → Raspberry Pi 5 FastAPI + Pi Agent Engine
  → DeepSeek（OpenCode Go）
  → 可选：Pi 本地 SearXNG / 网页抓取
  → Android 回复、状态、审批与通知
```

## 2. 已实现功能

### 协议与后端

- FastAPI WebSocket `/ws`，支持令牌认证、单设备连接替换、频率限制和关闭码。
- 统一 JSON 信封、协议版本校验、ISO-8601 UTC 时间戳和 256 KB 消息上限。
- `hello` / `server_hello` 握手、应用层 `ping` / `pong` 心跳和心跳超时处理。
- `hello.capabilities` 声明 `screen_context` / `ui_actions`；服务端只在能力声明且本地配置允许时使用对应功能。
- 持久消息 `seq`、客户端 ACK、outbox 重放、会话变化检测和断线恢复提示。
- `user_message`、`agent_reply`、`agent_status`、`proactive_push` 和 `error` 消息。
- `cancel {reason:"user_stop"}`：取消当前连接上的 Agent 任务，并作废旧轮次的挂起审批。
- 高危操作审批：`approval_request` / `approval_response` / `approval_expired`，绑定 `request_id`、`turn_id` 和 `expires_at`。
- Pi Agent Engine、双模型路由、SQLite/FTS5 记忆、APScheduler 定时任务和主动简报。
- 定时任务默认只读，审批默认 60 秒超时并按拒绝处理。
- 后端联网工具：`web_search`（自建 SearXNG）与 `web_fetch`；两者只在树莓派执行，Android 不直接访问互联网。
- 搜索/抓取支持服务器侧 `DOT_WEB_PROXY`，代理只作用于 web 工具，不影响 DeepSeek 或 WebSocket。
- SSRF 防护：拒绝回环、内网、链路本地、云元数据和 Tailscale `100.64.0.0/10`；重定向逐跳校验；只允许本轮用户消息或搜索结果中的 URL。
- 屏幕感知：服务端 `DOT_SCREEN_CONTEXT_ENABLED` + 客户端开关双门控；密码框文本清空并标记 `password`，敏感窗口上报 `secure_window=true` 且无节点。
- UI 执行：`tap_node` / `tap` / `swipe` / `input_text` / `back` / `home` / `open_app`；动作绑定 `screen_id`、`action_id` 幂等，客户端二次校验坐标和白名单/开关。
- 高危动作继续走审批；定时任务不能控制手机。

### Android 客户端

- 零 IDE 的 Gradle/Kotlin 工程：Min SDK 26、Target SDK 35、Jetpack Compose、Material 3。
- 使用 Kotlinx Serialization 实现全部上行/下行协议模型，包括 capability、`screen_id`、密码标记和安全窗口。
- OkHttp WebSocket：Bearer 认证、自动心跳、1–30 秒指数退避重连、消息大小校验和持久消息去重。
- 后端地址配置：模拟器 `:8000` 快捷预设、后端默认 `:8787` 预设及 Pi Tailscale 自定义地址。
- 常驻前台服务与低优先级连接通知；主动简报使用可展开的高优先级通知。
- 悬浮球：待命时是贴边的竖向 12dp 小标签；新消息会优雅地变成完整圆形、变红并脉冲，停留约 6 秒后缩回标签；红色保持到打开面板/主界面；已移除右上角感叹号。支持左右侧吸附和右/左滑动选择停靠侧。
- 半屏悬浮面板：文本输入、Markdown 对话、Agent 状态、最终回复和停止当前任务。
- Markdown 渲染：标题、粗体/斜体/删除线、列表、任务列表、引用、表格、代码块、链接、行内/块级 LaTeX；通知和日志降级为纯文本。
- 通过系统 `RecognizerIntent` 完成语音转写并发送，不直接申请麦克风权限。
- 全局审批悬浮卡：风险说明、动作内容、轮次信息、绝对过期时间和倒计时；无悬浮窗权限时可从主界面审批。
- 主界面采用成熟 App 结构：顶部状态栏 + 底部「对话 / 设置」两栏；聊天、审批和输入框集中在对话页，权限与后端配置集中在设置页。
- 对话页右上角三点菜单提供「开启新聊天」和「历史记录」；新聊天保留旧会话到历史，不会删除记录。
- 历史记录按会话分组：显示标题、摘要、时间和消息数，点击任意会话可恢复到对话页；支持一键清空。对话与主动简报持久化在本机（最多 300 条），冷启动后仍可查看。
- 输入框改为微信式布局：左侧语音按钮、中间圆角浅色输入框、右侧圆形发送/停止按钮；键盘弹出时输入区贴近键盘，不再出现大块空白。
- 主界面提供权限检测与授权跳转、连接状态、主动简报、最近对话和脱敏调试日志。
- 主界面新增“屏幕感知与手机操作”开关和无障碍设置入口；默认关闭，开启后需重新握手声明能力。
- 屏幕内操作优先使用 fast 模型（低推理），并缩短屏幕采集/动作回传等待，降低点按类任务的响应延迟。
- 可选 `AccessibilityService`：采集精简 `ui_tree`、密码脱敏、敏感应用/锁屏/息屏跳过；可执行受控 UI 动作并回传 `action_result`。
- 操作可视化：Dot 执行 UI 动作时，屏幕四边显示淡黄色柔光；tap 在目标位置显示淡黄光点，swipe 显示移动光点和轨迹。
- 所有 UI 动作在客户端未开启或无无障碍服务时安全忽略并回传 `unsupported`。

### 安全边界

APK 的 `uses-permission` 仍只有以下六项：

- `INTERNET`
- `ACCESS_NETWORK_STATE`
- `FOREGROUND_SERVICE`
- `FOREGROUND_SERVICE_DATA_SYNC`
- `POST_NOTIFICATIONS`
- `SYSTEM_ALERT_WINDOW`

无障碍服务通过 `BIND_ACCESSIBILITY_SERVICE` 特殊访问授权，不是普通 `uses-permission`；默认关闭，必须由用户在系统设置中手动开启，并在主界面打开屏幕感知/手机操作开关。不包含存储、通讯录、短信、相机、定位或录音权限。API 密钥、认证令牌、`.env`、数据库、SDK、AVD 和 APK 不进入 Git。

## 3. 已完成验证

- 后端：77 项测试通过，Ruff 检查通过。
- Android：27 项 JVM 测试通过（含 Markdown 归一化、悬浮球未读状态），`assembleDebug` 与 `assembleDebugAndroidTest` 成功。
- 审批边界测试覆盖到期前 1ms、到期时刻、非法时间戳和轮次不匹配。
- WebSocket 地址回归测试覆盖 `ws://`、`wss://`、默认路径、非法路径及 URL 中携带令牌等情况。
- 后端新增测试覆盖：SearXNG 解析、缓存、HTML 正文提取、URL 来源校验、跨站重定向、响应大小限制、私网/回环/Tailscale 地址拒绝、`secure_window` 清空节点、密码标记、`screen_id` 传输、`tap_node` 坐标解析。
- 使用 Pixel 7 / Android 35 Google APIs x86_64 AVD 完成 APK 安装和主 Activity 冷启动验证。
- 已在 AVD 手动开启无障碍服务并验证：fixture 页面 `ui_tree` 采集成功，节点包含“搜索/更多/输入框”，密码/安全窗口逻辑已接入；调试动作 `tap` 返回 `ok` 并回传执行后 `ui_tree`。
- 已修复操作光效在 IO 线程更新 View 导致的 `CalledFromWrongThreadException` 崩溃；所有光效操作切换到主线程。
- 已截图验收新 App 外壳：对话页、历史页按日期分组、设置页、竖向边缘标签、展开红色状态和全屏边缘黄色柔光。
- 已验证历史记录在 App 强制停止并重启后仍然存在。
- Android instrumented test 已编写（无障碍绑定 + 节点点击），但系统在 instrumentation 环境下不会稳定绑定无障碍服务，因此当前标记为 `@Ignore`，作为手动验收脚本保留。
- 已分别通过 WSL 临时后端和 Raspberry Pi 后端完成真实认证握手；Pi 端持久消息已处理并 ACK，用户已确认端到端闭环可用。
- **2026-12-03 真实联调（Pi 后端 + AVD 客户端）**：
  - 自建 SearXNG 在 Pi Docker 中运行，`/search?format=json` 返回中文结果。
  - 用户消息“查询杭州天气并用 Markdown 表格和 Python 代码块回答”经 Pi Agent Engine 调用 `web_search`，客户端显示带来源链接的天气表格和代码块。
  - 屏幕感知上报 fixture 页面 `ui_tree`；模型通过 `tap_node` 点击“搜索”，页面结果从“更多选项”变为“结果：”。
  - 模型继续执行 `input_text` 输入 `hello` 并点击“搜索”，页面显示“结果：hello”，验证读屏、节点选择、点击和输入闭环。
  - 客户端与 Pi 的 `agent_status`、持久消息 ACK、悬浮球红色未读状态正常。

## 4. 当前部署状态

- Raspberry Pi 5 已部署 2026-12-03 最新代码（commit `89ae9c7` 之后的本轮代码），`do-agent.service` 为 `active`。
- Pi `.env` 已开启：`DOT_WEB_ENABLED=true`、`DOT_SEARCH_BASE_URL=http://127.0.0.1:8888`、`DOT_SCREEN_CONTEXT_ENABLED=true`、`DOT_ENABLE_MOBILE_UI_CONTROL=true`。
- 自建 SearXNG 通过 Docker 运行在 `127.0.0.1:8888`，仅绑定回环地址；使用 360 搜索和搜狗引擎（Google/Bing/DuckDuckGo/Baidu 在当前网络下不可用或解析失败）。
- 部署时保留远端 `.env`；认证令牌已在真实联调后轮换，仓库和文档中不记录令牌。
- `dot_phone` AVD 用于开发验收，已安装 Debug APK；不用时可关闭，不影响 Pi 服务。

## 5. 已知限制

- P0 尚未在真实 Android 设备上完成长期后台存活、锁屏、网络切换和长时间重连验证；AVD 只完成采集/单次动作冒烟。
- 无障碍服务是高权限特殊访问；不同厂商 ROM 可能限制后台或无障碍绑定，需要真机逐一确认。
- instrumented test 受系统限制默认跳过，当前以 AVD 手动验收为主。
- 密码框文本已清空，但无障碍树仍可能暴露控件存在性；敏感应用 denylist 需要按用户实际使用继续补充。
- 当前协议没有文本分片消息；回复正文仍以最终 `agent_reply` 呈现，不伪造流式输出。
- 历史记录目前只保存在本机 Android，不会从后端 SQLite 回填；换设备或清空应用数据后历史为空。
- 屏幕内操作已优先使用 fast 模型，但端到端延迟仍受模型 API、网络和每一步动作回传影响，尚未做到“即时”。
- 语音功能依赖设备上可用的系统识别服务及宿主机麦克风转发；Google APIs 镜像不保证所有识别能力均可用。
- 联网搜索质量与可达性取决于自建 SearXNG 和 Pi 的出网环境；当前仅启用 360 搜索/搜狗，Google/Bing/DuckDuckGo/Baidu 在该网络下不可用。
- SearXNG 镜像通过 Docker 镜像站拉取；若镜像站失效，需要重新配置镜像或改为源码安装。
- 网页抓取不执行 JavaScript，复杂前端页面可能只能提取到少量正文。
- Android 悬浮窗拖拽、通知、语音及审批仍以人工验收为主，自动化 UI 测试矩阵不完整。
- 从 Windows 工作区经 WSL 执行 Bash 部署脚本时，需要确保脚本使用 LF 行尾。

## 6. 后续候选工作

1. 在真实 Android 手机上验证无障碍绑定、屏幕采集、`tap_node`、输入、滚动、审批和后台存活。
2. 为 SearXNG 增加健康检查/自动重启和引擎可用性告警；必要时补充代理或更多中文引擎。
3. 完善 instrumented test：用 debug 广播/文件桥接绕过 instrumentation 的无障碍绑定限制，建立可重复的 AVD 验收脚本。
4. 增加可配置的应用白名单/黑名单、动作审计日志和“暂停自动化”快捷开关。
5. 如需文本流式回复，先同步升级 `protocol/schema.md`、后端和 Android，再实现分片与幂等处理。
6. 继续评估 Compose 原生 Markdown/LaTeX 渲染器；当前 Markwon 方案优先保证 compileSdk 35 兼容。
