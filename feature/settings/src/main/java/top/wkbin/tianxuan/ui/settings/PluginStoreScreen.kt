package top.wkbin.tianxuan.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.compose.koinInject
import top.wkbin.tianxuan.core.plugin.InstalledRemotePlugin
import top.wkbin.tianxuan.ui.components.RuntimeIcon
import top.wkbin.tianxuan.ui.components.RuntimeIconName

/** Tiêu chí sắp xếp của cửa hàng plugin. */
private enum class StoreSort(val label: String) {
    POPULAR("Phổ biến"),
    STARS("Nhiều sao"),
    RECENT("Mới cập nhật"),
    NAME("Tên A–Z"),
}

/** Trạng thái tải dữ liệu của cửa hàng. */
private sealed interface StoreState {
    data object Loading : StoreState
    data class Ready(val plugins: List<InstalledRemotePlugin>) : StoreState
    data class Error(val message: String) : StoreState
}

/**
 * Cửa hàng plugin: tìm kiếm, lọc theo nguồn, sắp xếp theo phổ biến / nhiều sao / mới cập nhật,
 * bật tắt tại chỗ. Dữ liệu lấy từ danh mục plugin trong cài đặt (nguồn: GitHub/GitLab).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginStoreScreen(
    onBack: () -> Unit,
    controller: RemotePluginController? = null,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val service: top.wkbin.tianxuan.core.plugin.RemotePluginService = koinInject()
    val store: top.wkbin.tianxuan.core.plugin.RemotePluginStore = koinInject()
    val activeController = controller ?: remember { RemotePluginController(service, store, scope) }
    val installed by activeController.plugins.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(StoreSort.POPULAR) }
    var onlyInstalled by remember { mutableStateOf(false) }

    val visible = remember(installed, query, sort, onlyInstalled) {
        installed
            .filter { !onlyInstalled || it.isEnabled }
            .filter { plugin ->
                query.isBlank() ||
                    plugin.manifest.name.contains(query, ignoreCase = true) ||
                    plugin.manifest.description.contains(query, ignoreCase = true) ||
                    plugin.manifest.author.contains(query, ignoreCase = true)
            }
            .sortedWith(
                when (sort) {
                    StoreSort.POPULAR -> compareByDescending<InstalledRemotePlugin> { it.manifest.permissions.size }
                        .thenByDescending { it.manifest.version }
                    StoreSort.STARS -> compareByDescending { it.manifest.stars }
                        .thenBy { it.manifest.name }
                    StoreSort.RECENT -> compareByDescending { it.installedAt }
                    StoreSort.NAME -> compareBy { it.manifest.name.lowercase() }
                },
            )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Cửa hàng plugin") },
                navigationIcon = {
                    IconButton(onClick = onBack) { RuntimeIcon(RuntimeIconName.Back, Modifier.size(22.dp)) }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Tìm theo tên, mô tả hoặc tác giả…") },
                leadingIcon = { RuntimeIcon(RuntimeIconName.Search, Modifier.size(20.dp)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StoreSort.entries.forEach { option ->
                    FilterChip(
                        selected = sort == option,
                        onClick = { sort = option },
                        label = { Text(option.label, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Switch(checked = onlyInstalled, onCheckedChange = { onlyInstalled = it })
                Text("Chỉ hiện plugin đang bật", style = MaterialTheme.typography.bodySmall)
            }
            if (visible.isEmpty()) {
                Text(
                    if (installed.isEmpty()) {
                        "Chưa có plugin nào. Vào Cài đặt → Tính năng mới để cài từ GitHub hoặc GitLab."
                    } else {
                        "Không có plugin khớp với tìm kiếm."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(visible, key = { it.manifest.id }) { plugin ->
                        PluginStoreCard(plugin, onToggle = { on -> scope.launch { activeController.toggle(plugin.manifest.id, on) } })
                    }
                }
            }
        }
    }
}

@Composable
private fun PluginStoreCard(plugin: InstalledRemotePlugin, onToggle: (Boolean) -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RuntimeIcon(RuntimeIconName.Extension, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text(plugin.manifest.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        "${plugin.host} · v${plugin.manifest.version}" +
                            if (plugin.manifest.author.isNotBlank()) " · ${plugin.manifest.author}" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = plugin.isEnabled, onCheckedChange = onToggle)
            }
            if (plugin.manifest.description.isNotBlank()) {
                Text(
                    plugin.manifest.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RuntimeIcon(RuntimeIconName.Star, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.tertiary)
                Text(
                    if (plugin.manifest.stars > 0) "${plugin.manifest.stars} sao" else "Chưa có đánh giá",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (plugin.manifest.permissions.isNotEmpty()) {
                    Text(
                        "· ${plugin.manifest.permissions.size} quyền",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
