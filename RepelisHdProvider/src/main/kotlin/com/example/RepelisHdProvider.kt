package com.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class RepelisHdProvider : MainAPI() {
    override var mainUrl = "https://repelis-hd.online"
    override var name = "RePelisHD"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Cartoon)

    private val tag = "RepelisHD"
    private val apiOrigin = "https://playlatinsrc.co"
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
    private val siteHeaders = mapOf("User-Agent" to ua, "Accept-Language" to "es-ES,es;q=0.9")

    override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor = okhttp3.Interceptor { chain ->
        val original = chain.request()
        val url = original.url.toString()
        val ref = extractorLink.referer.takeIf { it.startsWith("http") }.orEmpty()
        val host = original.url.host.lowercase()
        val builder = original.newBuilder()
            .header("User-Agent", ua)
            .header("Accept", "*/*")
        if (ref.isNotBlank() && (host.contains("dropcdn") || host.contains("supercdn") || host.contains("doodstream"))) {
            builder.header("Referer", ref)
            builder.header("Origin", ref.trimEnd('/'))
        }
        if (host.contains("vimeos.zip") || host.contains("vimeos.net")) {
            val cred = VimeosAlt.creds[extractorLink.url]
            if (!cred.isNullOrBlank()) builder.header("X-XVS-Playback", cred)
            Log.d(tag, "[intercept] vimeos path=${original.url.encodedPath} cred=${!cred.isNullOrBlank()}")
        }
        val req = builder.build()
        val first = chain.proceed(req)
        Log.d(tag, "[intercept] ${first.code} ${first.header("Content-Type") ?: "?"} $host${original.url.encodedPath}")
        if (first.code != 429 && first.code != 503) return@Interceptor first
        first.close()
        Thread.sleep(1200L)
        val retry = chain.proceed(req)
        Log.d(tag, "[intercept] retry ${retry.code} $host${original.url.encodedPath}")
        retry
    }

    override val mainPage = mainPageOf(
        "/" to "Inicio",
        "/explorar?t=movie&sort=popular" to "Películas populares",
        "/explorar?t=tv&sort=popular" to "Series populares"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) "$mainUrl${request.data}" else "$mainUrl${request.data}&page=$page"
        val doc = getDoc(url) ?: return newHomePageResponse(emptyList(), false)
        val seen = HashSet<String>()
        val all = mutableListOf<SearchResponse>()

        doc.select("article.rp-hero-slide").forEach { hero ->
            val href = hero.selectFirst("a.rp-hero-btn[href]")?.attr("abs:href") ?: return@forEach
            val title = hero.selectFirst("h2.rp-hero-h2")?.text()?.trim() ?: return@forEach
            if (!seen.add(href)) return@forEach
            val poster = hero.selectFirst("img[src]")?.attr("abs:src")
            all.add(newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster })
        }
        doc.select("a.cv[href]").forEach { a ->
            val sr = toCard(a) ?: return@forEach
            if (seen.add(sr.url)) all.add(sr)
        }
        Log.d(tag, "getMainPage ${request.name} items=${all.size}")
        return newHomePageResponse(listOf(HomePageList(request.name, all)), hasNext = all.size >= 20)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = getDoc("$mainUrl/buscar?q=$encoded") ?: return emptyList()
        val stop = setOf("un", "una", "el", "la", "los", "las", "de", "del", "en", "y", "o", "con")
        val tokens = query.trim().lowercase().split(Regex("\\s+"))
            .filter { it.length >= 2 && it !in stop }
        val scored = doc.select("a.cv[href]").mapNotNull { toCard(it) }.map { s ->
            val name = fold(s.name)
            val hits = if (tokens.isEmpty()) 1 else tokens.count { name.contains(fold(it)) }
            s to hits
        }
        val need = minOf(2, tokens.size).coerceAtLeast(1)
        var items = scored.filter { it.second >= need }.sortedByDescending { it.second }.map { it.first }
        if (items.size < 3) items = scored.map { it.first }
        Log.d(tag, "search '$query' -> ${items.size} (site=${scored.size})")
        return items
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = getDoc(url) ?: return null
        val isMovie = url.contains("/ver-pelicula/")
        val rawTitle = doc.selectFirst("div.chh-dati h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" | RePelisHD")?.removePrefix("Ver ")
            ?: return null
        val title = rawTitle.replace(Regex("""\s*online\s+HD\s*$""", RegexOption.IGNORE_CASE), "").trim()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }
        val lds = ldObjects(doc)
        val ld = lds.firstOrNull { it.optString("@type") in listOf("Movie", "TVSeries") }
        val plot = (lds.firstOrNull { it.optString("@type") in listOf("Movie", "TVSeries", "VideoObject") }
            ?.optString("description", "").orEmpty())
            .ifBlank { doc.selectFirst("meta[property=og:description]")?.attr("content")?.substringAfter("gratis en español latino y castellano, sin registro. ") }
            ?.trim()
        val badges = doc.select("ul.chh-badge li").map { it.text().trim() }
        val year = badges.firstOrNull { it.matches(Regex("""\d{4}""")) }?.toIntOrNull()
        val score = badges.firstOrNull { it.contains("/10") }
            ?.substringBefore("/10")?.replace(Regex("""[^\d,.]"""), "")?.replace(',', '.')?.toFloatOrNull()
            ?.let { Score.from10(it) }
        val embedRef = lds.mapNotNull { it.optString("embedUrl").takeIf { s -> s.isNotBlank() } }
            .firstOrNull()
            ?: doc.selectFirst("div.player iframe[src]")?.attr("abs:src")
            ?: Regex("""playlatinsrc\.co/(?:movie|serial)/(tt\d+)""").find(doc.html())?.value
        val tt = Regex("""/(?:movie|serial)/(tt\d+)""").find(embedRef.orEmpty())?.groupValues?.get(1)
        if (tt.isNullOrBlank()) {
            Log.w(tag, "load sin tt en $url")
            return null
        }

        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, """{"tt":"$tt","type":"movie"}""") {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = score
            }
        }

        val initial = rscInitial(doc)
        val mediaId = initial?.optInt("mediaId", 0) ?: 0
        val seasonNums = initial?.optJSONArray("stagioni")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optInt("season_number") }
                .filter { it > 0 }.distinct()
        } ?: emptyList()
        val episodes = mutableListOf<Episode>()
        if (mediaId > 0 && seasonNums.isNotEmpty()) {
            for (s in seasonNums.take(15)) {
                try {
                    val resp = app.get("$mainUrl/api/folgen?m=$mediaId&s=$s",
                        headers = siteHeaders + ("Referer" to url) + ("Accept" to "application/json"),
                        timeout = 15L).text
                    val root = runCatching { JSONObject(resp) }.getOrNull() ?: continue
                    if (!root.optBoolean("ok")) continue
                    val arr = root.optJSONArray("episodi") ?: continue
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val e = o.optInt("episode_number")
                        if (e <= 0 || o.optInt("stream_available", 1) == 0) continue
                        val epName = o.optString("name").trim().ifBlank { "Episodio $e" }
                        val epPoster = o.optString("foto").takeIf { it.startsWith("http") }
                        val epPlot = o.optString("overview").trim().ifBlank { null }
                        episodes.add(newEpisode("""{"tt":"$tt","s":$s,"e":$e}""") {
                            this.name = epName
                            this.season = s
                            this.episode = e
                            this.posterUrl = epPoster
                            this.description = epPlot
                        })
                    }
                } catch (ex: Exception) {
                    if (ex is kotlinx.coroutines.CancellationException) throw ex
                    Log.w(tag, "load folgen s=$s fallo: ${ex.message}")
                }
            }
        }
        if (episodes.isEmpty()) {
            doc.select("ol.ce-lista li a[href*=/temporada-]").forEach { a ->
                val m = Regex("""/temporada-(\d+)/episodio-(\d+)""").find(a.attr("href")) ?: return@forEach
                val s = m.groupValues[1].toIntOrNull() ?: return@forEach
                val e = m.groupValues[2].toIntOrNull() ?: return@forEach
                val epTitle = a.selectFirst(".ce-txt b")?.text()?.trim()
                    ?.replace(Regex("""^\d+x\d+\s*[·•-]\s*"""), "") ?: "Episodio $e"
                episodes.add(newEpisode("""{"tt":"$tt","s":$s,"e":$e}""") {
                    this.name = epTitle.ifBlank { "Episodio $e" }
                    this.season = s
                    this.episode = e
                    this.posterUrl = a.selectFirst(".ce-foto img")?.attr("abs:src")
                })
            }
        }
        val sortedEps = episodes.sortedWith(compareBy<Episode> { it.season ?: 0 }.thenBy { it.episode ?: 0 })
        Log.d(tag, "load SERIE '$title' tt=$tt mediaId=$mediaId temporadas=${seasonNums.size} episodios=${sortedEps.size}")
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, sortedEps) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.score = score
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val info = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val tt = info.optString("tt").ifBlank { return false }
        val isMovie = info.optString("type") == "movie" || !info.has("s")
        val season = info.optInt("s", 1)
        val episode = info.optInt("e", 1)
        var emitted = 0
        val countingCallback: (ExtractorLink) -> Unit = { link ->
            if (link.url.isNotBlank()) {
                emitted++
                callback(link)
            }
        }

        try {
            val pagePath = if (isMovie) "movie/$tt" else "serial/$tt"
            val playerPage = app.get("$apiOrigin/$pagePath", headers = siteHeaders, timeout = 20L).text
            val token = Regex("""token:\s*"([^"]+)""").find(playerPage)?.groupValues?.get(1)
            if (token.isNullOrBlank()) {
                val alt = Regex("""<iframe[^>]*src="([^"]*unlimplay\.com[^"]*)"""").find(playerPage)?.groupValues?.get(1)
                Log.w(tag, "loadLinks sin token tt=$tt len=${playerPage.length} alt=${if (alt.isNullOrBlank()) "ninguna" else "unlimplay (Sitio no autorizado)"}")
                return false
            }
            val body = """{"type":"${if (isMovie) "movie" else "tv"}","id":"$tt","token":"$token"}"""
                .toRequestBody("application/json".toMediaType())
            val resp = app.post(
                "$apiOrigin/api/embed-links",
                requestBody = body,
                headers = siteHeaders + ("Content-Type" to "application/json"),
                timeout = 25L
            ).text
            val root = runCatching { JSONObject(resp) }.getOrNull() ?: return false
            if (!root.optBoolean("ok")) {
                Log.w(tag, "loadLinks API ok=false tt=$tt")
                return false
            }
            val sources = if (isMovie) {
                root.optJSONArray("sources")
            } else {
                val seasons = root.optJSONObject("tv")?.optJSONArray("seasons")
                val se = seasons?.let { findSeason(it, season) }
                val ep = se?.optJSONArray("episodes")?.let { findEpisode(it, episode) }
                ep?.optJSONArray("sources")
            } ?: JSONArray()

            val langOrder = listOf("latino", "castellano", "subtitulado")
            val items = (0 until sources.length()).mapNotNull { sources.optJSONObject(it) }
                .sortedBy { s -> langOrder.indexOf(s.optString("version").lowercase()).let { if (it < 0) 9 else it } }
            Log.d(tag, "loadLinks tt=$tt s=$season e=$episode sources=${items.size}")
            if (items.isEmpty()) {
                Log.w(tag, "loadLinks tt=$tt sin fuentes en playlatinsrc, probando alternativas (videoapi/vimeus)")
                emitAlt(playerPage, tt, isMovie, countingCallback, subtitleCallback)
                return emitted > 0
            }

            for (src in items) {
                val url = src.optString("url").ifBlank { continue }
                val name = src.optString("name", "Source")
                val version = src.optString("version", "").ifBlank { "latino" }.uppercase()
                val label = "$name [$version]"
                when {
                    url.contains("dr0pstream.com") || url.contains("superplayer.ws") ->
                        emitPacked(url, label, countingCallback)
                    url.contains("doodstream.com") ->
                        emitDood(url, label, countingCallback, subtitleCallback)
                    else -> loadExtractor(url, "$apiOrigin/", subtitleCallback, countingCallback)
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(tag, "loadLinks fallo tt=$tt: ${e::class.simpleName}: ${e.message}")
        }
        Log.d(tag, "loadLinks FIN tt=$tt emitidos=$emitted")
        return emitted > 0
    }

    private suspend fun emitAlt(
        playerPage: String,
        tt: String,
        isMovie: Boolean,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val unescape = { s: String -> s.replace("\\/", "/") }
        val videoApi = Regex("""VIDEOAPI_URL\s*=\s*"([^"]+)"""").find(playerPage)
            ?.groupValues?.get(1)?.let(unescape).orEmpty()
        val vimeus = Regex("""VIMEUS_URL\s*=\s*"([^"]+)"""").find(playerPage)
            ?.groupValues?.get(1)?.let(unescape).orEmpty()
        Log.d(tag, "emitAlt tt=$tt videoApi=${videoApi.isNotBlank()} vimeus=${vimeus.isNotBlank()}")
        val apiReferer = "$apiOrigin/${if (isMovie) "movie" else "serial"}/$tt"
        if (videoApi.startsWith("http")) {
            try {
                val html = app.get(videoApi, headers = siteHeaders + ("Referer" to apiReferer), timeout = 20L).text
                val vimeosEmbed = Regex("""<iframe[^>]*src="(https?://vimeos\.net/embed-[^"]+)"""")
                    .find(html)?.groupValues?.get(1)?.let(unescape)
                if (!vimeosEmbed.isNullOrBlank()) {
                    Log.d(tag, "emitAlt videoapi -> vimeos embed")
                    VimeosAlt().getUrl(vimeosEmbed, videoApi, subtitleCallback, callback)
                } else {
                    Log.w(tag, "emitAlt videoapi sin iframe vimeos len=${html.length}")
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(tag, "emitAlt videoapi fallo: ${e.message}")
            }
        }
        if (vimeus.contains("vimeos.net/embed-")) {
            try {
                VimeosAlt().getUrl(vimeus, apiReferer, subtitleCallback, callback)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(tag, "emitAlt vimeus fallo: ${e.message}")
            }
        }
    }

    private fun findSeason(arr: JSONArray, num: Int): JSONObject? {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optInt("season_number") == num) return o
        }
        return null
    }

    private fun findEpisode(arr: JSONArray, num: Int): JSONObject? {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optInt("episode_number") == num) return o
        }
        return null
    }

    private suspend fun emitPacked(
        embedUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val host = runCatching { java.net.URL(embedUrl).host }.getOrNull() ?: return
        val origin = "https://$host/"
        val embedHeaders = mapOf("User-Agent" to ua, "Referer" to "$apiOrigin/")
        try {
            val html = app.get(embedUrl, headers = embedHeaders, timeout = 15L).text
            val m = Regex("""\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
                .find(html) ?: return
            val unpacked = unpackDeanEdwards(m.groupValues[1], m.groupValues[2].toIntOrNull() ?: 36,
                m.groupValues[3].toIntOrNull() ?: 0, m.groupValues[4]) ?: return
            val urls = Regex("""https?://[^"'\s\\]+\.(?:m3u8|mp4)[^"'\s\\]*""")
                .findAll(unpacked).map { it.value }.distinct().toList()
            for (u in urls) {
                callback(newExtractorLink(name, label, u,
                    if (u.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                    this.referer = origin
                    this.headers = mapOf("User-Agent" to ua, "Referer" to origin)
                    this.quality = Qualities.Unknown.value
                })
            }
            Log.d(tag, "emitPacked $label host=$host urls=${urls.size}")
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(tag, "emitPacked $label fallo: ${e.message}")
        }
    }

    private suspend fun emitDood(
        embedUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val origin = "https://${runCatching { java.net.URL(embedUrl).host }.getOrNull() ?: "doodstream.com"}/"
        try {
            val html = app.get(embedUrl, headers = mapOf("User-Agent" to ua), timeout = 15L).text
            val pass = Regex("""\$\.get\('(/pass_md5/[^']+)'""").find(html)?.groupValues?.get(1)
            val token = Regex("""&token=([a-zA-Z0-9]+)&expiry=""").find(html)?.groupValues?.get(1)
            if (pass.isNullOrBlank() || token.isNullOrBlank()) {
                loadExtractor(embedUrl, "$apiOrigin/", subtitleCallback, callback)
                return
            }
            val part = app.get("$origin$pass".replaceFirst("https://https://", "https://"),
                headers = mapOf("User-Agent" to ua, "Referer" to embedUrl, "X-Requested-With" to "XMLHttpRequest"),
                timeout = 15L).text.trim()
            if (part.isBlank() || part == "RELOAD" || !part.startsWith("http")) {
                loadExtractor(embedUrl, "$apiOrigin/", subtitleCallback, callback)
                return
            }
            val rand = (1..10).map { "abcdefghijklmnopqrstuvwxyz0123456789"[(0..35).random()] }.joinToString("")
            val mp4 = "$part$rand?token=$token&expiry=${System.currentTimeMillis()}"
            callback(newExtractorLink(name, label, mp4, ExtractorLinkType.VIDEO) {
                this.referer = embedUrl
                this.headers = mapOf("User-Agent" to ua, "Referer" to embedUrl)
                this.quality = Qualities.Unknown.value
            })
            Log.d(tag, "emitDood $label OK")
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(tag, "emitDood $label fallo: ${e.message}")
            loadExtractor(embedUrl, "$apiOrigin/", subtitleCallback, callback)
        }
    }

    private fun unpackDeanEdwards(packed: String, base: Int, count: Int, dictRaw: String): String? {
        return try {
            val alphabet = "0123456789abcdefghijklmnopqrstuvwxyz"
            val k = dictRaw.split("|").toTypedArray()
            val result = StringBuilder(packed)
            for (idx in count - 1 downTo 0) {
                var n = idx
                var key = ""
                while (true) {
                    key = alphabet[n % base] + key
                    n /= base
                    if (n == 0) break
                }
                val value = k.getOrElse(idx) { "" }
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    val replaced = Regex("""\b${Regex.escape(key)}\b""")
                        .replace(result, Regex.escapeReplacement(value))
                    result.clear()
                    result.append(replaced)
                }
            }
            result.toString().replace("\\'", "'")
        } catch (_: Exception) { null }
    }

    private fun ldObjects(doc: Document): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        for (s in doc.select("script[type=application/ld+json]")) {
            val raw = s.html().trim()
            val arr = runCatching { JSONArray(raw) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
            } else {
                runCatching { out.add(JSONObject(raw)) }
            }
        }
        return out
    }

    private fun rscInitial(doc: Document): JSONObject? {
        val scripts = doc.select("script").joinToString("\n") { it.data() }
        val start = scripts.indexOf("""{\"mediaId\":""")
        if (start < 0) return null
        val chunk = scripts.substring(start).replace("\\\"", "\"").replace("\\\\", "\\")
        var depth = 0
        for (i in chunk.indices) {
            when (chunk[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return runCatching { JSONObject(chunk.substring(0, i + 1)) }.getOrNull()
                }
            }
        }
        return null
    }

    private fun toCard(a: Element): SearchResponse? {
        val href = a.attr("abs:href")
        if (!href.startsWith("$mainUrl/ver-")) return null
        val title = a.attr("title").ifBlank { a.selectFirst(".cv-t")?.text()?.trim() }.orEmpty()
        if (title.isBlank()) return null
        val poster = a.selectFirst("img[src]")?.attr("abs:src")
        val type = if (href.contains("/ver-serie/")) TvType.TvSeries else TvType.Movie
        return if (type == TvType.TvSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    private fun fold(s: String): String = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")

    private suspend fun getDoc(url: String): Document? {
        return try {
            Jsoup.parse(app.get(url, headers = siteHeaders, timeout = 25L).text, url)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(tag, "GET fallo $url -> ${e.message}")
            null
        }
    }
}
