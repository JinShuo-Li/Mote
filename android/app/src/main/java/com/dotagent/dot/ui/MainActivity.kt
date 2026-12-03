package com.dotagent.dot.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.dotagent.dot.DotRuntime
import com.dotagent.dot.R
import com.dotagent.dot.accessibility.DotAccessibilityService
import com.dotagent.dot.data.ServerPresets
import com.dotagent.dot.dotRuntime
import com.dotagent.dot.markdown.MarkdownPlainText
import com.dotagent.dot.markdown.MarkdownTextView
import com.dotagent.dot.network.LinkState
import com.dotagent.dot.service.DotForegroundService
import com.dotagent.dot.service.DotNotificationManager
import com.dotagent.dot.state.ApprovalPhase
import com.dotagent.dot.state.ApprovalPolicy
import com.dotagent.dot.state.ApprovalUiState
import com.dotagent.dot.state.ChatMessage
import com.dotagent.dot.ui.theme.DotTheme
import com.dotagent.dot.voice.VoiceInputActivity
import kotlinx.coroutines.delay
import java.time.Instant

class MainActivity : ComponentActivity() {
    private val permissionsVersion = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            DotTheme { MainScreen(permissionsVersion.intValue) }
        }
    }

    override fun onResume() {
        super.onResume()
        permissionsVersion.intValue++
        dotRuntime.state.markPushRead()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dotRuntime.state.markPushRead()
    }
}

@Composable
private fun MainScreen(permissionVersion: Int) {
    val context = LocalContext.current
    val runtime = context.dotRuntime
    val connection by runtime.client.status.collectAsState()
    val agentStatus by runtime.state.agentStatus.collectAsState()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showHistory by rememberSaveable { mutableStateOf(false) }
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            AppHeader(
                link = connection.state,
                agent = agentStatus.state,
                showChatActions = !showHistory && tab == 0,
                onNewChat = {
                    runtime.state.startNewChat()
                    showHistory = false
                    tab = 0
                },
                onHistory = { showHistory = true },
            )
        },
        bottomBar = {
            if (!showHistory && !imeVisible) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    NavigationBarItem(
                        selected = tab == 0,
                        onClick = { tab = 0 },
                        icon = { Icon(Icons.Filled.Home, contentDescription = null) },
                        label = { Text("对话") },
                        colors = navigationColors(),
                    )
                    NavigationBarItem(
                        selected = tab == 1,
                        onClick = { tab = 1 },
                        icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                        label = { Text("设置") },
                        colors = navigationColors(),
                    )
                }
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when {
                showHistory -> HistoryTab(
                    runtime = runtime,
                    onBack = { showHistory = false },
                    onOpenConversation = { conversationId ->
                        runtime.state.selectConversation(conversationId)
                        showHistory = false
                        tab = 0
                    },
                )
                tab == 0 -> ChatTab(runtime)
                else -> SettingsTab(runtime, permissionVersion)
            }
        }
    }
}

@Composable
private fun AppHeader(
    link: LinkState,
    agent: String,
    showChatActions: Boolean,
    onNewChat: () -> Unit,
    onHistory: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "Dot",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                "你的随身 AI 助手",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        StatusPill(link, agent)
        if (showChatActions) {
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "更多")
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    shape = RoundedCornerShape(22.dp),
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 4.dp,
                    shadowElevation = 14.dp,
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                    ),
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                "开启新聊天",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.Add,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        modifier = Modifier.padding(horizontal = 6.dp),
                        onClick = {
                            menuOpen = false
                            onNewChat()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                "历史记录",
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.DateRange,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        },
                        modifier = Modifier.padding(horizontal = 6.dp),
                        onClick = {
                            menuOpen = false
                            onHistory()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatTab(runtime: DotRuntime) {
    val messages by runtime.state.messages.collectAsState()
    val activeConversationId by runtime.state.activeConversationId.collectAsState()
    val visibleMessages = remember(messages, activeConversationId) {
        messages.filter { it.conversationId == activeConversationId }
    }
    val connection by runtime.client.status.collectAsState()
    val agentStatus by runtime.state.agentStatus.collectAsState()
    val approval by runtime.state.approval.collectAsState()
    var draft by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf("") }
    var approvalNow by remember { mutableStateOf(Instant.now()) }
    val listState = rememberLazyListState()
    val connected = connection.state == LinkState.READY || connection.state == LinkState.CONNECTED

    LaunchedEffect(visibleMessages.size) {
        if (visibleMessages.isNotEmpty()) {
            listState.animateScrollToItem(visibleMessages.size - 1)
        }
    }
    LaunchedEffect(approval?.request?.requestId, approval?.request?.turnId, approval?.phase) {
        val active = approval ?: return@LaunchedEffect
        if (active.phase != ApprovalPhase.ACTIVE) return@LaunchedEffect
        while (true) {
            approvalNow = Instant.now()
            if (!approvalNow.isBefore(active.expiresAt)) {
                runtime.expireApproval(active.request.requestId, active.request.turnId)
                break
            }
            delay(200)
        }
    }

    val density = LocalDensity.current
    val imeBottom = WindowInsets.ime.getBottom(density)
    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            state = listState,
            contentPadding = PaddingValues(
                start = 18.dp,
                end = 18.dp,
                top = 12.dp,
                bottom = 96.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            approval?.let { current ->
                item {
                    ApprovalCard(
                        current = current,
                        approvalNow = approvalNow,
                        onApprove = { runtime.respondToApproval(approved = true) },
                        onDeny = { runtime.respondToApproval(approved = false) },
                    )
                }
            }
            if (visibleMessages.isEmpty()) {
                item {
                    EmptyState(
                        title = "开始和 Dot 对话",
                        detail = "可以问天气、让它记住偏好，或让它操作当前屏幕。",
                    )
                }
            }
            items(visibleMessages.takeLast(100)) { message ->
                MessageBubble(message)
            }
            if (localError.isNotBlank()) {
                item { Text(localError, color = MaterialTheme.colorScheme.error) }
            }
        }
        Composer(
            modifier = Modifier.offset(
                y = -with(density) { imeBottom.toDp() },
            ),
            draft = draft,
            onDraftChange = { draft = it },
            connected = connected,
            agentState = agentStatus.state,
            onSend = {
                try {
                    if (runtime.sendMessage(draft)) draft = ""
                } catch (error: IllegalArgumentException) {
                    localError = error.message ?: "消息无效"
                }
            },
            onStop = { runtime.cancelActiveTask() },
        )
    }
}

@Composable
private fun Composer(
    modifier: Modifier = Modifier,
    draft: String,
    onDraftChange: (String) -> Unit,
    connected: Boolean,
    agentState: String,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        shadowElevation = 6.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(
                    onClick = {
                        context.startActivity(Intent(context, VoiceInputActivity::class.java))
                    },
                    modifier = Modifier
                        .size(46.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_mic),
                        contentDescription = "语音",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 46.dp, max = 120.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            RoundedCornerShape(23.dp),
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    decorationBox = { inner ->
                        if (draft.isEmpty()) {
                            Text(
                                "发消息…",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        inner()
                    },
                )
                if (agentState != "idle") {
                    IconButton(
                        onClick = onStop,
                        modifier = Modifier
                            .size(46.dp)
                            .background(MaterialTheme.colorScheme.error, CircleShape),
                    ) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "停止",
                            tint = MaterialTheme.colorScheme.onError,
                        )
                    }
                } else {
                    IconButton(
                        onClick = onSend,
                        enabled = connected,
                        modifier = Modifier
                            .size(46.dp)
                            .background(
                                if (connected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                CircleShape,
                            ),
                    ) {
                        Icon(
                            Icons.Filled.Send,
                            contentDescription = "发送",
                            tint = if (connected) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryTab(
    runtime: DotRuntime,
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
) {
    val messages by runtime.state.messages.collectAsState()
    val activeId by runtime.state.activeConversationId.collectAsState()
    val conversations = remember(messages) {
        messages.groupBy { it.conversationId }.map { (id, items) ->
            val sorted = items.sortedBy { it.timestamp }
            val firstUser = sorted.firstOrNull { it.fromUser }
                ?.let { MarkdownPlainText.toPlainText(it.text).replace('\n', ' ') }
            val fallbackDetail = sorted.firstOrNull { it.detail.isNotBlank() }?.detail
            val last = sorted.lastOrNull()
            ConversationSummary(
                id = id,
                title = firstUser?.takeIf { it.isNotBlank() }?.take(40)
                    ?: fallbackDetail?.take(40)
                    ?: "Dot 对话",
                preview = last?.let { MarkdownPlainText.toPlainText(it.text) }?.take(80).orEmpty(),
                updatedAt = last?.timestamp.orEmpty(),
                count = sorted.size,
            )
        }.sortedByDescending { it.updatedAt }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "历史记录",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "保存在本机 · ${conversations.size} 个对话",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                enabled = messages.isNotEmpty(),
                onClick = { runtime.state.clearHistory() },
            ) { Text("清空") }
        }
        if (conversations.isEmpty()) {
            EmptyState(
                title = "还没有历史记录",
                detail = "对话和主动简报会自动保存在这里。",
                modifier = Modifier.padding(18.dp),
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(conversations, key = { it.id }) { conversation ->
                    Surface(
                        onClick = { onOpenConversation(conversation.id) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    conversation.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                )
                                if (conversation.id == activeId) {
                                    Text(
                                        "当前",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            if (conversation.preview.isNotBlank()) {
                                Text(
                                    conversation.preview,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                )
                            }
                            Text(
                                "${conversation.updatedAt.take(16).replace('T', ' ')} · ${conversation.count} 条",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class ConversationSummary(
    val id: String,
    val title: String,
    val preview: String,
    val updatedAt: String,
    val count: Int,
)

@Composable
private fun SettingsTab(runtime: DotRuntime, permissionVersion: Int) {
    val context = LocalContext.current
    val config by runtime.settings.config.collectAsState()
    val connection by runtime.client.status.collectAsState()
    val agentStatus by runtime.state.agentStatus.collectAsState()
    val logs by runtime.state.logs.collectAsState()
    var serverUrl by remember { mutableStateOf(config.serverUrl) }
    var authToken by remember { mutableStateOf(config.authToken) }
    var localError by remember { mutableStateOf("") }
    var screenContext by remember { mutableStateOf(runtime.settings.screenContextEnabled) }
    var uiControl by remember { mutableStateOf(runtime.settings.uiControlEnabled) }
    val accessibilityActive = DotAccessibilityService.instance != null
    val connected = connection.state == LinkState.READY || connection.state == LinkState.CONNECTED

    val overlayGranted = remember(permissionVersion) { Settings.canDrawOverlays(context) }
    val notificationsGranted = remember(permissionVersion) {
        if (Build.VERSION.SDK_INT < 33) {
            DotNotificationManager(context).canNotify()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED && DotNotificationManager(context).canNotify()
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(config) {
        serverUrl = config.serverUrl
        authToken = config.authToken
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            "设置",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )

        SectionCard(title = "权限与常驻服务") {
            InfoRow("悬浮窗", if (overlayGranted) "已授权" else "未授权", overlayGranted)
            InfoRow("通知", if (notificationsGranted) "已授权" else "未授权", notificationsGranted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    if (!overlayGranted) {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    } else {
                        DotForegroundService.start(context, DotForegroundService.ACTION_SHOW_OVERLAY)
                    }
                }) { Text(if (overlayGranted) "显示悬浮球" else "开启悬浮窗") }
                OutlinedButton(onClick = {
                    if (Build.VERSION.SDK_INT >= 33) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            },
                        )
                    }
                }) { Text("通知权限") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { DotForegroundService.start(context) }) { Text("启动服务") }
                OutlinedButton(onClick = {
                    DotForegroundService.start(context, DotForegroundService.ACTION_STOP)
                }) { Text("停止") }
            }
            Text(
                "无障碍服务仅在手动开启后工作；不申请存储、通讯录、短信、相机、定位或录音权限。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "屏幕感知与手机操作") {
            InfoRow("无障碍服务", if (accessibilityActive) "已连接" else "未连接", accessibilityActive)
            SettingRow(
                title = "读取屏幕内容",
                subtitle = "只上报控件文本和位置，密码框与敏感应用自动脱敏。",
                checked = screenContext,
                enabled = accessibilityActive,
                onCheckedChange = { enabled ->
                    screenContext = enabled
                    runtime.settings.screenContextEnabled = enabled
                    if (enabled) {
                        DotAccessibilityService.instance?.refreshScreen()
                    } else {
                        DotAccessibilityService.instance?.clearScreen()
                        if (uiControl) {
                            uiControl = false
                            runtime.settings.uiControlEnabled = false
                        }
                    }
                    runtime.connect()
                },
            )
            SettingRow(
                title = "允许操作手机",
                subtitle = "点击、滑动、输入仍需服务端安全开关和高危审批。",
                checked = uiControl,
                enabled = accessibilityActive && screenContext,
                onCheckedChange = { enabled ->
                    uiControl = enabled
                    runtime.settings.uiControlEnabled = enabled
                    runtime.connect()
                },
            )
            OutlinedButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }) { Text("打开无障碍设置") }
        }

        SectionCard(title = "后端连接") {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("WebSocket 地址") },
                shape = RoundedCornerShape(16.dp),
                singleLine = true,
            )
            OutlinedTextField(
                value = authToken,
                onValueChange = { authToken = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("DOT_AUTH_TOKEN（可选）") },
                visualTransformation = PasswordVisualTransformation(),
                shape = RoundedCornerShape(16.dp),
                singleLine = true,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { serverUrl = ServerPresets.EMULATOR_USER }) {
                    Text("模拟器 :8000")
                }
                FilledTonalButton(onClick = { serverUrl = ServerPresets.EMULATOR_BACKEND_DEFAULT }) {
                    Text("默认 :8787")
                }
            }
            if (localError.isNotBlank()) {
                Text(localError, color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    try {
                        runtime.saveConfig(serverUrl, authToken)
                        runtime.connect()
                        localError = ""
                    } catch (error: IllegalArgumentException) {
                        localError = error.message ?: "配置无效"
                    }
                }) { Text("保存并连接") }
                OutlinedButton(onClick = { runtime.disconnect() }) { Text("断开") }
            }
            InfoRow("连接状态", connection.state.asChinese(), connected)
            Text(
                connection.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "调试日志", subtitle = "自动脱敏") {
            SelectionContainer {
                Text(
                    text = logs.takeLast(30).joinToString("\n") { "${it.timestamp}  ${it.message}" }
                        .ifBlank { "暂无日志" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun ApprovalCard(
    current: ApprovalUiState,
    approvalNow: Instant,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
) {
    SectionCard(
        title = "高危操作审批",
        subtitle = current.phase.asChinese(),
        containerColor = MaterialTheme.colorScheme.errorContainer,
        borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.25f),
    ) {
        Text(current.request.title, fontWeight = FontWeight.SemiBold)
        Text(current.request.reason)
        if (!current.request.summary.isNullOrBlank()) Text(current.request.summary.orEmpty())
        Text(
            "待执行动作：${ApprovalPolicy.describeAction(current.request.action)}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "request_id：${current.request.requestId}\nturn_id：${current.request.turnId}",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
        Text("expires_at：${current.request.expiresAt}", style = MaterialTheme.typography.bodySmall)
        if (current.phase == ApprovalPhase.ACTIVE) {
            val remaining = ApprovalPolicy.remainingSeconds(current.expiresAt, approvalNow)
            Text(
                "剩余 ${remaining}s · 到期自动拒绝",
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.Medium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onApprove) { Text("批准（仅本次）") }
                OutlinedButton(onClick = onDeny) { Text("拒绝") }
            }
        } else if (current.message.isNotBlank()) {
            Text(current.message)
        }
    }
}

@Composable
private fun EmptyState(title: String, detail: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            detail,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionCard(
    title: String,
    subtitle: String? = null,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    borderColor: Color = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            content()
        }
    }
}

@Composable
private fun StatusPill(link: LinkState, agent: String) {
    val busy = agent == "thinking" || agent == "acting" || agent == "waiting_approval"
    val text = when {
        busy -> "执行中"
        link == LinkState.READY -> "已连接"
        link == LinkState.CONNECTED -> "握手中"
        link == LinkState.CONNECTING -> "连接中"
        link == LinkState.RECONNECTING -> "等待重连"
        link == LinkState.ERROR -> "连接错误"
        else -> "未连接"
    }
    val container = when {
        busy -> MaterialTheme.colorScheme.secondaryContainer
        link == LinkState.READY -> MaterialTheme.colorScheme.primaryContainer
        link == LinkState.ERROR -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val content = when {
        busy -> MaterialTheme.colorScheme.onSecondaryContainer
        link == LinkState.READY -> MaterialTheme.colorScheme.onPrimaryContainer
        link == LinkState.ERROR -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = CircleShape, color = container) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(content, CircleShape),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(text, style = MaterialTheme.typography.labelMedium, color = content)
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val fromUser = message.fromUser
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (fromUser) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.92f),
            shape = RoundedCornerShape(
                topStart = 20.dp,
                topEnd = 20.dp,
                bottomStart = if (fromUser) 20.dp else 6.dp,
                bottomEnd = if (fromUser) 6.dp else 20.dp,
            ),
            color = if (fromUser) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
            border = if (fromUser) {
                null
            } else {
                BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
            },
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    if (fromUser) "你" else "Dot",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (fromUser) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
                if (fromUser) {
                    Text(message.text, style = MaterialTheme.typography.bodyLarge)
                } else {
                    MarkdownMessage(message.text)
                }
                if (message.detail.isNotBlank()) {
                    Text(
                        message.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownMessage(text: String) {
    AndroidView(
        modifier = Modifier.fillMaxWidth(),
        factory = { context -> MarkdownTextView(context) },
        update = { view -> view.setMarkdown(text) },
    )
}

@Composable
private fun navigationColors() = NavigationBarItemDefaults.colors(
    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
    selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

private fun LinkState.asChinese(): String = when (this) {
    LinkState.DISCONNECTED -> "未连接"
    LinkState.CONNECTING -> "连接中"
    LinkState.CONNECTED -> "握手中"
    LinkState.READY -> "已连接"
    LinkState.RECONNECTING -> "等待重连"
    LinkState.ERROR -> "连接错误"
}

private fun ApprovalPhase.asChinese(): String = when (this) {
    ApprovalPhase.ACTIVE -> "等待确认"
    ApprovalPhase.APPROVED -> "已批准"
    ApprovalPhase.DENIED -> "已拒绝"
    ApprovalPhase.EXPIRED -> "已过期"
}
