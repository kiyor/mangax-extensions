package eu.kanade.tachiyomi.extension.all.meizice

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
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class TypeFilter : Filter.Select<String>("分类", TYPES.map { it.first }.toTypedArray()) {
    val id: Int? get() = TYPES[state].second
}

class SortFilter : Filter.Select<String>("排序", arrayOf("最新", "热门（热度按时间降权）", "历史最热"))

/** Site tag「视频」(/tag/4111/) lists every album that has a video; titles end in "…P<n>V". */
class VideoFilter : Filter.CheckBox("只看有视频")

private val TYPES = listOf(
    "全部" to null,
    "Cosplay" to 6,
    "AI美女" to 10,
    "性感美女" to 1,
    "清纯美女" to 2,
    "丝袜美女" to 3,
    "美腿美女" to 4,
    "美胸美女" to 5,
    "制服诱惑" to 7,
    "网络美女" to 8,
    "大尺度美女" to 9,
)

/**
 * 爱妹子 (meizice.top): photo sets incl. cosplay and AI-generated 3D sets. Server-rendered HTML.
 * Each article is one "manga" with a single chapter; the article shows ~10 photos per page,
 * paged as /article/<id>/page/<n>/ with the last page number in the pager's data-page links.
 */
@Source
abstract class Meizice : KeiSource() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun Headers.Builder.configureHeaders(): Headers.Builder = set("User-Agent", DESKTOP_UA).add("Referer", "$baseUrl/")

    /**
     * 热门 = the site's /sort/hot/ is all-time (top entries are from 2021–2024), so instead each app page takes
     * [HOT_CHUNK] pages of /sort/new/ and re-sorts them by [hotScore]: the site's hot counter divided by age^1.5.
     * Chunks are consecutive in time, so later pages are older and rank lower anyway.
     */
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val now = System.currentTimeMillis()
        val pool = ArrayList<Pair<SManga, Double>>()
        var hasNext = true
        for (p in (page - 1) * HOT_CHUNK + 1..page * HOT_CHUNK) {
            val path = if (p == 1) "/sort/new/" else "/sort/new/page/$p/"
            val doc = client.get(baseUrl + path, Fetch.DOCUMENT).asJsoup()
            for (art in doc.select(ARTICLE)) {
                val manga = toManga(art) ?: continue
                val hot = art.selectFirst("footer hot")?.text()?.filter(Char::isDigit)?.toLongOrNull() ?: 0L
                val ageDays = art.selectFirst("footer time")?.text()?.let { day(it) }?.let { (now - it) / 86_400_000.0 } ?: 0.0
                pool += manga to hotScore(hot, ageDays)
            }
            hasNext = doc.select("link[rel=next], a[data-page=${p + 1}]").isNotEmpty()
            if (!hasNext) break
        }
        val ranked = pool.distinctBy { it.first.url }.sortedByDescending { it.second }.map { it.first }
        return MangasPage(ranked, hasNext && pool.isNotEmpty())
    }

    /** "Open in WebView" goes to mangax's own page: video on top (custom player, HLS proxied), then all images, original link kept. */
    override fun getMangaUrl(manga: SManga): String = playerUrl(manga.url)

    override fun getChapterUrl(chapter: SChapter): String = playerUrl(chapter.url)

    private fun playerUrl(path: String): String =
        MANGAX_PLAYER.toHttpUrl().newBuilder().addQueryParameter("url", baseUrl + path).build().toString()

    override suspend fun getLatestMangaList(page: Int): MangasPage = listing("/sort/new/", page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val q = query.trim()
        val videoOnly = filters.firstInstanceOrNull<VideoFilter>()?.state == true
        if (q.isNotEmpty()) {
            val path = if (page == 1) "/search/" else "/search/page/$page/"
            val url = (baseUrl + path).toHttpUrl().newBuilder().addQueryParameter("s", q).build()
            val res = parseList(client.get(url, Fetch.DOCUMENT).asJsoup(), page)
            return if (videoOnly) MangasPage(res.mangas.filter { VIDEO_TITLE.containsMatchIn(it.title) }, res.hasNextPage) else res
        }
        if (videoOnly) return listing(VIDEO_TAG, page)
        filters.firstInstanceOrNull<TypeFilter>()?.id?.let { return listing("/type/$it/", page) }
        return when (filters.firstInstanceOrNull<SortFilter>()?.state) {
            1 -> getPopularMangaList(page)
            2 -> listing("/sort/hot/", page)
            else -> getLatestMangaList(page)
        }
    }

    private suspend fun listing(base: String, page: Int): MangasPage {
        val path = if (page == 1) base else "${base}page/$page/"
        return parseList(client.get(baseUrl + path, Fetch.DOCUMENT).asJsoup(), page)
    }

    private fun parseList(doc: Document, page: Int): MangasPage {
        val mangas = doc.select(ARTICLE).mapNotNull { toManga(it) }.distinctBy { it.url }
        // Pager links are href="#" with data-page (JS-driven); <link rel=next> is in <head>.
        val hasNext = mangas.isNotEmpty() && doc.select("link[rel=next], a[data-page=${page + 1}]").isNotEmpty()
        return MangasPage(mangas, hasNext)
    }

    private fun toManga(art: Element): SManga? {
        val a = art.selectFirst("a.imgbox-link[href^=/article/]") ?: return null
        return SManga.create().apply {
            url = a.attr("href")
            title = countFirst(a.attr("title").ifBlank { art.selectFirst("img")?.attr("alt").orEmpty() })
            thumbnailUrl = art.selectFirst("img[data-original-src]")?.absUrl("data-original-src")
            genres = listOfNotNull(art.selectFirst("a.imgbox-a")?.text()?.takeIf { it.isNotBlank() })
            status = SManga.Status.COMPLETED
            updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE
        }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (fetchDetails) {
            val doc = client.get(baseUrl + manga.url, Fetch.DOCUMENT).asJsoup()
            doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }?.let { manga.title = countFirst(it) }
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }?.let { manga.thumbnailUrl = it }
            val tags = doc.select(".article-tags a[href^=/tag/]").map { it.text() }.filter { it.isNotBlank() }.distinct()
            if (tags.isNotEmpty()) manga.genres = tags
            val desc = doc.select("script[type=application/ld+json]").firstNotNullOfOrNull { s ->
                runCatching {
                    val o = s.data().parseAs<JsonElement>().jsonObject
                    if (o["@type"]?.jsonPrimitive?.content == "ImageGallery") o["description"]?.jsonPrimitive?.content else null
                }.getOrNull()
            }
            val videos = doc.select("video source[src]").size
            manga.description = if (videos > 0) {
                "▶ 含 $videos 段视频：点「在 WebView 中打开」直接播放（家里网络）" + (desc?.let { "\n\n$it" } ?: "")
            } else {
                desc
            }
            manga.status = SManga.Status.COMPLETED
            manga.updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE
            manga.initialized = true
        }
        val chapter = SChapter.create().apply {
            url = manga.url
            name = "全部"
            chapterNumber = 1f
        }
        return SMangaUpdate(manga, listOf(chapter))
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val first = client.get(baseUrl + chapter.url, Fetch.DOCUMENT).asJsoup()
        val last = first.select("a[data-page]").mapNotNull { it.attr("data-page").toIntOrNull() }.maxOrNull() ?: 1
        val urls = LinkedHashSet<String>()
        urls += images(first)
        for (n in 2..last) urls += images(client.get("$baseUrl${chapter.url}page/$n/", Fetch.DOCUMENT).asJsoup())
        return urls.mapIndexed { i, u -> Page(i, imageUrl = u) }
    }

    private fun images(doc: Document): List<String> = doc.select(".article-content img.item-image__img").mapNotNull { img ->
        listOf("data-src", "src").map { img.absUrl(it) }.firstOrNull { "/static/images/" in it }
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("有关键词时忽略分类和排序；分类不支持排序；只看有视频时按最新、忽略分类和排序"),
        VideoFilter(),
        SortFilter(),
        TypeFilter(),
    )

    companion object {
        private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
        private const val ARTICLE = "article.excerpt[data-content-kind=album]"
        private const val VIDEO_TAG = "/tag/4111/"
        private val VIDEO_TITLE = Regex("""\d+V\b""")

        /** Site titles end in a count like "88P", "88P1V", "20G4V", "86P56V"; show it first: "88P1V [写真] …". */
        private val COUNT_SUFFIX = Regex("""\s*-?\s*((?:\d+[PGV])+)\s*$""")

        fun countFirst(title: String): String {
            val m = COUNT_SUFFIX.find(title) ?: return title
            val rest = title.substring(0, m.range.first).trim()
            return if (rest.isEmpty()) title else "${m.groupValues[1]} $rest"
        }
        private const val MANGAX_PLAYER = "https://mangax.agent.kiyor.me/v"

        /** /sort/new/ pages (16 sets, ~1–3 days each) re-ranked per 热门 page. */
        private const val HOT_CHUNK = 6

        /** Site hot counter ÷ (age in days + 2)^1.5 — views accumulate with age, so older sets need proportionally more. */
        fun hotScore(hot: Long, ageDays: Double): Double = hot / Math.pow(ageDays.coerceAtLeast(0.0) + 2.0, 1.5)

        private val DAY = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        }

        fun day(text: String): Long? = runCatching { synchronized(DAY) { DAY.parse(text.trim())?.time } }.getOrNull()
    }
}
