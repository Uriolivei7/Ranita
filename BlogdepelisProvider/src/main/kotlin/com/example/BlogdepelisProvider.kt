package com.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

class BlogdepelisProvider : MainAPI() {
    override var mainUrl = "https://blogdepelis.net"
    override var name = "BlogDePelis"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Cartoon)
    override var lang = "mx"
    override val hasMainPage = true
    override val hasDownloadSupport = false

    private val tag = "BlogDePelis"
    private val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
    private val siteHeaders = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/")
    private val paulinitoReferer = "https://paulinito.com/"
    private val streamRegex = Regex("""["']file["']\s*:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
    private val bandwidthRegex = Regex("""BANDWIDTH=(\d+)""")

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        val isPlaylist = request.url.toString().contains(".m3u8", true) ||
            response.header("Content-Type").orEmpty().contains("mpegurl", true)
        if (!isPlaylist || response.code != 200) return@Interceptor response
        val body = response.body ?: return@Interceptor response
        val text = try {
            body.string()
        } catch (_: Exception) {
            return@Interceptor response
        }
        val fixed = fixBandwidth(text)
        if (fixed != text) Log.d(tag, "master BANDWIDTH saneado (${text.length} -> ${fixed.length})")
        val ct = if (fixed != text) "application/vnd.apple.mpegurl" else (response.header("Content-Type") ?: "application/vnd.apple.mpegurl")
        response.newBuilder()
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .body(fixed.toByteArray().toResponseBody(ct.toMediaTypeOrNull()))
            .build()
    }

    private fun fixBandwidth(text: String): String {
        val overflow = text.lineSequence()
            .filter { it.startsWith("#EXT-X-STREAM-INF") }
            .mapNotNull { bandwidthRegex.find(it)?.groupValues?.get(1)?.toLongOrNull() }
            .any { it > Int.MAX_VALUE }
        if (!overflow) return text
        return text.split("\n").joinToString("\n") { line ->
            if (!line.startsWith("#EXT-X-STREAM-INF")) line
            else bandwidthRegex.replace(line) { m ->
                val v = m.groupValues[1].toLongOrNull() ?: return@replace m.value
                "BANDWIDTH=${v / 1000}"
            }
        }
    }

    override val mainPage = mainPageOf("inicio" to mainUrl)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = getDoc(mainUrl) ?: return newHomePageResponse(emptyList(), false)
        val items = cards(doc).map { it.toSearchResponse() }
        Log.d(tag, "getMainPage items=${items.size}")
        return newHomePageResponse(listOf(HomePageList("Películas", items)), false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = getDoc("$mainUrl/?s=$encoded") ?: return emptyList()
        val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.length >= 2 }
        val items = cards(doc).map { it.toSearchResponse() }
            .filter { s -> tokens.isEmpty() || tokens.all { t -> s.name.lowercase().contains(t) } }
        Log.d(tag, "search '$query' -> ${items.size}")
        return items
    }

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = if (url.startsWith("http")) url else "$mainUrl/$url"
        val doc = getDoc(pageUrl) ?: return null
        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - Blog")
            ?: pageUrl.substringAfterLast("/").removeSuffix(".html").replace('-', ' ')
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val plot = doc.selectFirst(".bdp-hero-summary, .movie-info__overview, meta[property=og:description]")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }?.trim()
        Log.d(tag, "load '$title' poster=${!poster.isNullOrBlank()}")
        return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = if (data.startsWith("http")) data else "$mainUrl/$data"
        val page = getDoc(pageUrl) ?: return false
        val iframe = page.selectFirst("iframe[src]")?.attr("abs:src")
        if (iframe.isNullOrBlank()) {
            Log.w(tag, "loadLinks sin iframe en $pageUrl")
            return false
        }
        val origin = Regex("""^(https?://[^/]+)""").find(iframe)?.groupValues?.get(1) ?: paulinitoReferer.removeSuffix("/")

        val embedHtml = try {
            app.get(iframe, headers = siteHeaders, timeout = 20L).text
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(tag, "loadLinks embed fallo: ${e.message}")
            return false
        }
        val masters = streamRegex.findAll(embedHtml).map { it.groupValues[1] }.distinct().toList()
        if (masters.isEmpty()) {
            Log.w(tag, "loadLinks sin m3u8 en embed len=${embedHtml.length}")
            return false
        }
        val streamHeaders = mapOf("User-Agent" to UA, "Referer" to "$origin/")
        for (master in masters) {
            callback(newExtractorLink(name, "$name HD", master, ExtractorLinkType.M3U8) {
                this.referer = "$origin/"
                this.headers = streamHeaders
                this.quality = com.lagradost.cloudstream3.utils.Qualities.Unknown.value
            })
        }
        Log.d(tag, "loadLinks emitidos=${masters.size} origin=$origin")
        return true
    }

    private suspend fun getDoc(url: String): Document? {
        return try {
            Jsoup.parse(app.get(url, headers = siteHeaders, timeout = 25L).text, url)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(tag, "GET fallo $url -> ${e.message}")
            null
        }
    }

    private data class Card(val url: String, val title: String, val poster: String?)

    private fun Card.toSearchResponse(): SearchResponse {
        return newMovieSearchResponse(title, url, TvType.Movie) {
            this.posterUrl = poster
        }
    }

    private fun cards(doc: Document): List<Card> {
        val seen = HashSet<String>()
        return doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("abs:href")
            if (!href.matches(Regex("""^https://blogdepelis\.net/[a-z0-9-]+\.html(#.*)?$"""))) return@mapNotNull null
            val base = href.substringBefore("#")
            if (!seen.add(base)) return@mapNotNull null
            val img = a.selectFirst("img") ?: a.parent()?.selectFirst("img")
            val title = img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.selectFirst("h1,h2,h3")?.text()?.trim()
                ?: a.text().trim().takeIf { it.length > 2 }
                ?: base.substringAfterLast("/").removeSuffix(".html").replace('-', ' ')
            val poster = img?.attr("abs:src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("abs:data-src")?.takeIf { it.startsWith("http") }
            Card(base, title, poster)
        }.filter { it.title.isNotBlank() }
    }
}
