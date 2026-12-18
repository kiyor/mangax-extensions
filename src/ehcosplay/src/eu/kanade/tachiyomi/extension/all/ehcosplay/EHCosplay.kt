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

    /** "Open in WebView" goes to mangax's own page: all images + a 去码 button (Jasna LTX decensor, result swapped in). */
    override fun getMangaUrl(manga: SManga): String = playerUrl(manga.url)

    override fun getChapterUrl(chapter: SChapter): String = playerUrl(chapter.url)

    private fun playerUrl(path: String): String =
        MANGAX_PLAYER.toHttpUrl().newBuilder().addQueryParameter("url", baseUrl + path).build().toString()

    /**
     * 热门 = weighted ranking, not the site's newest-first order: each app page pulls [POPULAR_CHUNK] listing pages
     * (≥[POPULAR_MIN_RATING] stars) and re-sorts them by [hotScore] — rating dominates, age decays it.
     * Chunks are consecutive in time, so later pages are older and rank lower anyway.
     */
    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val pool = ArrayList<Pair<SManga, Double>>()
        var cursor: String? = if (page > 1) cursors["pop|$page"] ?: return MangasPage(emptyList(), false) else null
        val now = System.currentTimeMillis()
        repeat(POPULAR_CHUNK) {
            val url = listUrl("", POPULAR_MIN_RATING)
            if (cursor != null) url.addQueryParameter("next", cursor)
            val doc = client.get(url.build(), Fetch.DOCUMENT).asJsoup()
            for (tr in doc.select("table.itg tr")) {
                val manga = parseRow(tr, POPULAR_MIN_RATING) ?: continue
                val rating = rating(tr.selectFirst(".ir")!!.attr("style"))
                val ageHours = tr.selectFirst("[id^=posted_]")?.text()?.let { posted(it) }?.let { (now - it) / 3_600_000.0 } ?: 0.0
                pool += manga to hotScore(rating, ageHours)
            }
            cursor = doc.selectFirst("a#unext[href], a#dnext[href]")?.attr("href")?.toHttpUrl()?.queryParameter("next")
            if (cursor == null) return MangasPage(pool.sortedByDescending { it.second }.map { it.first }, false)
        }
        cursors["pop|${page + 1}"] = cursor!!
        return MangasPage(pool.sortedByDescending { it.second }.map { it.first }, true)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = list(page, "", MIN_RATING)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        // Tapping the 全裸/半裸/不裸 genre in the app searches that word; treat it as the tier filter. 有码 maps to its tag search.
        val word = query.trim()
        val tierFromQuery = TIERS.indexOf(word).takeIf { it > 0 }?.let { NudityFilter().apply { state = it }.query }
        val text = when {
            tierFromQuery != null -> null
            word == "有码" -> CENSORED_TAG_NAMES.joinToString(" ") { "~other:\"${it.substringAfter(':')}$\"" }
            // Tapping the "uploader:<name>" genre (or typing it) searches that uploader; EH needs quotes when the name has spaces.
            word.startsWith(UPLOADER) && ' ' in word -> "$UPLOADER\"${word.removePrefix(UPLOADER).trim('"')}\""
            else -> word.ifBlank { null }
        }
        val q = listOfNotNull(text, tierFromQuery ?: filters.firstInstanceOrNull<NudityFilter>()?.query).joinToString(" ")
        return list(page, q, MIN_RATING + (filters.firstInstanceOrNull<MinRatingFilter>()?.state ?: 0))
    }

    private suspend fun list(page: Int, query: String, minRating: Int): MangasPage {
        val key = "$query|$minRating"
        val url = listUrl(query, minRating)
        if (page > 1) url.addQueryParameter("next", cursors["$key|$page"] ?: return MangasPage(emptyList(), false))
        val doc = client.get(url.build(), Fetch.DOCUMENT).asJsoup()
        val mangas = doc.select("table.itg tr").mapNotNull { parseRow(it, minRating) }
        val next = doc.selectFirst("a#unext[href], a#dnext[href]")?.attr("href")?.toHttpUrl()?.queryParameter("next")
        if (next != null) cursors["$key|${page + 1}"] = next
        return MangasPage(mangas, next != null)
    }

    private fun listUrl(query: String, minRating: Int): HttpUrl.Builder {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("f_cats", ALL_BUT_COSPLAY.toString())
            .addQueryParameter("advsearch", "1")
            .addQueryParameter("f_sr", "on")
            .addQueryParameter("f_srdd", minRating.toString())
        if (query.isNotEmpty()) url.addQueryParameter("f_search", query)
        return url
    }

    private fun parseRow(tr: Element, minRating: Int): SManga? {
        val a = tr.selectFirst(".glname a[href*=/g/]") ?: return null
        if (tr.selectFirst(".glcat .cn, .gl1c .cn")?.text() != "Cosplay") return null
        val rating = tr.selectFirst(".ir")?.let { rating(it.attr("style")) } ?: return null
        if (rating < minRating) return null
        return SManga.create().apply {
            url = a.attr("href").toHttpUrl().encodedPath
            val pages = tr.select("div").firstNotNullOfOrNull { PAGES.matchEntire(it.ownText().trim())?.groupValues?.get(1) }
            title = withCount(a.selectFirst(".glink")?.text() ?: a.text(), pages)
            thumbnailUrl = tr.selectFirst(".glthumb img")?.let { img -> img.absUrl("data-src").ifBlank { img.absUrl("src") } }
            // The compact list shows only some tags, so the tier is only labelled here when they decide it; details label it from the full list.
            val rowTags = tr.select(".gt").map { it.attr("title") }
            val tier = when {
                "other:non-nude" in rowTags -> "不裸"
                "other:uncensored" in rowTags -> "全裸"
                rowTags.any { it in CENSORED_TAG_NAMES } -> "半裸"
                else -> null
            }
            genres = listOfNotNull(tier, censorLabel(rowTags), uploaderTag(tr)) + rowTags.map { it.substringAfter(':') }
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
            val pages = doc.select("#gdd tr").firstNotNullOfOrNull { PAGES.matchEntire(it.selectFirst(".gdt2")?.text()?.trim().orEmpty())?.groupValues?.get(1) }
            doc.selectFirst("#gn")?.text()?.takeIf { it.isNotBlank() }?.let { manga.title = withCount(it, pages) }
            doc.selectFirst("#gd1 > div")?.attr("style")?.let { COVER.find(it)?.groupValues?.get(1) }?.let { manga.thumbnailUrl = it }
            val tags = doc.select("#taglist div[id^=td_]").map { it.id().removePrefix("td_").replace('_', ' ') }
            if (tags.isNotEmpty()) {
                manga.genres = listOfNotNull(nudityTier(tags), censorLabel(tags), uploaderTag(doc.selectFirst("#gdn"))) + tags.map { it.substringAfter(':') }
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
        private const val MANGAX_PLAYER = "https://mangax.agent.kiyor.me/v"
        private const val UPLOADER = "uploader:"

        /** "uploader:<name>" from the row / #gdn link; kept with its prefix so tapping it searches that uploader. */
        fun uploaderTag(el: Element?): String? = el?.selectFirst("a[href*=/uploader/]")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { UPLOADER + it }

        private val PAGES = Regex("""(\d+) pages?""")

        /** Page count goes in front, same as 爱妹子 ("88P1V …"): "104P title". */
        fun withCount(title: String, pages: String?): String = if (pages == null) title else "${pages}P $title"

        private const val MIN_RATING = 3
        private const val POPULAR_MIN_RATING = 4

        /** Listing pages (25 rows, roughly one day of ≥3-star cosplay each) re-ranked per 热门 page. */
        private const val POPULAR_CHUNK = 6

        /**
         * Rating weight (r − 2.5)² — 4★ 2.25, 4.5★ 4, 5★ 6.25 — divided by √(age in days + 1).
         * So a 5★ from 5 days ago (2.55) still beats a fresh 4★ (2.25), but loses to a 1-day-old 4.5★ (2.83).
         */
        fun hotScore(rating: Double, ageHours: Double): Double {
            val w = (rating - 2.5) * (rating - 2.5)
            return w / Math.sqrt(ageHours.coerceAtLeast(0.0) / 24.0 + 1.0)
        }

        private val POSTED = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }

        /** Listing "posted" column, e.g. "2026-12-16 00:01" (UTC). */
        fun posted(text: String): Long? = runCatching { synchronized(POSTED) { POSTED.parse(text.trim())?.time } }.getOrNull()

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
