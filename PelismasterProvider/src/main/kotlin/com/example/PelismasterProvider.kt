package com.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URI

data class PmResolvedServer(
    val url: String,
    val type: ExtractorLinkType,
    val quality: Qualities
)

class PelismasterProvider : MainAPI() {

    companion object {
        const val TAG = "PelisMaster"
        const val PLAYER_API = "https://api-encrypted.moviemaster.lat"
        const val MAX_SERVERS = 12
        const val SEARCH_PAGES = 3
    }

    override var mainUrl = "https://pelismaster.com"
    override var name = "PelisMaster"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Cartoon, TvType.AsianDrama)

    override val mainPage = mainPageOf(
        "$mainUrl/series" to "Series",
        "$mainUrl/movies" to "Películas",
        "$mainUrl/movies?sort=trending" to "Tendencias",
        "$mainUrl/series?sort=popular" to "Populares",
        "$mainUrl/movies?sort=release" to "Estrenos",
        "$mainUrl/movies?sort=rating" to "Mejor valoradas",
    )

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    private fun unescape(s: String): String = s
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    private fun cleanTitle(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var t = raw.trim()
        val marks = listOf(" Online Gratis", " online gratis", " - PelisMaster")
        for (m in marks) {
            val i = t.indexOf(m)
            if (i > 0) t = t.substring(0, i)
        }
        if (t.startsWith("Ver ")) t = t.substring(4).trim()
        return t.trim()
    }
    
    private val PROMO_RE = Regex(
        """(?i)^\s*(?:ver|puedes ver|disfruta|mira)\s+.*?\bonline\s+gratis\b.*?\.\s*"""
    )
    
    private fun findLdDescription(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                val type = node.optString("@type", "")
                val d = node.optString("description", "").trim()
                if (d.isNotBlank() &&
                    (type.contains("TVSeries", true) || type.contains("Movie", true) || type.contains("Anime", true))
                ) return d
                for (k in node.keys()) {
                    val found = findLdDescription(node.opt(k)) ?: continue
                    return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findLdDescription(node.opt(i)) ?: continue
                    return found
                }
            }
        }
        return null
    }

    private fun jsonLdDescription(doc: Document): String? {
        for (el in doc.select("script[type=application/ld+json]")) {
            val raw = el.data().trim()
            if (raw.isBlank()) continue
            try {
                val node: Any? = if (raw.startsWith("[")) JSONArray(raw) else JSONObject(raw)
                val found = findLdDescription(node)
                if (!found.isNullOrBlank()) return found
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun cleanPlot(raw: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return PROMO_RE.replace(s, "").trim().takeIf { it.isNotBlank() }
    }

    private fun parseCards(doc: Document): List<SearchResponse> =
        doc.select("a.cd[href]").mapNotNull { a ->
            val href = a.attr("href")
            if (href.isBlank()) return@mapNotNull null
            val title = a.selectFirst("span.cd-t")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val poster = a.selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }
            val url = fixUrl(href)
            if (href.contains("/series/")) {
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
            } else {
                newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1) return null
        return try {
            val doc = app.get(request.data, timeout = 40L).document
            val items = parseCards(doc)
            Log.d(TAG, "getMainPage '${request.name}': ${items.size} items")
            if (items.isEmpty()) null else newHomePageResponse(HomePageList(request.name, items, true), false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "getMainPage fallo: ${e.message}")
            null
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        return try {
            val urls = (1..SEARCH_PAGES).map { p -> "$mainUrl/search?q=${enc(q)}&page=$p" }
            val docs = urls.amap { u -> app.get(u, timeout = 40L).document }
            val out = ArrayList<SearchResponse>()
            val seen = HashSet<String>()
            for (doc in docs) {
                for (c in parseCards(doc)) {
                    if (seen.add(c.url)) out.add(c)
                }
            }
            Log.d(TAG, "search '$q' -> ${out.size}")
            out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "search fallo: ${e.message}")
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val u = url.trim()
        if (u.isBlank()) return null
        return try {
            val doc = app.get(u, timeout = 40L).document
            val title = cleanTitle(
                doc.selectFirst("meta[property=og:title]")?.attr("content")
                    ?: doc.selectFirst("h1")?.text()
            )
            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            val plot = cleanPlot(jsonLdDescription(doc) ?: doc.selectFirst("meta[property=og:description]")?.attr("content"))
            val year = doc.selectFirst("p.meta a[href*='/year/']")?.text()?.trim()?.toIntOrNull()

            if (u.contains("/episode/")) {
                Log.d(TAG, "load episodio '$title'")
                newMovieLoadResponse(title, u, TvType.TvSeries, u) {
                    this.posterUrl = poster
                    this.plot = plot
                }
            } else if (u.contains("/series/")) {
                val eps = loadEpisodes(u, doc)
                Log.d(TAG, "load serie '$title': ${eps.size} episodios")
                newTvSeriesLoadResponse(title, u, TvType.TvSeries, eps) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                }
            } else {
                Log.d(TAG, "load pelicula '$title'")
                newMovieLoadResponse(title, u, TvType.Movie, u) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "load '$u' fallo: ${e.message}")
            null
        }
    }

    private suspend fun loadEpisodes(seriesUrl: String, firstDoc: Document): List<Episode> {
        val start = System.currentTimeMillis()
        val seasonHrefs = firstDoc.select("a[href*='/season/']")
            .map { it.attr("href") }
            .filter { it.isNotBlank() }
            .distinct()
        if (seasonHrefs.isEmpty()) return parseEpisodes(firstDoc, 1)
        
        val pages = seasonHrefs.amap { href ->
            val season = Regex("/season/(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val doc = try {
                if (href == seriesUrl) firstDoc else app.get(fixUrl(href), timeout = 40L).document
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "temporada $season fallo: ${e.message}")
                null
            }
            season to doc
        }
        val eps = ArrayList<Episode>()
        for ((season, doc) in pages) {
            if (doc != null) eps.addAll(parseEpisodes(doc, season))
        }
        Log.d(TAG, "loadEpisodes temporadas=${seasonHrefs.size} episodios=${eps.size} en ${System.currentTimeMillis() - start}ms")
        return eps
    }

    private fun parseEpisodes(doc: Document, season: Int): List<Episode> =
        doc.select("a.ep[href]").mapNotNull { a ->
            val href = a.attr("href")
            val n = Regex("/episode/(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapNotNull null
            val poster = a.selectFirst("span.ep-img img")?.attr("src")
            val label = a.selectFirst("span.ep-t")?.text()?.trim()

            val cleanLabel = label
                ?.replace(Regex("^\\d+(?:[.)]|\\s*-\\s*)\\s*"), "")
                ?.takeIf { it.isNotBlank() }
            val duration = a.selectFirst("span.ep-d")?.text()?.trim()
            newEpisode(fixUrl(href)) {
                this.episode = n
                this.season = season
                this.name = cleanLabel ?: "Episodio $n"
                this.posterUrl = poster
                if (!duration.isNullOrBlank()) {
                    Regex("(\\d+)\\s*h").find(duration)?.groupValues?.get(1)?.toIntOrNull()?.let { h ->
                        this.runTime = h * 60
                    }
                    Regex("(\\d+)\\s*min").find(duration)?.groupValues?.get(1)?.toIntOrNull()?.let { m ->
                        this.runTime = m
                    }
                }
            }
        }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(TAG, "Solicitando links para: $data")
        return try {
            val doc = app.get(data, timeout = 40L).document
            val rawEmbed = doc.selectFirst("[data-embed]")?.attr("data-embed")
            if (rawEmbed.isNullOrBlank()) {
                Log.e(TAG, "No se encontro el player (data-embed)")
                return false
            }
            val embed = unescape(rawEmbed)
            val passUrl = Regex("data-pass=\"([^\"]+)\"").find(embed)?.groupValues?.get(1)
            val src = Regex("src=\"([^\"]+)\"").find(embed)?.groupValues?.get(1)
            if (passUrl.isNullOrBlank() || src.isNullOrBlank()) {
                Log.e(TAG, "Player incompleto (pass/src)")
                return false
            }
            val qs = buildQuery(src)
            if (qs == null) {
                Log.e(TAG, "No se pudo armar la consulta del player: $src")
                return false
            }

            val allServers = LinkedHashMap<String, JSONObject>()
            var pass = ""
            var ordered: List<JSONObject> = emptyList()
            var resolvedList: List<PmResolvedServer?> = emptyList()
            for (round in 0..1) {
                pass = fetchPass(passUrl, data, round > 0)
                if (pass.isBlank()) continue
                val res = fetchServers(qs, pass, data)
                var added = 0
                for (s in res.second) {
                    val key = s.optString("id").ifBlank { s.optString("k") }
                    if (key.isNotBlank() && !allServers.containsKey(key)) {
                        allServers[key] = s
                        added++
                    }
                }
                if (allServers.isEmpty()) {
                    Log.e(TAG, "El API no devolvio servidores (el sitio no los generó para este título)")
                    return false
                }
                ordered = allServers.values
                    .sortedWith(
                        compareBy<JSONObject> { langPriority(it.optString("lang", "")) }
                            .thenBy { if (it.optString("mode", "").equals("directo", true)) 0 else 1 }
                    )
                    .take(MAX_SERVERS)
                resolvedList = ordered.amap { resolveServer(it, data) }
                if (resolvedList.any { it != null }) {
                    Log.d(TAG, "servers ronda ${round + 1}: ${allServers.size} (+$added nuevos), reproducibles=${resolvedList.count { it != null }}")
                    break
                }
                Log.w(TAG, "servers ronda ${round + 1}: ${allServers.size} (+$added nuevos), ninguno reproducible, reintentando")
                if (round < 1) kotlinx.coroutines.delay(3000L)
            }
            var found = false
            var emitted = 0
            var discarded = 0
            for ((i, s) in ordered.withIndex()) {
                if (emitted >= MAX_SERVERS) break
                val r = resolvedList.getOrNull(i) ?: run { discarded++; continue }
                val label = s.optString("name", "Servidor").takeIf { it.isNotBlank() } ?: "Servidor"
                val lang = s.optString("lang", "").takeIf { it.isNotBlank() }
                val name = if (lang != null) "$label [$lang]" else label
                Log.d(TAG, "link: $name (${r.type}, ${r.quality.name})")
                callback(
                    newExtractorLink(name, name, r.url, r.type) {
                        this.quality = r.quality.value
                        this.referer = data
                    }
                )
                found = true
                emitted++
            }
            if (!found && discarded > 0) {
                Log.w(TAG, "ningún servidor verificó (HTTP 502/503 del upstream), sin enlaces")
            }
            Log.d(TAG, "loadLinks -> $found links")
            found
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "loadLinks error: ${e.message}")
            false
        }
    }

    private fun buildQuery(src: String): String? {
        val path = src.substringAfter("/embed/", "").substringBefore("?").trim('/')
        val parts = path.split("/")
        if (parts.size < 2) return null
        val type = parts[0]
        val tmdb = parts[1]
        if (!tmdb.matches(Regex("\\d+"))) return null
        val qs = StringBuilder("tmdb=$tmdb&type=$type")
        if (type == "tv" && parts.size >= 4) {
            qs.append("&season=${parts[2]}&episode=${parts[3]}")
        }
        return qs.toString()
    }

    private suspend fun fetchPass(passUrl: String, referer: String, renew: Boolean): String {
        val url = if (passUrl.startsWith("/")) "$mainUrl$passUrl" else passUrl
        val full = if (renew) {
            if (url.contains("?")) "$url&renew=1" else "$url?renew=1"
        } else {
            url
        }
        return try {
            val body = app.get(
                full,
                referer = referer,
                headers = mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json",
                ),
                timeout = 15L
            ).text
            JSONObject(body).optString("pass", "")
        } catch (e: Exception) {
            Log.w(TAG, "player-pass fallo: ${e.message}")
            ""
        }
    }

    private suspend fun fetchServers(qs: String, pass: String, referer: String): Pair<Int, List<JSONObject>> {
        val url = "$PLAYER_API/servers?$qs" + if (pass.isNotBlank()) "&pass=$pass" else ""
        return try {
            val resp = app.get(url, referer = referer, headers = mapOf("Accept" to "application/json"), timeout = 20L)
            val body = resp.text
            if (resp.code != 200) {
                Log.w(TAG, "servers -> HTTP ${resp.code}: ${body.take(120)}")
                return resp.code to emptyList()
            }
            val arr = try {
                JSONObject(body).optJSONArray("servers")
            } catch (e: Exception) {
                null
            }
            if (arr == null || arr.length() == 0) {
                val pendiente = try {
                    JSONObject(body).optBoolean("pendiente", false)
                } catch (_: Exception) {
                    false
                }
                Log.w(TAG, "servers -> sin lista (pendiente=$pendiente): ${body.take(120)}")
                resp.code to emptyList()
            } else {
                val list = ArrayList<JSONObject>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    list.add(o)
                }
                Log.d(TAG, "servers -> ${list.size} (${list.map { it.optString("lang", "") }.distinct()})")
                resp.code to list
            }
        } catch (e: Exception) {
            Log.e(TAG, "servers fallo: ${e.message}")
            0 to emptyList()
        }
    }

    private fun langPriority(lang: String): Int = when {
        lang.equals("LAT", true) || lang.contains("Latino", true) -> 0
        lang.equals("ESP", true) || lang.contains("Castellano", true) -> 1
        lang.equals("SUB", true) || lang.contains("Subtitul", true) -> 2
        else -> 3
    }

    private suspend fun resolveServer(s: JSONObject, referer: String): PmResolvedServer? {
        val raw = s.optString("video", "")
        if (raw.isBlank()) return null
        val rUrl = if (raw.contains("r=")) raw else "$raw&r=1"
        for (attempt in 0..1) {
            if (attempt > 0) kotlinx.coroutines.delay(attempt * 700L)

            try {
                val resp = app.get(
                    rUrl,
                    referer = referer,
                    headers = mapOf("Accept" to "application/json"),
                    timeout = 20L
                )
                if (resp.code != 200) {
                    Log.w(TAG, "resolve HTTP ${resp.code} (intento ${attempt + 1}/2)")
                } else {
                    val j = try {
                        JSONObject(resp.text)
                    } catch (_: Exception) {
                        null
                    }
                    val url = j?.optString("url", "").orEmpty()
                    if (url.isNotBlank() && !j?.optString("type", "").equals("iframe", true)) {
                        val q = detectQuality(url, referer, true)
                        if (q != null) {
                            val type = if (j?.optString("type", "").equals("hls", true) || url.contains(".m3u8")) {
                                ExtractorLinkType.M3U8
                            } else {
                                ExtractorLinkType.VIDEO
                            }
                            return PmResolvedServer(url, type, q)
                        }
                        Log.w(TAG, "resolve &r=1 sin video real (anuncios), intento ${attempt + 1}/2")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "resolve fallo (${e.javaClass.simpleName}), intento ${attempt + 1}/2")
            }

            for (candidate in listOf(raw, "$raw&r=2")) {
                try {
                    val resp = app.get(
                        candidate,
                        referer = referer,
                        headers = mapOf("Accept" to "*/*"),
                        timeout = 20L
                    )
                    if (resp.code == 200 && resp.text.contains("#EXTM3U")) {
                        val q = detectQuality(candidate, referer, true)
                        if (q != null) {
                            Log.d(TAG, "resolve directo OK (${candidate.substringAfter("video?").take(24)})")
                            return PmResolvedServer(candidate, ExtractorLinkType.M3U8, q)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "resolve directo fallo (${e.javaClass.simpleName})")
                }
            }
            Log.w(TAG, "resolve descartado, intento ${attempt + 1}/2")
        }
        return null
    }

    private suspend fun isAdOnlyPlaylist(body: String, masterUrl: String, referer: String): Boolean {
        fun hasAdSegments(text: String): Boolean =
            text.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .any {
                    it.contains("tiktokcdn", true) || it.contains(".image", true) ||
                        it.contains(".jpg", true) || it.contains(".png", true)
                }

        if (hasAdSegments(body)) return true
        if (!body.contains("#EXT-X-STREAM-INF")) return false
        val ref = body.lines().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return false
        val variantUrl = try {
            URI(masterUrl).resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }
        return try {
            val r = app.get(
                variantUrl,
                referer = referer,
                headers = mapOf("Accept" to "*/*"),
                timeout = 15L
            )
            r.code == 200 && hasAdSegments(r.text)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun detectQuality(videoUrl: String, referer: String, allowAds: Boolean = false): Qualities? {
        if (videoUrl.isBlank()) return null
        for (attempt in 0..1) {
            if (attempt > 0) kotlinx.coroutines.delay(1200L)
            try {
                val resp = app.get(
                    videoUrl,
                    referer = referer,
                    headers = mapOf("Accept" to "*/*"),
                    timeout = 20L
                )
                val body = resp.text
                if (resp.code != 200 || !body.contains("#EXTM3U")) {
                    Log.w(TAG, "servidor caido (${resp.code}), se omite: ${videoUrl.take(70)}")
                    continue
                }
                if (isAdOnlyPlaylist(body, videoUrl, referer)) {
                    if (allowAds) {

                        Log.w(TAG, "playlist de anuncios, se emite para Cronet: ${videoUrl.take(70)}")
                        return Qualities.Unknown
                    }
                    Log.w(TAG, "playlist de anuncios, se omite: ${videoUrl.take(70)}")
                    return null
                }
                val res = Regex("RESOLUTION=(\\d+)x(\\d+)").findAll(body)
                    .map { it.groupValues[2].toIntOrNull() ?: 0 }
                    .maxOrNull() ?: 0
                return when {
                    res >= 2160 -> Qualities.P2160
                    res >= 1440 -> Qualities.P1440
                    res >= 1080 -> Qualities.P1080
                    res >= 720 -> Qualities.P720
                    res >= 480 -> Qualities.P480
                    res >= 360 -> Qualities.P360
                    res >= 240 -> Qualities.P240
                    else -> Qualities.Unknown
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "probe fallo (${e.javaClass.simpleName}), se omite")
            }
        }
        return null
    }
}
