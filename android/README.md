# Dot Android（第一版）

纯净 Kotlin / Jetpack Compose 客户端，Min SDK 26、Target SDK 35。第一版不包含无障碍服务，不读取屏幕，不申请存储、通讯录、短信、相机、定位或录音权限；收到任何 `action` 都回传 `unsupported`。

## 零 IDE 构建

先安装 JDK 17 与 Android SDK（默认路径 `C:\Android\Sdk`），然后在本目录执行：

```powershell
$env:JAVA_HOME = [Environment]::GetEnvironmentVariable('JAVA_HOME', 'User')
$env:ANDROID_HOME = 'C:\Android\Sdk'
.\gradlew.bat assembleDebug
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`（被 Git 忽略）。`local.properties`、SDK、AVD、APK 均不提交；Gradle Wrapper 是工程可复现构建所需的唯一二进制工具文件。

## 地址与安全

- 模拟器用户指定预设：`ws://10.0.2.2:8000/ws`
- 当前后端默认端口预设：`ws://10.0.2.2:8787/ws`
- 树莓派：填写 `ws://<Tailscale-IP>:8787/ws`，生产环境建议使用 `wss://`
- 令牌使用独立输入框，通过 `Authorization: Bearer` 发送，不拼入 URL，也不写入日志。
- 为支持 Tailscale IP 与模拟器的 `ws://`，当前允许明文连接；请勿跨不可信网络使用明文模式。

设备 ID 与恢复序号只存储在应用私有 SharedPreferences 中。客户端处理持久消息后才回 `client_ack`，并按服务端会话及 `seq` 去重。未知 UI 动作一律忽略并回传 `unsupported`。

## 已实现功能

- `DotForegroundService`：维持长连接，接收主动简报并发送可展开的高优先级通知。
- `DotOverlayManager`：可拖动、松手贴边的状态悬浮球，以及不切换当前应用的半屏文本/语音面板。
- `ApprovalOverlay`：全屏顶层审批卡，展示动作、风险、`turn_id`、`expires_at` 和倒计时；无悬浮窗权限时在主界面审批。
- 主界面：连接配置、连接状态、权限检测与授权跳转、最近对话、完整主动简报及脱敏日志。
- 语音：通过系统 `RecognizerIntent` 一键转写并发送；未识别到服务时回退文本输入，不申请 `RECORD_AUDIO`。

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

唯一事实来源为仓库根目录 `protocol/schema.md`。模型位于 `network/protocol/`，覆盖全部客户端与服务端消息。除最终回复外，界面实时展示 `agent_status`；当前协议没有文本分片消息，不伪造流式字段。停止按钮发送协议定义的 `cancel {reason:"user_stop"}`。
