# Dot Android（第一版）

纯净 Kotlin / Jetpack Compose 客户端，Min SDK 26、Target SDK 35。包含可选的 `AccessibilityService` 屏幕感知与 UI 执行器，但默认关闭；不申请存储、通讯录、短信、相机、定位或录音权限。未开启屏幕感知时不会上报 `ui_tree`，未开启手机操作时收到 `action` 会回传 `unsupported`。

## 零 IDE 构建

先安装 JDK 17 与 Android SDK（默认路径 `C:\Android\Sdk`），然后在本目录执行：

```powershell
$env:JAVA_HOME = [Environment]::GetEnvironmentVariable('JAVA_HOME', 'User')
$env:ANDROID_HOME = 'C:\Android\Sdk'
.\gradlew.bat testDebugUnitTest assembleDebug
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`（被 Git 忽略）。`local.properties`、SDK、AVD、APK 均不提交；Gradle Wrapper 是工程可复现构建所需的唯一二进制工具文件。

发布构建启用 R8 与资源压缩。复制 `keystore.properties.example` 为 `keystore.properties` 并填入本机密钥库信息后执行 `.\gradlew.bat assembleRelease`；该文件与密钥库均被 Git 忽略，缺失时仍可构建未签名包。

## 地址与安全

- 模拟器用户指定预设：`ws://10.0.2.2:8000/ws`
- 当前后端默认端口预设：`ws://10.0.2.2:8787/ws`
- 树莓派：填写 `ws://<Tailscale-IP>:8787/ws`，生产环境建议使用 `wss://`
- 令牌使用独立输入框，通过 `Authorization: Bearer` 发送，不拼入 URL，也不写入日志。
- 为支持 Tailscale IP 与模拟器的 `ws://`，当前允许明文连接；请勿跨不可信网络使用明文模式。

设备 ID 与恢复序号只存储在应用私有 SharedPreferences 中；认证令牌与本地对话历史使用 Android Keystore 的 AES-256-GCM 加密。客户端处理持久消息后才回 `client_ack`，并按服务端会话及 `seq` 去重。未知 UI 动作一律忽略并回传 `unsupported`。

客户端在 `hello` 与每条 `user_message` 中携带当前 `conversation_id`；服务端回复和简报携带各自的 `conversation_id`，客户端据此归档。历史页通过鉴权 HTTP `GET /history/conversations` 与 `GET /history` 回填，`DELETE /history` 同时清空本机与服务端。

`AccessibilityService` 属于系统“特殊访问”能力，不是普通运行时权限。APK 的 `uses-permission` 仍只有网络、前台服务、通知和悬浮窗；无障碍服务需要用户在主界面跳转系统设置后手动开启。屏幕感知与手机操作各有独立开关，默认关闭；关闭后不采集、不执行。

## 已实现功能

- `DotForegroundService`：维持长连接，接收主动简报并发送可展开的高优先级通知。
- `DotOverlayManager`：右侧贴边只露一小部分的悬浮球；新消息先弹出、再变红并脉冲，红色保持到打开面板/主界面；半屏文本/语音面板不切换当前应用。
- Markdown：标题、粗体/斜体、列表、引用、表格、代码块、链接和 `$...$` / `$$...$$` LaTeX 公式；通知栏自动降级为纯文本。
- `ApprovalOverlay`：全屏顶层审批卡，展示动作、风险、`turn_id`、`expires_at` 和倒计时；无悬浮窗权限时在主界面审批。
- 主界面：底部「对话 / 设置」两栏；对话页右上角三点菜单提供「开启新聊天」和「历史记录」，输入框为微信式圆角布局。
- 历史记录：按会话分组显示标题、摘要、时间和消息数，点击可恢复；只有服务端记录的对话会自动下载；对话与主动简报保存在本机（最多 300 条、512 KB），App 冷启动后仍可查看。
- `DotAccessibilityService`：默认关闭；开启后上报精简 `ui_tree`（`screen_id` 为内容哈希，内容不变不重复上报），密码框脱敏，敏感应用/安全窗口跳过；可执行 `tap` / `swipe` / `input_text` / `back` / `home` / `open_app`，动作绑定 `screen_id` 并支持 `action_id` 幂等。执行后等待无障碍事件（带超时兜底）再回传 `ui_tree`。
- `ActionFeedbackOverlay`：操作期间屏幕四边显示淡黄色柔光；tap 用淡黄光点标出目标，swipe 用移动光点和轨迹标出滑动路径，不拦截触摸。
- 语音：通过系统 `RecognizerIntent` 一键转写并发送；未识别到服务时回退文本输入，不申请 `RECORD_AUDIO`。
- 免打扰：设置页可配置起止时间（支持跨午夜），期间简报静音；通知提供“打开”和“1 小时后提醒”，后者由 AlarmManager 重新投递。
- 网络恢复：注册默认网络回调，切换 Wi‑Fi/蜂窝后立即重连，不等待指数退避。

首次使用先打开主界面，按提示授予悬浮窗和通知权限，再启动常驻服务。点击“停止 / 打断”发送 `cancel`，服务端取消当前 Agent 任务并作废挂起审批。

## 模拟器安装与启动

```powershell
& 'C:\Android\Sdk\emulator\emulator.exe' -list-avds
Start-Process 'C:\Android\Sdk\emulator\emulator.exe' -ArgumentList '-avd','dot_phone','-gpu','host'
& 'C:\Android\Sdk\platform-tools\adb.exe' wait-for-device
& 'C:\Android\Sdk\platform-tools\adb.exe' install -r '.\app\build\outputs\apk\debug\app-debug.apk'
& 'C:\Android\Sdk\platform-tools\adb.exe' shell am start -n 'com.dotagent.dot/.ui.MainActivity'
```

`dot_phone` 使用 Pixel 7、Android 35 Google APIs x86_64 镜像；AVD 配置开启 `hw.keyboard=yes`、`hw.audioInput=yes` 和 host GPU。系统语音识别是否可用取决于模拟器内是否安装识别服务，Google APIs 镜像不保证包含该服务。

## 协议

唯一事实来源为仓库根目录 `protocol/schema.md`。模型位于 `network/protocol/`，覆盖全部客户端与服务端消息。除最终回复外，界面实时展示 `agent_status` 的阶段提示（如“正在搜索网页”“正在点击”）；当前协议没有文本分片消息，不伪造流式字段。停止按钮发送协议定义的 `cancel {reason:"user_stop"}`。
