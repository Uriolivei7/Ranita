package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import android.util.Log
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import org.json.JSONObject
import java.util.UUID
import kotlinx.coroutines.CancellationException

class RetrotveProvider : MainAPI() {
    override var mainUrl = "https://retrotve.com"
    override var name = "RetroTVE"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Movie,
        TvType.Cartoon
    )

    override val mainPage = mainPageOf(
        "/category/animacion/?tr_post_type=2" to "Series Animadas",
        "/category/liveaction/" to "Series Live Action",
        "/category/animacion/?tr_post_type=1" to "Películas Animadas",
        "/peliculas/" to "Películas"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) {
            "$mainUrl${request.data}"
        } else {
            "$mainUrl${request.data.removeSuffix("/")}/page/$page/"
        }
        Log.d("RetrotveProvider", "getMainPage: URL = $url")
        
        val document = app.get(url).document
        val home = ArrayList<SearchResponse>()
        val seenLinks = mutableSetOf<String>()
        
        document.select(".TpRwCont .MovieList > li, .TpRwCont .MovieList .TPostMv, section .MovieList > li").forEach { element ->
            val linkElement = element.selectFirst("a[href*='/serie/'], a[href*='/pelicula/']")
            val link = linkElement?.attr("href") ?: return@forEach
            if (seenLinks.contains(link)) return@forEach
            seenLinks.add(link)
            
            val title = element.selectFirst(".Title")?.text() ?: element.selectFirst("h3")?.text() ?: return@forEach
            val poster = fixPosterUrl(element.selectFirst(".Image img")?.attr("src")
                ?: element.selectFirst(".Image img")?.attr("data-src"))
            
            if (title.isNotEmpty() && title.length > 2) {
                val tvType = if (link.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
                home.add(
                    newTvSeriesSearchResponse(title, link, tvType) {
                        this.posterUrl = poster
                    }
                )
            }
        }
        
        Log.d("RetrotveProvider", "getMainPage: found ${home.size} items")
        
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = false
            ),
            hasNext = home.size >= 20
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        Log.d("RetrotveProvider", "search: query = $query")
        val document = app.get("$mainUrl/?s=$query").document
        val results = ArrayList<SearchResponse>()
        val seenLinks = mutableSetOf<String>()
        
        document.select("section .MovieList > li, section .TPostMv, .TpRwCont main .MovieList > li").forEach { element ->
            val link = element.selectFirst("a[href*='/serie/'], a[href*='/pelicula/']")?.attr("href") ?: return@forEach
            
            if (!link.contains("/serie/") && !link.contains("/pelicula/")) return@forEach
            if (seenLinks.contains(link)) return@forEach
            seenLinks.add(link)
            
            val title = element.selectFirst(".Title")?.text() ?: element.selectFirst("h3")?.text() ?: return@forEach
            val poster = fixPosterUrl(element.selectFirst(".Image img")?.attr("src")
                ?: element.selectFirst(".Image img")?.attr("data-src"))
            
            if (title.isEmpty() || title.length < 3) return@forEach
            
            val tvType = if (link.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
            results.add(
                newTvSeriesSearchResponse(title, link, tvType) {
                    this.posterUrl = poster
                }
            )
        }
        Log.d("RetrotveProvider", "search: ${results.size} resultados")
        return results
    }

    private fun extractEpisodePoster(row: Element): String? {
        row.selectFirst(".MvTbImg img")?.let { img ->
            val src = img.attr("src")
            if (src.isNotBlank()) return if (src.startsWith("//")) "https:$src" else src
        }
        row.selectFirst(".MvTbImg span.cnv")?.let { span ->
            val encoded = span.text()
            val decoded = encoded
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
            try {
                val doc = Jsoup.parse(decoded)
                val src = doc.selectFirst("img")?.attr("src")
                if (!src.isNullOrBlank()) return if (src.startsWith("//")) "https:$src" else src
            } catch (_: Exception) {}
        }
        return null
    }

    private fun fixPosterUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return if (url.startsWith("//")) "https:$url" else url
    }

    override suspend fun load(url: String): LoadResponse? {
        Log.d("RetrotveProvider", "load: url = $url")
        val document = app.get(url).document
        
        val title = document.selectFirst("h1.Title, h1")?.text() ?: return null
        val poster = fixPosterUrl(document.selectFirst(".TPost.Single .Image img")?.attr("src")
            ?: document.selectFirst(".TPost.Single .Image img")?.attr("data-src")
            ?: document.selectFirst(".TPostBg img")?.attr("src")
            ?: document.selectFirst("meta[property='og:image']")?.attr("content"))
        val description = document.selectFirst(".Description p")?.text()
        
        val year = document.selectFirst(".Year")?.text()?.filter { it.isDigit() }?.take(4)?.toIntOrNull()
        
        val isMovie = url.contains("/pelicula/")
        
        val episodes = ArrayList<Episode>()
        
        if (!isMovie) {
            document.select(".Wdgt.AABox").forEach { seasonBox ->
                val seasonTitle = seasonBox.selectFirst(".Title.AA-Season span")?.text()
                    ?: seasonBox.selectFirst(".Title")?.text()
                val seasonNum = seasonTitle?.filter { it.isDigit() }?.toIntOrNull() ?: 1
                
                Log.d("RetrotveProvider", "Found season: $seasonNum")
                
                seasonBox.select(".TPTblCn tbody tr").forEach { row ->
                    val episodeUrl = row.selectFirst("a[href*='/seriestv/']")?.attr("href") ?: return@forEach
                    val episodeName = row.selectFirst(".MvTbTtl a")?.text() ?: "Episodio"
                    val episodeNum = row.selectFirst(".Num")?.text()?.toIntOrNull()
                    val posterUrl = extractEpisodePoster(row)
                    
                    episodes.add(newEpisode(episodeUrl) {
                        this.name = episodeName
                        this.episode = episodeNum ?: episodes.size + 1
                        this.season = seasonNum
                        this.posterUrl = posterUrl
                    })
                }
            }
            
            if (episodes.isEmpty()) {
                document.select(".TPTblCn tbody tr").forEach { row ->
                    val episodeUrl = row.selectFirst("a[href*='/seriestv/']")?.attr("href") ?: return@forEach
                    val episodeName = row.selectFirst(".MvTbTtl a")?.text() ?: "Episodio"
                    val episodeNum = row.selectFirst(".Num")?.text()?.toIntOrNull()
                    val posterUrl = extractEpisodePoster(row)
                    
                    episodes.add(newEpisode(episodeUrl) {
                        this.name = episodeName
                        this.episode = episodeNum ?: episodes.size + 1
                        this.posterUrl = posterUrl
                    })
                }
            }
        }
        
        val recommendations = document.select(".TpSbList li, .Relacionados li").mapNotNull { element ->
            val recUrl = element.selectFirst("a[href]")?.attr("href") ?: return@mapNotNull null
            if (!recUrl.contains("/serie/") && !recUrl.contains("/pelicula/")) return@mapNotNull null
            val recTitle = element.selectFirst(".Title")?.text() ?: return@mapNotNull null
            val recPoster = fixPosterUrl(element.selectFirst("img")?.attr("src") ?: element.selectFirst("img")?.attr("data-src"))
            
            val recType = if (recUrl.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
            newTvSeriesSearchResponse(recTitle, recUrl, recType) {
                this.posterUrl = recPoster
            }
        }
        
        return if (isMovie) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.recommendations = recommendations
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.recommendations = recommendations
            }
        }
    }

    private suspend fun extractSendvid(url: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val embedUrl = if (url.contains("/embed/")) url else url.replace("/?", "/embed/?")
            Log.d("RetrotveProvider", "Sendvid: Using custom extractor for: $embedUrl")
            SendvidExtractor().getUrl(embedUrl, referer, subtitleCallback, callback)
        } catch (e: Exception) {
            Log.e("RetrotveProvider", "Sendvid error: ${e.message}")
            e.printStackTrace()
        }
    }

    private suspend fun extractTokyoVideo(url: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val resp = app.get(url, referer = referer)
            val doc = resp.document
            Log.d("RetrotveProvider", "TokyoVideo: code=${resp.code}, len=${doc.html().length}")

            val source = doc.selectFirst("video source[src]")
            if (source != null) {
                val videoUrl = source.attr("src")
                Log.d("RetrotveProvider", "TokyoVideo: found $videoUrl")
                callback(newExtractorLink("TokyoVideo", "TokyoVideo", videoUrl) {
                    this.referer = "https://www.tokyvideo.com/"
                    this.quality = 1080
                })
            } else {
                Log.d("RetrotveProvider", "TokyoVideo: no source found, falling back to loadExtractor")
                loadExtractor(url, referer, subtitleCallback, callback)
            }
        } catch (e: Exception) {
            Log.e("RetrotveProvider", "TokyoVideo error: ${e.message}")
            loadExtractor(url, referer, subtitleCallback, callback)
        }
    }

    private suspend fun extractVkApi(url: String, referer: String, callback: (ExtractorLink) -> Unit): Boolean {
        val ids = Regex("""[?&]oid=(-?\d+)""").find(url)?.groupValues?.get(1)
        val vid = Regex("""[?&]id=(\d+)""").find(url)?.groupValues?.get(1)
        if (ids == null || vid == null) return false
        val vkHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Referer" to "https://vkvideo.ru/",
            "Origin" to "https://vkvideo.ru"
        )
        val streamHeaders = vkHeaders
        return try {
            val embedUrl = "https://vkvideo.ru/video_ext.php?oid=$ids&id=$vid&hd=2&autoplay=1"
            val page = app.get(embedUrl, headers = vkHeaders + ("Referer" to referer), timeout = 15L).text
            val hashes = Regex("""\{"method":"video\.getHashes".*?"response":(\{.*?\})\}""")
                .find(page)?.groupValues?.get(1)
            val viewHash = hashes?.let { runCatching { JSONObject(it).optString("video") }.getOrNull() }
            if (viewHash.isNullOrBlank()) {
                Log.w("RetrotveProvider", "VK API: sin viewHash en embed len=${page.length}")
                return false
            }
            val api = "https://api.vkvideo.ru/method/"
            val tokenResp = app.post(
                "${api}auth.getAnonymToken",
                headers = vkHeaders,
                data = mapOf(
                    "client_id" to "6287487",
                    "client_secret" to "QbYic1K3lEV5kTGiqlq2",
                    "scopes" to "video_anonymous",
                    "device_id" to UUID.randomUUID().toString(),
                    "v" to "5.293"
                ),
                timeout = 15L
            ).text
            val token = JSONObject(tokenResp).optJSONObject("response")?.optString("token").orEmpty()
            if (token.isBlank()) {
                Log.w("RetrotveProvider", "VK API: sin token anonimo: ${tokenResp.take(160)}")
                return false
            }
            val embedResp = app.post(
                "${api}video.getEmbed",
                headers = vkHeaders,
                data = mapOf(
                    "owner_id" to ids,
                    "video_id" to vid,
                    "hash" to viewHash,
                    "access_token" to token,
                    "v" to "5.293",
                    "module" to "embed"
                ),
                timeout = 20L
            ).text
            val video = JSONObject(embedResp).optJSONObject("response")?.optJSONObject("video")
            val files = video?.optJSONObject("files")
            val hls = files?.optString("hls_ondemand").orEmpty()
                .ifBlank { files?.optString("dash_ondemand").orEmpty() }
            val mp4 = files?.optString("mp4_480").orEmpty()
            var emitted = false
            if (hls.startsWith("http")) {
                val type = if (hls.contains(".mpd")) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
                callback(newExtractorLink(name, "$name VK", hls, type) {
                    this.referer = "https://vkvideo.ru/"
                    this.headers = streamHeaders
                    this.quality = Qualities.Unknown.value
                })
                emitted = true
            }
            if (mp4.startsWith("http")) {
                callback(newExtractorLink(name, "$name VK (MP4)", mp4, ExtractorLinkType.VIDEO) {
                    this.referer = "https://vkvideo.ru/"
                    this.headers = streamHeaders
                    this.quality = Qualities.P480.value
                })
                emitted = true
            }
            Log.d("RetrotveProvider", "VK API oid=$ids id=$vid dur=${video?.optInt("duration")} hls=${hls.startsWith("http")} mp4=${mp4.startsWith("http")} emitted=$emitted")
            emitted
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("RetrotveProvider", "VK API fallo: ${e::class.simpleName}: ${e.message}")
            false
        }
    }

    private suspend fun extractVKVideo(url: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val fixedUrl = url.replace("vkvideo.ru", "vk.com")
            if (fixedUrl != url) Log.d("RetrotveProvider", "VKVideo: rewritten $url -> $fixedUrl")
            val resp = app.get(fixedUrl, referer = referer, timeout = 60L)
            val page = resp.text
            Log.d("RetrotveProvider", "VKVideo: code=${resp.code}, page len=${page.length}")
            Log.d("RetrotveProvider", "VKVideo: page sample=${page.take(2000)}")

            var foundAny = false

            val progressive = createVkLink("VKVideo %dp", page, Regex(""""url([0-9]+)"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE), referer, callback) { match ->
                val url2 = match.groupValues[2].replace("\\/", "/").replace("\\u0026", "&")
                Pair(url2, match.groupValues[1].toIntOrNull() ?: 720)
            }

            val hls1 = createVkLink("VKVideo HLS", page, Regex(""""hls_(\w+)"\s*:\s*"([^"]+)""""), referer, callback) { match ->
                val url2 = match.groupValues[2].replace("\\/", "/")
                Pair(url2, 1080)
            }

            val mp4 = createVkLink("VKVideo %dp", page, Regex(""""mp4_(\d+)"\s*:\s*"([^"]+)""""), referer, callback) { match ->
                val url2 = match.groupValues[2].replace("\\/", "/")
                val q = match.groupValues[1].toIntOrNull() ?: 720
                Pair(url2, q)
            }

            val dash1 = createVkLink("VKVideo DASH", page, Regex(""""dash_(\w+)"\s*:\s*"([^"]+)""""), referer, callback) { match ->
                val url2 = match.groupValues[2].replace("\\/", "/")
                Pair(url2, 1080)
            }

            val hls2 = createVkLink("VKVideo HLS", page, Regex(""""hls"\s*:\s*"([^"]+)""""), referer, callback) { match ->
                Pair(match.groupValues[1].replace("\\/", "/"), 1080)
            }

            val dash2 = createVkLink("VKVideo DASH", page, Regex(""""dash"\s*:\s*"([^"]+)""""), referer, callback) { match ->
                Pair(match.groupValues[1].replace("\\/", "/"), 1080)
            }

            val live = createVkLink("VKVideo Live", page, Regex(""""live"\s*:\s*"([^"]+)""""), referer, callback) { match ->
                Pair(match.groupValues[1].replace("\\/", "/"), 1080)
            }

            val videoUrl = createVkLink("VKVideo", page, Regex(""""video_url"\s*:\s*"([^"]+)""""), referer, callback) { match ->
                Pair(match.groupValues[1].replace("\\/", "/"), 720)
            }

            val directHls = createVkLink("VKVideo HLS", page, Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*"""), referer, callback) { match ->
                Pair(match.value.replace("\\/", "/"), 1080)
            }

            val directMp4 = createVkLink("VKVideo", page, Regex("""https?://[^"'\s]+\.mp4[^"'\s]*"""), referer, callback) { match ->
                Pair(match.value.replace("\\/", "/"), 720)
            }

            val dataVideo = createVkLink("VKVideo", page, Regex("""data-video-url\s*=\s*"([^"]+)""""), referer, callback) { match ->
                Pair(match.groupValues[1].replace("\\/", "/"), 720)
            }

            val dataHls = createVkLink("VKVideo HLS", page, Regex("""data-hls\s*=\s*"([^"]+)""""), referer, callback) { match ->
                Pair(match.groupValues[1].replace("\\/", "/"), 1080)
            }

            foundAny = progressive || hls1 || mp4 || dash1 || hls2 || dash2 || live || videoUrl || directHls || directMp4 || dataVideo || dataHls

            if (!foundAny) {
                Log.d("RetrotveProvider", "VKVideo: no URL found, trying loadExtractor ($url)")
                loadExtractor(url, referer, subtitleCallback, callback)
                loadExtractor(fixedUrl, referer, subtitleCallback, callback)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("RetrotveProvider", "VKVideo error: ${e.message}")
            loadExtractor(url, referer, subtitleCallback, callback)
        }
    }

    private suspend fun createVkLink(
        labelFormat: String,
        page: String,
        pattern: Regex,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        extract: (MatchResult) -> Pair<String, Int>
    ): Boolean {
        var found = false
        for (match in pattern.findAll(page)) {
            val (videoUrl, quality) = extract(match)
            if (!videoUrl.startsWith("http")) continue
            val label = if (labelFormat.contains("%d")) {
                labelFormat.replace("%d", quality.toString())
            } else {
                labelFormat
            }
            Log.d("RetrotveProvider", "VKVideo: found $label -> ${videoUrl.take(80)}")
            callback(newExtractorLink("VKVideo", label, videoUrl) {
                this.referer = referer
                this.quality = quality
            })
            found = true
        }
        return found
    }

    private suspend fun emitByse(
        url: String,
        pageUrl: String,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val browserHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Referer" to pageUrl
        )
        val html = try {
            app.get(url, headers = browserHeaders, timeout = 20L).text
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("RetrotveProvider", "[Byse] GET fallo: ${e.message}")
            return false
        }
        if (!html.contains("Byse Frontend", true)) {
            if (html.contains("video not found", true) || html.contains("video record missing", true)) {
                Log.w("RetrotveProvider", "[Byse] video no encontrado en origen, omitido")
            } else {
                Log.d("RetrotveProvider", "[Byse] no es Byse Frontend, probando loadExtractor")
                loadExtractor(url, pageUrl, subtitleCallback, callback)
            }
            return false
        }
        return try {
            val origin = runCatching { "https://${java.net.URI(url).host}" }.getOrDefault(mainUrl)
            val sources = ByseHttpExtractor().extract(url, pageUrl, origin)
            Log.d("RetrotveProvider", "[Byse] sources=${sources.size}")
            var found = false
            for (s in sources) {
                if (s.url.contains(".m3u8") || s.url.contains("master.txt")) {
                    val secs = byseMasterSeconds(s.url, "$origin/")
                    if (secs != null && secs < 180f) {
                        Log.w("RetrotveProvider", "[Byse] preview de ${secs.toInt()}s omitido (video incompleto/anti-leech en origen)")
                        continue
                    }
                }
                for (sub in s.subtitles) subtitleCallback(sub)
                val type = if (s.url.contains(".m3u8") || s.url.contains("master.txt")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                callback(newExtractorLink(name, "$serverName - Byse", s.url, type) {
                    this.referer = "$origin/"
                    this.headers = browserHeaders + ("Referer" to "$origin/")
                    this.quality = Qualities.Unknown.value
                })
                found = true
            }
            if (!found) Log.w("RetrotveProvider", "[Byse] sin fuentes reproducibles (preview o video muerto en origen)")
            found
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("RetrotveProvider", "[Byse] error: ${e.message}")
            false
        }
    }

    private suspend fun byseMasterSeconds(masterUrl: String, referer: String): Float? {
        return try {
            val headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                "Referer" to referer
            )
            var text = app.get(masterUrl, headers = headers, timeout = 8L).text
            val variants = text.lines().filter { it.trim().startsWith("http") }
            if (variants.isEmpty()) {
                val dur = Regex("""#EXTINF:([\d.]+)""").findAll(text).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                if (dur > 0) return dur.toFloat()
                val firstVariant = text.lines().firstOrNull { it.contains("URI=\"http") }
                    ?.let { Regex("""URI="([^"]+)"""").find(it)?.groupValues?.get(1) }
                if (!firstVariant.isNullOrBlank()) {
                    val abs = if (firstVariant.startsWith("http")) firstVariant
                    else java.net.URL(java.net.URL(masterUrl), firstVariant).toString()
                    text = app.get(abs, headers = headers, timeout = 8L).text
                }
            } else {
                val abs = if (variants.first().trim().startsWith("http")) variants.first().trim()
                else java.net.URL(java.net.URL(masterUrl), variants.first().trim()).toString()
                text = app.get(abs, headers = headers, timeout = 8L).text
            }
            val total = Regex("""#EXTINF:([\d.]+)""").findAll(text).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
            if (total > 0) total.toFloat() else null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }

    private suspend fun emitOkruRetro(
        url: String,
        pageUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = Regex("""/(?:videoembed|video)/(\d+)""").find(url)?.groupValues?.get(1) ?: return false
        val embed = "https://ok.ru/videoembed/$id"
        val okHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:135.0) Gecko/20100101 Firefox/135.0",
            "Referer" to "https://ok.ru/",
            "Origin" to "https://ok.ru"
        )
        return try {
            val html = app.get(embed, headers = okHeaders, timeout = 20L).text
                .replace("&quot;", "\"").replace("&amp;", "&").replace("\\u0026", "&").replace("\\/", "/")
            val opts = Regex("""data-options="([^"]+)"""").find(html)?.groupValues?.get(1)?.let {
                it.replace("&quot;", "\"").replace("&amp;", "&").replace("\\u0026", "&").replace("\\/", "/")
            }
            val meta = opts?.let { Regex("""\{[^{}]*"metadata"\s*:\s*\{.*\}\s*\}""").find(it)?.value }
            val hls = Regex(""""hlsManifestUrl"\s*:\s*"([^"]+)"""").find(meta ?: opts ?: html)?.groupValues?.get(1)
            var emitted = false
            if (!hls.isNullOrBlank()) {
                callback(newExtractorLink(name, "$name OK.ru HLS", hls, ExtractorLinkType.M3U8) {
                    this.referer = "https://ok.ru/"
                    this.headers = okHeaders
                    this.quality = Qualities.Unknown.value
                })
                emitted = true
            } else {
                Regex(""""videos"\s*:\s*\[(.*?)\]""", RegexOption.DOT_MATCHES_ALL).find(meta ?: opts ?: html)?.let { arr ->
                    val qualityMap = mapOf("full" to 1080, "hd" to 720, "sd" to 480, "low" to 360, "mobile" to 240)
                    for (m in Regex(""""name"\s*:\s*"([^"]+)"\s*,\s*"url"\s*:\s*"([^"]+)"""").findAll(arr.groupValues[1])) {
                        val u = m.groupValues[2].replace("\\/", "/").replace("\\u0026", "&")
                        if (!u.startsWith("http")) continue
                        callback(newExtractorLink(name, "$name OK.ru ${m.groupValues[1]}", u, ExtractorLinkType.VIDEO) {
                            this.referer = "https://ok.ru/"
                            this.headers = okHeaders
                            this.quality = qualityMap[m.groupValues[1].lowercase()] ?: Qualities.Unknown.value
                        })
                        emitted = true
                    }
                }
            }
            Log.d("RetrotveProvider", "OK.ru id=$id hls=${!hls.isNullOrBlank()} emitted=$emitted")
            emitted
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("RetrotveProvider", "OK.ru id=$id fallo: ${e.message}")
            false
        }
    }

    private suspend fun processPlayerPage(
        playerUrl: String,
        referer: String,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        Log.d("RetrotveProvider", "processPlayerPage: $playerUrl (server: $serverName)")
        
        try {
            val playerResponse = app.get(playerUrl, referer = referer)
            Log.d("RetrotveProvider", "processPlayerPage: code=${playerResponse.code}, url=${playerResponse.url}")
            val playerDoc = playerResponse.document
            Log.d("RetrotveProvider", "processPlayerPage: page title=${playerDoc.title()}, html len=${playerDoc.html().length}")
            
            val iframeCount = playerDoc.select("iframe[src]").size
            Log.d("RetrotveProvider", "Found $iframeCount iframes in player page")
            
            if (iframeCount == 0) {
                Log.d("RetrotveProvider", "No iframes found - checking for alternative content")
                val pageText = playerDoc.html()
                // Check for any video-related content
                val videoSrc = Regex("""https?://[^"'\s]+\.(mp4|m3u8)[^"'\s]*""").findAll(pageText).toList()
                Log.d("RetrotveProvider", "Direct video URLs in page: ${videoSrc.map { it.value }}")
                playerDoc.select("script").forEach { script ->
                    val content = script.html()
                    if (content.contains("player") || content.contains("video") || content.contains("source")) {
                        Log.d("RetrotveProvider", "Relevant script: ${content.take(300)}")
                    }
                }
            }
            
            playerDoc.select("iframe[src]").forEach { iframe ->
                val src = iframe.attr("src") ?: return@forEach
                if (src.isBlank()) return@forEach
                
                val fixedSrc = if (src.startsWith("//")) "https:$src" else src
                Log.d("RetrotveProvider", "Found iframe: $fixedSrc")
                
                when {
                    fixedSrc.contains("sendvid.com") -> {
                        extractSendvid(fixedSrc, playerUrl, subtitleCallback, callback)
                    }
                    fixedSrc.contains("filemoon.") || fixedSrc.contains("filemoon.to") || fixedSrc.contains("byse") -> {
                        Log.d("RetrotveProvider", "-> Filemoon/Byse: $fixedSrc")
                        emitByse(fixedSrc, playerUrl, serverName, subtitleCallback, callback)
                    }
                    fixedSrc.contains("ok.ru") || fixedSrc.contains("odnoklassniki") -> {
                        Log.d("RetrotveProvider", "-> OK.RU: using extractor for: $fixedSrc")
                        emitOkruRetro(fixedSrc, playerUrl, callback)
                    }
                    fixedSrc.contains("vk.com") || fixedSrc.contains("vkvideo") -> {
                        Log.d("RetrotveProvider", "-> VKVideo: using API extractor for: $fixedSrc")
                        if (!extractVkApi(fixedSrc, playerUrl, callback)) {
                            extractVKVideo(fixedSrc, playerUrl, subtitleCallback, callback)
                        }
                    }
                    fixedSrc.contains("tokyvideo.com") -> {
                        Log.d("RetrotveProvider", "-> TokyoVideo: using custom extractor for: $fixedSrc")
                        extractTokyoVideo(fixedSrc, playerUrl, subtitleCallback, callback)
                    }
                    fixedSrc.contains("mega.") || fixedSrc.contains("mega.nz") -> {
                        Log.d("RetrotveProvider", "-> MEGA: extracting via local proxy: $fixedSrc")
                        val megaResult = MegaExtractor.extractMegaUrl(fixedSrc)
                        if (megaResult != null) {
                            val localUrl = megaResult.url
                            Log.d("RetrotveProvider", "-> MEGA proxy URL: $localUrl (port=${megaResult.port})")
                            Log.d("RetrotveProvider", "-> MEGA stream: ${megaResult.stream.writtenBytes.get()}/${megaResult.stream.fileSize} bytes, failed=${megaResult.stream.failed}, complete=${megaResult.stream.downloadComplete.get()}")
                            callback(newExtractorLink(
                                source = "RetroTVE",
                                name = "MEGA",
                                url = localUrl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.referer = playerUrl
                                this.quality = 720
                            })
                            Log.d("RetrotveProvider", "-> MEGA callback emitted successfully")
                        } else {
                            Log.e("RetrotveProvider", "-> MEGA extraction failed")
                        }
                    }
                    fixedSrc.contains("yourupload.com") || fixedSrc.contains("yourupload.") -> {
                        Log.d("RetrotveProvider", "-> YourUpload: using loadExtractor for: $fixedSrc")
                        loadExtractor(fixedSrc, playerUrl, subtitleCallback, callback)
                    }
                    fixedSrc.contains("uqload.") -> {
                        Log.d("RetrotveProvider", "-> Uqload: using loadExtractor for: $fixedSrc")
                        loadExtractor(fixedSrc, playerUrl, subtitleCallback, callback)
                    }
                    fixedSrc.contains("gdriveplayer") -> {
                        Log.d("RetrotveProvider", "-> GDrivePlayer: using loadExtractor for: $fixedSrc")
                        loadExtractor(fixedSrc, playerUrl, subtitleCallback, callback)
                    }
                    fixedSrc.contains("mediafire") -> {
                        Log.d("RetrotveProvider", "-> MediaFire: using loadExtractor for: $fixedSrc")
                        loadExtractor(fixedSrc, playerUrl, subtitleCallback, callback)
                    }
                    else -> {
                        Log.d("RetrotveProvider", "-> Using generic extractor for: $fixedSrc")
                        loadExtractor(fixedSrc, playerUrl, subtitleCallback, callback)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("RetrotveProvider", "processPlayerPage error: ${e.message}")
            e.printStackTrace()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d("RetrotveProvider", "loadLinks: data = $data")

        val document = app.get(data).document
        Log.d("RetrotveProvider", "loadLinks: page title = ${document.title()}")
        
        val trtype = if (data.contains("/pelicula/")) "1" else "2"
        
        Log.d("RetrotveProvider", "Searching for player URLs in episode page")
        
        val allEmbeds = mutableListOf<Pair<String, String>>()
        var correctTrid: String? = null
        
        document.select("iframe[src*='trembed']").forEach { iframe ->
            val src = iframe.attr("src")
            if (src.contains("trembed") && src.contains("trid")) {
                val fixedSrc = if (src.startsWith("//")) "https:$src" else src
                val tridMatch = Regex("""trid=(\d+)""").find(fixedSrc)
                tridMatch?.groupValues?.get(1)?.let { trid ->
                    if (correctTrid == null) {
                        correctTrid = trid
                        Log.d("RetrotveProvider", "Found correct trid from iframe: $trid")
                    }
                }
                allEmbeds.add(fixedSrc to "Iframe")
                Log.d("RetrotveProvider", "Found trembed iframe: $fixedSrc")
            }
        }
        
        document.select(".TPlayerTb[id], .TPlayer[id]").forEach { tab ->
            val tabId = tab.attr("id")
            Log.d("RetrotveProvider", "Checking tab: $tabId, html=${tab.html().take(200)}")
            
            tab.select("iframe[src]").forEach { iframe ->
                val src = iframe.attr("src")
                if (src.contains("retrotve.com") && src.contains("trembed") && src.contains("trid")) {
                    val fixedSrc = if (src.startsWith("//")) "https:$src" else src
                    val tridMatch = Regex("""trid=(\d+)""").find(fixedSrc)
                    tridMatch?.groupValues?.get(1)?.let { trid ->
                        if (correctTrid == null) {
                            correctTrid = trid
                            Log.d("RetrotveProvider", "Found correct trid from tab $tabId: $trid")
                        }
                    }
                    if (!allEmbeds.any { it.first == fixedSrc }) {
                        allEmbeds.add(fixedSrc to tabId)
                        Log.d("RetrotveProvider", "Found trembed iframe in $tabId: $fixedSrc")
                    }
                }
            }
            
            tab.select("div[data-src*='trembed']").forEach { div ->
                val src = div.attr("data-src")
                if (src.contains("trembed") && src.contains("trid")) {
                    val fixedSrc = if (src.startsWith("//")) "https:$src" else src
                    val tridMatch = Regex("""trid=(\d+)""").find(fixedSrc)
                    tridMatch?.groupValues?.get(1)?.let { trid ->
                        if (correctTrid == null) {
                            correctTrid = trid
                            Log.d("RetrotveProvider", "Found correct trid from data-src: $trid")
                        }
                    }
                    if (!allEmbeds.any { it.first == fixedSrc }) {
                        allEmbeds.add(fixedSrc to tabId)
                        Log.d("RetrotveProvider", "Found trembed data-src in $tabId: $fixedSrc")
                    }
                }
            }
        }
        
        if (correctTrid != null) {
            Log.d("RetrotveProvider", "Using correct trid: $correctTrid, trying all trembed options")
            
            for (trembed in 0..5) {
                val playerUrl = "$mainUrl/?trembed=$trembed&trid=$correctTrid&trtype=$trtype"
                if (!allEmbeds.any { it.first.contains("trembed=$trembed&") && it.first.contains("trid=$correctTrid") }) {
                    allEmbeds.add(playerUrl to "Opt${trembed + 1}")
                    Log.d("RetrotveProvider", "Generated trembed $trembed: $playerUrl")
                }
            }
        } else {
            Log.d("RetrotveProvider", "No trid found! Checking page for alternative embeds...")
            document.select("iframe[src]").forEach {
                Log.d("RetrotveProvider", "Page iframe: ${it.attr("src")}")
            }
            document.select("video[src], source[src]").forEach {
                Log.d("RetrotveProvider", "Direct video: ${it.attr("src")}")
            }
        }
        
        val uniqueEmbeds = allEmbeds.distinctBy { it.first }
        Log.d("RetrotveProvider", "Found ${uniqueEmbeds.size} unique embed URLs to process")

        var emitted = 0
        val countingCallback: (ExtractorLink) -> Unit = { link ->
            if (link.url.isNotBlank()) {
                emitted++
                callback(link)
            }
        }
        uniqueEmbeds.forEach { (playerUrl, serverName) ->
            processPlayerPage(playerUrl, data, serverName, subtitleCallback, countingCallback)
        }

        Log.d("RetrotveProvider", "loadLinks FIN total emitidos=$emitted embeds=${uniqueEmbeds.size}")
        return emitted > 0
    }

}

fun getBaseName(url: String): String {
    return url.substringAfter("://").substringBefore("/").substringBefore(".")
}

fun fixHostsLinks(url: String): String {
    return url
        .replaceFirst("https://hglink.to", "https://streamwish.to")
        .replaceFirst("https://swdyu.com", "https://streamwish.to")
        .replaceFirst("https://cybervynx.com", "https://streamwish.to")
        .replaceFirst("https://dumbalag.com", "https://streamwish.to")
        .replaceFirst("https://mivalyo.com", "https://vidhidepro.com")
        .replaceFirst("https://dinisglows.com", "https://vidhidepro.com")
        .replaceFirst("https://dhtpre.com", "https://vidhidepro.com")
        .replaceFirst("https://filemoon.link", "https://filemoon.sx")
        .replaceFirst("https://sblona.com", "https://watchsb.com")
        .replaceFirst("https://lulu.st", "https://lulustream.com")
        .replaceFirst("https://uqload.io", "https://uqload.com")
        .replaceFirst("https://uqload.cx", "https://uqload.com")
        .replaceFirst("https://do7go.com", "https://dood.la")
        .replaceFirst("https://short.ink/", "https://")
}