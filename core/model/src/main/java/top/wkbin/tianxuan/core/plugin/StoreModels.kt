package top.wkbin.tianxuan.core.plugin

import kotlinx.serialization.Serializable

/** Nguồn của một mục trong cửa hàng plugin. */
enum class StoreSource(val label: String) {
    GITHUB("GitHub"),
    MCP_REGISTRY("MCP chính thức"),
    NPM("npm"),
}

/** Một mục duyệt được trong cửa hàng (chưa cài). */
@Serializable
data class StoreEntry(
    val id: String,
    val name: String,
    val description: String = "",
    val author: String = "",
    val version: String = "",
    val stars: Int = 0,
    /** Điểm phổ biến chuẩn hóa 0..100 để so sánh giữa các nguồn khác thang đo. */
    val popularity: Int = 0,
    val source: StoreSource = StoreSource.GITHUB,
    /** URL để cài (repo HTML hoặc URL manifest tùy nguồn). */
    val installUrl: String,
    /** Đường dẫn trang chủ để người dùng xem thêm. */
    val homepageUrl: String = "",
    val updatedAtEpochMs: Long = 0,
    val topics: List<String> = emptyList(),
    /** Với npm: tên package để chạy `npm i -g`. */
    val npmPackage: String? = null,
)

/** Kết quả một trang duyệt cửa hàng. */
data class StorePage(
    val entries: List<StoreEntry>,
    val nextCursor: String? = null,
    val error: String? = null,
)

/** Thứ tự sắp xếp dùng chung cho mọi nguồn. */
enum class StoreSortOrder { POPULAR, STARS, RECENT, NAME }
