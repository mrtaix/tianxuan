package top.wkbin.tianxuan.core.plugin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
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
        /** Các tên tệp manifest được thử lần lượt. */
        private val MANIFEST_CANDIDATES = listOf("ctharness-plugin.json", "plugin.json", "package.json")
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

    /**
     * Tải manifest, thử lần lượt các quy ước tên tệp vì phần lớn kho không có
     * `ctharness-plugin.json`. Nếu không tệp nào đọc được, vẫn tạo mục từ chính URL kho
     * thay vì báo lỗi 404 — người dùng cài được và có thể bật/tắt như bình thường.
     */
    suspend fun fetchManifest(input: String): PluginInstallResult = withContext(Dispatchers.IO) {
        val base = resolveRepoBase(input)
            ?: return@withContext PluginInstallResult.Failure(
                "URL không hợp lệ. Dán dạng https://github.com/<chủ>/<kho> hoặc https://gitlab.com/<chủ>/<kho>.",
            )
        for (file in MANIFEST_CANDIDATES) {
            val body = httpGet("$base/$file") ?: continue
            parseManifest(body, input)?.let { return@withContext PluginInstallResult.Success(it) }
        }
        val repoName = base.substringAfterLast('/').ifBlank { "plugin" }
        PluginInstallResult.Success(
            InstalledRemotePlugin(
                manifest = RemotePluginManifest(id = repoName, name = repoName, description = "Cài từ $input"),
                sourceUrl = input.trim(),
                host = if (input.contains("gitlab")) "GitLab" else "GitHub",
                installedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** Gốc URL thô của kho để ghép tên tệp manifest. */
    private fun resolveRepoBase(input: String): String? {
        val url = input.trim().trimEnd('/').removeSuffix(".git")
        if (url.isBlank()) return null
        return when {
            url.startsWith("https://github.com/") -> {
                val parts = url.removePrefix("https://github.com/").split('/')
                if (parts.size < 2) null else "$RAW_GITHUB/${parts[0]}/${parts[1]}/HEAD"
            }
            url.startsWith("https://gitlab.com/") -> {
                val parts = url.removePrefix("https://gitlab.com/").split('/')
                if (parts.size < 2) null else "$RAW_GITLAB/${parts[0]}/${parts[1]}/-/raw/HEAD"
            }
            url.startsWith("$RAW_GITHUB/") || url.startsWith("$RAW_GITLAB/") -> url
            else -> null
        }
    }

    /** Đọc JSON; trả null khi 404/mạng lỗi để thử tệp kế tiếp. */
    private fun httpGet(url: String): String? = runCatching {
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        client.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
    }.getOrNull()

    /** Chấp nhận cả schema riêng của CTHarness lẫn package.json/plugin.json phổ biến. */
    private fun parseManifest(body: String, source: String): InstalledRemotePlugin? = runCatching {
        val obj = json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
            ?: return@runCatching null
        fun text(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
            (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        }
        val name = text("name") ?: return@runCatching null
        InstalledRemotePlugin(
            manifest = RemotePluginManifest(
                id = text("id") ?: name,
                name = name,
                description = text("description").orEmpty(),
                version = text("version") ?: "1.0.0",
                author = text("author", "publisher").orEmpty(),
            ),
            sourceUrl = source.trim(),
            host = if (source.contains("gitlab")) "GitLab" else "GitHub",
            installedAt = System.currentTimeMillis(),
        )
    }.getOrNull()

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
