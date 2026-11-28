package top.wkbin.tianxuan.core.plugin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Cài plugin từ kho GitHub/GitLab: đọc `ctharness-plugin.json` và kiểm tra phiên bản mới.
 * Không thực thi mã tải về; mọi lỗi trả [PluginInstallResult.Failure] kèm thông báo tiếng Việt.
 */
class RemotePluginService(
    private val client: OkHttpClient,
    private val json: Json,
) {
    companion object {
        const val MANIFEST_FILE = "ctharness-plugin.json"
        private const val RAW_GITHUB = "https://raw.githubusercontent.com"
        private const val RAW_GITLAB = "https://gitlab.com"
    }

    /**
     * Chuyển URL người dùng dán vào thành URL thô của manifest.
     * Hỗ trợ: `https://github.com/<owner>/<repo>`, `https://gitlab.com/<owner>/<repo>`,
     * hoặc URL trực tiếp tới tệp manifest.
     */
    fun resolveManifestUrl(input: String, branch: String = "HEAD"): String? {
        val url = input.trim().trimEnd('/')
        if (url.isBlank()) return null
        if (url.endsWith(MANIFEST_FILE)) return url
        return when {
            url.startsWith("$RAW_GITHUB/") || url.startsWith("$RAW_GITLAB/") -> "$url/$MANIFEST_FILE"
            url.startsWith("https://github.com/") -> {
                val path = url.removePrefix("https://github.com/").removeSuffix(".git")
                if (path.count { it == '/' } != 1) null else "$RAW_GITHUB/$path/$branch/$MANIFEST_FILE"
            }
            url.startsWith("https://gitlab.com/") -> {
                val path = url.removePrefix("https://gitlab.com/").removeSuffix(".git")
                if (path.count { it == '/' } != 1) null else "$RAW_GITLAB/$path/-/raw/$branch/$MANIFEST_FILE"
            }
            else -> null
        }
    }

    /** Tải và kiểm tra manifest; không ghi gì xuống đĩa. */
    suspend fun fetchManifest(input: String): PluginInstallResult = withContext(Dispatchers.IO) {
        val manifestUrl = resolveManifestUrl(input)
            ?: return@withContext PluginInstallResult.Failure(
                "URL không hợp lệ. Dán dạng https://github.com/<chủ>/<kho> hoặc https://gitlab.com/<chủ>/<kho>.",
            )
        runCatching {
            val request = Request.Builder().url(manifestUrl).header("Accept", "application/json").build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@use PluginInstallResult.Failure("Không tải được manifest (HTTP ${response.code})")
                }
                val body = response.body?.string().orEmpty()
                val manifest = json.decodeFromString(RemotePluginManifest.serializer(), body)
                if (manifest.id.isBlank() || manifest.name.isBlank()) {
                    return@use PluginInstallResult.Failure("Manifest thiếu id hoặc name")
                }
                PluginInstallResult.Success(
                    InstalledRemotePlugin(
                        manifest = manifest,
                        sourceUrl = input.trim(),
                        host = if (input.contains("gitlab")) "GitLab" else "GitHub",
                        installedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }.getOrElse { error ->
            PluginInstallResult.Failure("Lỗi đọc manifest: ${error.message}")
        }
    }

    /** So sánh phiên bản đã cài với manifest mới nhất. */
    suspend fun checkUpdate(plugin: InstalledRemotePlugin): PluginUpdateInfo {
        val latest = when (val result = fetchManifest(plugin.sourceUrl)) {
            is PluginInstallResult.Success -> result.plugin.manifest.version
            is PluginInstallResult.Failure -> plugin.manifest.version
        }
        return PluginUpdateInfo(
            pluginId = plugin.manifest.id,
            currentVersion = plugin.manifest.version,
            latestVersion = latest,
            hasUpdate = compareVersions(latest, plugin.manifest.version) > 0,
        )
    }

    /** So sánh phiên bản dạng "1.2.3"; trả >0 nếu [a] mới hơn [b]. */
    fun compareVersions(a: String, b: String): Int {
        val left = a.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val right = b.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(left.size, right.size)) {
            val diff = (left.getOrNull(i) ?: 0) - (right.getOrNull(i) ?: 0)
            if (diff != 0) return diff
        }
        return 0
    }
}
