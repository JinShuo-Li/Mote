# Dot Agent 开发计划（当前迭代）

> 本文件记录本轮任务的执行计划与完成状态。协议字段仍以 `protocol/schema.md` 为准，
> 功能状态最终同步到 `STATUS.md`。

## 阶段 1：Markdown 全功能渲染（Android）

- [ ] 引入 Markwon + JLaTeXMath 依赖
- [ ] 新增 `MarkdownNormalizer`：保护代码块、统一 `$...$` / `$$...$$` / `\(...\)` / `\[...\]`
- [ ] 新增 `MarkdownRenderer` / `MarkdownTextView` / `MarkdownPlainText`
- [ ] 悬浮面板、主界面、主动简报统一渲染
- [ ] 通知栏降级为纯文本
- [ ] 单元测试覆盖公式归一化、代码保护、货币符号
- [ ] `assembleDebug` + `testDebugUnitTest` 通过

## 阶段 2：悬浮球交互（Android）

- [ ] 删除右上角 `!` 徽标
- [ ] 默认吸附右侧，只露出约 22dp
- [ ] 新消息先弹出、再变红、脉冲，停留约 6 秒后收回
- [ ] 红色保持到打开面板/主界面
- [ ] `agent_reply` 与 `proactive_push` 都产生未读提醒
- [ ] 面板打开时隐藏悬浮球，关闭后恢复
- [ ] 左右两侧吸附、拖动、横竖屏边界处理
- [ ] `assembleDebug` + `testDebugUnitTest` 通过

## 阶段 3：后端网络能力（树莓派）

- [ ] 新增 `web_search`（自建 SearXNG）与 `web_fetch`
- [ ] 服务端配置 SearXNG 地址与 `DOT_WEB_PROXY`（不进入 Android）
- [ ] SSRF 防护：拒绝内网、回环、链路本地、Tailscale `100.64/10`
- [ ] 抓取内容限制大小、超时、重定向、正文提取、内存缓存
- [ ] URL 来源校验，防止把记忆内容外发
- [ ] 工具挂载到 Node/Pi 引擎与旧 Python 引擎
- [ ] 系统提示要求 Markdown 输出、引用来源、网页内容不可信
- [ ] `pytest` + `ruff` 通过

## 阶段 4：P0-A 只读屏幕感知

- [ ] `DotAccessibilityService` + `dot_accessibility_service.xml`
- [ ] `UiTreeCollector`：节点过滤、密码框脱敏、敏感应用/安全窗口跳过
- [ ] 屏幕变化防抖上报 `ui_tree`
- [ ] `hello.capabilities` 声明 `screen_context` / `ui_actions`
- [ ] 服务端 `DOT_SCREEN_CONTEXT_ENABLED` 双开关
- [ ] 主界面权限引导与开关
- [ ] 后端协议模型与测试同步

## 阶段 5：P0-B 受控 UI 执行器

- [ ] `ActionExecutor`：tap / swipe / input_text / back / home / open_app
- [ ] `ACTION_SET_TEXT`、`ACTION_IME_ENTER`、手势回调
- [ ] `action.screen_id` 绑定最新屏幕
- [ ] `action_id` 幂等、坐标校验、包名白名单、限流
- [ ] `action_result` 携带执行后 `ui_tree`
- [ ] 双开关：服务端 `DOT_ENABLE_MOBILE_UI_CONTROL` + 客户端开关
- [ ] 高危动作继续走审批

## 阶段 6：P0-C 测试、真机与文档

- [ ] Debug-only 测试页面与 instrumented tests
- [ ] 协议/桥接/风险测试补齐
- [ ] AVD 安装、冷启动、读屏、执行器人工验收
- [ ] 真机验证（如可用）：后台、锁屏、网络切换、重连
- [ ] 更新 `protocol/schema.md`、`STATUS.md`、`README.md`、`android/README.md`

## 提交顺序

1. `feat(android): render markdown with math and code blocks`
2. `feat(android): dock dot and pulse on new messages`
3. `feat(backend): add searxng search and web fetch tools`
4. `feat(protocol): add screen context capability flags`
5. `feat(android): capture ui tree read-only`
6. `feat(android): execute approved ui actions`
7. `test(android): add accessibility instrumented tests`
8. `docs: update status for markdown web and p0`
