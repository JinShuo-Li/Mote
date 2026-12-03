# Dot Agent 开发计划（当前迭代）

> 本文件记录本轮任务的执行计划与完成状态。协议字段仍以 `protocol/schema.md` 为准，
> 功能状态最终同步到 `STATUS.md`。

## 阶段 1：Markdown 全功能渲染（Android）

- [x] 引入 Markwon + JLaTeXMath 依赖
- [x] 新增 `MarkdownNormalizer`：保护代码块、统一 `$...$` / `$$...$$` / `\(...\)` / `\[...\]`
- [x] 新增 `MarkdownRenderer` / `MarkdownTextView` / `MarkdownPlainText`
- [x] 悬浮面板、主界面、主动简报统一渲染
- [x] 通知栏降级为纯文本
- [x] 单元测试覆盖公式归一化、代码保护、货币符号
- [x] `assembleDebug` + `testDebugUnitTest` 通过
- [x] 已用 AVD 截图确认标题、粗体/斜体、代码块、列表、行内/块级公式

## 阶段 2：悬浮球交互（Android）

- [x] 删除右上角 `!` 徽标
- [x] 默认吸附右侧，只露出约 22dp（`FLAG_LAYOUT_NO_LIMITS`）
- [x] 新消息先弹出、再变红、脉冲，停留约 6 秒后收回
- [x] 红色保持到打开面板/主界面
- [x] `agent_reply` 与 `proactive_push` 都产生未读提醒
- [x] 面板打开时隐藏悬浮球，关闭后恢复
- [x] 左右两侧吸附、拖动、横竖屏边界处理
- [x] `assembleDebug` + `testDebugUnitTest` 通过
- [x] 已用 AVD 截图确认贴边、弹出变红、收回后保持红色

## 阶段 3：后端网络能力（树莓派）

- [x] 新增 `web_search`（自建 SearXNG）与 `web_fetch`
- [x] 服务端配置 SearXNG 地址与 `DOT_WEB_PROXY`（不进入 Android）
- [x] SSRF 防护：拒绝内网、回环、链路本地、Tailscale `100.64/10`
- [x] 抓取内容限制大小、超时、重定向、正文提取、内存缓存
- [x] URL 来源校验，防止把记忆内容外发
- [x] 工具挂载到 Node/Pi 引擎与旧 Python 引擎
- [x] 系统提示要求 Markdown 输出、引用来源、网页内容不可信
- [x] `pytest` + `ruff` 通过（76 项后端测试）
- [x] 在 Pi 上实际启动 SearXNG 并完成真实联网问答（360/搜狗引擎，Markdown 天气表格 + 代码块）

## 阶段 4：P0-A 只读屏幕感知

- [x] `DotAccessibilityService` + `dot_accessibility_service.xml`
- [x] `UiTreeCollector`：节点过滤、密码框脱敏、敏感应用/安全窗口跳过
- [x] 屏幕变化防抖上报 `ui_tree`
- [x] `hello.capabilities` 声明 `screen_context` / `ui_actions`
- [x] 服务端 `DOT_SCREEN_CONTEXT_ENABLED` 双开关
- [x] 主界面权限引导与开关
- [x] 后端协议模型与测试同步
- [x] AVD 手动验证 fixture 页面采集到“搜索/更多/输入框”节点

## 阶段 5：P0-B 受控 UI 执行器

- [x] `ActionExecutor`：tap_node / tap / swipe / input_text / back / home / open_app
- [x] `ACTION_SET_TEXT`、`ACTION_IME_ENTER`、手势回调
- [x] `action.screen_id` 绑定最新屏幕
- [x] `action_id` 幂等、坐标校验、限流
- [x] `action_result` 携带执行后 `ui_tree`
- [x] 双开关：服务端 `DOT_ENABLE_MOBILE_UI_CONTROL` + 客户端开关
- [x] 高危动作继续走审批
- [x] AVD 手动调试动作返回 `ok` 并回传执行后 `ui_tree`
- [ ] 应用白名单/黑名单的界面配置
- [ ] 真机上的多应用点击/输入/滚动验收

## 阶段 6：P0-C 测试、真机与文档

- [x] Debug-only 测试页面与 instrumented tests（系统限制下 `@Ignore`，作为手动脚本）
- [x] 协议/桥接/风险测试补齐
- [x] AVD 安装、冷启动、读屏、执行器人工验收
- [ ] 真机验证（如可用）：后台、锁屏、网络切换、重连
- [x] 更新 `protocol/schema.md`、`STATUS.md`、`README.md`、`android/README.md`

## 阶段 7：会话、可靠性与工程化（本轮）

- [x] 协议加入 `conversation_id`（hello / user_message / agent_reply / proactive_push），后端按对话隔离上下文
- [x] SQLite 迁移：对话列、摘要表、每轮指标表；旧库自动 `ALTER TABLE`
- [x] 后台会话摘要（超过 30 条后压缩较早内容，prompt 使用“摘要 + 最近 12 条”）
- [x] 历史回填：`/history/conversations`、`/history`、`/history/export`、`DELETE /history`，Android 历史页支持服务端记录
- [x] 认证只接受 Bearer 头；新增 `DOT_DEVICE_TOKENS` 设备令牌与吊销；拒绝 URL 查询令牌
- [x] `/health` 仅存活探测；新增鉴权 `/status`（引擎、开关、指标）
- [x] 每轮指标：延迟、步数、工具/动作次数、token 用量、结果；`DOT_HISTORY_RETENTION_DAYS` 清理
- [x] 推理模型可重试失败时降级到 fast 模型
- [x] 风险判定：坐标包含匹配（取最小节点）、资金类应用确认/金额规则
- [x] Pi 引擎改为使用 Python 下发的工具清单；`DOT_AGENT_ENGINE=auto`
- [x] Android：`conversation_id` 贯穿；历史合并；Keystore 加密令牌与历史
- [x] Android：无障碍事件驱动的动作等待、内容哈希 `screen_id`、未变化不重复上报
- [x] Android：网络恢复立即重连；免打扰时段与“1 小时后提醒”通知操作
- [x] Android：MainActivity 拆分；R8 + 资源压缩 + 可选签名配置
- [x] systemd 加固：`ProtectSystem=strict`、只写 `data/`
- [x] 测试与构建：后端 88 项、Node 3 项、Android 30 项；`assembleDebug` 与 `assembleRelease` 通过
- [x] 旧库 `conversation_id` 迁移回归测试（部署时实际发现并修复）
- [x] `web_search` 在 SearXNG 无结果时回退 Bing RSS，并验证可用
- [x] 部署到 Pi：握手、迁移、systemd 加固、真实一轮 Agent 均验证通过
- [x] Android 0.3.0 签名发布包：构建期注入默认地址、`ANDROID_ID` 派生稳定设备 ID、启动自动重连、电池优化入口
- [x] 发布包在 AVD 上连通 Pi 完成真实一轮对话，验证 R8 后的网络/序列化/UI
- [x] 补全真机安装与首次使用文档
- [x] 审批入口修复：全屏卡 + 红色悬浮球面板 + 高优先级通知；开启手机操作前强制悬浮窗权限并启动常驻服务
- [x] 审批默认关闭（`DOT_ACTION_APPROVAL_ENABLED=false`），高危动作仍记录分类
- [x] 排查“模型服务暂时不可用”：根因是 Pi 到 Cloudflare 的 IPv4 连接超时，IPv6 正常；设置 Node IPv6 优先并区分网络错误提示
- [ ] 真机验收（无障碍、后台、锁屏、网络切换）
- [ ] token 级流式回复（需协议升级）

## 实际提交

1. `feat(android): render markdown with math and code blocks`
2. `feat(android): dock dot and pulse on new messages`
3. `feat(backend): add searxng search and web fetch tools`
4. `feat(protocol): add screen context capabilities and node-targeted actions`
5. `feat(android): add markdown math, docked dot and guarded accessibility`
6. `fix(android): render latex through markwon lifecycle and polish panel`
7. `docs: update status for markdown web and p0`
