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
    private val cardUrlRegex = Regex("""^https://blogdepelis\.net/[a-z0-9-]+\.html(#.*)?$""")
    private val seasonUrlRegex = Regex("""-temporada-(\d+)\.html$""")
    private val epLabelRegex = Regex("""T(\d+)\s*X\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val iframeSrcRegex = Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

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
        val all = cards(doc)
        val movies = all.filter { !it.isSeries }.map { it.toSearchResponse() }
        val series = all.filter { it.isSeries }.map { it.toSearchResponse() }
        Log.d(tag, "getMainPage peliculas=${movies.size} series=${series.size}")
        return newHomePageResponse(listOf(
            HomePageList("Series", series),
            HomePageList("Películas", movies)
        ), false)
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
        val heading = doc.selectFirst(".watch-heading")
        val isSeries = heading?.selectFirst("span")?.text().orEmpty().equals("SERIE", true) ||
            doc.selectFirst("button[data-iframe]") != null ||
            seasonUrlRegex.containsMatchIn(pageUrl)
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val rawPlot = doc.selectFirst(".bdp-hero-summary, .movie-info__overview, meta[property=og:description]")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }?.trim()
        val plot = rawPlot?.substringAfter(": ")?.takeIf { it.length > 20 } ?: rawPlot
        val year = doc.selectFirst(".watch-heading__meta")?.select("span")
            ?.map { it.text().trim() }?.firstOrNull { it.matches(Regex("""\d{4}""")) }?.toIntOrNull()
        val score = doc.selectFirst(".watch-heading__meta b")?.text()
            ?.replace(Regex("""[^\d,.]"""), "")?.replace(',', '.')?.toFloatOrNull()

        if (isSeries) {
            val rawTitle = doc.selectFirst(".watch-heading__title")?.text()?.trim()
                ?: doc.selectFirst("h1")?.text()?.trim()
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - Blog")
                ?: pageUrl.substringAfterLast("/").removeSuffix(".html").replace('-', ' ')
            val defaultSeason = seasonUrlRegex.find(pageUrl)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val baseTitle = rawTitle.replace(Regex("""\s*[–—-]\s*Temporada\s*\d+.*$""", RegexOption.IGNORE_CASE), "").trim()
            val title = if (rawTitle.contains("Temporada", true)) rawTitle.replace('–', '-').replace('—', '-')
            else "$baseTitle - Temporada $defaultSeason"
            val episodes = parseEpisodeButtons(doc, defaultSeason)
                .distinctBy { "${it.season}|${it.episode}" }
                .sortedWith(compareBy<Episode> { it.season ?: 0 }.thenBy { it.episode ?: 0 })
            Log.d(tag, "load SERIE '$title' temporada=$defaultSeason episodios=${episodes.size}")
            return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = score?.let { Score.from10(it) }
            }
        }

        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore(" - Blog")
            ?: pageUrl.substringAfterLast("/").removeSuffix(".html").replace('-', ' ')
        Log.d(tag, "load PELICULA '$title' poster=${!poster.isNullOrBlank()}")
        return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.score = score?.let { Score.from10(it) }
        }
    }

    private fun parseEpisodeButtons(doc: Document, defaultSeason: Int): List<Episode> {
        return doc.select("button[data-iframe]").mapNotNull { btn ->
            val iframeHtml = btn.attr("data-iframe")
            val src = iframeSrcRegex.find(iframeHtml)?.groupValues?.get(1)?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val label = btn.text().trim()
            val m = epLabelRegex.find(label)
            val season = m?.groupValues?.get(1)?.toIntOrNull() ?: defaultSeason
            val ep = m?.groupValues?.get(2)?.toIntOrNull() ?: return@mapNotNull null
            newEpisode(src) {
                name = "Episodio $ep"
                this.season = season
                episode = ep
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val iframe = when {
            data.startsWith("https://paulinito.com/player/") -> data
            data.startsWith("http") && data.contains("/player/") -> data
            else -> {
                val pageUrl = if (data.startsWith("http")) data else "$mainUrl/$data"
                val page = getDoc(pageUrl) ?: return false
                page.selectFirst("iframe[src]")?.attr("abs:src")
            }
        }
        if (iframe.isNullOrBlank()) {
            Log.w(tag, "loadLinks sin iframe en $data")
            return false
        }
        val origin = Regex("""^(https?://[^/]+)""").find(iframe)?.groupValues?.get(1) ?: paulinitoReferer.removeSuffix("/")

        val embedHtml = try {
            app.get(iframe, headers = siteHeaders, timeout = 20L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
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
                this.quality = Qualities.Unknown.value
            })
        }
        Log.d(tag, "loadLinks emitidos=${masters.size} origin=$origin")
        return true
    }

    private suspend fun getDoc(url: String): Document? {
        return try {
            Jsoup.parse(app.get(url, headers = siteHeaders, timeout = 25L).text, url)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(tag, "GET fallo $url -> ${e.message}")
            null
        }
    }

    private data class Card(val url: String, val title: String, val poster: String?, val isSeries: Boolean)

    private fun Card.toSearchResponse(): SearchResponse {
        return if (isSeries) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
        }
    }

    private fun cards(doc: Document): List<Card> {
        val seen = HashSet<String>()
        val result = mutableListOf<Card>()
        doc.select("article[data-hero-background]").forEach { hero ->
            val title = hero.selectFirst("h1")?.text()?.trim() ?: return@forEach
            val href = hero.selectFirst("a.button--primary[href], a[href]")?.attr("abs:href") ?: return@forEach
            val base = href.substringBefore("#")
            if (!base.matches(cardUrlRegex) || !seen.add(base)) return@forEach
            val bg = hero.attr("data-hero-background").takeIf { it.startsWith("http") }
                ?.replace("/w1280/", "/w500/")
            result.add(Card(base, title, bg, false))
        }
        result.addAll(doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("abs:href")
            if (!href.matches(cardUrlRegex)) return@mapNotNull null
            val base = href.substringBefore("#")
            if (!seen.add(base)) return@mapNotNull null
            val img = a.selectFirst("img") ?: a.parent()?.selectFirst("img")
            val rawTitle = img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.attr("aria-label").takeIf { it.isNotBlank() }
                ?: a.selectFirst("h1,h2,h3")?.text()?.trim()
                ?: a.text().trim().takeIf { it.length > 2 }
                ?: base.substringAfterLast("/").removeSuffix(".html").replace('-', ' ')
            val seasonNum = seasonUrlRegex.find(base)?.groupValues?.get(1)
            val isSeries = seasonNum != null || rawTitle.contains("Temporada", true)
            val baseTitle = rawTitle.replace(Regex("""\s*[–—-]\s*Temporada\s*\d+.*$""", RegexOption.IGNORE_CASE), "").trim()
            val title = if (isSeries) {
                val n = seasonNum ?: Regex("""Temporada\s*(\d+)""", RegexOption.IGNORE_CASE).find(rawTitle)?.groupValues?.get(1)
                if (n != null) "$baseTitle - Temporada $n" else rawTitle
            } else rawTitle
            val poster = img?.attr("abs:src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("abs:data-src")?.takeIf { it.startsWith("http") }
            Card(base, title.ifBlank { rawTitle }, poster, isSeries)
        }.filter { it.title.isNotBlank() })
        Log.d(tag, "cards total=${result.size} hero=${result.take(5).map { it.title }}")
        return result
    }
}
