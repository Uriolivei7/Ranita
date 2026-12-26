package com.horis.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import java.net.URLEncoder
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.Jsoup

class PrimevideoProvider : MainAPI() {
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"
    override var mainUrl = "https://net90.cc"
    override var name = "PrimeVideo"
    override val hasMainPage = true
    private val ott = "pv"
    @Volatile private var lastBypassCookie = ""
    private var lastLoadedId = ""
    private val cloudflareKiller by lazy { CloudflareKiller() }

    init {
        Log.e("Netmirror", "PrimevideoProvider init called")
    }

    private fun pvPoster(id: String): String = buildVerticalPosterUrlWithProxy(id, "pv")
    private fun pvBg(id: String): String = "https://imgcdn.kim/pv/h/$id.jpg"
    private fun pvEpPoster(id: String): String = "https://imgcdn.kim/pvepimg/150/$id.jpg"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val cookie = try { bypass(mainUrl) } catch (_: Exception) { "" }
        if (cookie.length <= 10) { Log.e("Netmirror", "getMainPage: bypass failed"); return null }
        Log.e("Netmirror", "getMainPage cookie=${cookie.take(40)}...")

        val cookies = mobileCookies(cookie, ott)
        val mHeaders = mobileHeaders(ott, cookie, mapOf("Referer" to "$mainUrl/mobile/home?app=1"))

        try {
            val doc = app.get(
                "$mainUrl/mobile/home?app=1",
                headers = mHeaders,
                cookies = cookies,
                referer = "$mainUrl/mobile/home?app=1"
            ).document

            val items = doc.select(".tray-container, #top10").mapNotNull { tray ->
                val name = tray.select("h2, span").text().ifBlank { return@mapNotNull null }
                val results = tray.select("article, .top10-post").mapNotNull { el ->
                    val id = el.selectFirst("a")?.attr("data-post")?.ifBlank { null } ?: el.attr("data-post").ifBlank { null } ?: return@mapNotNull null
                    newAnimeSearchResponse("", NewTvId(id).toJson()) {
                        posterUrl = pvPoster(id)
                        posterHeaders = mapOf("Referer" to "$mainUrl/home")
                    }
                }
                if (results.isEmpty()) return@mapNotNull null
                HomePageList(name, results, isHorizontalImages = false)
            }
            Log.e("Netmirror", "getMainPage: ${items.size} categories")
            return newHomePageResponse(items, hasNext = false)
        } catch (e: Exception) {
            Log.e("Netmirror", "getMainPage failed: ${e.message}")
            return null
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        Log.e("Netmirror", "search called query=$query")
        val cookie = try { bypass(mainUrl) } catch (_: Exception) { "" }
        if (cookie.length <= 10) { Log.e("Netmirror", "search: bypass failed"); return emptyList() }

        val cookies = mobileCookies(cookie, ott)
        val mHeaders = mobileHeaders(ott, cookie, mapOf("Referer" to "$mainUrl/home"))

        try {
            val url = "$mainUrl/mobile/pv/search.php?s=${URLEncoder.encode(query, "UTF-8")}&t=${System.currentTimeMillis()}"
            val rawResp = app.get(url, headers = mHeaders, cookies = cookies, referer = "$mainUrl/home")
            val data = fromJson<MobileSearchData>(rawResp.text)
            val results = data.searchResult.orEmpty().map { item ->
                newAnimeSearchResponse(item.t, NewTvId(item.id).toJson()) {
                    posterUrl = pvPoster(item.id)
                    posterHeaders = mapOf("Referer" to "$mainUrl/home")
                }
            }
            Log.e("PrimeVideo", "search '$query' -> ${results.size}")
            return results
        } catch (e: Exception) {
            Log.e("Netmirror", "search failed: ${e.message}")
            return emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = parseJson<NewTvId>(url).id
        val cookie = try { bypass(mainUrl) } catch (_: Exception) { "" }
        if (cookie.length <= 10) { Log.e("Netmirror", "load: bypass failed"); return null }

        val cookies = mobileCookies(cookie, ott)
        val mHeaders = mobileHeaders(ott, cookie, mapOf("Referer" to "$mainUrl/home"))

        val rawResponse = app.get(
            "$mainUrl/mobile/pv/post.php?id=$id&t=${System.currentTimeMillis()}",
            headers = mHeaders,
            cookies = cookies,
            referer = "$mainUrl/home"
        ).text
        val data = fromJson<MobilePostData>(rawResponse)
        Log.d("PrimeVideo", "load id=$id titulo=${data.title ?: id}")

        val title = data.title ?: id
        val cast = data.cast?.split(",")?.map { it.trim() }?.map { ActorData(Actor(it)) } ?: emptyList()
        val genre = data.genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        val rating = data.match?.replace("IMDb ", "")
        val runTime = convertRuntimeToMinutes(data.runtime ?: "")
        val isSeries = data.episodes?.any { it != null } == true

        val audioNames = data.lang?.mapNotNull { lang -> lang.l?.takeIf { it.isNotBlank() } }
        val audioInfo = if (audioNames.isNullOrEmpty()) null else audioNames.joinToString(", ")
        val enhancedPlot = buildString {
            append(data.desc ?: "")
            if (audioInfo != null) {
                append("\n\n-- Audio: $audioInfo")
            }
        }

        val suggest = data.suggest?.map {
            newAnimeSearchResponse("", NewTvId(it.id).toJson()) {
                posterUrl = pvPoster(it.id)
            }
        }

        if (!isSeries) {
            return newMovieLoadResponse(title, url, TvType.Movie, NewTvLoadData(title, id).toJson()) {
                posterUrl = pvPoster(id)
                backgroundPosterUrl = pvBg(id)
                plot = enhancedPlot; year = data.year?.toIntOrNull(); this.tags = genre
                actors = cast; this.score = Score.from10(rating); duration = runTime
                recommendations = suggest
                contentRating = data.ua
            }
        }

        val episodes = arrayListOf<Episode>()

        data.season?.forEach { season ->
            if (!season.id.isNullOrBlank())
                episodes.addAll(getEpisodes(title, season.id, 1))
        }

        if (episodes.isEmpty() && !data.episodes.isNullOrEmpty()) {
            data.episodes.filterNotNull().mapTo(episodes) {
                newEpisode(NewTvLoadData(title, it.id)) {
                    name = it.t
                    episode = it.ep.replace("E", "").toIntOrNull()
                    season = it.s.replace("S", "").toIntOrNull()
                    posterUrl = pvEpPoster(it.id)
                    this.runTime = it.time.replace("m", "").toIntOrNull()
                }
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            posterUrl = pvPoster(id)
            backgroundPosterUrl = pvBg(id)
            plot = enhancedPlot; year = data.year?.toIntOrNull(); this.tags = genre
            actors = cast; this.score = Score.from10(rating); duration = runTime
            recommendations = suggest
            contentRating = data.ua
        }
    }

    private suspend fun getEpisodes(
        title: String, sid: String, page: Int
    ): List<Episode> {
        val episodes = arrayListOf<Episode>()
        val cookie = try { bypass(mainUrl) } catch (_: Exception) { "" }
        if (cookie.length <= 10) return episodes
        val cookies = mobileCookies(cookie, ott)
        val mHeaders = mobileHeaders(ott, cookie, mapOf("Referer" to "$mainUrl/home"))
        var pg = page
        while (true) {
            val rawEp = app.get(
                "$mainUrl/mobile/pv/episodes.php?s=$sid&series=$title&t=${System.currentTimeMillis()}&page=$pg",
                headers = mHeaders,
                cookies = cookies,
                referer = "$mainUrl/home"
            ).text
            val data = fromJson<MobileEpisodesData>(rawEp)

            data.episodes.orEmpty().mapTo(episodes) {
                newEpisode(NewTvLoadData(title, it.id)) {
                    name = it.t
                    episode = it.ep.replace("E", "").toIntOrNull()
                    season = it.s.replace("S", "").toIntOrNull()
                    posterUrl = pvEpPoster(it.id)
                    this.runTime = it.time.replace("m", "").toIntOrNull()
                }
            }

            if (data.nextPageShow != 1) break
            pg++
        }
        return episodes
    }

    @Suppress("ObjectLiteralToLambda")
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        return object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request()
                val url = request.url.toString()

                if (!url.contains(".m3u8") && !url.contains(".ts") && !url.contains(".jpg") &&
                    !url.contains(".vtt") && !url.contains(".srt")) {
                    return chain.proceed(request)
                }

                var cookie = lastBypassCookie
                if (cookie.isBlank()) {
                    cookie = NetflixMirrorStorage.getCookie().first ?: ""
                }
                val rawCookie = try {
                    java.net.URLDecoder.decode(cookie, "UTF-8")
                } catch (_: Exception) {
                    cookie.replace("%3A%3A", "::")
                }

                val addHash = NetflixMirrorStorage.getAddhash().first ?: ""

                val cookieStr = if (addHash.isNotBlank()) {
                    "t_hash_t=$rawCookie; addhash=$addHash; hd=on; ott=pv"
                } else {
                    "t_hash_t=$rawCookie; hd=on; ott=pv"
                }

                val newRequest = request.newBuilder()
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 13; Pixel 5 Build/TQ3A.230901.001; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/144.0.7559.132 Safari/537.36 /OS.Gatu v3.0")
                    .header("Referer", "$mainUrl/mobile/home?app=1")
                    .header("Origin", mainUrl)
                    .header("Cookie", cookieStr)
                    .build()

                val response = chain.proceed(newRequest)

                if (url.contains(".m3u8")) {
                    return repairNetmirrorResponse(response, newRequest)
                }

                try {
                    val body = response.peekBody(1048576L)
                    val html = body.string()
                    if (html.contains("Just a moment", ignoreCase = true)) {
                        Log.d("Netmirror", "Cloudflare detected, resolving...")
                        return cloudflareKiller.intercept(chain)
                    }
                } catch (_: Exception) { }

                return response
            }
        }
    }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = parseJson<NewTvLoadData>(data).id
        var emitted = 0
        fun done(source: String): Boolean {
            Log.e("PrimeVideo", "loadLinks FIN id=$id emitidos=$emitted fuente=$source")
            return emitted > 0
        }

        try {
            val apiBase = resolveApiUrl()
            val userToken = getNewTvUserToken(apiBase, ott)
            Log.d("PrimeVideo", "loadLinks API apiBase=$apiBase token=${userToken.take(12)}")
            if (userToken.isNotBlank()) {
                val pResp = app.get(
                    "$apiBase/newtv/player.php?id=$id",
                    headers = buildNewTvHeaders(ott, mapOf("Usertoken" to userToken)),
                    timeout = 15L
                )
                val player = tryParseJson<NewTvPlayerResponse>(pResp.text)
                val linkUrl = player?.video_link?.takeIf { it.isNotBlank() }
                if (linkUrl != null) {
                    val ref = player.referer?.takeIf { it.isNotBlank() } ?: "$mainUrl/"
                    val masterText = app.get(linkUrl, headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Pixel 5 Build/TQ3A.230901.001; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/144.0.7559.132 Safari/537.36 /OS.Gatu v3.0",
                        "Referer" to ref,
                        "Origin" to mainUrl
                    ), timeout = 10L).text
                    val variants = netmasterVariants(masterText)
                    val broken = masterText.contains("https:///")
                    Log.d("PrimeVideo", "API master id=$id variants=$variants brokenCdn=$broken len=${masterText.length}")
                    if (variants > 0 && !broken) {
                        Log.e("PrimeVideo", "API player OK host=${try { java.net.URL(linkUrl).host } catch (_: Exception) { linkUrl.take(60) }}")
                        callback(newExtractorLink(name, name, linkUrl, type = ExtractorLinkType.M3U8) {
                            referer = ref
                            headers = mapOf(
                                "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Pixel 5 Build/TQ3A.230901.001; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/144.0.7559.132 Safari/537.36 /OS.Gatu v3.0",
                                "Referer" to ref,
                                "Origin" to mainUrl
                            )
                        })
                        emitted++
                        return done("API")
                    }
                    Log.w("PrimeVideo", "API player master sin fuente (variants=$variants broken=$broken), probando WEB")
                } else {
                    Log.w("PrimeVideo", "API player sin video_link: ${pResp.text.take(160)}")
                }
            }
        } catch (e: Exception) {
            Log.w("PrimeVideo", "API player fallo: ${e::class.simpleName}: ${e.message}")
        }

        if (id != lastLoadedId) {
            NetflixMirrorStorage.clearCookie()
            lastLoadedId = id
        }
        val cookie = try { bypass(mainUrl) } catch (_: Exception) { "" }
        lastBypassCookie = cookie
        Log.d("PrimeVideo", "loadLinks WEB id=$id")

        for (domain in listOf("https://net90.cc", "https://net11.cc", "https://net27.cc")) {
            try {
                val resp = app.get("$domain/mobile/pv/playlist.php?id=$id", headers = mobileHeaders(ott, cookie))
                val items = tryParseJsonList<PlaylistItem>(resp.text)
                val src = items?.firstOrNull()?.sources?.firstOrNull()?.file
                if (!src.isNullOrBlank()) {
                    val fixedSrc = src
                        .replace("in=unknown::ep", "in=$cookie")
                        .replace("in=unknown%3A%3Aep", "in=$cookie")
                        .replace("::ep::99", "::ep::m")
                        .replace("%3A%3Aep%3A%3A99", "%3A%3Aep%3A%3Am")
                        .replace("&hp=yes", "")
                        .replace("hp=yes&", "")
                        .replace("?hp=yes", "?")

                    val m3u8 = (if (fixedSrc.startsWith("http")) fixedSrc else "$domain$fixedSrc") + "&_t=${System.currentTimeMillis()}"
                    Log.d("PrimeVideo", "M3U8 WEB host=${try { java.net.URL(m3u8).host } catch (_: Exception) { domain }}")

                    val webMaster = try {
                        app.get(m3u8, headers = mobileHeaders(ott, cookie, mapOf("Referer" to "$domain/mobile/home?app=1")), timeout = 10L).text
                    } catch (_: Exception) { "" }
                    val webVariants = netmasterVariants(webMaster)
                    val webBroken = webMaster.contains("https:///")
                    Log.d("PrimeVideo", "WEB master id=$id variants=$webVariants brokenCdn=$webBroken len=${webMaster.length}")
                    if (webVariants == 0 || webBroken || !webMaster.startsWith("#EXT")) {
                        Log.w("PrimeVideo", "WEB master sin fuente en $domain, probando siguiente")
                        continue
                    }

                    items.firstOrNull()?.tracks.orEmpty().forEach { t ->
                        if (t.kind == "captions" && !t.file.isNullOrBlank()) {
                            val subLang = t.label?.substringBefore(" [")?.lowercase() ?: "und"
                            val subUrl = if (t.file.startsWith("//")) "https:${t.file}" else t.file
                            Log.d("Netmirror", "subtitle lang=$subLang url=$subUrl")
                            subtitleCallback(newSubtitleFile(subLang, subUrl))
                        }
                    }

                    callback(newExtractorLink(name, name, m3u8, type = ExtractorLinkType.M3U8) {
                        referer = "$domain/"
                    })
                    emitted++
                    return done("WEB")
                }
            } catch (e: Exception) {
                Log.w("PrimeVideo", "$domain fallo: ${e::class.simpleName}: ${e.message}")
            }
        }
        return done("NINGUNO")
    }
}