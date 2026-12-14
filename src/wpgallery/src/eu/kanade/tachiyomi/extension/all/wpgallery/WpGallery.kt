package eu.kanade.tachiyomi.extension.all.wpgallery

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Locale

@Serializable
class Rendered(val rendered: String = "")

@Serializable
class FeaturedMedia(@SerialName("source_url") val sourceUrl: String? = null)

@Serializable
class Embedded(@SerialName("wp:featuredmedia") val featured: List<FeaturedMedia> = emptyList())

@Serializable
class WpPost(
    val id: Long,
    val date: String = "",
    val link: String = "",
    val title: Rendered = Rendered(),
    val content: Rendered = Rendered(),
    @SerialName("_embedded") val embedded: Embedded? = null,
)

@Serializable
class WpCategory(val id: Long, val name: String, val count: Int = 0)

class CategoryFilter(private val cats: List<WpCategory>) :
    Filter.Select<String>("分类", (listOf("全部") + cats.map { "${Jsoup.parse(it.name).text()} (${it.count})" }).toTypedArray()) {
    val selected: Long? get() = if (state == 0) null else cats[state - 1].id
}

/**
 * Photo-set sites built on WordPress. Each post is one "manga" with a single chapter holding every photo.
 * Listing, search and category filtering all go through the stock /wp-json/wp/v2 REST API.
 */
@Source
abstract class WpGallery : KeiSource() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun Headers.Builder.configureHeaders(): Headers.Builder = add("Referer", "$baseUrl/")

    private val api get() = "$baseUrl/wp-json/wp/v2"

    override suspend fun getPopularMangaList(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getLatestMangaList(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$api/posts".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", PER_PAGE.toString())
            .addQueryParameter("_embed", "wp:featuredmedia")
            .addQueryParameter("_fields", "id,date,link,title,_links,_embedded")
        if (query.isNotBlank()) url.addQueryParameter("search", query.trim())
        filters.firstInstanceOrNull<CategoryFilter>()?.selected?.let { url.addQueryParameter("categories", it.toString()) }
        // WordPress answers 400 rest_post_invalid_page_number past the last page.
        val response = client.get(url.build(), Fetch.XHR, ensureSuccess = false)
        if (response.code == 400) return MangasPage(emptyList(), false).also { response.close() }
        val totalPages = response.header("X-WP-TotalPages")?.toIntOrNull() ?: 0
        val posts = response.parseAs<List<WpPost>>()
        return MangasPage(posts.map(::toManga), page < totalPages)
    }

    private fun toManga(post: WpPost) = SManga.create().apply {
        url = "/?p=${post.id}"
        title = Jsoup.parse(post.title.rendered).text()
        thumbnailUrl = post.embedded?.featured?.firstOrNull()?.sourceUrl?.let(::fixImageUrl)
        description = title
        updateStrategy = keiyoushi.source.model.UpdateStrategy.ONLY_FETCH_ONCE
        status = SManga.Status.COMPLETED
        memo = JsonObject(mapOf("date" to JsonPrimitive(parseDate(post.date))))
        initialized = true
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val date = runCatching { manga.memo["date"]!!.jsonPrimitive.long }.getOrDefault(0L)
        val chapter = SChapter.create().apply {
            url = manga.url
            name = "全部"
            chapterNumber = 1f
            dateUpload = date
        }
        return SMangaUpdate(manga, listOf(chapter))
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val id = chapter.url.substringAfter("p=")
        val post = client.get("$api/posts/$id?_fields=id,link,content", Fetch.XHR).parseAs<WpPost>()
        var images = Jsoup.parse(post.content.rendered, baseUrl).select("img").mapNotNull(::imageOf)
        if (images.isEmpty()) {
            // hotgirl.asia keeps the photos out of post content; the page lists them as itemprop images,
            // the first of which is the post's own cover.
            val doc = client.get(post.link, Fetch.DOCUMENT).asJsoup()
            images = doc.select("img[itemprop=image]").mapNotNull(::imageOf).drop(1)
        }
        return images.distinct().mapIndexed { i, u -> Page(i, imageUrl = fixImageUrl(u)) }
    }

    private fun imageOf(img: org.jsoup.nodes.Element): String? {
        val u = listOf("data-src", "data-lazy-src", "data-original", "src")
            .firstNotNullOfOrNull { img.absUrl(it).takeIf(String::isNotBlank) } ?: return null
        if (u.startsWith("data:") || "/wp-content/plugins/" in u || u.endsWith(".svg") || u.endsWith(".gif")) return null
        return u
    }

    // files.everiaclub.com serves a certificate for another domain over https; plain http works.
    private fun fixImageUrl(u: String) = if (u.startsWith("https://files.everiaclub.com/")) "http://" + u.removePrefix("https://") else u

    private fun parseDate(s: String): Long = runCatching { DATE_FORMAT.parse(s)!!.time }.getOrDefault(0L)

    override val supportsFilterFetching get() = true

    override suspend fun fetchFilterData(): JsonElement =
        client.get("$api/categories?per_page=100&orderby=count&order=desc&_fields=id,name,count", Fetch.XHR)
            .parseAs<List<WpCategory>>()
            .filter { it.count > 0 }
            .toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val cats = data?.let { runCatching { it.parseAs<List<WpCategory>>() }.getOrNull() } ?: return FilterList(
            Filter.Header("点「重置」加载分类"),
        )
        return FilterList(Filter.Header("搜索时分类同样生效"), CategoryFilter(cats))
    }

    companion object {
        private const val PER_PAGE = 24
        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
    }
}
