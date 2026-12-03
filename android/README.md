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

发布构建启用 R8 与资源压缩，并从本机 `keystore.properties` 读取签名信息（参考 `keystore.properties.example`）。密钥库与口令均在 Git 之外：

```powershell
$env:JAVA_HOME = [Environment]::GetEnvironmentVariable('JAVA_HOME', 'User')
.\gradlew.bat testDebugUnitTest assembleRelease
```

未配置密钥库时仍能构建，但产物是未签名包，不能直接安装。已经签名的包换签名后必须卸载旧包再装。

## 默认后端地址（构建期）

发布包**不会内置认证令牌**。默认后端地址可在构建时注入，优先级为 Gradle 属性 → `local.properties` / `dot.properties` → 环境变量：

```powershell
.\gradlew.bat assembleRelease "-Pdot.defaultServerUrl=ws://<Tailscale-IP>:8787/ws"
# 或写入 android/local.properties：
# dot.defaultServerUrl=ws://<Tailscale-IP>:8787/ws
```

未注入时发布包默认为空，首次打开需手动填写；Debug 包未注入时回退到模拟器地址 `ws://10.0.2.2:8000/ws`。个人构建不应把地址提交进仓库。

## 地址与安全

- 模拟器用户指定预设：`ws://10.0.2.2:8000/ws`（仅 Debug 包显示）
- 后端默认端口预设：`ws://10.0.2.2:8787/ws`（仅 Debug 包显示）
- 树莓派：填写 `ws://<Tailscale-IP>:8787/ws`，生产环境建议使用 `wss://`；发布包可在构建时通过 `dot.defaultServerUrl` 预填
- 令牌使用独立输入框，通过 `Authorization: Bearer` 发送，不拼入 URL，也不写入日志。
- 为支持 Tailscale IP 与模拟器的 `ws://`，当前允许明文连接；请勿跨不可信网络使用明文模式。

设备 ID 与恢复序号只存储在应用私有 SharedPreferences 中；认证令牌与本地对话历史使用 Android Keystore 的 AES-256-GCM 加密。客户端处理持久消息后才回 `client_ack`，并按服务端会话及 `seq` 去重。未知 UI 动作一律忽略并回传 `unsupported`。

客户端在 `hello` 与每条 `user_message` 中携带当前 `conversation_id`；服务端回复和简报携带各自的 `conversation_id`，客户端据此归档。历史页通过鉴权 HTTP `GET /history/conversations` 与 `GET /history` 回填，`DELETE /history` 同时清空本机与服务端。

`AccessibilityService` 属于系统“特殊访问”能力，不是普通运行时权限。APK 的 `uses-permission` 只有网络、前台服务、通知、悬浮窗和“忽略电池优化”；无障碍服务需要用户在主界面跳转系统设置后手动开启。屏幕感知与手机操作各有独立开关，默认关闭；关闭后不采集、不执行。

### 审批在哪里显示

服务端默认**不要求**高危审批（`DOT_ACTION_APPROVAL_ENABLED=false`）；打开该开关后，审批会同时出现在三个位置：

- **全屏审批卡**：覆盖当前应用，带倒计时、批准、拒绝；
- **悬浮球面板**：审批待处理时 Dot 变红并脉冲，点开后面板顶部显示同一张审批卡；
- **高优先级通知**：带“打开审批”按钮，作为通知权限可用时的兜底。

开启“允许操作手机”前必须先授予悬浮窗权限，App 会主动拦截并跳转授权页；同时会启动常驻服务。这样审批卡不会因为服务未运行或悬浮窗权限缺失而无处显示。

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

## 真机安装

发布包路径为 `app/build/outputs/apk/release/app-release.apk`，包名 `com.dotagent.dot`，最低 Android 8.0（API 26）。

- **USB**：手机开启开发者选项与 USB 调试，连接电脑后执行：

  ```powershell
  & 'C:\Android\Sdk\platform-tools\adb.exe' install -r '.\app\build\outputs\apk\release\app-release.apk'
  & 'C:\Android\Sdk\platform-tools\adb.exe' shell am start -n 'com.dotagent.dot/.ui.MainActivity'
  ```

  如果手机上装过 Debug 包，需先 `adb uninstall com.dotagent.dot`，否则会因签名不同安装失败。
- **无线/文件传输**：把 APK 复制到手机可访问的位置（聊天软件、网盘、Tailscale 传输均可），用文件管理器或浏览器打开安装；首次需允许“安装未知应用”。

首次打开后按设置页顺序操作：

1. 确认“WebSocket 地址”为 `ws://<Tailscale-IP>:8787/ws`（发布包可在构建时预填）。
2. 在 Pi 的 `~/dot-agent/backend/.env` 中读取 `DOT_AUTH_TOKEN`，填入“设备令牌”；令牌以 Keystore 加密保存，不会写入日志。
3. 授予悬浮窗和通知权限；Android 13 及以上会弹出通知权限请求。
4. 在“后台保活”中申请忽略电池优化；国产 ROM 还需在系统设置中允许自启动和后台运行。
5. 启动常驻服务；需要读屏/操作手机时，再到系统“无障碍”中开启 Dot，并回到 App 打开对应开关。

## 模拟器安装与启动

```powershell
& 'C:\Android\Sdk\emulator\emulator.exe' -list-avds
Start-Process 'C:\Android\Sdk\emulator\emulator.exe' -ArgumentList '-avd','dot_phone','-gpu','host'
& 'C:\Android\Sdk\platform-tools\adb.exe' wait-for-device
& 'C:\Android\Sdk\platform-tools\adb.exe' install -r '.\app\build\outputs\apk\debug\app-debug.apk'
& 'C:\Android\Sdk\platform-tools\adb.exe' shell am start -n 'com.dotagent.dot/.ui.MainActivity'
```

`dot_phone` 使用 Pixel 7、Android 35 Google APIs x86_64 镜像；AVD 配置开启 `hw.keyboard=yes`、`hw.audioInput=yes` 和 host GPU。系统语音识别是否可用取决于模拟器内是否安装识别服务，Google APIs 镜像不保证包含该服务。

Debug 包内置审批测试广播，可在不连后端的情况下检查三种审批界面：

```powershell
& adb shell appops set com.dotagent.dot SYSTEM_ALERT_WINDOW allow
& adb shell am broadcast -p com.dotagent.dot -a com.dotagent.dot.DEBUG_CONNECT
& adb shell am broadcast -p com.dotagent.dot -a com.dotagent.dot.DEBUG_APPROVAL
# 只看悬浮球面板（跳过全屏卡）：
& adb shell am broadcast -p com.dotagent.dot -a com.dotagent.dot.DEBUG_APPROVAL --ez panel_only true
```

该广播只存在于 Debug 源集，发布包不包含。

## 协议

唯一事实来源为仓库根目录 `protocol/schema.md`。模型位于 `network/protocol/`，覆盖全部客户端与服务端消息。除最终回复外，界面实时展示 `agent_status` 的阶段提示（如“正在搜索网页”“正在点击”）；当前协议没有文本分片消息，不伪造流式字段。停止按钮发送协议定义的 `cancel {reason:"user_stop"}`。
