package com.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer

class AnimeLatinoComProvider : MainAPI() {
    override var mainUrl = "https://anime-latino.com"
    override var name = "AnimeLatino"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    companion object {
        private const val TAG = "AnimeLatino"
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "/animes/" to "Animes",
        "/animes/?estado=emision" to "En emisión",
        "/series/" to "Series",
        "/peliculas/" to "Películas",
        "/genero/accion/" to "Acción",
        "/genero/aventura/" to "Aventura",
        "/genero/comedia/" to "Comedia",
        "/genero/drama/" to "Drama",
        "/genero/fantasia/" to "Fantasía",
    )

    private val headers = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "es-ES,es;q=0.9,en;q=0.8",
    )

    private fun pageUrl(path: String, page: Int): String {
        if (page <= 1) return "$mainUrl$path"
        return if (path.contains("?")) "$mainUrl$path&page=$page" else "$mainUrl$path?page=$page"
    }

    private suspend fun getDoc(url: String): org.jsoup.nodes.Document? {
        return try {
            val resp = app.get(url, headers = headers, timeout = 20L)
            if (resp.text.contains("Just a moment", ignoreCase = true) ||
                resp.text.contains("challenge-platform", ignoreCase = true)
            ) {
                Log.w(TAG, "Cloudflare challenge en $url")
                null
            } else {
                Jsoup.parse(resp.text, url)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "GET fallo $url: ${e.message}")
            null
        }
    }

    private fun toCard(el: org.jsoup.nodes.Element, fallbackType: TvType = TvType.Anime): SearchResponse? {
        val a = el.selectFirst("h2.emp-card-title a")
            ?: el.selectFirst("a.emp-card-media")
            ?: el.selectFirst("a[href]") ?: return null
        val href = a.attr("abs:href").takeIf { it.isNotBlank() } ?: return null
        val title = el.selectFirst("h2.emp-card-title")?.text()?.trim()
            ?: el.selectFirst("img[alt]")?.attr("alt")?.removePrefix("Póster de ")?.trim()
            ?: return null
        if (title.isBlank()) return null
        val poster = el.selectFirst("img[src]")?.attr("abs:src")?.takeIf { it.isNotBlank() }
        val isMovie = href.contains("/pelicula/")
        val type = if (isMovie) TvType.AnimeMovie else fallbackType
        val builder: SearchResponse.() -> Unit = {
            if (!poster.isNullOrBlank()) this.posterUrl = poster
        }
        return if (isMovie) newMovieSearchResponse(title, href, type, true, builder)
        else newTvSeriesSearchResponse(title, href, type, true, builder)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = pageUrl(request.data, page)
        Log.d(TAG, "getMainPage ${request.name} page=$page -> $url")
        val doc = getDoc(url)
        if (doc == null) {
            Log.w(TAG, "getMainPage ${request.name} sin HTML")
            return newHomePageResponse(request.name, emptyList(), false)
        }
        val cards = doc.select("article.emp-card")
        val items = cards.mapNotNull { toCard(it) }.distinctBy { it.url }
        val hasNext = cards.size >= 20 || doc.selectFirst("a[rel=next], a.next[href], a[href*='page=${page + 1}']") != null
        Log.d(TAG, "getMainPage ${request.name} cards=${cards.size} items=${items.size} hasNext=$hasNext")
        return newHomePageResponse(request.name, items, hasNext)
    }

    private fun foldText(s: String): String = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")

    override suspend fun search(query: String): List<SearchResponse> {
        Log.d(TAG, "search '$query'")
        val enc = URLEncoder.encode(query, "UTF-8")
        val found = mutableListOf<SearchResponse>()

        val doc = getDoc("$mainUrl/?s=$enc")
        if (doc != null) {
            for (el in doc.select("article.emp-result")) {
                val a = el.selectFirst("h2.emp-result-title a")
                    ?: el.selectFirst("a.emp-result-media[href]") ?: continue
                val href = a.attr("abs:href").takeIf { it.isNotBlank() } ?: continue
                val title = el.selectFirst("h2.emp-result-title")?.text()?.trim()
                    ?: el.selectFirst("img[alt]")?.attr("alt")?.removePrefix("Póster de ")?.trim()
                    ?: continue
                if (title.isBlank()) continue
                val poster = el.selectFirst("a.emp-result-media img[src]")?.attr("abs:src")
                val isMovie = href.contains("/pelicula/")
                val type = if (isMovie) TvType.AnimeMovie else TvType.Anime
                val builder: SearchResponse.() -> Unit = { if (!poster.isNullOrBlank()) this.posterUrl = poster }
                found.add(if (isMovie) newMovieSearchResponse(title, href, type, true, builder)
                          else newTvSeriesSearchResponse(title, href, type, true, builder))
            }
        }

        if (found.isEmpty()) {
            try {
                val resp = app.get(
                    "$mainUrl/wp-json/emperor/v1/search?q=$enc",
                    headers = headers,
                    timeout = 20L
                )
                val arr = try {
                    JSONObject(resp.text).optJSONArray("items") ?: JSONArray()
                } catch (e: Exception) {
                    Log.w(TAG, "search JSON invalido: ${e.message}")
                    JSONArray()
                }
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("title").trim()
                    val href = o.optString("url").trim()
                    if (title.isBlank() || href.isBlank()) continue
                    val thumb = o.optString("thumb").trim()
                    val isMovie = href.contains("/pelicula/") || o.optString("type").contains("Pel")
                    val type = if (isMovie) TvType.AnimeMovie else TvType.Anime
                    val builder: SearchResponse.() -> Unit = { if (thumb.isNotBlank()) this.posterUrl = thumb }
                    found.add(if (isMovie) newMovieSearchResponse(title, href, type, true, builder)
                              else newTvSeriesSearchResponse(title, href, type, true, builder))
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "search API fallo: ${e.message}")
            }
        }

        val tokens = query.split(Regex("\\s+")).map { foldText(it) }.filter { it.length >= 2 }
        val relevant = if (tokens.isEmpty()) found else found.filter { r ->
            val t = foldText(r.name)
            tokens.all { tok -> t.contains(tok) || (tok.length > 3 && t.contains(tok.dropLast(1))) }
        }
        val out = (if (relevant.isNotEmpty()) relevant else found).distinctBy { it.url }
        Log.d(TAG, "search '$query' -> ${out.size}: ${out.take(8).joinToString { it.name }}")
        return out
    }

    private fun posterOf(doc: org.jsoup.nodes.Document): String? {
        val candidates = listOfNotNull(
            doc.selectFirst(".emp-hero-poster img[src]")?.attr("abs:src"),
            doc.selectFirst("img[src*='poster']")?.attr("abs:src"),
            doc.selectFirst("meta[property=og:image]")?.attr("content"),
        )
        return candidates.firstOrNull {
            it.isNotBlank() && !it.contains("anime-latino-icono") && !it.contains("logo")
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        Log.d(TAG, "load $url")
        val doc = getDoc(url) ?: return null

        if (url.contains("/capitulo/")) {
            val title = doc.selectFirst("h1")?.text()?.trim()
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?: url.substringAfterLast("/").replace('-', ' ')
            return newMovieLoadResponse(title, url, TvType.Anime, url) {
                this.posterUrl = posterOf(doc)
            }
        }

        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.removeSuffix(" | Anime-Latino.Com")?.removePrefix("▷ Ver ")?.trim()
            ?: return null
        val poster = posterOf(doc)
        val plot = doc.selectFirst(".emp-seo-body p")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
        val tags = doc.select("a.emp-chip[href*='/genero/']").map { it.text().trim() }.filter { it.isNotBlank() }

        if (url.contains("/pelicula/")) {
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
            }
        }

        val episodes = mutableListOf<Episode>()
        for (li in doc.select("ol.emp-ep-list > li[data-emp-ep]")) {
            val href = li.selectFirst("a[href]")?.attr("abs:href") ?: continue
            val seasonEp = Regex("temporada-(\\d+)-episodio-(\\d+)").find(href)
            val season = seasonEp?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val epNum = seasonEp?.groupValues?.get(2)?.toIntOrNull() ?: (episodes.size + 1)

            val strong = li.selectFirst(".emp-ep-info strong")?.text()?.trim()
            val fromStrong = strong?.replace(
                Regex("^Episodio\\s*\\d+\\s*[–-]\\s*", RegexOption.IGNORE_CASE), ""
            )?.trim()
            val name = when {
                !fromStrong.isNullOrBlank() -> fromStrong
                else -> {
                    val alt = li.selectFirst(".emp-ep-thumb img[alt]")?.attr("alt")?.trim()
                    val fromAlt = alt?.substringAfterLast(":")?.trim()
                    if (!fromAlt.isNullOrBlank() && fromAlt != alt) fromAlt else "Episodio $epNum"
                }
            }
            val epPoster = li.selectFirst(".emp-ep-thumb img[src]")?.attr("abs:src")
            episodes.add(newEpisode(href) {
                this.name = name
                this.season = season
                this.episode = epNum
                if (!epPoster.isNullOrBlank()) this.posterUrl = epPoster
            })
        }
        Log.d(TAG, "load $title episodios=${episodes.size}")
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
        }
    }

    private suspend fun loadExt(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        label: String
    ): Boolean {
        val collected = mutableListOf<ExtractorLink>()
        try {
            loadExtractor(url, referer, subtitleCallback) { link -> collected.add(link) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "loadExtractor $label error: ${e.message}")
        }
        for (link in collected) {
            callback(newExtractorLink(name, "$label [${link.name}]", link.url, link.type) {
                this.referer = link.referer ?: referer
                this.headers = link.headers ?: headers
                this.quality = link.quality
            })
        }
        Log.d(TAG, "loadExt $label -> emitted=${collected.size}")
        return collected.isNotEmpty()
    }

    private suspend fun emitByse(
        url: String,
        hubUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        label: String
    ): Boolean {
        val html = try {
            app.get(url, headers = headers + ("Referer" to hubUrl), timeout = 20L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "byse embed falló: ${e.message}")
            null
        }
        if (html == null || !html.contains("Byse Frontend")) {
            return loadExt(url, hubUrl, subtitleCallback, callback, label)
        }
        return try {
            val hubHost = runCatching { "https://${java.net.URI(hubUrl).host}" }.getOrDefault(mainUrl)
            val sources = ByseHttpExtractor().extract(url, hubUrl, hubHost)
            Log.d(TAG, "byse sources=${sources.size}")
            var found = false
            for (s in sources) {
                for (sub in s.subtitles) subtitleCallback(sub)
                val isHls = s.url.contains(".m3u8")
                callback(newExtractorLink(name, "$label Byse", s.url,
                    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    this.referer = hubHost
                    this.headers = headers + ("Referer" to hubUrl)
                    this.quality = Qualities.Unknown.value
                })
                found = true
            }
            if (!found) loadExt(url, hubUrl, subtitleCallback, callback, label) else true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "byse error: ${e.message}")
            loadExt(url, hubUrl, subtitleCallback, callback, label)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(TAG, "loadLinks $data")
        val doc = getDoc(data) ?: return false

        val servers = mutableListOf<String>()
        val fillers = doc.selectFirst("[data-emp-fillers]")?.attr("data-emp-fillers")
        if (!fillers.isNullOrBlank()) {
            try {
                val arr = JSONArray(fillers.replace("&quot;", "\""))
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim()
                    if (u.startsWith("http") && u !in servers) servers.add(u)
                }
            } catch (e: Exception) {
                Log.w(TAG, "fillers JSON invalido: ${e.message}")
            }
        }
        for (btn in doc.select("button.emp-server[data-src]")) {
            val u = btn.attr("data-src").trim()
            if (u.startsWith("http") && u !in servers) servers.add(u)
        }

        Log.d(TAG, "loadLinks servidores=${servers.size}")
        var found = 0
        for (u in servers) {
            val label = when {
                u.contains("byse") -> "Byse"
                u.contains("playmogo") -> "Playmogo"
                else -> runCatching { java.net.URI(u).host }.getOrDefault("Server")
            }
            val ok = if (u.contains("byse")) {
                emitByse(u, data, subtitleCallback, callback, label)
            } else {
                loadExt(u, data, subtitleCallback, callback, label)
            }
            if (ok) found++
        }
        Log.d(TAG, "loadLinks servidores=${servers.size} emitidos=$found")
        return found > 0
    }
}
