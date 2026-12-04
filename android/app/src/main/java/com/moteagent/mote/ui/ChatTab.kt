package com.moteagent.mote.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.moteagent.mote.MoteRuntime
import com.moteagent.mote.R
import com.moteagent.mote.markdown.MarkdownTextView
import com.moteagent.mote.network.LinkState
import com.moteagent.mote.state.ApprovalPhase
import com.moteagent.mote.state.ApprovalPolicy
import com.moteagent.mote.state.ApprovalUiState
import com.moteagent.mote.state.ChatMessage
import com.moteagent.mote.voice.VoiceInputActivity
import kotlinx.coroutines.delay
import java.time.Instant

@Composable
internal fun ChatTab(runtime: MoteRuntime) {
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
                        title = "Chat with Mote",
                        detail = "Ask about the weather, save preferences, or let Mote read your screen.",
                    )
                }
            }
            items(visibleMessages.takeLast(100)) { message ->
                MessageBubble(message)
            }
            agentStatus.detail.takeIf { it.isNotBlank() && agentStatus.state != "idle" }?.let { detail ->
                item {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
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
                    localError = error.message ?: "Invalid message"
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
                        contentDescription = "Voice",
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
                                "Message Mote…",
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
                            contentDescription = "Stop",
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
                            contentDescription = "Send",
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
private fun ApprovalCard(
    current: ApprovalUiState,
    approvalNow: Instant,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
) {
    SectionCard(
        title = "High-Risk Approval",
        subtitle = current.phase.asLabel(),
        containerColor = MaterialTheme.colorScheme.errorContainer,
        borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.25f),
    ) {
        Text(current.request.title, fontWeight = FontWeight.SemiBold)
        Text(current.request.reason)
        if (!current.request.summary.isNullOrBlank()) Text(current.request.summary.orEmpty())
        Text(
            "Pending action: ${ApprovalPolicy.describeAction(current.request.action)}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "request_id: ${current.request.requestId}\nturn_id: ${current.request.turnId}",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
        Text("expires_at: ${current.request.expiresAt}", style = MaterialTheme.typography.bodySmall)
        if (current.phase == ApprovalPhase.ACTIVE) {
            val remaining = ApprovalPolicy.remainingSeconds(current.expiresAt, approvalNow)
            Text(
                "${remaining}s remaining · Auto-denies on expiry",
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.Medium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onApprove) { Text("Approve (Once)") }
                OutlinedButton(onClick = onDeny) { Text("Deny") }
            }
        } else if (current.message.isNotBlank()) {
            Text(current.message)
        }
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
                androidx.compose.foundation.BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                )
            },
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    if (fromUser) "You" else "Mote",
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
