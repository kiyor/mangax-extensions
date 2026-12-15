package eu.kanade.tachiyomi.extension.all.ehcosplay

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
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.concurrent.ConcurrentHashMap

class MinRatingFilter : Filter.Select<String>("最低评分", arrayOf("3 星", "4 星", "5 星"))

/**
 * 尺度三档（主人 2026-12-14 定：「必须注明无码的才是全裸的」）：
 * 全裸 = 明确标了 other:uncensored；不裸 = other:non-nude；半裸 = 其余（含有码、以及露点但没标打码的）。
 * 有码（mosaic / full censorship）另外打「有码」标签。
 */
private val TIERS = arrayOf("全部", "全裸", "半裸", "不裸")

class NudityFilter : Filter.Select<String>("尺度", TIERS) {
    val query: String? get() = when (state) {
        1 -> "-$NON_NUDE $UNCENSORED"
        2 -> "-$NON_NUDE -$UNCENSORED"
        3 -> NON_NUDE
        else -> null
    }
}

private const val NON_NUDE = "other:\"non-nude$\""
private const val UNCENSORED = "other:\"uncensored$\""
private val CENSORED_TAG_NAMES = setOf("other:mosaic censorship", "other:full censorship")

/** 「有码」label from tags ("ns:name"). */
fun censorLabel(tags: Collection<String>): String? = if (tags.any { it in CENSORED_TAG_NAMES }) "有码" else null

/** Tier from a gallery's full tag list ("ns:name"). */
fun nudityTier(tags: Collection<String>): String = when {
    "other:non-nude" in tags -> "不裸"
    "other:uncensored" in tags -> "全裸"
    else -> "半裸"
}

/**
 * E-Hentai, Cosplay category only, rated 3 stars or higher.
 * Both rules are applied by the site (f_cats excludes every other category, f_srdd is the minimum rating)
 * and again on each listing row, so nothing outside them can reach the app.
 * Listings page with a `next=<gid>` cursor, kept per query in [cursors].
 */
@Source
abstract class EHCosplay : KeiSource() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)

    override fun Headers.Builder.configureHeaders(): Headers.Builder = set("User-Agent", DESKTOP_UA).add("Referer", "$baseUrl/").add("Cookie", "nw=1")

    private val cursors = ConcurrentHashMap<String, String>()

    override suspend fun getPopularMangaList(page: Int): MangasPage = list(page, "", 4)

    override suspend fun getLatestMangaList(page: Int): MangasPage = list(page, "", MIN_RATING)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        // Tapping the 全裸/半裸/不裸 genre in the app searches that word; treat it as the tier filter. 有码 maps to its tag search.
        val word = query.trim()
        val tierFromQuery = TIERS.indexOf(word).takeIf { it > 0 }?.let { NudityFilter().apply { state = it }.query }
        val text = when {
            tierFromQuery != null -> null
            word == "有码" -> CENSORED_TAG_NAMES.joinToString(" ") { "~other:\"${it.substringAfter(':')}$\"" }
            else -> word.ifBlank { null }
        }
        val q = listOfNotNull(text, tierFromQuery ?: filters.firstInstanceOrNull<NudityFilter>()?.query).joinToString(" ")
        return list(page, q, MIN_RATING + (filters.firstInstanceOrNull<MinRatingFilter>()?.state ?: 0))
    }

    private suspend fun list(page: Int, query: String, minRating: Int): MangasPage {
        val key = "$query|$minRating"
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("f_cats", ALL_BUT_COSPLAY.toString())
            .addQueryParameter("advsearch", "1")
            .addQueryParameter("f_sr", "on")
            .addQueryParameter("f_srdd", minRating.toString())
        if (query.isNotEmpty()) url.addQueryParameter("f_search", query)
        if (page > 1) url.addQueryParameter("next", cursors["$key|$page"] ?: return MangasPage(emptyList(), false))
        val doc = client.get(url.build(), Fetch.DOCUMENT).asJsoup()
        val mangas = doc.select("table.itg tr").mapNotNull { parseRow(it, minRating) }
        val next = doc.selectFirst("a#unext[href], a#dnext[href]")?.attr("href")?.toHttpUrl()?.queryParameter("next")
        if (next != null) cursors["$key|${page + 1}"] = next
        return MangasPage(mangas, next != null)
    }

    private fun parseRow(tr: Element, minRating: Int): SManga? {
        val a = tr.selectFirst(".glname a[href*=/g/]") ?: return null
        if (tr.selectFirst(".glcat .cn, .gl1c .cn")?.text() != "Cosplay") return null
        val rating = tr.selectFirst(".ir")?.let { rating(it.attr("style")) } ?: return null
        if (rating < minRating) return null
        return SManga.create().apply {
            url = a.attr("href").toHttpUrl().encodedPath
            title = a.selectFirst(".glink")?.text() ?: a.text()
            thumbnailUrl = tr.selectFirst(".glthumb img")?.let { img -> img.absUrl("data-src").ifBlank { img.absUrl("src") } }
            // The compact list shows only some tags, so the tier is only labelled here when they decide it; details label it from the full list.
            val rowTags = tr.select(".gt").map { it.attr("title") }
            val tier = when {
                "other:non-nude" in rowTags -> "不裸"
                "other:uncensored" in rowTags -> "全裸"
                rowTags.any { it in CENSORED_TAG_NAMES } -> "半裸"
                else -> null
            }
            genres = listOfNotNull(tier, censorLabel(rowTags)) + rowTags.map { it.substringAfter(':') }
            author = tr.select(".gt[title^=cosplayer:]").joinToString { it.attr("title").substringAfter(':') }.ifBlank { null }
            description = "★ ${"%.1f".format(rating)}"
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
            val doc = gallery(manga.url, 0)
            doc.selectFirst("#gn")?.text()?.takeIf { it.isNotBlank() }?.let { manga.title = it }
            doc.selectFirst("#gd1 > div")?.attr("style")?.let { COVER.find(it)?.groupValues?.get(1) }?.let { manga.thumbnailUrl = it }
            val tags = doc.select("#taglist div[id^=td_]").map { it.id().removePrefix("td_").replace('_', ' ') }
            if (tags.isNotEmpty()) {
                manga.genres = listOfNotNull(nudityTier(tags), censorLabel(tags)) + tags.map { it.substringAfter(':') }
                manga.author = tags.filter { it.startsWith("cosplayer:") }.joinToString { it.substringAfter(':') }.ifBlank { null }
            }
            val info = doc.select("#gdd tr").joinToString("\n") { it.text() }
            val ratingLabel = doc.selectFirst("#rating_label")?.text().orEmpty()
            manga.description = listOfNotNull(doc.selectFirst("#gj")?.text()?.takeIf { it.isNotBlank() }, ratingLabel.ifBlank { null }, info)
                .joinToString("\n")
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

    private suspend fun gallery(path: String, p: Int): Document {
        // ?nw=always would 302 back to the bare gallery URL and drop ?p=; the nw=1 cookie (see configureHeaders) skips the warning instead.
        val url: HttpUrl = (baseUrl + path).toHttpUrl().newBuilder().apply {
            if (p > 0) addQueryParameter("p", p.toString())
        }.build()
        return client.get(url, Fetch.DOCUMENT).asJsoup()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val first = gallery(chapter.url, 0)
        val last = first.select("table.ptt a[href*=p=]").mapNotNull { it.attr("href").toHttpUrl().queryParameter("p")?.toIntOrNull() }.maxOrNull() ?: 0
        val links = LinkedHashSet<String>()
        links += viewerLinks(first)
        for (p in 1..last) links += viewerLinks(gallery(chapter.url, p))
        return links.mapIndexed { i, u -> Page(i, url = u) }
    }

    private fun viewerLinks(doc: Document): List<String> = doc.select("#gdt a[href*=/s/]").map { it.attr("href").toHttpUrl().encodedPath }

    override suspend fun getImageUrl(page: Page): String {
        val doc = client.get(baseUrl + page.url, Fetch.DOCUMENT).asJsoup()
        return doc.selectFirst("img#img")!!.absUrl("src")
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("只收 Cosplay 分类、3 星以上"),
        NudityFilter(),
        MinRatingFilter(),
    )

    companion object {
        private const val MIN_RATING = 3

        // f_cats is a bitmask of EXCLUDED categories: all ten (1023) minus Cosplay (64).
        private const val ALL_BUT_COSPLAY = 1023 - 64
        private val COVER = Regex("""url\((.+?)\)""")
        private val POS = Regex("""background-position:\s*(-?\d+)px\s+(-?\d+)px""")

        /** The star sprite offset encodes the rounded average: x steps 16px per star, y=-21 is the half-star row. */
        fun rating(style: String): Double {
            val m = POS.find(style) ?: return 0.0
            val x = m.groupValues[1].toInt()
            val y = m.groupValues[2].toInt()
            return 5 + x / 16.0 - if (y == -21) 0.5 else 0.0
        }

        private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
    }
}
