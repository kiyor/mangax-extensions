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

class TypeFilter : Filter.Select<String>("分类", TYPES.map { it.first }.toTypedArray()) {
    val id: Int? get() = TYPES[state].second
}

class SortFilter : Filter.Select<String>("排序", arrayOf("最新", "最热"))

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

    override suspend fun getPopularMangaList(page: Int): MangasPage = listing("/sort/hot/", page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = listing("/sort/new/", page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val q = query.trim()
        if (q.isNotEmpty()) {
            val path = if (page == 1) "/search/" else "/search/page/$page/"
            val url = (baseUrl + path).toHttpUrl().newBuilder().addQueryParameter("s", q).build()
            return parseList(client.get(url, Fetch.DOCUMENT).asJsoup(), page)
        }
        filters.firstInstanceOrNull<TypeFilter>()?.id?.let { return listing("/type/$it/", page) }
        return if (filters.firstInstanceOrNull<SortFilter>()?.state == 1) getPopularMangaList(page) else getLatestMangaList(page)
    }

    private suspend fun listing(base: String, page: Int): MangasPage {
        val path = if (page == 1) base else "${base}page/$page/"
        return parseList(client.get(baseUrl + path, Fetch.DOCUMENT).asJsoup(), page)
    }

    private fun parseList(doc: Document, page: Int): MangasPage {
        val mangas = doc.select("article.excerpt[data-content-kind=album]").mapNotNull { art ->
            val a = art.selectFirst("a.imgbox-link[href^=/article/]") ?: return@mapNotNull null
            SManga.create().apply {
                url = a.attr("href")
                title = a.attr("title").ifBlank { art.selectFirst("img")?.attr("alt").orEmpty() }
                thumbnailUrl = art.selectFirst("img[data-original-src]")?.absUrl("data-original-src")
                genres = listOfNotNull(art.selectFirst("a.imgbox-a")?.text()?.takeIf { it.isNotBlank() })
                status = SManga.Status.COMPLETED
                updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE
            }
        }.distinctBy { it.url }
        // Pager links are href="#" with data-page (JS-driven); <link rel=next> is in <head>.
        val hasNext = mangas.isNotEmpty() && doc.select("link[rel=next], a[data-page=${page + 1}]").isNotEmpty()
        return MangasPage(mangas, hasNext)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (fetchDetails) {
            val doc = client.get(baseUrl + manga.url, Fetch.DOCUMENT).asJsoup()
            doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }?.let { manga.title = it }
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }?.let { manga.thumbnailUrl = it }
            val tags = doc.select(".article-tags a[href^=/tag/]").map { it.text() }.filter { it.isNotBlank() }.distinct()
            if (tags.isNotEmpty()) manga.genres = tags
            manga.description = doc.select("script[type=application/ld+json]").firstNotNullOfOrNull { s ->
                runCatching {
                    val o = s.data().parseAs<JsonElement>().jsonObject
                    if (o["@type"]?.jsonPrimitive?.content == "ImageGallery") o["description"]?.jsonPrimitive?.content else null
                }.getOrNull()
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
        Filter.Header("有关键词时忽略分类和排序；分类不支持排序"),
        SortFilter(),
        TypeFilter(),
    )

    companion object {
        private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
    }
}
