package eu.kanade.tachiyomi.extension.all.jjgirls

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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

/**
 * JJGirls: AV idol photo galleries. Listing pages are link farms where every entry is
 * `/gallery/<id>/<model>/<target url>`; only targets hosted on jjgirls.com itself are photo sets.
 */
@Source
abstract class JJGirls : KeiSource() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun Headers.Builder.configureHeaders(): Headers.Builder = set("User-Agent", DESKTOP_UA).add("Referer", "$baseUrl/")

    override suspend fun getPopularMangaList(page: Int): MangasPage = parseList(client.get("$baseUrl/archive/$page", Fetch.DOCUMENT).asJsoup(), page < 99)

    override suspend fun getLatestMangaList(page: Int): MangasPage = getPopularMangaList(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getPopularMangaList(page)
        if (page > 1) return MangasPage(emptyList(), false)
        val url = "$baseUrl/match.php".toHttpUrl().newBuilder().addQueryParameter("model", query.trim()).build()
        return parseList(client.get(url, Fetch.DOCUMENT).asJsoup(), false)
    }

    private fun parseList(doc: Document, hasNext: Boolean): MangasPage {
        val mangas = doc.select("a[href^=/gallery/]").mapNotNull { a ->
            val href = a.attr("href")
            val parts = href.removePrefix("/gallery/").split("/", limit = 3)
            if (parts.size < 3) return@mapNotNull null
            val (id, model, target) = parts
            val path = target.removePrefix("https://jjgirls.com").removePrefix("http://jjgirls.com")
            if (path == target || !path.startsWith("/")) return@mapNotNull null
            val segs = path.trim('/').split('/')
            SManga.create().apply {
                url = path
                // e.g. "Yuna Mori · caribbeancom 080925-001"; set id alone is not meaningful.
                title = listOf(model, segs.getOrNull(segs.size - 3)?.takeIf { segs.size >= 4 }, segs.lastOrNull())
                    .filterNot { it.isNullOrBlank() }.joinToString(" · ")
                thumbnailUrl = a.selectFirst("img")?.absUrl("src")?.takeIf { it.isNotBlank() } ?: "$baseUrl/thumbs/160222/$id.jpg"
                author = model
                // Tapping a tag in the app runs a search with its text; search here is by model, so the model goes first.
                genres = listOfNotNull(model, segs.getOrNull(segs.size - 3)?.takeIf { segs.size >= 4 }, segs.firstOrNull()?.takeIf { segs.size >= 4 })
                    .filter { it.isNotBlank() }.distinct()
                status = SManga.Status.COMPLETED
                updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE
                initialized = true
            }
        }.distinctBy { it.url }
        return MangasPage(mangas, hasNext && mangas.isNotEmpty())
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val chapter = SChapter.create().apply {
            url = manga.url
            name = "全部"
            chapterNumber = 1f
        }
        return SMangaUpdate(manga, listOf(chapter))
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val doc = client.get(baseUrl + chapter.url, Fetch.DOCUMENT).asJsoup()
        return doc.select("a[href$=.jpg], a[href$=.jpeg]")
            .map { it.attr("href") }
            .filter { it.startsWith(chapter.url) }
            .distinct()
            .sortedBy { NUM.find(it)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }
            .mapIndexed { i, u -> Page(i, imageUrl = baseUrl + u) }
    }

    companion object {
        private val NUM = Regex("""-(\d+)\.jpe?g$""")
        private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
    }
}
