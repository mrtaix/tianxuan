package top.wkbin.tianxuan.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import top.wkbin.tianxuan.ui.components.RuntimeIcon
import top.wkbin.tianxuan.ui.components.RuntimeIconName

/**
 * Danh sách tính năng dự kiến bổ sung, kèm lối vào Cửa hàng plugin.
 *
 * Tính năng đã dùng được không đặt ở đây: công tắc tin nhắn hàng đợi nằm trong
 * "Thực thi và ngữ cảnh agent", sao lưu nằm trong "Container Linux và lưu trữ",
 * /btw dùng ngay ở thanh soạn tin.
 */
private data class UpcomingFeature(
    val icon: RuntimeIconName,
    val title: String,
    val description: String,
)

private val upcomingFeatures = listOf(
    UpcomingFeature(
        RuntimeIconName.Key,
        "Đăng nhập GitHub, ChatGPT, Antigravity, Claude, OpenCode",
        "Bổ sung luồng đăng nhập/ủy quyền cho các nhà cung cấp và công cụ AI phổ biến ngay trong ứng dụng.",
    ),
    UpcomingFeature(
        RuntimeIconName.Info,
        "Rà soát lại tính năng subagent",
        "Kiểm tra và sửa các lỗi còn lại ở cơ chế ủy quyền cho agent con.",
    ),
    UpcomingFeature(
        RuntimeIconName.Search,
        "Nâng cấp chất lượng truy xuất RAG",
        "Cải thiện độ chính xác truy xuất và khả năng bổ sung ngữ cảnh của kho tri thức.",
    ),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewFeaturesScreen(
    onBack: () -> Unit,
    onOpenPluginStore: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Tính năng mới") },
                navigationIcon = {
                    IconButton(onClick = onBack) { RuntimeIcon(RuntimeIconName.Back, Modifier.size(22.dp)) }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    "Đã dùng được",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            item {
                OutlinedButton(onClick = onOpenPluginStore, modifier = Modifier.fillMaxWidth()) {
                    RuntimeIcon(RuntimeIconName.Extension, Modifier.size(18.dp))
                    Text("  Mở cửa hàng plugin")
                }
            }
            item {
                Text(
                    "Sẽ bổ sung sau",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            items(upcomingFeatures) { feature ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RuntimeIcon(
                        feature.icon,
                        Modifier.size(20.dp).padding(top = 2.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(feature.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            feature.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
