# Dot Agent 开发状态

> 最近核实：2026-12-03
> 本文记录当前已实现、已验证和已部署的功能，以及明确存在的限制。协议字段仍以 [`protocol/schema.md`](protocol/schema.md) 为唯一事实来源；规划事项不得写成已完成。

## 1. 当前里程碑

**第一版安全闭环已部署。本轮完成对话上下文隔离与历史回填、事件驱动的屏幕等待、设备级令牌、Keystore 加密、可观测性、免打扰与发布构建加固，并已部署到 Raspberry Pi（`engine=pi`，systemd 加固生效）。部署过程中发现并修复了旧数据库缺少 `conversation_id` 列的迁移缺陷。0.3.1 签名发布包进一步完成真机适配：构建参数注入默认后端地址、设备 ID 跨重装稳定、启动自动重连、电池优化入口；同时修复了高危审批“找不到入口”的问题（全屏卡 + 红色悬浮球面板 + 高优先级通知），并按使用反馈将手机操作审批默认关闭。真机验收仍待执行。**

当前链路为：

```text
Android 悬浮球 / 主界面
  → Tailscale 私网 WebSocket（Bearer 令牌）
  → Raspberry Pi 5 FastAPI + Pi/Python Agent Engine
  → DeepSeek（OpenCode Go）
  → 可选：Pi 本地 SearXNG / 网页抓取
  → Android 回复、状态、审批与通知
  ↕ 同一端口的鉴权 HTTP：历史回填 / 导出 / 删除 / 指标
```

## 2. 已实现功能

### 协议与后端

- FastAPI WebSocket `/ws`，支持令牌认证、单设备连接替换、频率限制和关闭码。
- **认证只接受 `Authorization: Bearer` 请求头**，不再接受 URL 查询参数。
- 可选的 `DOT_DEVICE_TOKENS` 设备令牌表：令牌即设备身份，握手时校验 `device_id` 必须与令牌绑定，删除条目即吊销。
- 未配置设备令牌时使用共享 `DOT_AUTH_TOKEN`；HTTP 辅助接口需额外 `X-Dot-Device`。
- 统一 JSON 信封、协议版本校验、ISO-8601 UTC 时间戳和 256 KB 消息上限。
- `hello` / `server_hello` 握手、应用层 `ping` / `pong` 心跳和心跳超时处理。
- `hello.capabilities` 声明 `screen_context` / `ui_actions`；服务端只在能力声明且本地配置允许时使用对应功能。
- **会话隔离**：`hello`、`user_message`、`agent_reply`、`proactive_push` 携带 `conversation_id`；SQLite 按对话存储，prompt 只取当前对话的最近消息，旧的上下文不再泄漏到“新聊天”。
- **历史压缩**：对话超过 30 条后，后台用 fast 模型把较早消息压缩为摘要（保留偏好、事实、未完成事项），prompt 使用“摘要 + 最近 12 条”。
- 持久消息 `seq`、客户端 ACK、outbox 重放、会话变化检测和断线恢复提示。
- `user_message`、`agent_reply`、`agent_status`、`proactive_push` 和 `error` 消息。
- `cancel {reason:"user_stop"}`：取消当前连接上的 Agent 任务，并作废旧轮次的挂起审批。
- 高危操作审批：`approval_request` / `approval_response` / `approval_expired`，绑定 `request_id`、`turn_id` 和 `expires_at`。
- **风险判定增强**：节点匹配优先取“包含点击坐标的最小节点”，再退回中心点距离；资金类应用中点击确认按钮、或输入纯数字金额，即使指令不含支付关键词也直接判为高危。
- Pi Agent Engine、双模型路由、SQLite/FTS5 记忆、APScheduler 定时任务和主动简报。
- **推理模型故障降级**：推理模型可重试失败时自动改用 fast 模型，避免整轮直接失败。
- 定时任务默认只读；审批默认关闭（`DOT_ACTION_APPROVAL_ENABLED=false`），启用后 60 秒超时并按拒绝处理；简报写入固定 `briefings` 对话。
- 后端联网工具：`web_search`（自建 SearXNG，失败或无结果时自动回退 Bing RSS）与 `web_fetch`；两者只在树莓派执行，Android 不直接访问互联网。
- 搜索/抓取支持服务器侧 `DOT_WEB_PROXY`，代理只作用于 web 工具，不影响 DeepSeek 或 WebSocket。
- SSRF 防护：拒绝回环、内网、链路本地、云元数据和 Tailscale `100.64.0.0/10`；重定向逐跳校验；只允许本轮用户消息或搜索结果中的 URL。
- 屏幕感知：服务端 `DOT_SCREEN_CONTEXT_ENABLED` + 客户端开关双门控；密码框文本清空并标记 `password`，敏感窗口上报 `secure_window=true` 且无节点。
- UI 执行：`tap_node` / `tap` / `swipe` / `input_text` / `back` / `home` / `open_app`；动作绑定 `screen_id`、`action_id` 幂等，客户端二次校验坐标和白名单/开关。
- **审批默认关闭**：高危动作仍会被分类并写入日志，但默认直接执行以避免每步等待；设为 `DOT_ACTION_APPROVAL_ENABLED=true` 才恢复“先审批后执行”。定时任务仍不能控制手机，手机端“停止/打断”始终可用。
- **工具清单单一来源**：Node/Pi 引擎不再自带一份工具 schema，而是使用 Python 随请求下发的工具定义；Python 仍逐次复核策略与风险。
- **自动引擎选择**：`DOT_AGENT_ENGINE=auto` 时，有 `pi_engine/dist` 且能找到 node 就用 Pi，否则回退到进程内 Python 循环。
- **可观测性**：`turn_metrics` 记录每轮延迟、步数、工具/动作次数、token 用量和结果；`/status` 返回近 7 天聚合（成功率、平均/P95 延迟、token、模型分布）。
- **HTTP 辅助接口（全部鉴权）**：`/status`、`/history/conversations`、`/history`、`/history/export`、`DELETE /history`。
- **数据生命周期**：`DOT_HISTORY_RETENTION_DAYS>0` 时每 6 小时清理过期对话和指标；支持导出与按对话删除。
- `/health` 仅返回存活状态与版本，不再暴露模型名、设备数和开关。

### Android 客户端

- 零 IDE 的 Gradle/Kotlin 工程：Min SDK 26、Target SDK 35、Jetpack Compose、Material 3；版本 `0.2.0`（versionCode 2）。
- 使用 Kotlinx Serialization 实现全部上行/下行协议模型，包括 capability、`conversation_id`、`screen_id`、密码标记和安全窗口。
- **会话 ID 贯穿**：`hello` / `user_message` 上报当前对话，回复和简报按服务端返回的 `conversation_id` 归档；“开启新聊天”现在真正切换后端上下文。
- **历史回填**：历史页从后端拉取对话列表，点击只有服务端记录的对话会自动下载；一键清空同时删除本机与服务端历史。
- **本地加密**：认证令牌与会话历史使用 Android Keystore 的 AES-256-GCM 加密；旧明文数据在下次读写时自动迁移。
- OkHttp WebSocket：Bearer 认证、自动心跳、1–30 秒指数退避重连、消息大小校验和持久消息去重。
- **网络恢复即时重连**：注册默认网络回调，Wi‑Fi/蜂窝切换后跳过退避立即重试。
- 后端地址配置：模拟器 `:8000` 快捷预设、后端默认 `:8787` 预设及 Pi Tailscale 自定义地址。
- 常驻前台服务与低优先级连接通知；主动简报使用可展开的高优先级通知。
- **免打扰时段**：可配置起止时间（支持跨午夜），期间简报静音提醒；通知提供“打开”和“1 小时后提醒”两个操作，稍后提醒由 AlarmManager 重新投递。
- 悬浮球：待命时是贴边的竖向 12dp 小标签；新消息会优雅地变成完整圆形、变红并脉冲，停留约 6 秒后缩回标签；红色保持到打开面板/主界面；支持左右侧吸附和右/左滑动选择停靠侧。
- 半屏悬浮面板：文本输入、Markdown 对话、Agent 状态、最终回复和停止当前任务。
- Markdown 渲染：标题、粗体/斜体/删除线、列表、任务列表、引用、表格、代码块、链接、行内/块级 LaTeX；通知和日志降级为纯文本。
- 通过系统 `RecognizerIntent` 完成语音转写并发送，不直接申请麦克风权限。
- 全局审批悬浮卡：风险说明、动作内容、轮次信息、绝对过期时间和倒计时；审批待处理时悬浮球变红并脉冲，悬浮球面板顶部也会显示同一张审批卡，另有高优先级通知兜底。开启“允许操作手机”前必须授予悬浮窗权限，并会自动启动常驻服务。
- 主界面采用成熟 App 结构：顶部状态栏 + 底部「对话 / 设置」两栏；聊天、审批和输入框集中在对话页，权限、免打扰与后端配置集中在设置页。
- 对话页右上角三点菜单提供「开启新聊天」和「历史记录」；新聊天保留旧会话到历史，不会删除记录。
- 历史记录按会话分组：显示标题、摘要、时间和消息数，点击任意会话可恢复到对话页；支持一键清空。
- 输入框为微信式布局：左侧语音按钮、中间圆角浅色输入框、右侧圆形发送/停止按钮；键盘弹出时输入区贴近键盘。
- 主界面提供权限检测与授权跳转、连接状态、主动简报、最近对话、服务端指标和脱敏调试日志。
- 主界面提供“屏幕感知与手机操作”开关和无障碍设置入口；默认关闭，开启后需重新握手声明能力。
- 屏幕内操作优先使用 fast 模型（低推理），并缩短屏幕采集/动作回传等待，降低点按类任务的响应延迟。
- **事件驱动的动作等待**：执行动作后等待无障碍事件（tap 800ms、输入 1s、滑动 1.2s、打开应用 2.5s 超时兜底），不再固定 sleep 180/500ms。
- **屏幕去重**：`screen_id` 改为“包名 + 节点内容”的 SHA-256 前 16 位；内容未变化时不重复上报。
- 可选 `AccessibilityService`：采集精简 `ui_tree`、密码脱敏、敏感应用/锁屏/息屏跳过；可执行受控 UI 动作并回传 `action_result`。
- 操作可视化：Dot 执行 UI 动作时，屏幕四边显示淡黄色柔光；tap 在目标位置显示淡黄光点，swipe 显示移动光点和轨迹。
- 所有 UI 动作在客户端未开启或无无障碍服务时安全忽略并回传 `unsupported`。
- 界面文件已拆分：`MainActivity` 只保留外壳，对话、历史、设置、通用组件分别成文件。
- 发布构建启用 R8 与资源压缩，签名从本机 `keystore.properties` 读取（文件已 gitignore）。
- **发布包可配置**：`dot.defaultServerUrl` 通过 Gradle 属性、`local.properties` 或环境变量注入；未注入的发布包默认为空地址，不会误连作者机器；Debug 包仍预填模拟器地址。
- **设备 ID 跨重装稳定**：首次启动由 `ANDROID_ID` 的 SHA-256 前 8 字节派生（同签名、同用户、同设备）；重装不会产生新身份，独立设备令牌与历史不中断。
- **启动自动重连**：地址与令牌都已保存时，进程启动即连接，无需再次点“保存并连接”。
- **真机保活入口**：设置页显示电池优化状态，可申请忽略电池优化或跳转应用设置；同时提示国产 ROM 的自启动/后台限制。

### 安全边界

APK 的 `uses-permission` 仍只有以下七项：

- `INTERNET`
- `ACCESS_NETWORK_STATE`
- `FOREGROUND_SERVICE`
- `FOREGROUND_SERVICE_DATA_SYNC`
- `POST_NOTIFICATIONS`
- `SYSTEM_ALERT_WINDOW`
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（仅用于调起系统的电池优化豁免确认，不读取其他应用信息）

无障碍服务通过 `BIND_ACCESSIBILITY_SERVICE` 特殊访问授权，不是普通 `uses-permission`；默认关闭，必须由用户在系统设置中手动开启，并在主界面打开屏幕感知/手机操作开关。不包含存储、通讯录、短信、相机、定位或录音权限。API 密钥、认证令牌、`.env`、数据库、SDK、AVD、APK 和签名文件不进入 Git；令牌与本地历史以 Keystore 加密保存。

## 3. 已完成验证

- 后端：**89 项测试通过**，`ruff check` 与 `ruff format --check` 通过。
- Pi 引擎：`npm run check` 通过，3 项 Node 测试通过（工具清单构建、`reply` 终止、策略防御）。
- Android：**31 项 JVM 测试通过**；`assembleDebug` 与 `assembleRelease`（R8 + 资源压缩）均成功。
- **2026-12-03 发布包验证（0.3.1，已签名）**：
  - `apksigner verify` 通过，签名证书为本地 RSA-4096（证书 SHA-256 前缀 `acf5a8bf…`），`versionCode=4`、`versionName=0.3.1`、`minSdk=26`、`targetSdk=35`。
  - 在 Pixel 7 / Android 35 AVD 上卸载 Debug 包后安装签名发布包，冷启动正常，设置页“后台保活”“关于”“内置地址”正常显示。
  - 发布包通过 Tailscale 直连 Pi：Bearer 握手成功，状态从“未连接”变为“已连接”；发送真实消息后收到 Agent 回复（`fast` 模型），证明 R8 压缩后的网络、序列化和 UI 链路可用。
  - 强制停止进程后重新打开 App，未点“保存并连接”即自动恢复连接，验证配置持久化与自动重连。
  - 设置页显示稳定设备 ID（`android-` + 16 位十六进制摘要），电池优化状态与申请入口可正常调起系统页面。
  - **审批入口验证**：用 Debug 测试广播注入审批后，全屏审批卡正常显示（含 request_id、turn_id、倒计时、批准/拒绝）；悬浮球变红并脉冲；点开悬浮球面板后顶部显示同一张审批卡和倒计时；主界面聊天页同时显示审批卡。
  - 开启“允许操作手机”时会拦截未授予悬浮窗权限的情况并跳转授权；同时启动常驻服务，保证审批卡有宿主。
  - 后端新增测试确认：`action_approval_enabled=false`（默认）时高危动作不请求审批并直接执行；显式开启后仍走审批。
- **2026-12-03 “模型服务暂时不可用”排查**：
  - 日志显示真实错误是 `Pi agent error: Request timed out.: Connect Timeout Error ... (UND_ERR_CONNECT_TIMEOUT)`，即 Pi 到 `opencode.ai`（Cloudflare）的 TCP 连接超时，不是模型侧故障。
  - 实测 Pi 的 **IPv4 直连全部超时**（`curl -4` 连续 6 次 20 秒失败），**IPv6 正常**（3/3，约 0.6 秒）；Node/undici 的连接预算是 10 秒，一次连接超时就被包装成 `LLMError`；另一次 150 秒失败是同一网络卡住直到引擎超时。
  - 已在 Pi 的 `.env` 设置 `DOT_PI_ENGINE_NODE_OPTIONS=--dns-result-order=ipv6first`，让 Node 优先走可用的 IPv6；同时新增 `LLMNetworkError`，用户提示改为“连接模型服务超时，请检查树莓派网络后重试”，不再误报为模型服务故障。
  - 修复后真实一轮模型回复耗时约 2 秒。
- **2026-12-03 实际部署验证（Pi）**：
  - 旧库自动迁移成功：`conversations.conversation_id` 已添加，原有 51 条消息归入 `default`；`conversation_summaries`、`turn_metrics` 建表成功。
  - systemd 加固生效：`ProtectSystem=strict`、`ProtectHome=read-only`、`ReadWritePaths=.../data`、`RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX`。
  - 真实 WebSocket：Bearer 头握手、`conversation_id`、`ping/pong`、`server_hello` 正常；`/status` 返回 `engine=pi`、`pi_engine_ready=true`、模型与风险开关正确。
  - 真实一轮 Agent：Node/Pi 引擎收到 Python 下发的工具清单，通过桥接执行 `web_search`/`web_fetch`，客户端收到 `agent_status` 的阶段进度（“正在搜索网页”“正在读取网页”）和最终回复。
  - 部署中发现 SearXNG 的 sogou 引擎因版本不兼容崩溃、360 返回空；已加入 Bing RSS 回退并验证可直接返回中文结果。
- 新增后端测试覆盖：对话隔离与摘要、指标聚合、历史接口鉴权与按对话过滤、令牌绑定设备、URL 查询令牌被拒绝、资金类应用确认/金额规则、坐标包含匹配。
- 新增 Android 测试覆盖：`conversation_id` 序列化与缺省值、跨午夜免打扰判断。
- 审批边界测试覆盖到期前 1ms、到期时刻、非法时间戳和轮次不匹配。
- WebSocket 地址回归测试覆盖 `ws://`、`wss://`、默认路径、非法路径及 URL 中携带令牌等情况。
- 后端此前测试覆盖 SearXNG 解析、缓存、HTML 正文提取、URL 来源校验、跨站重定向、响应大小限制、私网/回环/Tailscale 地址拒绝、`secure_window` 清空节点、密码标记、`screen_id` 传输、`tap_node` 坐标解析。
- 使用 Pixel 7 / Android 35 Google APIs x86_64 AVD 完成 APK 安装和主 Activity 冷启动验证。
- 已在 AVD 手动开启无障碍服务并验证：fixture 页面 `ui_tree` 采集成功，节点包含“搜索/更多/输入框”，密码/安全窗口逻辑已接入；调试动作 `tap` 返回 `ok` 并回传执行后 `ui_tree`。
- 已修复操作光效在 IO 线程更新 View 导致的 `CalledFromWrongThreadException` 崩溃；所有光效操作切换到主线程。
- 已截图验收旧 App 外壳：对话页、历史页按日期分组、设置页、竖向边缘标签、展开红色状态和全屏边缘黄色柔光。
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

- Raspberry Pi 5 **已部署本轮代码**（2026-12-03 23:58 CST），`do-agent.service` 为 `active`，`engine=pi`，`pi_engine_ready=true`。
- 部署前单元文件与数据库已备份：`~/.config/systemd/user/do-agent.service.bak`、`~/dot_agent.db.bak`。
- Pi `.env` 保持原样并新增：`DOT_WEB_ENABLED=true`、`DOT_SEARCH_BASE_URL=http://127.0.0.1:8888`、`DOT_SCREEN_CONTEXT_ENABLED=true`、`DOT_ENABLE_MOBILE_UI_CONTROL=true`、`DOT_AGENT_ENGINE=pi`、`DOT_ACTION_APPROVAL_ENABLED=false`、`DOT_PI_ENGINE_NODE_OPTIONS=--dns-result-order=ipv6first`。
- 自建 SearXNG 通过 Docker 运行在 `127.0.0.1:8888`，仅绑定回环地址。当前 sogou 引擎因 SearXNG 版本不兼容崩溃、360 返回空，搜索自动走 Bing RSS 回退；若要恢复 SearXNG，需要升级镜像或修复引擎配置。
- `DOT_HISTORY_RETENTION_DAYS` 未设置（默认 0，永久保留）。
- 认证令牌不在仓库和文档中记录；部署验证只读取必要字段。
- `dot_phone` AVD 用于开发验收；当前安装的是 0.3.1 签名发布包，不用时可关闭，不影响 Pi 服务。
- 0.3.1 发布包由本机密钥库签名，密钥库与口令只保存在 `android/dot-release.jks` 与 `android/keystore.properties`（均已 gitignore）；丢失后无法覆盖升级，只能卸载重装。

## 5. 已知限制

- 本轮改动已在 Pi 部署并通过握手、迁移和一轮真实 Agent 验证；0.3.1 发布包也已在 AVD 上验证审批入口与真实对话。P0 仍缺真实 Android 设备的长期后台存活、锁屏、网络切换和长时间重连验证。
- **审批默认关闭是明确的安全取舍**：支付、发送、删除等高风险动作会被分类和记录，但不会停下来等待人工确认。若需要恢复审批，在 Pi 的 `.env` 设置 `DOT_ACTION_APPROVAL_ENABLED=true` 并重启；手机端“停止/打断”是默认的人为中断手段。
- 审批卡依赖悬浮窗权限和常驻服务；虽然已做权限拦截与通知兜底，部分厂商 ROM 仍可能限制后台服务或悬浮窗。
- SearXNG 当前引擎不可用（sogou 版本不兼容、360 空结果），搜索依赖 Bing RSS 回退；Bing 的可达性同样取决于 Pi 的出网环境。
- 无障碍服务是高权限特殊访问；不同厂商 ROM 可能限制后台或无障碍绑定，需要真机逐一确认。
- instrumented test 受系统限制默认跳过，当前以 AVD 手动验收为主。
- 密码框文本已清空，但无障碍树仍可能暴露控件存在性；敏感应用 denylist 需要按用户实际使用继续补充。
- 回复仍是整段下发，没有 token 级流式输出；本轮改进了 `agent_status` 的阶段提示，真正分片需要升级协议。
- 上下文摘要为后台尽力而为，失败时静默回退到最近 12 条消息；摘要不参与计费展示。
- Pi 引擎目前不回报 token 用量，`/status` 中的 token 统计对 Pi 路径为 0；延迟、步数和成功率正常记录。
- 设备级令牌需要手动写入 `.env`；共享令牌模式下没有设备间隔离。
- 发布包的默认后端地址来自构建机参数；未注入时为空白，需要首次手动填写。认证令牌不会写入 APK，只能在设置页输入。
- 发布 APK 使用本机密钥库签名；更换签名或卸载重装会丢失本机历史（服务端历史仍可按设备 ID 回填）。
- 历史记录会同时保存在本机与服务端；`DOT_HISTORY_RETENTION_DAYS` 默认 0（永久保留），需要用户主动配置。
- 屏幕内操作已优先使用 fast 模型，但端到端延迟仍受模型 API、网络和每一步动作回传影响，尚未做到“即时”。
- 语音功能依赖设备上可用的系统识别服务及宿主机麦克风转发；Google APIs 镜像不保证所有识别能力均可用。
- 联网搜索质量与可达性取决于自建 SearXNG / Bing RSS 和 Pi 的出网环境；当前 SearXNG 引擎不可用，实际依赖 Bing RSS。
- Pi 所在网络到 Cloudflare/OpenCode 的 **IPv4 路径不通**，当前依赖 IPv6；若网络切换或 IPv6 失效，会再次出现连接超时。已用 `DOT_PI_ENGINE_NODE_OPTIONS=--dns-result-order=ipv6first` 缓解，但没有从根上修复网络。
- 网页抓取不执行 JavaScript，复杂前端页面可能只能提取到少量正文。
- Android 悬浮窗拖拽、通知、语音及审批仍以人工验收为主，自动化 UI 测试矩阵不完整。
- 从 Windows 工作区经 WSL 执行 Bash 部署脚本时，需要确保脚本使用 LF 行尾。

## 6. 后续候选工作

1. 在真实 Android 手机上安装 0.3.0 签名包，完成无障碍、屏幕采集、点按/输入/滚动、审批、免打扰和后台存活验收。
2. 升级 SearXNG 镜像或修复 sogou/360 引擎，恢复自建搜索；保留 Bing RSS 作为回退。
3. 如需 token 级流式回复，先升级 `protocol/schema.md`，加入带 `message_id`/`seq` 的 `agent_reply_delta` 并实现幂等处理。
4. 为 SearXNG 增加健康检查/自动重启和引擎可用性告警。
5. 完善 instrumented test：用 debug 广播/文件桥接绕过 instrumentation 的无障碍绑定限制，建立可重复的 AVD 验收脚本。
6. 继续评估 Compose 原生 Markdown/LaTeX 渲染器；当前 Markwon 方案优先保证 compileSdk 35 兼容。
