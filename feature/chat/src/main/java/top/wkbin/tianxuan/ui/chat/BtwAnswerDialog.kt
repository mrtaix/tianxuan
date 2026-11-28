package top.wkbin.tianxuan.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import top.wkbin.tianxuan.ui.components.RuntimeAlertDialog
import top.wkbin.tianxuan.ui.components.RuntimeIcon
import top.wkbin.tianxuan.ui.components.RuntimeIconName

/**
 * Hộp thoại chat riêng cho "/btw".
 *
 * - Dùng đúng model mà phiên chat đang chạy (ChatViewModel truyền xuống).
 * - Có ô nhập và nút gửi để hỏi tiếp ngay trong hộp thoại; các lượt hỏi–đáp được giữ
 *   trong cuộc trò chuyện phụ, KHÔNG ghi vào lịch sử hội thoại chính.
 */
@Composable
fun BtwAnswerDialog(
    thread: List<Pair<String, String>>,
    isLoading: Boolean,
    onSend: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(thread.size) {
        if (thread.isNotEmpty()) listState.animateScrollToItem((thread.size - 1).coerceAtLeast(0))
    }

    RuntimeAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RuntimeIcon(
                    RuntimeIconName.Info,
                    Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text("Câu hỏi phụ /btw", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(thread) { index, pair ->
                        val (question, answer) = pair
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "Bạn: $question",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                when {
                                    answer.isNotBlank() -> answer
                                    isLoading && index == thread.lastIndex -> "Đang trả lời…"
                                    else -> ""
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text("Hỏi tiếp trong mạch /btw…") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                if (draft.isNotBlank() && !isLoading) {
                                    onSend(draft)
                                    draft = ""
                                }
                            },
                            enabled = draft.isNotBlank() && !isLoading,
                        ) {
                            RuntimeIcon(RuntimeIconName.ArrowUp, Modifier.size(20.dp))
                        }
                    },
                )
                Text(
                    "Không ghi vào lịch sử hội thoại và không làm gián đoạn agent đang chạy.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Đóng") }
        },
    )
}
