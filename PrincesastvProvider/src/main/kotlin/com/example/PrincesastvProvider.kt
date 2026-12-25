package com.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer

class PrincesastvProvider : MainAPI() {
    override var mainUrl = "https://www.princesastv.org"
    override var name = "PrincesasTV"
    override val supportedTypes = setOf(TvType.Movie)
    override var lang = "mx"
    override val hasMainPage = true
    override val hasDownloadSupport = false

    private val tag = "PrincesasTV"
    private val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
    private val siteHeaders = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/")
    private val paulinitoReferer = "https://paulinito.com/"
    private val streamHeaders = mapOf("User-Agent" to UA, "Referer" to paulinitoReferer)
    private val masterRegex = Regex("""["']file["']\s*:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
    private val subRegex = Regex("""["']file["']\s*:\s*["']([^"']+\.srt[^"']*)["']""", RegexOption.IGNORE_CASE)
    private val promoRegex = Regex(
        """(?i)^\s*(?:disfruta|ver|puedes ver)\s+.*?\ben\s+espa[ñn]ol\s+latino\b\.?\s*"""
    )

    private fun fold(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")

    private fun cleanPlot(raw: String): String {
        val cleaned = promoRegex.replace(raw.trim(), "").trim()
        return cleaned.ifBlank { raw.trim() }
    }

    override val mainPage = mainPageOf(
        "catalogo" to "Catálogo",
        "populares" to "Populares",
        "barbie" to "Barbie",
        "princesas" to "Princesas"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val (url, filter) = when (request.data) {
                "barbie" -> mainUrl to "barbie"
                "princesas" -> mainUrl to "princesas"
                "populares" -> mainUrl to "populares"
                else -> {
                    val p = if (page <= 1) "$mainUrl/pelicula/" else "$mainUrl/pelicula/page/$page/"
                    p to null
                }
            }
            val doc = getDoc(url) ?: return newHomePageResponse(emptyList(), false)
            var items = cards(doc).map { it.toSearchResponse() }
            if (filter != null) {
                val filtered = cards(doc).filter { c -> c.group.equals(filter, true) || c.title.lowercase().contains(filter) }
                    .map { it.toSearchResponse() }
                if (filtered.isNotEmpty()) items = filtered
            }
            items = items.distinctBy { it.url }
            Log.d(tag, "getMainPage ${request.name} page=$page -> ${items.size} items")
            newHomePageResponse(
                listOf(HomePageList(request.name, items)),
                hasNext = filter == null && items.size >= 24
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(tag, "getMainPage ${request.name} fallo: ${e.message}")
            newHomePageResponse(emptyList(), false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val doc = getDoc("$mainUrl/?s=$encoded&post_type=movies") ?: return emptyList()
        val tokens = fold(q).split(Regex("""\s+""")).filter { it.length >= 2 }
            .map { if (it.endsWith("s") && it.length > 3) it.dropLast(1) else it }
        val items = cards(doc).map { it.toSearchResponse() }
            .filter { s -> tokens.all { t -> fold(s.name).contains(t) } }
            .distinctBy { it.url }
        Log.d(tag, "search '$q' -> ${items.size}")
        return items
    }

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = if (url.startsWith("http")) url else "$mainUrl/$url"
        val doc = getDoc(pageUrl) ?: return null
        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" | ")?.trim()
            ?: pageUrl.substringAfterLast("/").trimEnd('/').replace('-', ' ')
        if (title.isBlank()) return null
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val rawPlot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim().orEmpty()
        val year = Regex("""\((\d{4})\)""").find(
            doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
        )?.groupValues?.get(1)?.toIntOrNull()
        Log.d(tag, "load '$title' poster=${!poster.isNullOrBlank()} plot=${rawPlot.isNotBlank()}")
        return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
            this.posterUrl = poster
            this.plot = cleanPlot(rawPlot)
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = if (data.startsWith("http")) data else "$mainUrl/$data"
        val page = getDoc(pageUrl) ?: return false
        val options = page.select("li.dooplay_player_option").filterNot { it.attr("data-nume").equals("trailer", true) }
        if (options.isEmpty()) {
            Log.w(tag, "loadLinks sin opciones en $pageUrl")
            return false
        }
        var emitted = 0
        val seen = mutableSetOf<String>()
        for (opt in options) {
            val post = opt.attr("data-post").trim()
            val nume = opt.attr("data-nume").trim()
            val type = opt.attr("data-type").trim().ifBlank { "movie" }
            val lang = opt.selectFirst(".title")?.text()?.trim()?.ifBlank { "Español" } ?: "Español"
            if (post.isBlank() || nume.isBlank()) continue
            val embedUrl = try {
                val resp = app.post(
                    "$mainUrl/wp-admin/admin-ajax.php",
                    headers = siteHeaders + ("X-Requested-With" to "XMLHttpRequest"),
                    data = mapOf("action" to "doo_player_ajax", "post" to post, "nume" to nume, "type" to type),
                    referer = pageUrl,
                    timeout = 20L
                )
                JSONObject(resp.text).optString("embed_url").trim()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "loadLinks AJAX $nume fallo: ${e.message}")
                continue
            }
            if (!embedUrl.startsWith("http")) continue
            val embedHtml = try {
                app.get(embedUrl, headers = siteHeaders, timeout = 20L).text
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "loadLinks embed $nume fallo: ${e.message}")
                continue
            }
            val masters = masterRegex.findAll(embedHtml).map { it.groupValues[1] }.distinct().toList()
            if (masters.isEmpty()) {
                Log.w(tag, "loadLinks $lang sin m3u8 en embed len=${embedHtml.length}")
                continue
            }
            for (master in masters) {
                if (!seen.add(master)) continue
                callback(newExtractorLink(name, "$name [$lang]", master, ExtractorLinkType.M3U8) {
                    this.referer = paulinitoReferer
                    this.headers = streamHeaders
                    this.quality = Qualities.Unknown.value
                })
                emitted++
            }
            subRegex.findAll(embedHtml).map { it.groupValues[1] }.distinct()
                .filterNot { it.contains("thumbnail", true) || it.contains("xywh", true) }
                .forEach { subUrl ->
                    subtitleCallback(newSubtitleFile(lang, subUrl) {
                        this.headers = streamHeaders
                    })
                }
        }
        Log.d(tag, "loadLinks emitidos=$emitted opciones=${options.size} origin=paulinito.com")
        return emitted > 0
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

    private data class Card(val url: String, val title: String, val poster: String?, val group: String)

    private fun Card.toSearchResponse(): SearchResponse =
        newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }

    private fun cards(doc: Document): List<Card> {
        val seen = HashSet<String>()
        return doc.select("article.pc-card").mapNotNull { el ->
            val a = el.selectFirst("a[href*='/pelicula/']") ?: return@mapNotNull null
            val href = a.attr("abs:href").substringBefore("#")
            if (!href.startsWith("$mainUrl/pelicula/") || !seen.add(href)) return@mapNotNull null
            val img = el.selectFirst("img")
            val title = el.attr("data-title").takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.attr("aria-label").removePrefix("Ver ").takeIf { it.isNotBlank() }
                ?: href.substringAfterLast("/").trimEnd('/').replace('-', ' ')
            val poster = img?.attr("abs:src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("abs:data-src")?.takeIf { it.startsWith("http") }
            val group = el.attr("data-group").ifBlank { el.attr("data-card") }
            Card(href, title, poster, group)
        }
    }
}
