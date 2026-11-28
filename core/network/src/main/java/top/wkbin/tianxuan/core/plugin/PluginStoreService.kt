package top.wkbin.tianxuan.core.plugin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Cửa hàng plugin đa nguồn: GitHub, MCP Registry chính thức và npm.
 *
 * Tất cả endpoint đều công khai, không cần API key. GitHub bị giới hạn ~10 request/phút khi
 * không xác thực, nên kết quả được [StoreCache] giữ lại để tránh gọi lặp.
 */
class PluginStoreService(
    private val client: OkHttpClient,
    private val json: Json,
) {
    companion object {
        private const val GITHUB_SEARCH = "https://api.github.com/search/repositories"
        private const val MCP_REGISTRY = "https://registry.modelcontextprotocol.io/v0/servers"
        private const val NPM_SEARCH = "https://registry.npmjs.org/-/v1/search"
        private const val PAGE_SIZE = 20
    }

    /** Duyệt cửa hàng theo nguồn. [cursor] dùng cho MCP registry và offset cho các nguồn khác. */
    suspend fun browse(
        source: StoreSource,
        query: String,
        sort: StoreSortOrder,
        cursor: String? = null,
    ): StorePage = withContext(Dispatchers.IO) {
        runCatching {
            when (source) {
                StoreSource.GITHUB -> browseGitHub(query, sort, cursor)
                StoreSource.MCP_REGISTRY -> browseMcpRegistry(query, cursor)
                StoreSource.NPM -> browseNpm(query, cursor)
            }
        }.getOrElse { StorePage(entries = emptyList(), error = "Lỗi mạng: ${it.message}") }
    }

    // ── GitHub ────────────────────────────────────────────────────────────────
    private fun browseGitHub(query: String, sort: StoreSortOrder, cursor: String?): StorePage {
        val page = (cursor?.toIntOrNull() ?: 0) + 1
        val url = (GITHUB_SEARCH.toHttpUrlOrNull() ?: return StorePage(emptyList(), error = "URL lỗi")).newBuilder()
            .addQueryParameter("q", if (query.isBlank()) "topic:mcp-server" else "$query topic:mcp-server")
            .addQueryParameter("sort", if (sort == StoreSortOrder.RECENT) "updated" else "stars")
            .addQueryParameter("order", "desc")
            .addQueryParameter("per_page", PAGE_SIZE.toString())
            .addQueryParameter("page", page.toString())
            .build()
        val body = get(url.toString(), "application/vnd.github+json") ?: return StorePage(emptyList(), error = "Không gọi được GitHub")
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return StorePage(emptyList(), error = "GitHub trả dữ liệu không đọc được")
        val items = root["items"]?.jsonArray ?: return StorePage(emptyList(), error = "GitHub không có kết quả")
        val entries = items.mapNotNull { element -> element.jsonObject.toGitHubEntry() }
        return StorePage(entries = entries, nextCursor = if (entries.size == PAGE_SIZE) page.toString() else null)
    }

    private fun JsonObject.toGitHubEntry(): StoreEntry? {
        val fullName = this["full_name"]?.jsonPrimitive?.content ?: return null
        val htmlUrl = this["html_url"]?.jsonPrimitive?.content.orEmpty()
        val stars = this["stargazers_count"]?.jsonPrimitive?.intOrNull ?: 0
        return StoreEntry(
            id = "gh:$fullName",
            name = fullName.substringAfter('/'),
            description = this["description"]?.jsonPrimitive?.content.orEmpty(),
            author = this["owner"]?.jsonObject?.get("login")?.jsonPrimitive?.content.orEmpty(),
            stars = stars,
            popularity = normalizeStars(stars),
            source = StoreSource.GITHUB,
            installUrl = htmlUrl,
            homepageUrl = htmlUrl,
            updatedAtEpochMs = parseIso(this["pushed_at"]?.jsonPrimitive?.content),
            topics = (this["topics"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.content } ?: emptyList(),
        )
    }

    // ── MCP Registry chính thức ───────────────────────────────────────────────
    private fun browseMcpRegistry(query: String, cursor: String?): StorePage {
        val url = (MCP_REGISTRY.toHttpUrlOrNull() ?: return StorePage(emptyList(), error = "URL lỗi")).newBuilder()
            .apply { cursor?.let { addQueryParameter("cursor", it) } }
            .build()
        val body = get(url.toString(), "application/json") ?: return StorePage(emptyList(), error = "Không gọi được MCP Registry")
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return StorePage(emptyList(), error = "MCP Registry trả dữ liệu không đọc được")
        val servers = root["servers"]?.jsonArray ?: return StorePage(emptyList(), error = "MCP Registry không có dữ liệu")
        val entries = servers.mapNotNull { element ->
            val server = element.jsonObject["server"]?.jsonObject ?: return@mapNotNull null
            val name = server["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val title = server["title"]?.jsonPrimitive?.content ?: name
            StoreEntry(
                id = "mcp:$name",
                name = title,
                description = server["description"]?.jsonPrimitive?.content.orEmpty(),
                author = name.substringBefore('/'),
                version = server["version"]?.jsonPrimitive?.content.orEmpty(),
                source = StoreSource.MCP_REGISTRY,
                installUrl = server["websiteUrl"]?.jsonPrimitive?.content ?: "https://registry.modelcontextprotocol.io",
                homepageUrl = server["websiteUrl"]?.jsonPrimitive?.content.orEmpty(),
                popularity = 50,
            )
        }.filter { query.isBlank() || it.name.contains(query, true) || it.description.contains(query, true) }
        val next = root["metadata"]?.jsonObject?.get("nextCursor")?.jsonPrimitive?.content
        return StorePage(entries = entries, nextCursor = next)
    }

    // ── npm ───────────────────────────────────────────────────────────────────
    private fun browseNpm(query: String, cursor: String?): StorePage {
        val from = cursor?.toIntOrNull() ?: 0
        val url = (NPM_SEARCH.toHttpUrlOrNull() ?: return StorePage(emptyList(), error = "URL lỗi")).newBuilder()
            .addQueryParameter("text", if (query.isBlank()) "mcp-server" else query)
            .addQueryParameter("size", PAGE_SIZE.toString())
            .addQueryParameter("from", from.toString())
            .build()
        val body = get(url.toString(), "application/json") ?: return StorePage(emptyList(), error = "Không gọi được npm")
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return StorePage(emptyList(), error = "npm trả dữ liệu không đọc được")
        val objects = root["objects"]?.jsonArray ?: return StorePage(emptyList(), error = "npm không có kết quả")
        val entries = objects.mapNotNull { element ->
            val obj = element.jsonObject
            val pkg = obj["package"]?.jsonObject ?: return@mapNotNull null
            val name = pkg["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val popularityScore = obj["score"]?.jsonObject?.get("final")?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            StoreEntry(
                id = "npm:$name",
                name = name,
                description = pkg["description"]?.jsonPrimitive?.content.orEmpty(),
                author = pkg["publisher"]?.jsonObject?.get("username")?.jsonPrimitive?.content.orEmpty(),
                version = pkg["version"]?.jsonPrimitive?.content.orEmpty(),
                popularity = popularityScore.coerceIn(0.0, 100.0).toInt(),
                source = StoreSource.NPM,
                installUrl = pkg["links"]?.jsonObject?.get("npm")?.jsonPrimitive?.content.orEmpty(),
                homepageUrl = pkg["links"]?.jsonObject?.get("homepage")?.jsonPrimitive?.content.orEmpty(),
                updatedAtEpochMs = parseIso(pkg["date"]?.jsonPrimitive?.content),
                npmPackage = name,
            )
        }
        val total = root["total"]?.jsonPrimitive?.intOrNull ?: 0
        val nextFrom = from + PAGE_SIZE
        return StorePage(entries = entries, nextCursor = if (nextFrom < total) nextFrom.toString() else null)
    }

    // ── Tiện ích ──────────────────────────────────────────────────────────────
    private fun get(url: String, accept: String): String? = runCatching {
        val request = Request.Builder().url(url).header("Accept", accept)
            .header("User-Agent", "CTHarness-PluginStore").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()
        }
    }.getOrNull()

    /** Quy đổi số sao sang thang 0..100 (log để repo nhỏ vẫn có điểm). */
    private fun normalizeStars(stars: Int): Int {
        if (stars <= 0) return 0
        val log = kotlin.math.log10(stars.toDouble() + 1.0) / kotlin.math.log10(100_000.0)
        return (log * 100).toInt().coerceIn(0, 100)
    }

    private fun parseIso(value: String?): Long {
        if (value.isNullOrBlank()) return 0
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                .parse(value.substringBefore('.').trimEnd('Z') + "Z")?.time ?: 0L
        }.getOrDefault(0L)
    }
}
