package top.wkbin.tianxuan.ui.settings

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.CoroutineScope
import top.wkbin.tianxuan.core.plugin.InstalledRemotePlugin
import top.wkbin.tianxuan.core.plugin.PluginInstallResult
import top.wkbin.tianxuan.core.plugin.PluginUpdateInfo

/**
 * Thao tác với plugin cài từ GitHub/GitLab.
 *
 * Tách khỏi SettingsViewModel để giữ file đó trong giới hạn số dòng của architecture-policy;
 * ViewModel chỉ cần giữ một thực thể [RemotePluginController] và chuyển tiếp lời gọi.
 */
internal class RemotePluginController(
    private val service: top.wkbin.tianxuan.core.plugin.RemotePluginService,
    private val store: top.wkbin.tianxuan.core.plugin.RemotePluginStore,
    scope: CoroutineScope,
) {
    val plugins: StateFlow<List<InstalledRemotePlugin>> =
        store.plugins.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Cài plugin từ URL kho; trả thông báo hiển thị cho người dùng. */
    suspend fun install(url: String): String = when (val r = service.fetchManifest(url)) {
        is PluginInstallResult.Success -> {
            store.upsert(r.plugin)
            "Đã cài ${r.plugin.manifest.name} v${r.plugin.manifest.version}"
        }
        is PluginInstallResult.Failure -> r.message
    }

    suspend fun toggle(id: String, enabled: Boolean) = store.setEnabled(id, enabled)
    suspend fun remove(id: String) = store.remove(id)

    /** Kiểm tra cập nhật cho toàn bộ plugin đang cài. */
    suspend fun checkUpdates(): List<PluginUpdateInfo> = plugins.value.map { service.checkUpdate(it) }
}
