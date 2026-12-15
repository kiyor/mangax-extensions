package eu.kanade.tachiyomi.extension.zh.rawotakumx

import eu.kanade.tachiyomi.multisrc.mangareader.MangaReader
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MANGAX_URL = "http://192.168.10.52:8795/t"
private const val MANGAX_TX_URL = "http://192.168.10.52:8795/tx"
private const val MANGAX_HEADER = "X-Mangax"
private const val MANGAX_STATUS_URL = "http://192.168.10.52:8795/status"
private const val MANGAX_CHAPTER_URL = "http://192.168.10.52:8795/chapter"

// Page image URLs get this fragment when the page list was built with mangax reachable. The app keys its
// image cache on the full URL, so translated pages and raw (away-from-home) pages never share a cache
// entry; the fragment is never sent over the wire.
private const val MX_FRAGMENT = "mx"

// Covers live on mgoimg.view47.com, which sits behind a Cloudflare managed challenge (2026-12-14) that the
// app's HTTP client cannot pass. wsrv.nl fetches the same file server-side and passes it through.
private const val COVER_HOST = "mgoimg.view47.com"
private const val COVER_PROXY = "https://wsrv.nl/"

@Source
abstract class RawOtaku : MangaReader() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)
        .addInterceptor(::proxyCover)
        .addInterceptor(::translateImage)

    private fun proxyCover(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != COVER_HOST) return chain.proceed(request)
        val url = COVER_PROXY.toHttpUrl().newBuilder()
            .addQueryParameter("url", request.url.toString().removePrefix("https://"))
            .build()
        return chain.proceed(request.newBuilder().url(url).build())
    }

    // The app fetches the raw page itself (so Cloudflare is handled by its own interceptor/cookies),
    // then posts the bytes to the home mangax proxy (OCR + LLM translation). Off the home LAN
    // mangax is unreachable, so the raw image is returned instead of failing the page.
    private fun translateImage(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header(MANGAX_HEADER) == null) return chain.proceed(request)
        val translatedMode = request.url.fragment == MX_FRAGMENT
        val raw = chain.proceed(request.newBuilder().removeHeader(MANGAX_HEADER).build())
        if (!raw.isSuccessful || !translatedMode) return raw
        val type = raw.body.contentType()
        val bytes = raw.body.bytes()
        val proxied = Request.Builder()
            .url(
                MANGAX_URL.toHttpUrl().newBuilder()
                    .addQueryParameter("url", request.url.newBuilder().fragment(null).build().toString())
                    .addQueryParameter("force", "1")
                    .build(),
            )
            .post(bytes.toRequestBody(type))
            .build()
        val response = try {
            chain
                .withConnectTimeout(3, TimeUnit.SECONDS)
                .withReadTimeout(180, TimeUnit.SECONDS)
                .proceed(proxied)
        } catch (_: IOException) {
            // mangax went away mid-chapter (left home): show the raw page. It lands under the "#mx" cache
            // key, which only happens in this rare case; clearing the chapter cache fixes it.
            return raw.newBuilder().body(bytes.toResponseBody(type)).build()
        }
        if (response.isSuccessful && response.header("X-Mangax-Result") != "failed") return response
        response.close()
        // Reachable but translation failed: error out instead of returning the raw page, so the
        // untranslated image is not cached as the translated one. The reader shows a retry button.
        throw IOException("mangax 翻译失败，点重试")
    }

    override fun getImageRequest(page: Page): Request = super.getImageRequest(page).newBuilder()
        .header(MANGAX_HEADER, "1")
        .build()

    private val txClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    // Right after the screen wakes, Wi-Fi may still be reconnecting and the pool may hold a connection
    // that died while asleep; one failed probe would leave the whole chapter raw. Retry on fresh
    // connections before concluding we are away from home (~6s worst case off-LAN).
    private fun mangaxReachable(): Boolean {
        val probe = txClient.newBuilder().connectTimeout(1500, TimeUnit.MILLISECONDS).readTimeout(3, TimeUnit.SECONDS).build()
        repeat(3) { attempt ->
            try {
                if (probe.newCall(Request.Builder().url(MANGAX_STATUS_URL).build()).execute().use { it.isSuccessful }) return true
            } catch (_: IOException) {
                probe.connectionPool.evictAll()
            }
            if (attempt < 2) Thread.sleep(500)
        }
        return false
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val pages = super.getPageList(chapter)
        if (!mangaxReachable()) return pages
        reportChapter(chapter, pages)
        return pages.map { p -> Page(p.index, imageUrl = p.imageUrl?.let { "$it#$MX_FRAGMENT" }) }
    }

    private val bgScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    // Tell mangax the whole chapter (and the next one) so it translates ahead in the background; the
    // reader then mostly hits its cache. Fire-and-forget: any failure here only loses the prefetch.
    private fun reportChapter(chapter: SChapter, pages: List<Page>) {
        val chapterUrl = baseUrl + chapter.url.substringBeforeLast('#')
        val chapterId = chapter.url.substringAfterLast('#', "")
        bgScope.launch {
            val doc = runCatching {
                val html = client.newCall(Request.Builder().url(chapterUrl).headers(headers).build()).execute()
                    .use { it.body.string() }
                Jsoup.parse(html, chapterUrl)
            }.getOrNull()
            val manga = doc?.selectFirst("h2.manga-name")?.text()?.trim().orEmpty()
            val next: JsonObject? = doc?.let { runCatching { nextChapter(it, chapterId) }.getOrNull() }
            val body = JsonObject(
                buildMap {
                    put("chapter", JsonPrimitive(chapterUrl))
                    put("referer", JsonPrimitive("$baseUrl/"))
                    put("manga", JsonPrimitive(manga))
                    put("name", JsonPrimitive(chapter.name))
                    put("pages", JsonArray(pages.mapNotNull { it.imageUrl?.let(::JsonPrimitive) }))
                    if (next != null) put("next", next)
                },
            )
            runCatching {
                txClient.newCall(
                    Request.Builder()
                        .url(MANGAX_CHAPTER_URL)
                        .post(body.toString().toRequestBody("application/json".toMediaType()))
                        .build(),
                ).execute().close()
            }
        }
    }

    private suspend fun nextChapter(doc: org.jsoup.nodes.Document, chapterId: String): JsonObject? {
        if (chapterId.isEmpty()) return null
        // Reader page lists all chapters newest-first; the next chapter is the item just above this one.
        val items = doc.select("#ja-chapters li.chapter-item")
        val idx = items.indexOfFirst { it.attr("data-id") == chapterId }
        if (idx <= 0) return null
        val item = items[idx - 1]
        val href = item.selectFirst("a")?.absUrl("href")?.takeIf { it.startsWith(baseUrl) } ?: return null
        val nextChapter = SChapter.create().apply { url = href.removePrefix(baseUrl) + "#" + item.attr("data-id") }
        val nextPages = super.getPageList(nextChapter).mapNotNull { it.imageUrl?.let(::JsonPrimitive) }
        if (nextPages.isEmpty()) return null
        val name = item.selectFirst(".name")?.text() ?: ""
        return JsonObject(mapOf("chapter" to JsonPrimitive(href), "name" to JsonPrimitive(name), "pages" to JsonArray(nextPages)))
    }

    // Synopsis is sent to mangax /tx (cached server-side by text hash). Off the home LAN, or on any
    // error, the original Japanese description is kept.
    override fun parseMangaDetails(document: Document, manga: SManga) {
        super.parseMangaDetails(document, manga)
        val orig = manga.description?.takeIf { it.isNotBlank() } ?: return
        val zh = try {
            txClient.newCall(
                Request.Builder()
                    .url(MANGAX_TX_URL)
                    .post(orig.toRequestBody("text/plain; charset=utf-8".toMediaType()))
                    .build(),
            ).execute().use { if (it.isSuccessful) it.body.string().trim() else null }
        } catch (_: IOException) {
            null
        }
        if (!zh.isNullOrEmpty() && zh != orig) {
            manga.description = "$zh\n\n—— 原文 ——\n$orig"
        }
    }

    override fun addPage(page: Int, builder: HttpUrl.Builder) {
        builder.addQueryParameter("p", page.toString())
    }

    // =============================== Search ===============================

    override val searchPathSegment = ""
    override val searchKeyword = "q"

    // ============================== Chapters ==============================

    override val chapterIdSelect = "ja-chaps"

    // =============================== Pages ================================

    override fun getAjaxUrl(id: String): String = "$baseUrl/json/chapter?mode=vertical&id=$id"

    // =============================== Filters ==============================

    override fun getFilterList(data: JsonElement?) = FilterList(
        Note,
        Filter.Separator(),
        TypeFilter(),
        StatusFilter(),
        LanguageFilter(),
        getSortFilter(),
        GenreFilter(),
    )

    override fun sortFilterValues(): Array<Pair<String, String>> = arrayOf(
        Pair("デフォルト", "default"),
        Pair("最新の更新", "latest-updated"),
        Pair("最も見られました", "most-viewed"),
        Pair("Title [A-Z]", "title-az"),
        Pair("Title [Z-A]", "title-za"),
    )
}
