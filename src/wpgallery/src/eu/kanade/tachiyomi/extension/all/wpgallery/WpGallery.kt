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
class Embedded(
    @SerialName("wp:featuredmedia") val featured: List<FeaturedMedia> = emptyList(),
    @SerialName("wp:term") val terms: List<List<WpTerm>> = emptyList(),
)

@Serializable
class WpTerm(val id: Long = 0, val name: String = "", val taxonomy: String = "")

@Serializable
class WpPost(
    val id: Long,
    val slug: String = "",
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
 * A site's "most viewed" listing. [rest] rankings are a REST orderby (they combine with search/category);
 * the others are theme pages scraped for post links, then resolved through the REST API by slug.
 */
class Ranking(
    val label: String,
    val path: String = "",
    val selector: String = "",
    val paged: Boolean = false,
    val rest: Boolean = false,
    /** rest only: limit to posts from the last N days (orderby=post_views otherwise surfaces 2020–2022 posts). */
    val withinDays: Int = 0,
    /** Weighted: merge these theme pages, read each post's view count, re-sort by views ÷ age^1.5. */
    val weighted: List<String> = emptyList(),
    val viewsSelector: String = "",
)

class SortFilter(rankings: List<Ranking>) :
    Filter.Select<String>("排序", (listOf("最新") + rankings.map { it.label }).toTypedArray())

/**
 * Photo-set sites built on WordPress. Each post is one "manga" with a single chapter holding every photo.
 * Listing, search and category filtering all go through the stock /wp-json/wp/v2 REST API.
 */
@Source
abstract class WpGallery : KeiSource() {

    // files.everiaclub.com hotlink-protects by Referer: anything but everiaclub.com gets a 1000x1000 placeholder.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4).addInterceptor { chain ->
        val req = chain.request()
        if (req.url.host == "files.everiaclub.com") {
            chain.proceed(req.newBuilder().header("Referer", "https://everiaclub.com/").build())
        } else {
            chain.proceed(req)
        }
    }

    override fun Headers.Builder.configureHeaders(): Headers.Builder = add("Referer", "$baseUrl/")

    private val api get() = "$baseUrl/wp-json/wp/v2"

    private val rankings: List<Ranking> by lazy {
        when (baseUrl.toHttpUrl().host) {
            "hotgirl.asia" -> listOf("week", "month", "year").map { p ->
                Ranking(mapOf("week" to "本周热门", "month" to "本月热门", "year" to "年度热门")[p]!!, "/top-$p-viewed/page/%d/", ".ml-item > a[href]", paged = true)
            }
            "xiuren.biz" -> listOf(
                Ranking("热门（浏览按时间降权）", selector = "h3.jeg_post_title a", weighted = listOf("/popular-this-month/", "/most_popular/"), viewsSelector = ".jeg_meta_views"),
                Ranking("最热", "/most_popular/", "h3.jeg_post_title a"),
                Ranking("本月热门", "/popular-this-month/", "h3.jeg_post_title a"),
            )
            "nudebird.biz" -> listOf(Ranking("热门（近 30 天浏览最多）", rest = true, withinDays = 30), Ranking("浏览最多（全部时间）", rest = true))
            else -> emptyList()
        }
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage =
        rankings.firstOrNull()?.let { rankingList(it, page, "", FilterList()) } ?: getLatestMangaList(page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = restList(page, "", FilterList(), null)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val sort = filters.firstInstanceOrNull<SortFilter>()?.state ?: 0
        val ranking = rankings.getOrNull(sort - 1) ?: return restList(page, query, filters, null)
        return rankingList(ranking, page, query, filters)
    }

    private suspend fun rankingList(r: Ranking, page: Int, query: String, filters: FilterList): MangasPage {
        if (r.rest) return restList(page, query, filters, r)
        if (r.weighted.isNotEmpty()) return weightedList(r, page)
        if (!r.paged && page > 1) return MangasPage(emptyList(), false)
        val doc = client.get(baseUrl + r.path.replace("%d", page.toString()), Fetch.DOCUMENT).asJsoup()
        // Links keep WordPress' own percent-encoded slugs, which is exactly what the REST slug filter matches.
        val slugs = doc.select(r.selector).map { slugOf(it.attr("href")) }.filter { it.isNotBlank() }.distinct()
        if (slugs.isEmpty()) return MangasPage(emptyList(), false)
        val bySlug = postsBySlug(slugs)
        val mangas = slugs.mapNotNull { bySlug[it.lowercase()] }.map(::toManga)
        return MangasPage(mangas, r.paged && slugs.size >= 20)
    }

    /** Site rankings are all-time or calendar-month; merge them and rank by views ÷ (age in days + 2)^1.5 instead. */
    private suspend fun weightedList(r: Ranking, page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), false)
        val views = LinkedHashMap<String, Long>()
        for (path in r.weighted) {
            val doc = client.get(baseUrl + path, Fetch.DOCUMENT).asJsoup()
            for (a in doc.select(r.selector)) {
                val slug = slugOf(a.attr("href")).takeIf { it.isNotBlank() } ?: continue
                val block = a.parents().firstOrNull { it.selectFirst(r.viewsSelector) != null } ?: continue
                views[slug] = maxOf(views[slug] ?: 0L, viewCount(block.selectFirst(r.viewsSelector)!!.text()))
            }
        }
        if (views.isEmpty()) return MangasPage(emptyList(), false)
        val bySlug = postsBySlug(views.keys.toList())
        val now = System.currentTimeMillis()
        val mangas = views.entries.mapNotNull { (slug, v) ->
            val post = bySlug[slug.lowercase()] ?: return@mapNotNull null
            val ageDays = parseDate(post.date).takeIf { it > 0 }?.let { (now - it) / 86_400_000.0 } ?: 0.0
            post to hotScore(v, ageDays)
        }.sortedByDescending { it.second }.map { toManga(it.first) }
        return MangasPage(mangas, false)
    }

    private fun slugOf(href: String) = href.trimEnd('/').substringAfterLast('/')

    private suspend fun postsBySlug(slugs: List<String>): Map<String, WpPost> {
        val url = "$api/posts".toHttpUrl().newBuilder()
            .addEncodedQueryParameter("slug", slugs.joinToString(","))
            .addQueryParameter("per_page", "100")
            .addQueryParameter("_embed", "wp:featuredmedia,wp:term")
            .addQueryParameter("_fields", "id,slug,date,link,title,_links,_embedded")
            .build()
        return client.get(url, Fetch.XHR).parseAs<List<WpPost>>().associateBy { it.slug.lowercase() }
    }

    private suspend fun restList(page: Int, query: String, filters: FilterList, r: Ranking?): MangasPage {
        val url = "$api/posts".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", PER_PAGE.toString())
            .addQueryParameter("_embed", "wp:featuredmedia,wp:term")
            .addQueryParameter("_fields", "id,date,link,title,_links,_embedded")
        if (query.isNotBlank()) {
            // Tapping a tag in the app searches for its exact name; turn that into a real tag/category filter.
            val term = findTerm("tags", query) ?: findTerm("categories", query)
            when {
                term == null -> url.addQueryParameter("search", query.trim())
                term.first == "tags" -> url.addQueryParameter("tags", term.second.toString())
                else -> url.addQueryParameter("categories", term.second.toString())
            }
        }
        // post-views-counter hooks WP_Query, so the REST API accepts its orderby.
        if (r != null) url.addQueryParameter("orderby", "post_views").addQueryParameter("order", "desc")
        if (r != null && r.withinDays > 0) {
            val since = java.text.SimpleDateFormat("yyyy-MM-dd'T'00:00:00", java.util.Locale.US)
                .format(java.util.Date(System.currentTimeMillis() - r.withinDays * 86_400_000L))
            url.addQueryParameter("after", since)
        }
        filters.firstInstanceOrNull<CategoryFilter>()?.selected?.let { url.addQueryParameter("categories", it.toString()) }
        // WordPress answers 400 rest_post_invalid_page_number past the last page.
        val response = client.get(url.build(), Fetch.XHR, ensureSuccess = false)
        if (response.code == 400) return MangasPage(emptyList(), false).also { response.close() }
        val totalPages = response.header("X-WP-TotalPages")?.toIntOrNull() ?: 0
        val posts = response.parseAs<List<WpPost>>()
        return MangasPage(posts.map(::toManga), page < totalPages)
    }

    private suspend fun findTerm(taxonomy: String, query: String): Pair<String, Long>? {
        val q = query.trim()
        val url = "$api/$taxonomy".toHttpUrl().newBuilder()
            .addQueryParameter("search", q)
            .addQueryParameter("per_page", "20")
            .addQueryParameter("_fields", "id,name")
            .build()
        val terms = runCatching { client.get(url, Fetch.XHR).parseAs<List<WpTerm>>() }.getOrDefault(emptyList())
        return terms.firstOrNull { Jsoup.parse(it.name).text().equals(q, ignoreCase = true) }?.let { taxonomy to it.id }
    }

    private fun toManga(post: WpPost) = SManga.create().apply {
        url = "/?p=${post.id}"
        title = countFirst(Jsoup.parse(post.title.rendered).text())
        thumbnailUrl = post.embedded?.featured?.firstOrNull()?.sourceUrl?.let(::fixImageUrl)
        genres = post.embedded?.terms.orEmpty().flatten()
            .filter { it.taxonomy == "category" || it.taxonomy == "post_tag" }
            .map { Jsoup.parse(it.name).text() }.filter { it.isNotBlank() }.distinct()
        description = title
        updateStrategy = keiyoushi.source.model.UpdateStrategy.ONLY_FETCH_ONCE
        status = SManga.Status.COMPLETED
        memo = JsonObject(mapOf("date" to JsonPrimitive(parseDate(post.date))))
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // The app may keep a row stored without genres (e.g. first seen through a listing that never filled them),
        // so the details refresh always re-reads the post's own categories/tags.
        if (fetchDetails) {
            val id = manga.url.substringAfter("p=")
            val url = "$api/posts/$id".toHttpUrl().newBuilder()
                .addQueryParameter("_embed", "wp:featuredmedia,wp:term")
                .addQueryParameter("_fields", "id,slug,date,link,title,_links,_embedded")
                .build()
            runCatching { client.get(url, Fetch.XHR).parseAs<WpPost>() }.getOrNull()?.let { post ->
                val fresh = toManga(post)
                if (fresh.genres.isNotEmpty()) manga.genres = fresh.genres
                if (manga.thumbnailUrl.isNullOrBlank()) manga.thumbnailUrl = fresh.thumbnailUrl
                manga.memo = fresh.memo
            }
            manga.initialized = true
        }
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
        val sort = if (rankings.isEmpty()) emptyList() else listOf(SortFilter(rankings))
        val note = if (rankings.any { !it.rest }) listOf(Filter.Header("热门榜单是站点的排行页，不跟搜索和分类叠加")) else emptyList()
        val cats = data?.let { runCatching { it.parseAs<List<WpCategory>>() }.getOrNull() }
            ?: return FilterList(sort + note + Filter.Header("点「重置」加载分类"))
        return FilterList(sort + note + CategoryFilter(cats))
    }

    companion object {
        private const val PER_PAGE = 24

        /** XiuRen "… [138P]" / NudeBird "… (53P)": count goes in front like 爱妹子 → "138P …". */
        private val COUNT_SUFFIX = Regex("""\s*[\[(（]\s*(\d+\s*[PpVv](?:\s*\+?\s*\d+\s*[Vv])?)\s*[\])）]\s*$""")

        fun countFirst(title: String): String {
            val m = COUNT_SUFFIX.find(title) ?: return title
            val rest = title.substring(0, m.range.first).trim()
            return if (rest.isEmpty()) title else "${m.groupValues[1].replace(" ", "").uppercase()} $rest"
        }

        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)

        /** Views accumulate with age, so older posts need proportionally more: views ÷ (age in days + 2)^1.5. */
        fun hotScore(views: Long, ageDays: Double): Double = views / Math.pow(ageDays.coerceAtLeast(0.0) + 2.0, 1.5)

        /** "329.5k" / "1.2m" / "980" → count. */
        fun viewCount(text: String): Long {
            val m = Regex("""([\d.,]+)\s*([kKmM]?)""").find(text) ?: return 0L
            val n = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return 0L
            return (n * when (m.groupValues[2].lowercase()) { "k" -> 1e3; "m" -> 1e6; else -> 1.0 }).toLong()
        }
    }
}
