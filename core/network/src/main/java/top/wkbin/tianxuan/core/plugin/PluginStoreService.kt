package top.wkbin.tianxuan.core.plugin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Cửa hàng plugin đa nguồn: GitHub, MCP Registry chính thức và npm.
 *
 * Chỉ dùng API registry/archive công khai (không chạy script npm hay hook git), mọi URL phải
 * HTTPS và không nhúng credential, lỗi được dịch thành câu người dùng xử lý được, và request
 * có thể huỷ khi rời màn hình.
 */
class PluginStoreService(
    client: OkHttpClient,
    private val json: Json,
    private val npmRegistry: String = "https://registry.npmjs.org",
    private val githubApi: String = "https://api.github.com",
    private val mcpRegistry: String = "https://registry.modelcontextprotocol.io",
    private val githubToken: () -> String? = { null },
) {
    companion object {
        private const val PAGE_SIZE = 30
        private const val DEFAULT_TOPICS = "claude-skills OR agent-skills OR claude-code-plugin OR mcp-server"
        private const val MAX_QUERY = 160
    }

    private val client = client.newBuilder()
        .followSslRedirects(false)
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    suspend fun browse(
        source: StoreSource,
        query: String,
        sort: StoreSortOrder,
        cursor: String? = null,
    ): StorePage = withContext(Dispatchers.IO) {
        runCatching {
            require(query.length <= MAX_QUERY) { "Từ khoá quá dài (tối đa $MAX_QUERY ký tự)." }
            when (source) {
                StoreSource.GITHUB -> browseGitHub(query, sort, cursor)
                StoreSource.MCP_REGISTRY -> browseMcp(query, cursor)
                StoreSource.NPM -> browseNpm(query, sort, cursor)
            }
        }.getOrElse { error -> StorePage(emptyList(), error = explain(error)) }
    }

    private suspend fun browseGitHub(query: String, sort: StoreSortOrder, cursor: String?): StorePage {
        val page = (cursor?.toIntOrNull() ?: 0) + 1
        val q = if (query.isBlank()) "$DEFAULT_TOPICS in:topics stars:>50"
        else "${query.trim()} in:name,description,topics"
        val url = githubApi.toHttpUrl().newBuilder()
            .addPathSegments("search/repositories")
            .addQueryParameter("q", q)
            .addQueryParameter("sort", if (sort == StoreSortOrder.RECENT) "updated" else "stars")
            .addQueryParameter("order", "desc")
            .addQueryParameter("per_page", PAGE_SIZE.toString())
            .addQueryParameter("page", page.toString())
            .build()
        val data = metadata(url.toString(), githubHeaders())
        val items = data["items"]?.jsonArray ?: return StorePage(emptyList(), error = "GitHub không trả về kết quả.")
        val entries = items.mapNotNull { element ->
            val repo = element.jsonObject
            val fullName = repo["full_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val topics = repo["topics"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
            val stars = repo["stargazers_count"]?.jsonPrimitive?.intOrNull ?: 0
            StoreEntry(
                id = "gh:$fullName",
                name = repo["name"]?.jsonPrimitive?.contentOrNull ?: fullName.substringAfter('/'),
                description = repo["description"]?.jsonPrimitive?.contentOrNull.orEmpty().take(600),
                author = fullName.substringBefore('/'),
                stars = stars,
                popularity = normalizeStars(stars),
                source = StoreSource.GITHUB,
                installUrl = "https://github.com/$fullName",
                homepageUrl = repo["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                updatedAtEpochMs = epochMillis(repo["pushed_at"]?.jsonPrimitive?.contentOrNull) ?: 0,
                topics = topics,
            )
        }
        return StorePage(entries = entries, nextCursor = if (entries.size == PAGE_SIZE) page.toString() else null)
    }

    private suspend fun browseMcp(query: String, cursor: String?): StorePage {
        if (query.isNotBlank() && query.trim().length < 3) {
            return StorePage(emptyList(), error = "Nhập ít nhất 3 ký tự để tìm trên MCP Registry.")
        }
        val builder = mcpRegistry.toHttpUrl().newBuilder()
            .addPathSegments("v0/servers")
            .addQueryParameter("limit", PAGE_SIZE.toString())
        if (query.isNotBlank()) builder.addQueryParameter("search", query.trim())
        cursor?.let { builder.addQueryParameter("cursor", it) }
        val data = metadata(builder.build().toString(), emptyMap())
        val servers = data["servers"]?.jsonArray ?: return StorePage(emptyList(), error = "MCP Registry không có dữ liệu.")
        val seen = HashSet<String>()
        val entries = servers.mapNotNull { element ->
            val server = (element.jsonObject["server"] ?: element).jsonObject
            val id = server["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val version = server["version"]?.jsonPrimitive?.contentOrNull.orEmpty()
            // Registry có thể trả nhiều phiên bản cùng name; key phải duy nhất cho LazyColumn.
            val uniqueKey = if (version.isBlank()) id else "$id@$version"
            if (!seen.add(uniqueKey)) return@mapNotNull null
            StoreEntry(
                id = "mcp:$uniqueKey",
                name = server["title"]?.jsonPrimitive?.contentOrNull ?: id.substringAfterLast('/'),
                description = server["description"]?.jsonPrimitive?.contentOrNull.orEmpty().take(600),
                author = id.substringBefore('/'),
                version = version,
                popularity = 50,
                source = StoreSource.MCP_REGISTRY,
                installUrl = server["websiteUrl"]?.jsonPrimitive?.contentOrNull
                    ?: server["repository"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty(),
                homepageUrl = server["websiteUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }
        val next = (data["metadata"] as? JsonObject)?.get("nextCursor")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }?.takeIf(String::isNotBlank)
        return StorePage(entries = entries, nextCursor = next)
    }

    private suspend fun browseNpm(query: String, sort: StoreSortOrder, cursor: String?): StorePage {
        val from = cursor?.toIntOrNull() ?: 0
        val text = query.trim().ifBlank { "keywords:claude-plugin" }.take(64)
        val url = npmRegistry.toHttpUrl().newBuilder()
            .addPathSegments("-/v1/search")
            .addQueryParameter("text", text)
            .addQueryParameter("size", PAGE_SIZE.toString())
            .addQueryParameter("from", from.toString())
            .build()
        val data = metadata(url.toString(), emptyMap())
        val objects = data["objects"]?.jsonArray ?: return StorePage(emptyList(), error = "npm không trả về kết quả.")
        val entries = objects.mapNotNull { element ->
            val obj = element.jsonObject
            val pkg = obj["package"]?.jsonObject ?: return@mapNotNull null
            val name = pkg["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val keywords = pkg["keywords"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
            val score = (obj["score"]?.jsonObject?.get("final")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0) * 100
            val links = pkg["links"] as? JsonObject
            StoreEntry(
                id = "npm:$name",
                name = name,
                description = pkg["description"]?.jsonPrimitive?.contentOrNull.orEmpty().take(600),
                author = pkg["publisher"]?.jsonObject?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty(),
                version = pkg["version"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                popularity = score.toInt().coerceIn(0, 100),
                source = StoreSource.NPM,
                installUrl = links?.get("repository")?.jsonPrimitive?.contentOrNull
                    ?: links?.get("npm")?.jsonPrimitive?.contentOrNull.orEmpty(),
                homepageUrl = links?.get("homepage")?.jsonPrimitive?.contentOrNull.orEmpty(),
                updatedAtEpochMs = epochMillis(pkg["date"]?.jsonPrimitive?.contentOrNull) ?: 0,
                topics = keywords,
                npmPackage = name,
            )
        }.let { list ->
            if (sort == StoreSortOrder.STARS || sort == StoreSortOrder.POPULAR) list.sortedByDescending { it.popularity } else list
        }
        val total = data["total"]?.jsonPrimitive?.intOrNull ?: 0
        val nextFrom = from + PAGE_SIZE
        return StorePage(entries = entries, nextCursor = if (nextFrom < total) nextFrom.toString() else null)
    }

    private fun githubHeaders(): Map<String, String> = buildMap {
        put("Accept", "application/vnd.github+json")
        githubToken()?.takeIf(String::isNotBlank)?.let { put("Authorization", "Bearer $it") }
    }

    private fun checked(url: String): HttpUrl = url.toHttpUrl().also {
        require(it.scheme == "https") { "Chỉ cho phép tải qua HTTPS." }
        require(it.username.isEmpty() && it.password.isEmpty()) { "Không được nhúng thông tin đăng nhập vào URL." }
    }

    private suspend fun metadata(url: String, headers: Map<String, String>): JsonObject =
        request(url, headers) { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            require(bytes.size <= 4 * 1024 * 1024) { "Phản hồi quá lớn." }
            json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        }

    private suspend fun <T> request(
        url: String,
        headers: Map<String, String>,
        read: (Response) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val builder = Request.Builder().url(checked(url)).header("User-Agent", "CTHarness-PluginStore")
        headers.forEach { (key, value) -> builder.header(key, value) }
        val call = client.newCall(builder.build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (!it.isSuccessful) {
                            throw IOException(sourceError(it.code, it.header("X-RateLimit-Remaining")))
                        }
                        read(it)
                    }
                    if (continuation.isActive) continuation.resume(result)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }

    internal fun sourceError(code: Int, remaining: String?): String = when {
        (code == 403 || code == 429) && remaining == "0" ->
            "Đã hết hạn mức GitHub cho lượt này (HTTP $code). Đợi vài phút rồi thử lại."
        code == 401 || code == 403 -> "Nguồn từ chối yêu cầu (HTTP $code). Kiểm tra quyền truy cập."
        code == 404 -> "Không tìm thấy (HTTP 404). Kiểm tra lại tên gói hoặc kho."
        code == 422 -> "Từ khoá không hợp lệ với nguồn này (HTTP 422)."
        code >= 500 -> "Nguồn đang lỗi phía họ (HTTP $code). Thử lại sau."
        else -> "Nguồn trả về HTTP $code."
    }

    private fun explain(error: Throwable): String = when (error) {
        is IllegalArgumentException -> error.message ?: "Tham số không hợp lệ."
        is IOException -> "Không kết nối được: ${error.message}. Kiểm tra mạng rồi thử lại."
        else -> "Lỗi: ${error.message ?: error::class.simpleName}"
    }

    private fun normalizeStars(stars: Int): Int {
        if (stars <= 0) return 0
        val log = kotlin.math.log10(stars.toDouble() + 1.0) / kotlin.math.log10(100_000.0)
        return (log * 100).toInt().coerceIn(0, 100)
    }

    private fun epochMillis(text: String?): Long? = text?.takeIf(String::isNotBlank)?.let {
        runCatching { Instant.parse(it).toEpochMilli() }
            .getOrNull() ?: runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull()
    }
}
