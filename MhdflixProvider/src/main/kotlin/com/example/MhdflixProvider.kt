package com.example

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup

class MhdflixProvider : MainAPI() {
    companion object {
        var pluginContext: Context? = null
    }

    override var mainUrl = "https://ww2.mhdflix.com"
    override var name = "MHDFLIX"
    override val hasMainPage = true
    override var lang = "mx"
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.AsianDrama)

    private val baseHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "es-ES,es;q=0.9,en;q=0.8",
        "Referer" to "$mainUrl/"
    )

    private fun fixUrlPath(path: String?): String {
        if (path.isNullOrBlank() || path.contains("undefined")) return ""
        val actualPath = if (path.startsWith("/_next/image")) {
            try {
                val query = path.substringAfter("?")
                val params = query.split("&").associate {
                    val parts = it.split("=", limit = 2)
                    if (parts.size == 2) parts[0] to java.net.URLDecoder.decode(parts[1], "UTF-8")
                    else parts[0] to ""
                }
                params["url"] ?: path
            } catch (_: Exception) { path }
        } else path
        return if (actualPath.startsWith("http")) actualPath
        else "https://image.tmdb.org/t/p/w500$actualPath"
    }

    override val mainPage = mainPageOf(
        "tv" to "Series Recientes",
        "anime" to "Animes Recientes",
        "dorama" to "Doramas Recientes",
        "movie" to "Películas Recientes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        Log.d("Mhdflix-MainPage", "=== getMainPage START ===")
        Log.d("Mhdflix-MainPage", "request.name: ${request.name}, category: ${request.data}")

        val tvType = when (request.data) {
            "movie" -> TvType.Movie
            "anime" -> TvType.Anime
            "dorama" -> TvType.AsianDrama
            else -> TvType.TvSeries
        }

        return try {
            val apiPath = when (request.data) {
                "movie" -> "/api/medias?type=movie&page=$page&limit=25"
                "anime" -> "/api/medias?type=tv&page=$page&limit=25&category=anime"
                "dorama" -> "/api/medias?type=tv&page=$page&limit=25&category=dorama"
                else -> "/api/medias?type=tv&page=$page&limit=25"
            }

            val url = "$mainUrl$apiPath"
            val referer = when (request.data) {
                "movie" -> "$mainUrl/movies"
                "anime" -> "$mainUrl/tvs/category/anime"
                "dorama" -> "$mainUrl/tvs/category/dorama"
                else -> "$mainUrl/tvs"
            }

            Log.d("Mhdflix-MainPage", "Fetching: $url")

            val response = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to baseHeaders.getValue("User-Agent"),
                    "Referer" to referer,
                    "Accept" to "application/json, text/plain, */*"
                )
            ).text

            val apiResponse = tryParseJson<MediasApiResponse>(response)
            val items = apiResponse?.data ?: emptyList()

            Log.d("Mhdflix-MainPage", "Got ${items.size} items for ${request.data}")

            val searchResponses = items.mapNotNull { item ->
                val title = item.title ?: return@mapNotNull null
                val id = item.id ?: return@mapNotNull null
                val type = item.type ?: "tv"
                val slug = item.slug ?: return@mapNotNull null
                val url = if (type == "movie") "$mainUrl/movies/$id/$slug" else "$mainUrl/tvs/$id/$slug"

                Log.d("Mhdflix-MainPage", "  Item: title='$title', genres=${item.genre}")

                newMovieSearchResponse(title, url, if (type == "movie") TvType.Movie else tvType) {
                    this.posterUrl = fixUrlPath(item.poster)
                }
            }

            if (searchResponses.isEmpty()) null
            else {
                newHomePageResponse(
                    list = HomePageList(request.name, searchResponses),
                    hasNext = apiResponse?.totalPage?.let { it > page } ?: false
                )
            }
        } catch (e: Exception) {
            Log.e("Mhdflix-MainPage", "Error: ${e.message}")
            null
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        Log.d("Mhdflix-Search", "=== search START - query: '$query' ===")
        
        val searchUrl = "$mainUrl/api/search?query=${query.replace(" ", "+")}&page=1&limit=25"
        Log.d("Mhdflix-Search", "API URL: $searchUrl")
        
        return try {
            val response = app.get(
                searchUrl,
                headers = mapOf(
                    "User-Agent" to baseHeaders.getValue("User-Agent"),
                    "Referer" to "$mainUrl/search?q=${query.replace(" ", "%20")}",
                    "Accept" to "application/json, text/plain, */*"
                )
            ).text
            
            Log.d("Mhdflix-Search", "Response: ${response.take(500)}")
            
            val searchResponse = parseJson<SearchApiResponse>(response)
            val results = searchResponse.data.mapNotNull { item ->
                val slug = item.slug ?: item.title?.lowercase()?.replace(Regex("[^a-z0-9]+"), "-")?.trim('-') ?: return@mapNotNull null
                val type = item.type ?: "tv"
                val url = if (type == "movie") "$mainUrl/movies/${item.id}/$slug" else "$mainUrl/tvs/${item.id}/$slug"
                val tvType = if (type == "movie") TvType.Movie else TvType.TvSeries
                
                Log.d("Mhdflix-Search", "  Result: title='${item.title}', poster='${item.poster}', url='$url'")
                
                newMovieSearchResponse(item.title ?: "", url, tvType) {
                    this.posterUrl = fixUrlPath(item.poster)
                }
            }
            
            Log.d("Mhdflix-Search", "=== search END - returning ${results.size} results ===")
            results
        } catch (e: Exception) {
            Log.e("Mhdflix-Search", "Error: ${e.message}", e)
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        Log.d("Mhdflix-Load", "=== load START - url: $url ===")
        
        if (url.contains("/episode/")) {
            return loadEpisodePage(url)
        }

        val html = app.get(url, headers = baseHeaders).text
        Log.d("Mhdflix-Load", "HTML length: ${html.length}")

        val doc = Jsoup.parse(html)
        
        val title = doc.selectFirst("meta[property='og:title']")?.attr("content")
            ?: doc.selectFirst("title")?.text()?.substringBefore("|")?.trim()
            ?: "Sin título"
        
        val poster = doc.selectFirst("meta[property='og:image']")?.attr("content") ?: ""
        val description = doc.selectFirst("meta[property='og:description']")?.attr("content")
            ?: doc.selectFirst("meta[name='description']")?.attr("content")
            ?: ""
        
        val idFromUrl = Regex("""/(?:movies|tvs)/(\d+)/""").find(url)?.groupValues?.get(1)?.toLongOrNull()
        val typeFromUrl = if (url.contains("/movies/")) "movie" else "tv"

        val score = doc.selectFirst("div.rounded-full.border-4 span")?.text()?.toIntOrNull()
        val year = doc.select("div.flex.flex-row.gap-2 p.text-sm.text-gray-500").firstOrNull { it.text().contains(Regex("""\d{4}""")) }?.text()?.substringBefore("-")?.takeIf { it.length == 4 }?.toIntOrNull()
        val genresFromPage = try {
            val h1 = doc.selectFirst("h1.text-3xl, h1")
            val infoRow = h1?.nextElementSibling()
            infoRow?.select("div.flex-wrap a[href^='/genres?genre=']")?.mapNotNull { it.text().takeIf { t -> t.isNotBlank() } }?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) { null }

        Log.d("Mhdflix-Load", "title: $title, poster: $poster, idFromUrl: $idFromUrl, type: $typeFromUrl, score: $score, year: $year, genres: $genresFromPage")

        val tvType = if (typeFromUrl == "movie") TvType.Movie else TvType.TvSeries

        val apiTags = try {
            val genreResponse = app.get(
                "$mainUrl/api/search?query=$idFromUrl&page=1&limit=1",
                headers = mapOf(
                    "User-Agent" to baseHeaders.getValue("User-Agent"),
                    "Referer" to url,
                    "Accept" to "application/json, text/plain, */*"
                )
            ).text
            val genreData = tryParseJson<SearchApiResponse>(genreResponse)
            genreData?.data?.firstOrNull { it.id == idFromUrl }?.genre?.mapNotNull { it }?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.d("Mhdflix-Load", "Failed to fetch genres: ${e.message}")
            null
        }
        val tags = genresFromPage ?: apiTags

        val recommendations = doc.select("h2:containsOwn(Recomendaciones) + div.grid > div.relative > a")
            .mapNotNull { card ->
                val href = card.attr("href")
                if (href.isBlank() || !href.startsWith("/")) return@mapNotNull null
                
                val link = "$mainUrl$href"
                val img = card.selectFirst("img")
                val poster = img?.attr("src") ?: ""
                val recTitle = img?.attr("alt") ?: ""
                val recType = if (href.startsWith("/movies/")) TvType.Movie else TvType.TvSeries
                
                Log.d("Mhdflix-Load", "  Rec: title='$recTitle', poster='$poster', link='$link'")
                
                newMovieSearchResponse(recTitle, link, recType) {
                    this.posterUrl = fixUrlPath(poster)
                }
            }.take(20)
        
        Log.d("Mhdflix-Load", "Total recommendations: ${recommendations.size}")

        if (tvType == TvType.Movie) {
            return newMovieLoadResponse(title, url, TvType.Movie, idFromUrl.toString()) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
                this.recommendations = recommendations
                this.score = score?.let { Score.from10(it) }
                if (year != null) this.year = year
            }
        } else {
            val episodes = loadEpisodesFromApi(idFromUrl, url)
            
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = description
                    this.tags = tags
                    this.recommendations = recommendations
                    this.score = score?.let { Score.from10(it) }
                    if (year != null) this.year = year
                }
            }
            
            Log.d("Mhdflix-Load", "No episodes found via API, returning single episode placeholder")
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, listOf(newEpisode(url) {
                this.name = title
            })) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
                this.recommendations = recommendations
                this.score = score?.let { Score.from10(it) }
                if (year != null) this.year = year
            }
        }
    }

    private suspend fun loadEpisodesFromApi(tvId: Long?, tvUrl: String): List<Episode> {
        if (tvId == null) return emptyList()
        
        Log.d("Mhdflix-Load", "Fetching seasons for TV ID: $tvId")
        
        val seasonsHeaders = mapOf(
            "User-Agent" to baseHeaders.getValue("User-Agent"),
            "Referer" to "$mainUrl/",
            "Accept" to "application/json, text/plain, */*"
        )
        
        val seasonsResponse = try {
            val res = app.get("$mainUrl/api/series/$tvId/seasons", headers = seasonsHeaders).text
            Log.d("Mhdflix-Load", "Seasons response: ${res.take(300)}")
            tryParseJson<SeasonsApiResponse>(res)
        } catch (e: Exception) {
            Log.e("Mhdflix-Load", "Failed to fetch seasons: ${e.message}")
            null
        }
        
        if (seasonsResponse?.data.isNullOrEmpty()) {
            Log.d("Mhdflix-Load", "No seasons found")
            return emptyList()
        }
        
        val episodes = mutableListOf<Episode>()
        
        for (season in seasonsResponse.data) {
            val seasonId = season.id ?: continue
            val seasonNum = season.seasonNumber ?: continue
            
            Log.d("Mhdflix-Load", "Fetching episodes for season $seasonNum (id=$seasonId)")
            
            val episodesHeaders = mapOf(
                "User-Agent" to baseHeaders.getValue("User-Agent"),
                "Referer" to "$tvUrl?seasson=$seasonId",
                "Accept" to "application/json, text/plain, */*"
            )
            
            var page = 1
            var hasMore = true
            
            while (hasMore) {
                try {
                    val epUrl = "$mainUrl/api/series/season/$seasonId/episodes?page=$page"
                    Log.d("Mhdflix-Load", "  Requesting: $epUrl with Referer: ${episodesHeaders["Referer"]}")
                    val res = app.get(epUrl, headers = episodesHeaders).text
                    Log.d("Mhdflix-Load", "  Response: ${res.take(200)}")
                    
                    val epResponse = tryParseJson<EpisodesApiResponse>(res)
                    val seasonEpisodes = epResponse?.data ?: emptyList()
                    
                    Log.d("Mhdflix-Load", "  Season $seasonNum page $page: ${seasonEpisodes.size} episodes")
                    
                    for (ep in seasonEpisodes) {
                        val epId = ep.idEpisodios ?: continue
                        val epNum = ep.numEpisode ?: continue
                        val epTitle = ep.title?.takeIf { it.isNotBlank() } ?: "Episodio $epNum"
                        val epPoster = ep.posterPath?.takeIf { it.isNotBlank() }?.let { fixUrlPath(it) } ?: "$mainUrl/_next/image?url=%2Fnone-image.png&w=640&q=75"
                        
                        episodes.add(newEpisode("$mainUrl/tvs/episode/$epId") {
                            this.name = epTitle
                            this.season = seasonNum
                            this.episode = epNum
                            this.posterUrl = epPoster
                            this.description = ep.overview?.takeIf { it.isNotBlank() }
                        })
                    }
                    
                    hasMore = seasonEpisodes.isNotEmpty() && seasonEpisodes.size >= 20
                    page++
                } catch (e: Exception) {
                    Log.e("Mhdflix-Load", "Failed to fetch episodes page $page: ${e.message}")
                    hasMore = false
                }
            }
        }
        
        Log.d("Mhdflix-Load", "Total episodes loaded: ${episodes.size}")
        return episodes
    }

    private suspend fun loadEpisodePage(url: String): LoadResponse? {
        Log.d("Mhdflix-EpPage", "=== loadEpisodePage - url: $url ===")
        
        val epId = Regex("""/episode/(\d+)""").find(url)?.groupValues?.get(1)
        val epUrl = "$mainUrl/api/links?id=$epId&type=episode"
        
        var episodeTitle: String
        var description: String
        var poster: String
        
        try {
            val html = app.get(url, headers = baseHeaders).text
            val doc = Jsoup.parse(html)
            episodeTitle = doc.selectFirst("meta[property='og:title']")?.attr("content")
                ?: doc.selectFirst("title")?.text()?.substringBefore("|")?.trim()
                ?: "Episodio $epId"
            description = doc.selectFirst("meta[property='og:description']")?.attr("content") ?: ""
            poster = doc.selectFirst("meta[property='og:image']")?.attr("content") ?: ""
        } catch (e: Exception) {
            episodeTitle = "Episodio $epId"
            description = ""
            poster = ""
        }
        
        Log.d("Mhdflix-EpPage", "episodeTitle: $episodeTitle, epId: $epId")

        val serieMatch = Regex("""/tvs/(\d+)/([^/]+)""").find(url)
        val serieUrl = if (serieMatch != null) "$mainUrl/tvs/${serieMatch.groupValues[1]}/${serieMatch.groupValues[2]}" else url

        return newTvSeriesLoadResponse(episodeTitle, serieUrl, TvType.TvSeries, listOf(newEpisode(url) {
            this.name = episodeTitle
            this.season = 1
            this.episode = 1
            this.description = description.takeIf { it.isNotBlank() }
            this.posterUrl = poster
        })) {
            this.posterUrl = poster
            this.plot = description.takeIf { it.isNotBlank() }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d("Mhdflix-Links", "=== loadLinks START - data: $data ===")
        
        val contentInfo = extractContentInfo(data)
        if (contentInfo == null) {
            Log.e("Mhdflix-Links", "Could not extract ID from: $data")
            return false
        }
        
        val (id, type) = contentInfo
        val apiUrl = "$mainUrl/api/links?id=$id&type=$type"
        Log.d("Mhdflix-Links", "API URL: $apiUrl")
        
        return try {
            val response = app.get(
                apiUrl,
                headers = mapOf(
                    "User-Agent" to baseHeaders.getValue("User-Agent"),
                    "Referer" to data,
                    "Accept" to "application/json, text/plain, */*"
                )
            ).text
            
            Log.d("Mhdflix-Links", "Response: $response")
            
            when {
                response.trim().startsWith("[") -> {
                    val links = parseJson<List<ApiLink>>(response)
                    processApiLinks(links, data, subtitleCallback, callback)
                }
                response.trim().startsWith("{") -> {
                    val singleLink = tryParseJson<ApiLink>(response)
                    if (singleLink != null) {
                        processApiLinks(listOf(singleLink), data, subtitleCallback, callback)
                    } else {
                        false
                    }
                }
                else -> {
                    val doc = Jsoup.parse(response)
                    val iframes = doc.select("iframe[src]")
                    var found = false
                    for (iframe in iframes) {
                        val src = iframe.attr("src")
                        if (src.isNotBlank() && !src.contains("undefined")) {
                            loadExtractor(fixUrl(src), data, subtitleCallback, callback)
                            found = true
                        }
                    }
                    found
                }
            }
        } catch (e: Exception) {
            Log.e("Mhdflix-Links", "API error: ${e.message}", e)
            val html = app.get(data, headers = baseHeaders).text
            val doc = Jsoup.parse(html)
            var found = false
            for (iframe in doc.select("iframe[src]")) {
                val src = iframe.attr("src")
                if (src.isNotBlank() && !src.contains("undefined")) {
                    loadExtractor(fixUrl(src), data, subtitleCallback, callback)
                    found = true
                }
            }
            found
        }
    }

    @Suppress("DEPRECATION")
    private fun createExtractorLink(
        source: String,
        name: String,
        url: String,
        referer: String?,
        quality: Int?,
        type: ExtractorLinkType?
    ): ExtractorLink {
        return ExtractorLink(
            source = source,
            name = name,
            url = url,
            referer = referer?.takeIf { it.isNotBlank() } ?: "",
            quality = quality ?: Qualities.Unknown.value,
            type = type ?: ExtractorLinkType.VIDEO
        )
    }

    private fun isDirectMediaUrl(url: String): Boolean {

        val lower = url.lowercase()
        if (lower.contains("/e/") || lower.contains("/v/") || lower.contains("/embed")) return false
        val path = url.substringAfter("://").substringAfter("/")
        return path.contains(".mp4", ignoreCase = true) ||
               path.contains(".m3u8", ignoreCase = true) ||
               path.contains(".mkv", ignoreCase = true) ||
               path.contains(".webm", ignoreCase = true) ||
               path.contains(".ts", ignoreCase = true) ||
               path.contains(".avi", ignoreCase = true) ||
               path.contains("streamtape", ignoreCase = true)
    }

    private fun isMediaCandidate(cand: String, pageUrl: String): Boolean {
        val c = cand.trimEnd('/')
        if (c.equals(pageUrl.trimEnd('/'), ignoreCase = true)) return false
        val cl = c.lowercase()
        if (cl.contains("/e/") || cl.contains("/v/") || cl.contains("/embed")) return false
        return true
    }

    private suspend fun tryStreamTapeExtract(
        url: String,
        referer: String,
        languageName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val html = app.get(url, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                "Referer" to referer,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            ), timeout = 15L).text
            val m = Regex("""["']((?:https?://[^"'<>]+)?/?get_video\?[^"'<>\s]+)["']""").find(html)
                ?: run {
                    Log.w("Mhdflix-Links", "[StreamTape] sin get_video en $url")
                    return false
                }
            var videoUrl = m.groupValues[1].replace("\\/", "/").replace("&amp;", "&").trim()
            if (videoUrl.startsWith("/")) videoUrl = "https://streamtape.com$videoUrl"
            if (!videoUrl.startsWith("http")) return false
            Log.d("Mhdflix-Links", "[StreamTape] get_video -> ${videoUrl.take(120)}")
            callback(newExtractorLink("MHDFLIX", "StreamTape - $languageName", videoUrl, ExtractorLinkType.VIDEO) {
                this.referer = url
                this.headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                    "Referer" to url,
                )
            })
            true
        } catch (e: Exception) {
            Log.w("Mhdflix-Links", "[StreamTape] error: ${e.message}")
            false
        }
    }

    private fun fixEmbedUrl(url: String): String {

        return url
            .replaceFirst("https://hglink.to", "https://streamwish.to")
            .replaceFirst("https://swdyu.com", "https://streamwish.to")
            .replaceFirst("https://bysedikamoum.com", "https://filemoon.sx")
            .replaceFirst("https://filemoon.link", "https://filemoon.sx")
    }

    private fun unpackDeanEdwards(packed: String, base: Int, count: Int, dictRaw: String): String? {
        return try {
            val k = dictRaw.split("|").toTypedArray()
            val result = StringBuilder(packed)

            for (idx in count - 1 downTo 0) {
                val key = idx.toString(base)
                val value = k.getOrElse(idx) { "" }
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    val replaced = Regex("\\b${Regex.escape(key)}\\b").replace(result, Regex.escapeReplacement(value))
                    result.clear()
                    result.append(replaced)
                }
            }
            result.toString().replace("\\'", "'")
        } catch (_: Exception) { null }
    }

    private fun isVidHideFamily(url: String): Boolean {
        val h = try { java.net.URL(url).host.lowercase() } catch (_: Exception) { "" }
        return h.contains("vidhide") || h.contains("filelions") ||
            h.contains("minochinos") || h.contains("mivalyo") ||
            h.contains("dinisglows") || h.contains("dhtpre") || h.contains("morencius")
    }

    private fun parseHlsLinksMap(unpacked: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        Regex("""links\s*[=:]\s*\{([^}]+)\}""", RegexOption.DOT_MATCHES_ALL).find(unpacked)?.let { block ->
            Regex(""""(hls\d)"\s*:\s*"([^"]+)"""").findAll(block.groupValues[1]).forEach { m ->
                out[m.groupValues[1]] = m.groupValues[2]
            }
        }
        if (out.isEmpty()) {
            Regex(""""(hls\d)"\s*:\s*"([^"]+)"""").findAll(unpacked).forEach { m ->
                out[m.groupValues[1]] = m.groupValues[2]
            }
        }
        return out
    }

    private suspend fun tryVidHideProMh(
        url: String,
        referer: String,
        languageName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        try {
            Log.d("Mhdflix-Links", "[VH-Pro] trying $url")
            val headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                "Accept" to "*/*",
                "Referer" to referer,
            )
            val res = app.get(url, headers = headers, timeout = 20L)
            if (!res.isSuccessful) {
                Log.w("Mhdflix-Links", "[VH-Pro] HTTP ${res.code}")
                return 0
            }
            val html = res.text

            var linksMap: Map<String, String>? = null
            val packerRegex = Regex("""\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
            for (pm in packerRegex.findAll(html)) {
                val decoded = unpackDeanEdwards(
                    pm.groupValues[1],
                    pm.groupValues[2].toIntOrNull() ?: 36,
                    pm.groupValues[3].toIntOrNull() ?: 0,
                    pm.groupValues[4]
                ) ?: continue
                val found = parseHlsLinksMap(decoded)
                if (found.isNotEmpty()) {
                    linksMap = found
                    break
                }
            }
            if (linksMap.isNullOrEmpty()) {
                Log.w("Mhdflix-Links", "[VH-Pro] sin links{hls} en $url")
                return 0
            }

            val preferOrder = listOf("hls2", "hls3", "hls4")
            val orderedKeys = preferOrder.filter { linksMap.containsKey(it) } +
                linksMap.keys.filter { it !in preferOrder }

            data class Variant(val key: String, val url: String)
            val resolved = orderedKeys.mapNotNull { key ->
                var u = linksMap[key] ?: return@mapNotNull null
                if (u.startsWith("//")) u = "https:$u"
                val embedOrigin = Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.get(1)
                    ?: "https://vidhidepro.com"
                if (u.startsWith("/")) u = "$embedOrigin$u"
                if (!u.startsWith("http")) return@mapNotNull null
                Variant(key, u)
            }
            if (resolved.isEmpty()) return 0

            val probeHeaders = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                "Referer" to url,
            )
            val reachable = java.util.Collections.synchronizedSet(mutableSetOf<Variant>())
            val redirectReachable = java.util.Collections.synchronizedSet(mutableSetOf<Variant>())
            val redirectFallback = java.util.Collections.synchronizedSet(mutableSetOf<Variant>())
            coroutineScope {
                resolved.map { v ->
                    async {
                        try {

                            val r = app.get(v.url, headers = probeHeaders, timeout = 10L, allowRedirects = false)
                            val code = r.code
                            if (code in 200..299) {
                                val ok = r.text.trimStart().startsWith("#EXTM3U")
                                Log.d("Mhdflix-Links", "[VH-Pro] probe ${v.key} -> $code m3u8=$ok")
                                if (ok) reachable.add(v)
                            } else if (code in 300..399) {
                                val target = r.headers["Location"]?.let {
                                    runCatching { java.net.URL(java.net.URL(v.url), it).toString() }.getOrNull()
                                }
                                var targetOk = false
                                if (!target.isNullOrBlank() && target != v.url) {
                                    val tr = app.get(target, headers = probeHeaders, timeout = 10L, allowRedirects = false)
                                    val tok = tr.code in 200..299 && tr.text.trimStart().startsWith("#EXTM3U")
                                    Log.d("Mhdflix-Links", "[VH-Pro] probe ${v.key} redirect -> ${tr.code} m3u8=$tok ${target.take(100)}")
                                    if (tok) {
                                        redirectReachable.add(Variant(v.key, target))
                                        targetOk = true
                                    }
                                }
                                if (!targetOk) redirectFallback.add(v)
                            } else {
                                Log.d("Mhdflix-Links", "[VH-Pro] probe ${v.key} -> $code")
                            }
                        } catch (_: Exception) { }
                    }
                }.awaitAll()
            }
            val reachableOrdered = orderedKeys.mapNotNull { k -> reachable.firstOrNull { it.key == k } }
            val toEmit = if (reachableOrdered.isNotEmpty()) {

                reachableOrdered
            } else {
                val redirected = orderedKeys.mapNotNull { k -> redirectReachable.firstOrNull { it.key == k } } +
                    orderedKeys.mapNotNull { k -> redirectFallback.firstOrNull { it.key == k } }
                if (redirected.isNotEmpty()) {
                    Log.d("Mhdflix-Links", "[VH-Pro] solo variantes redirigidas disponibles (${redirected.size})")
                    redirected
                } else {
                    Log.w("Mhdflix-Links", "[VH-Pro] ningún master responde, emitiendo todos igual")
                    resolved
                }
            }

            val vidHeaders = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                "Referer" to url,
                "Origin" to url.substringBeforeLast("/"),
            )
            for (v in toEmit) {
                Log.d("Mhdflix-Links", "[VH-Pro] emit ${v.key} url=${v.url.take(120)}")
                callback(newExtractorLink("MHDFLIX", "VidHidePro - ${v.key} [$languageName]", v.url, ExtractorLinkType.M3U8) {
                    this.referer = url
                    this.headers = vidHeaders
                })
            }
            Log.d("Mhdflix-Links", "[VH-Pro] emitted ${toEmit.size} variants")
            return toEmit.size
        } catch (e: Exception) {
            Log.e("Mhdflix-Links", "[VH-Pro] error: ${e.message}")
            return 0
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun inlineExtract(
        url: String,
        referer: String,
        prefixName: String,
        languageName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        try {
            val resp = app.get(url, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
                "Referer" to referer,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            ), timeout = 15L)
            val html = resp.text

            val m3u8Regex = Regex("""(https?://[^"'<>\s]+\.(?:m3u8|mp4)[^"'<>\s]*)""")

            val directMatch = m3u8Regex.findAll(html).map { it.value }
                .firstOrNull { isMediaCandidate(it, url) }
            if (directMatch != null) {
                callback.invoke(createExtractorLink(prefixName, "${prefixName} [$languageName]", directMatch, referer, Qualities.Unknown.value, INFER_TYPE))
                return true
            }

            try {
                val evalFn = "eval(function(p,a,c,k,e,d){"
                val evalStart = html.indexOf(evalFn)
                if (evalStart >= 0) {
                    val callStart = html.indexOf("}('", evalStart)
                    if (callStart >= 0) {
                        var argIdx = callStart + 2
                        if (argIdx < html.length && html[argIdx] == '\'') argIdx++
                        if (argIdx < html.length) {
                            val pStart = argIdx
                            while (argIdx < html.length && html[argIdx] != '\'') argIdx++
                            if (argIdx < html.length) {
                                val p = html.substring(pStart, argIdx); argIdx++
                                if (argIdx < html.length && html[argIdx] == ',') argIdx++
                                while (argIdx < html.length && html[argIdx] == ' ') argIdx++
                                val aStart = argIdx
                                while (argIdx < html.length && html[argIdx].isDigit()) argIdx++
                                val a = html.substring(aStart, argIdx).toIntOrNull() ?: 36
                                if (argIdx < html.length && html[argIdx] == ',') argIdx++
                                while (argIdx < html.length && html[argIdx] == ' ') argIdx++
                                val cStart = argIdx
                                while (argIdx < html.length && html[argIdx].isDigit()) argIdx++
                                val c = html.substring(cStart, argIdx).toIntOrNull() ?: 0
                                if (argIdx < html.length && html[argIdx] == ',') argIdx++
                                while (argIdx < html.length && html[argIdx] == ' ') argIdx++
                                if (argIdx < html.length && html[argIdx] == '\'') {
                                    argIdx++
                                    val kStart = argIdx
                                    while (argIdx < html.length && html[argIdx] != '\'') argIdx++
                                    if (argIdx < html.length) {
                                        val k = html.substring(kStart, argIdx).split("|")
                                        var decoded = p
                                        for (idx in k.indices.reversed()) {
                                            if (k[idx].isBlank()) continue
                                            decoded = decoded.replace(Regex("\\b${idx.toString(a)}\\b"), k[idx])
                                        }
                                        val decodedM3u8 = m3u8Regex.findAll(decoded).map { it.value }
                                            .firstOrNull { isMediaCandidate(it, url) }
                                        if (decodedM3u8 != null) {
                                            callback.invoke(createExtractorLink(prefixName, "${prefixName} [$languageName]", decodedM3u8, referer, Qualities.Unknown.value, INFER_TYPE))
                                            return true
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) { }

            val doc = resp.document
            doc.select("iframe[src]").forEach { iframe ->
                val src = iframe.attr("src")
                if (src.isNotBlank() && !src.contains("undefined")) {
                    val iframeUrl = fixEmbedUrl(fixUrl(src))
                    Log.d("Mhdflix-Links", "Fallback: following iframe to $iframeUrl")
                    loadExtractor(iframeUrl, referer, subtitleCallback) { link ->
                        if (link.url.isNotBlank()) {
                            val videoLink = ExtractorLink(
                                source = prefixName,
                                name = "${link.name} [$languageName]",
                                url = link.url,
                                referer = link.referer.ifBlank { "" },
                                quality = link.quality,
                                type = link.type
                            )
                            videoLink.headers = link.headers
                            callback.invoke(videoLink)
                            found = true
                        }
                    }
                }
            }
        } catch (_: Exception) { }
        return found
    }

    private fun isVoeFamily(url: String): Boolean {
        val h = try { java.net.URL(url).host.lowercase() } catch (_: Exception) { url.lowercase() }
        return h.contains("voe") || MhdflixVoe.voeMirrors.any { mirror ->
            h.contains(mirror.removePrefix("https://"))
        }
    }

    private fun isStreamWishFamily(url: String): Boolean {
        val h = try { java.net.URL(url).host.lowercase() } catch (_: Exception) { url.lowercase() }
        return h.contains("streamwish") || h.contains("hglink") || h.contains("swdyu") ||
               h.contains("dumbalag") || h.contains("cybervynx") || h.contains("awish")
    }

    private suspend fun parseMhStreamWishHtml(
        html: String,
        pageUrl: String,
        linkReferer: String,
        emit: suspend (ExtractorLink) -> Unit
    ): Boolean {
        val m3u8Regex = Regex("""(https?://[^"'\s<>]+\.m3u8[^"'\s<>]*)""")
        val mp4Regex = Regex("""(https?://[^"'\s<>]+\.(?:mp4|m4v)[^"'\s<>]*)""")
        val fileRegex = Regex("""(?:file|src)\s*:\s*["']((?:https?:)?//[^"']+)["']""")
        fun resolve(u: String): String {
            var r = u.replace("\\/", "/").trim()
            if (r.startsWith("//")) r = "https:$r"
            if (r.startsWith("/")) {
                val base = runCatching { java.net.URL(pageUrl).let { "${it.protocol}://${it.host}" } }.getOrDefault("")
                r = base + r
            }
            return r
        }
        var found = false
        suspend fun link(u: String) {
            if (u.contains(".m3u8") || u.contains(".mp4") || u.contains(".m4v")) {
                Log.d("Mhdflix-Links", "[SW] parse: ${u.take(120)}")
                emit(newExtractorLink("MHDFLIX", "StreamWish", u, INFER_TYPE) { this.referer = linkReferer })
                found = true
            }
        }
        for (m in m3u8Regex.findAll(html)) link(m.value)
        if (!found) for (m in fileRegex.findAll(html)) link(resolve(m.groupValues[1]))
        if (!found) for (m in mp4Regex.findAll(html)) link(m.value)
        if (!found) {
            val packerRegex = Regex("""\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
            for (pm in packerRegex.findAll(html)) {
                val decoded = unpackDeanEdwards(
                    pm.groupValues[1],
                    pm.groupValues[2].toIntOrNull() ?: 36,
                    pm.groupValues[3].toIntOrNull() ?: 0,
                    pm.groupValues[4]
                ) ?: continue
                for (m in m3u8Regex.findAll(decoded)) link(m.value)
                if (!found) for (m in fileRegex.findAll(decoded)) link(resolve(m.groupValues[1]))
                if (found) break
            }
        }
        if (!found) {
            val iframes = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .findAll(html).map { it.groupValues[1] }
                .filter { it.contains("streamwish") || it.contains("/e/") }.take(2).toList()
            for (src in iframes) {
                try {
                    val ihtml = app.get(resolve(src), headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
                        "Referer" to pageUrl,
                    ), timeout = 15L).text
                    for (m in m3u8Regex.findAll(ihtml)) link(m.value)
                    if (!found) for (m in fileRegex.findAll(ihtml)) link(resolve(m.groupValues[1]))
                } catch (_: Exception) {}
                if (found) break
            }
        }
        if (!found) {
            Log.w("Mhdflix-Links", "[SW] sin m3u8: pageHasJW=${html.contains("jwplayer")} hasSources=${html.contains("sources")} hasEval=${html.contains("eval(")}")
        }
        return found
    }

    private val mhWebViewMutex = Mutex()

    private suspend fun renderMhWebView(pageUrl: String, waitMs: Long = 14000L): String? = mhWebViewMutex.withLock {
        withContext(Dispatchers.Main) {
            val ctx = pluginContext ?: run {
                Log.w("Mhdflix-Links", "[SW-Web] sin context")
                return@withContext null
            }
            var webView: WebView? = null
            try {
                webView = WebView(ctx)
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36"
                }
                val deferred = CompletableDeferred<String?>()
                val handler = Handler(Looper.getMainLooper())
                class Bridge {
                    @JavascriptInterface
                    fun onHtml(html: String) {
                        if (!deferred.isCompleted) deferred.complete(html)
                    }
                }
                webView.addJavascriptInterface(Bridge(), "MhBridge")
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val ready = "(function(){var h=document.documentElement.outerHTML;" +
                            "return h.includes('.m3u8')||h.includes('jwplayer')||h.includes('sources');})()"
                        view?.evaluateJavascript(ready) { r ->
                            if (r == "true") {
                                view.evaluateJavascript(
                                    "(function(){MhBridge.onHtml(document.documentElement.outerHTML);})()", null
                                )
                            }
                        }
                    }
                }
                webView.loadUrl(pageUrl)
                val result = withTimeoutOrNull(waitMs) { deferred.await() }
                if (result != null) Log.d("Mhdflix-Links", "[SW-Web] HTML len=${result.length}")
                result
            } catch (t: Throwable) {
                Log.w("Mhdflix-Links", "[SW-Web] error: ${t::class.simpleName}: ${t.message}")
                null
            } finally {
                try { webView?.destroy() } catch (_: Exception) {}
            }
        }
    }

    private suspend fun tryStreamWishMh(
        url: String,
        referer: String,
        linkName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var count = 0
        suspend fun emit(link: ExtractorLink) {
            if (link.url.isBlank()) return
            callback(newExtractorLink("MHDFLIX", "$linkName [StreamWish]", link.url, link.type) {
                this.referer = link.referer.ifBlank { referer }
                this.quality = link.quality
                this.headers = link.headers
            })
            count++
        }
        try {
            val html = app.get(url, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36",
                "Referer" to referer,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            ), timeout = 15L).text
            Log.d("Mhdflix-Links", "[SW] fetch len=${html.length} challenge=${html.contains("Loading...")}")
            parseMhStreamWishHtml(html, url, referer) { emit(it) }
            if (count == 0) {
                val rendered = renderMhWebView(url)
                if (rendered != null) parseMhStreamWishHtml(rendered, url, referer) { emit(it) }
            }
        } catch (e: Exception) {
            Log.w("Mhdflix-Links", "[SW] error: ${e.message}")
        }
        Log.d("Mhdflix-Links", "[SW] emitted=$count")
        return count
    }

    @Suppress("DEPRECATION")
    private fun createSubtitleFile(lang: String, url: String): SubtitleFile {
        return SubtitleFile(
            lang = lang,
            url = url
        )
    }

    private suspend fun processApiLinks(
        links: List<ApiLink>,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d("Mhdflix-Links", "Processing ${links.size} links with referer: $referer")

        val directLinks = mutableListOf<ApiLink>()
        val extractorLinks = mutableListOf<Pair<ApiLink, String>>()

        for (item in links) {
            val videoUrl = item.url ?: item.embedUrl ?: item.iframeUrl
            if (videoUrl.isNullOrBlank() || videoUrl.contains("undefined")) continue
            if (isDirectMediaUrl(videoUrl)) {
                directLinks.add(item)
            } else {
                extractorLinks.add(item to videoUrl)
            }
        }

        var found = false
        for (item in directLinks) {
            val videoUrl = item.url ?: item.embedUrl ?: item.iframeUrl ?: continue
            val serverName = item.server?.name ?: item.serverName ?: "Server"
            val languageName = item.language?.name ?: item.languageName ?: "Latino"
            val qualityName = item.quality?.name ?: ""
            val linkName = "$serverName - $languageName"

            val qualityValue = when {
                qualityName.contains("4k", ignoreCase = true) || qualityName.contains("2160") -> Qualities.P2160.value
                qualityName.contains("1080") || qualityName.contains("full hd") -> Qualities.P1080.value
                qualityName.contains("720") -> Qualities.P720.value
                qualityName.contains("480") -> Qualities.P480.value
                else -> Qualities.Unknown.value
            }
            callback.invoke(createExtractorLink(name, linkName, videoUrl, referer, qualityValue, ExtractorLinkType.VIDEO))
            found = true

            item.subtitles?.forEach { sub ->
                sub.url?.let { subtitleCallback.invoke(createSubtitleFile(sub.name ?: languageName, fixUrl(it))) }
            }
        }

        if (extractorLinks.isNotEmpty()) {
            coroutineScope {
                extractorLinks.map { (item, videoUrl) ->
                    launch {
                        val serverName = item.server?.name ?: item.serverName ?: "Server"
                        val languageName = item.language?.name ?: item.languageName ?: "Latino"
                        val linkName = "$serverName - $languageName"
                        val fixedUrl = fixEmbedUrl(videoUrl)
                        var foundByExtractor = false

                        if (isVidHideFamily(fixedUrl)) {
                            try {
                                val n = tryVidHideProMh(fixedUrl, referer, languageName, subtitleCallback) { link ->
                                    callback.invoke(link)
                                    found = true
                                }
                                if (n > 0) {
                                    foundByExtractor = true
                                    Log.d("Mhdflix-Links", "VidHide custom OK: $serverName ($n links)")
                                }
                            } catch (e: Exception) {
                                Log.e("Mhdflix-Links", "VidHide custom falló: ${e.message}")
                            }
                        }
                        if (!foundByExtractor && fixedUrl.contains("streamtape", ignoreCase = true)) {
                            try {
                                if (tryStreamTapeExtract(fixedUrl, referer, languageName) { link ->
                                        callback.invoke(link)
                                        found = true
                                    }) {
                                    foundByExtractor = true
                                    Log.d("Mhdflix-Links", "StreamTape custom OK: $serverName")
                                }
                            } catch (e: Exception) {
                                Log.e("Mhdflix-Links", "StreamTape custom falló: ${e.message}")
                            }
                        }

                        if (!foundByExtractor && isVoeFamily(fixedUrl)) {
                            try {
                                val voeLinks = mutableListOf<ExtractorLink>()
                                withTimeout(45000L) {
                                    MhdflixVoe().getUrl(fixedUrl, referer, subtitleCallback) { link ->
                                        if (link.url.isNotBlank()) voeLinks.add(link)
                                    }
                                }

                                for (link in voeLinks) {
                                    callback(newExtractorLink(name, "$linkName [Voe]", link.url, link.type) {
                                        this.referer = link.referer.ifBlank { referer }
                                        this.quality = link.quality
                                        this.headers = link.headers
                                    })
                                    found = true
                                    foundByExtractor = true
                                }
                                if (foundByExtractor) Log.d("Mhdflix-Links", "VOE directo OK: $serverName")
                            } catch (e: TimeoutCancellationException) {
                                Log.w("Mhdflix-Links", "VOE directo timeout (45s): $serverName")
                            } catch (e: Exception) {
                                Log.e("Mhdflix-Links", "VOE directo falló: ${e.message}")
                            }
                        }
                        if (!foundByExtractor && isStreamWishFamily(fixedUrl)) {
                            try {
                                if (tryStreamWishMh(fixedUrl, referer, linkName, subtitleCallback, callback) > 0) {
                                    foundByExtractor = true
                                    found = true
                                    Log.d("Mhdflix-Links", "StreamWish directo OK: $serverName")
                                }
                            } catch (e: Exception) {
                                Log.e("Mhdflix-Links", "StreamWish directo falló: ${e.message}")
                            }
                        }
                        if (!foundByExtractor) {
                        try {
                            val ok = withTimeout(20000L) {
                                loadExtractor(fixedUrl, referer, subtitleCallback) { link ->
                                    Log.d("Mhdflix-Links", "Extractor callback: url=${link.url.take(100)}, source=${link.source}")
                                    if (link.url.isNotBlank()) {
                                        @Suppress("DEPRECATION")
                                        val videoLink = ExtractorLink(
                                            source = linkName,
                                            name = "${link.name} [$languageName]",
                                            url = link.url,
                                            referer = link.referer.ifBlank { "" },
                                            quality = link.quality,
                                            type = link.type
                                        )
                                        videoLink.headers = link.headers
                                        callback.invoke(videoLink)
                                        found = true
                                        foundByExtractor = true
                                    }
                                }
                            }
                            item.subtitles?.forEach { sub ->
                                sub.url?.let { subtitleCallback.invoke(createSubtitleFile(sub.name ?: languageName, fixUrl(it))) }
                            }
                            if (ok) Log.d("Mhdflix-Links", "Extractor OK: $serverName")
                        } catch (e: TimeoutCancellationException) {
                            Log.w("Mhdflix-Links", "Extractor timed out (20s): $serverName")
                        } catch (e: Exception) {
                            Log.e("Mhdflix-Links", "Extractor failed: $serverName - ${e.message}")
                        }
                        }

                        if (!foundByExtractor) {
                            Log.d("Mhdflix-Links", "Inline fallback for: $fixedUrl")
                            try {
                                if (inlineExtract(fixedUrl, referer, linkName, languageName, subtitleCallback, callback)) {
                                    found = true
                                }
                            } catch (e: Exception) {
                                Log.e("Mhdflix-Links", "Inline fallback error: ${e.message}")
                            }
                        }
                    }
                }
            }
        }

        Log.d("Mhdflix-Links", "processApiLinks - found=$found")
        return found
    }

    private fun extractContentInfo(data: String): Pair<String, String>? {
        Regex("""/movies/(\d+)""").find(data)?.groupValues?.get(1)?.let { id ->
            return Pair(id, "movie")
        }
        Regex("""/tvs/episode/(\d+)""").find(data)?.groupValues?.get(1)?.let { id ->
            return Pair(id, "episode")
        }
        Regex("""/tvs/(\d+)""").find(data)?.groupValues?.get(1)?.let { id ->
            return Pair(id, "episode")
        }
        if (data.all { it.isDigit() }) {
            return Pair(data, "movie")
        }
        return null
    }

    data class MediasApiResponse(
        @JsonProperty("data") val data: List<MediasItem> = emptyList(),
        @JsonProperty("totalPage") val totalPage: Int? = null,
        @JsonProperty("status") val status: Int? = null
    )

    data class MediasItem(
        @JsonProperty("id") val id: Long? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("backdrop") val backdrop: String? = null,
        @JsonProperty("genre") val genre: List<String?> = emptyList(),
        @JsonProperty("date") val date: String? = null,
        @JsonProperty("duration") val duration: String? = null,
        @JsonProperty("rating") val rating: Int? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("logo") val logo: String? = null,
        @JsonProperty("views") val views: Int? = null
    )

    data class SeasonsApiResponse(
        @JsonProperty("data") val data: List<SeasonItem> = emptyList()
    )

    data class SeasonItem(
        @JsonProperty("id") val id: Long? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("posterPath") val posterPath: String? = null,
        @JsonProperty("seasonNumber") val seasonNumber: Int? = null,
        @JsonProperty("isSerie") val isSerie: Long? = null
    )

    data class EpisodesApiResponse(
        @JsonProperty("data") val data: List<EpisodeItem> = emptyList()
    )

    data class EpisodeItem(
        @JsonProperty("idEpisodios") val idEpisodios: Long? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("airDate") val airDate: String? = null,
        @JsonProperty("numEpisode") val numEpisode: Int? = null,
        @JsonProperty("numSeason") val numSeason: Int? = null,
        @JsonProperty("posterPath") val posterPath: String? = null,
        @JsonProperty("mediaId") val mediaId: Long? = null
    )

    data class SearchApiResponse(
        @JsonProperty("data") val data: List<SearchResultItem> = emptyList(),
        @JsonProperty("totalPage") val totalPage: Int? = null,
        @JsonProperty("status") val status: Int? = null
    )

    data class SearchResultItem(
        @JsonProperty("id") val id: Long? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("backdrop") val backdrop: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("genre") val genre: List<String?> = emptyList(),
        @JsonProperty("date") val date: String? = null,
        @JsonProperty("duration") val duration: String? = null,
        @JsonProperty("rating") val rating: Int? = null
    )

    data class ApiLink(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("embedUrl") val embedUrl: String? = null,
        @JsonProperty("iframeUrl") val iframeUrl: String? = null,
        @JsonProperty("language") val language: ApiLanguage? = null,
        @JsonProperty("languageName") val languageName: String? = null,
        @JsonProperty("quality") val quality: ApiQuality? = null,
        @JsonProperty("server") val server: ApiServer? = null,
        @JsonProperty("serverName") val serverName: String? = null,
        @JsonProperty("subtitles") val subtitles: List<ApiSubtitle>? = null
    )

    data class ApiLanguage(@JsonProperty("name") val name: String? = null)
    data class ApiQuality(@JsonProperty("name") val name: String? = null)
    data class ApiServer(@JsonProperty("name") val name: String? = null)
    data class ApiSubtitle(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("name") val name: String? = null
    )
}