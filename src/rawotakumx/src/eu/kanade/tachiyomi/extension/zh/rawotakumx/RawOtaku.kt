package eu.kanade.tachiyomi.extension.zh.rawotakumx

import eu.kanade.tachiyomi.multisrc.mangareader.MangaReader
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.model.Page
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.nodes.Document
import keiyoushi.source.model.SManga
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MANGAX_URL = "http://192.168.10.52:8795/t"
private const val MANGAX_TX_URL = "http://192.168.10.52:8795/tx"
private const val MANGAX_HEADER = "X-Mangax"

@Source
abstract class RawOtaku : MangaReader() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)
        .addInterceptor(::translateImage)

    // The app fetches the raw page itself (so Cloudflare is handled by its own interceptor/cookies),
    // then posts the bytes to the home mangax proxy (OCR + LLM translation). Off the home LAN
    // mangax is unreachable, so the raw image is returned instead of failing the page.
    private fun translateImage(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header(MANGAX_HEADER) == null) return chain.proceed(request)
        val raw = chain.proceed(request.newBuilder().removeHeader(MANGAX_HEADER).build())
        if (!raw.isSuccessful) return raw
        val type = raw.body.contentType()
        val bytes = raw.body.bytes()
        val proxied = Request.Builder()
            .url(
                MANGAX_URL.toHttpUrl().newBuilder()
                    .addQueryParameter("url", request.url.toString())
                    .addQueryParameter("force", "1")
                    .build(),
            )
            .post(bytes.toRequestBody(type))
            .build()
        try {
            val response = chain
                .withConnectTimeout(3, TimeUnit.SECONDS)
                .withReadTimeout(180, TimeUnit.SECONDS)
                .proceed(proxied)
            if (response.isSuccessful) return response
            response.close()
        } catch (_: IOException) {
        }
        return raw.newBuilder().body(bytes.toResponseBody(type)).build()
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
