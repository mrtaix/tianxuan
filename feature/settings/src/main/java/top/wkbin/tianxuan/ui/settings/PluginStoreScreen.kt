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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import top.wkbin.tianxuan.core.plugin.PluginStoreService
import top.wkbin.tianxuan.core.plugin.StoreEntry
import top.wkbin.tianxuan.core.plugin.StoreSortOrder
import top.wkbin.tianxuan.core.plugin.StoreSource
import top.wkbin.tianxuan.ui.components.RuntimeIcon
import top.wkbin.tianxuan.ui.components.RuntimeIconName

private data class StoreUiState(
    val entries: List<StoreEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val cursor: String? = null,
)

/**
 * Cửa hàng plugin đa nguồn: GitHub, MCP Registry chính thức và npm.
 * Có tìm kiếm, sắp xếp theo phổ biến / nhiều sao / mới cập nhật / tên, phân trang và cài đặt.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginStoreScreen(onBack: () -> Unit) {
    val service: PluginStoreService = koinInject()
    val remoteService: top.wkbin.tianxuan.core.plugin.RemotePluginService = koinInject()
    val remoteStore: top.wkbin.tianxuan.core.plugin.RemotePluginStore = koinInject()
    val scope = rememberCoroutineScope()
    val controller = remember { RemotePluginController(remoteService, remoteStore, scope) }
    val installed by controller.plugins.collectAsStateWithLifecycle()

    var source by remember { mutableStateOf(StoreSource.GITHUB) }
    var sort by remember { mutableStateOf(StoreSortOrder.STARS) }
    var query by remember { mutableStateOf("") }
    var state by remember { mutableStateOf(StoreUiState()) }
    var status by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(source, sort) {
        state = state.copy(loading = true, error = null)
        val page = service.browse(source, query, sort, null)
        state = if (page.error != null) {
            state.copy(loading = false, error = page.error)
        } else {
            state.copy(entries = page.entries, cursor = page.nextCursor, loading = false)
        }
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
            TabRow(selectedTabIndex = source.ordinal) {
                StoreSource.entries.forEach { option ->
                    Tab(
                        selected = source == option,
                        onClick = { source = option },
                        text = { Text(option.label, style = MaterialTheme.typography.labelMedium) },
                    )
                }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Tìm theo tên hoặc mô tả…") },
                leadingIcon = { RuntimeIcon(RuntimeIconName.Search, Modifier.size(20.dp)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StoreSortOrder.entries.forEach { option ->
                    val label = when (option) {
                        StoreSortOrder.POPULAR -> "Phổ biến"
                        StoreSortOrder.STARS -> "Nhiều sao"
                        StoreSortOrder.RECENT -> "Mới cập nhật"
                        StoreSortOrder.NAME -> "A–Z"
                    }
                    FilterChip(
                        selected = sort == option,
                        onClick = { sort = option },
                        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
            status?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            when {
                state.loading && state.entries.isEmpty() -> Row(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    horizontalArrangement = Arrangement.Center,
                ) { CircularProgressIndicator(Modifier.size(28.dp)) }
                state.error != null -> Text(
                    state.error ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp),
                )
                state.entries.isEmpty() -> Text(
                    "Không có kết quả. Thử từ khoá khác hoặc đổi nguồn.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(state.entries, key = { it.id }) { entry ->
                        StoreEntryCard(
                            entry = entry,
                            installed = installed.any { it.sourceUrl == entry.installUrl },
                            onInstall = {
                                scope.launch {
                                    status = "Đang cài ${entry.name}…"
                                    status = controller.install(entry.installUrl)
                                }
                            },
                        )
                    }
                    if (state.cursor != null) {
                        item {
                            Button(
                                onClick = {
                                    scope.launch {
                                        val page = service.browse(source, query, sort, state.cursor)
                                        if (page.error == null) {
                                            state = state.copy(
                                                entries = state.entries + page.entries,
                                                cursor = page.nextCursor,
                                            )
                                        } else {
                                            status = page.error
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Tải thêm") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StoreEntryCard(entry: StoreEntry, installed: Boolean, onInstall: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RuntimeIcon(RuntimeIconName.Extension, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text(entry.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        buildString {
                            append(entry.source.label)
                            if (entry.author.isNotBlank()) append(" · ${entry.author}")
                            if (entry.version.isNotBlank()) append(" · v${entry.version}")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(onClick = onInstall, enabled = !installed) {
                    Text(if (installed) "Đã cài" else "Cài")
                }
            }
            if (entry.description.isNotBlank()) {
                Text(
                    entry.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (entry.stars > 0) {
                    RuntimeIcon(RuntimeIconName.Star, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.tertiary)
                    Text("${entry.stars}", style = MaterialTheme.typography.labelSmall)
                }
                entry.npmPackage?.let {
                    Text("npm i -g $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
