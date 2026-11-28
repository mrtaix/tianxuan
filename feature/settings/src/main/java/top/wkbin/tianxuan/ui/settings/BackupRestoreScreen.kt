package top.wkbin.tianxuan.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel
import top.wkbin.tianxuan.ui.components.RuntimeIcon
import top.wkbin.tianxuan.ui.components.RuntimeIconName

/**
 * Sao lưu và phục hồi dữ liệu người dùng: hội thoại + cấu hình ứng dụng.
 *
 * Đặt trong nhóm "Container Linux và lưu trữ" vì bản chất là thao tác trên dữ liệu lưu trữ,
 * không phải tính năng thử nghiệm.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupRestoreScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = koinViewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val exporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                status = runCatching { viewModel.exportBackup() }.fold(
                    onSuccess = { json ->
                        runCatching {
                            context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) }
                                ?: error("không mở được tệp đích")
                        }.fold({ "Đã xuất bản sao lưu ra tệp." }, { "Xuất thất bại: ${it.message}" })
                    },
                    onFailure = { "Xuất thất bại: ${it.message}" },
                )
                busy = false
            }
        }
    }

    val importer = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                val raw = runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
                status = if (raw == null) "Không đọc được tệp đã chọn" else {
                    viewModel.importBackup(raw).fold(
                        { r -> "Đã nhập ${r.sessions} phiên và ${r.entries} tin nhắn." },
                        { "Nhập thất bại: ${it.message}" },
                    )
                }
                busy = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Sao lưu và phục hồi") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        RuntimeIcon(RuntimeIconName.Back, Modifier.size(22.dp))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        RuntimeIcon(RuntimeIconName.FolderDownload, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("Nội dung được sao lưu", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    }
                    Text(
                        "Toàn bộ phiên hội thoại và tin nhắn, cùng cấu hình ứng dụng. Không bao gồm API Key, mật khẩu hay khóa bí mật để tránh lộ khi chia sẻ tệp.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(
                onClick = { exporter.launch("ctharness-backup.json") },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Xuất bản sao lưu") }
            OutlinedButton(
                onClick = { importer.launch(arrayOf("application/json", "*/*")) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Nhập từ tệp sao lưu") }
            status?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "Nhập sẽ ghi đè phiên có cùng mã định danh và giữ nguyên các phiên khác đang có.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
