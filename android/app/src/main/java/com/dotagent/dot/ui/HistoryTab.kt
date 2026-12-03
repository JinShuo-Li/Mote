package com.dotagent.dot.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dotagent.dot.DotRuntime
import com.dotagent.dot.markdown.MarkdownPlainText
import com.dotagent.dot.state.ChatMessage

private data class ConversationSummary(
    val id: String,
    val title: String,
    val preview: String,
    val updatedAt: String,
    val count: Int,
    val remote: Boolean,
)

@Composable
internal fun HistoryTab(
    runtime: DotRuntime,
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
) {
    val messages by runtime.state.messages.collectAsState()
    val activeId by runtime.state.activeConversationId.collectAsState()
    val remote by runtime.state.remoteConversations.collectAsState()
    val loading by runtime.state.historyLoading.collectAsState()

    LaunchedEffect(Unit) { runtime.syncHistory() }

    val conversations = remember(messages, remote) {
        val local = messages.groupBy { it.conversationId }.map { (id, items) ->
            summaryOf(id, items, remote = false)
        }
        val localIds = local.map { it.id }.toSet()
        val fromServer = remote
            .filter { it.id !in localIds }
            .map {
                ConversationSummary(
                    id = it.id,
                    title = it.preview.takeIf { text -> text.isNotBlank() }?.take(40)
                        ?: "历史对话",
                    preview = it.preview,
                    updatedAt = it.lastAt,
                    count = it.messageCount,
                    remote = true,
                )
            }
        (local + fromServer).sortedByDescending { it.updatedAt }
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
                    if (loading) "正在同步…" else "本机与服务端 · ${conversations.size} 个对话",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                enabled = messages.isNotEmpty() || remote.isNotEmpty(),
                onClick = { runtime.clearHistory() },
            ) { Text("清空") }
        }
        if (conversations.isEmpty()) {
            EmptyState(
                title = "还没有历史记录",
                detail = "对话、主动简报和历史记录会自动保存在本机与服务端。",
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
                            if (conversation.preview.isNotBlank() &&
                                conversation.preview != conversation.title
                            ) {
                                Text(
                                    conversation.preview,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                )
                            }
                            Text(
                                buildString {
                                    append(conversation.updatedAt.take(16).replace('T', ' '))
                                    append(" · ")
                                    append(conversation.count)
                                    append(" 条")
                                    if (conversation.remote) append(" · 服务端")
                                },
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

private fun summaryOf(id: String, items: List<ChatMessage>, remote: Boolean): ConversationSummary {
    val sorted = items.sortedBy { it.timestamp }
    val firstUser = sorted.firstOrNull { it.fromUser }
        ?.let { MarkdownPlainText.toPlainText(it.text).replace('\n', ' ') }
    val fallbackDetail = sorted.firstOrNull { it.detail.isNotBlank() }?.detail
    val last = sorted.lastOrNull()
    return ConversationSummary(
        id = id,
        title = firstUser?.takeIf { it.isNotBlank() }?.take(40)
            ?: fallbackDetail?.take(40)
            ?: "Dot 对话",
        preview = last?.let { MarkdownPlainText.toPlainText(it.text) }?.take(80).orEmpty(),
        updatedAt = last?.timestamp.orEmpty(),
        count = sorted.size,
        remote = remote,
    )
}
