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
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MANGAX_URL = "http://192.168.10.52:8795/t"
private const val MANGAX_HEADER = "X-Mangax"

@Source
abstract class RawOtaku : MangaReader() {

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)
        .addInterceptor(::translateImage)

    // Pages go through the home mangax proxy (OCR + LLM translation); off the home LAN it is
    // unreachable, so fall back to the raw image instead of failing the page.
    private fun translateImage(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header(MANGAX_HEADER) == null) return chain.proceed(request)
        val original = request.newBuilder().removeHeader(MANGAX_HEADER).build()
        val proxied = original.newBuilder()
            .url(
                MANGAX_URL.toHttpUrl().newBuilder()
                    .addQueryParameter("url", original.url.toString())
                    .addQueryParameter("force", "1")
                    .build(),
            )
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
        return chain.proceed(original)
    }

    override fun getImageRequest(page: Page): Request = super.getImageRequest(page).newBuilder()
        .header(MANGAX_HEADER, "1")
        .build()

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
