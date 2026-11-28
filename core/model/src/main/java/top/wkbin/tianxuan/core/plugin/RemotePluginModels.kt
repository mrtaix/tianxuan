package top.wkbin.tianxuan.core.plugin

import kotlinx.serialization.Serializable

@Serializable
data class RemotePluginManifest(
    val id: String,
    val name: String,
    val description: String = "",
    val version: String = "1.0.0",
    val author: String = "",
    val permissions: List<String> = emptyList(),
    val iconName: String = "Extension",
    /** Số sao của kho (nếu manifest khai báo); dùng để sắp xếp "nhiều sao". */
    val stars: Int = 0,
    /** Đường dẫn tương đối tới tệp hướng dẫn/prompt mà plugin đóng góp (tùy chọn). */
    val entry: String? = null,
)

@Serializable
data class InstalledRemotePlugin(
    val manifest: RemotePluginManifest,
    /** URL gốc của kho, dùng để kiểm tra cập nhật. */
    val sourceUrl: String,
    val host: String,
    val installedAt: Long,
    val isEnabled: Boolean = true,
)

/** Kết quả kiểm tra cập nhật cho một plugin đã cài. */
@Serializable
data class PluginUpdateInfo(
    val pluginId: String,
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
)

/** Kết quả cài plugin: thành công kèm plugin, hoặc thất bại kèm lý do tiếng Việt. */
sealed interface PluginInstallResult {
    data class Success(val plugin: InstalledRemotePlugin) : PluginInstallResult
    data class Failure(val message: String) : PluginInstallResult
}

