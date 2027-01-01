package com.example

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import org.jsoup.Jsoup
import kotlin.collections.ArrayList
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.text.SimpleDateFormat
import java.util.Locale
import okhttp3.Interceptor
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun slRender(token: String, offsetMs: Long): String {
    val minute = (System.currentTimeMillis() + offsetMs) / 60000L
    val input = "$token:$minute:sololatino_render_shield_2026".toByteArray(Charsets.UTF_8)
    val hex = java.security.MessageDigest.getInstance("SHA-256").digest(input)
        .joinToString("") { "%02x".format(it) }
    return hex.take(16)
}

class SoloLatinoProvider : MainAPI() {
    companion object {
        var pluginContext: Context? = null
    }
    override var mainUrl = "https://sololatino.net"
    override var name = "SoloLatino"
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Cartoon,
    )

    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true

    private val baseHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "es-ES,es;q=0.5",
        "sec-ch-ua" to "\"Chromium\";v=\"146\", \"Not-A.Brand\";v=\"24\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "sec-fetch-dest" to "document",
        "sec-fetch-mode" to "navigate",
        "sec-fetch-site" to "none",
        "sec-gpc" to "1",
        "Referer" to mainUrl
    )

    private suspend fun safeAppGet(
        url: String,
        retries: Int = 3,
        delayMs: Long = 2000L,
        timeoutMs: Long = 20L
    ): String? {
        for (i in 0 until retries) {
            try {
                Log.d("SoloLatino", "safeAppGet - Intento ${i + 1}/$retries para URL: $url")
                val res = app.get(url, timeout = timeoutMs, headers = baseHeaders)
                val body = res.text
                Log.d("SoloLatino", "safeAppGet - HTTP ${res.code} len=${body.length} para URL: $url")
                if (res.code == 200 && !isCfChallenge(body)) return body
                if (res.code == 429) {
                    Log.w("SoloLatino", "safeAppGet - Rate limit 429, esperando 15s para: $url")
                    delay(15000L)
                    continue
                }
                if (res.code == 403 || res.code == 503 || isCfChallenge(body)) {
                    Log.w("SoloLatino", "safeAppGet - challenge HTTP ${res.code}, usando WebView para: $url")
                    val ready = "(function(){var t=(document.title||'').toLowerCase();var h=document.documentElement.outerHTML;return !t.includes('just a moment')&&!t.includes('un momento')&&!h.includes('cf-challenge-running')&&h.length>2000;})()"
                    val rendered = renderViaWebView(url, mainUrl, waitMs = 18000L, readyJs = ready)
                    if (!rendered.isNullOrBlank() && !isCfChallenge(rendered)) {
                        Log.d("SoloLatino", "safeAppGet - WebView OK len=${rendered.length} para: $url")
                        return rendered
                    }
                    Log.w("SoloLatino", "safeAppGet - WebView no resolvio challenge para: $url")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SoloLatino", "safeAppGet - Error intento ${i + 1}: ${e.message}", e)
            }
            if (i < retries - 1) delay(delayMs)
        }
        Log.e("SoloLatino", "safeAppGet - Fallaron todos los intentos para URL: $url")
        return null
    }

    private suspend fun safeAppGetDoc(url: String, timeoutMs: Long = 30L) =
        app.get(url, timeout = timeoutMs, headers = baseHeaders).document

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        val cdnDomains = listOf("dramiyos", "phtilzjvfok", "acek-cdn", "vidhidepro", "vidhide", "premilkyway", "cyou")

        val cdnPaths = listOf("/hls2/", "/hls3/", ".urlset/")
        return Interceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            val isCdn = cdnDomains.any { url.contains(it, ignoreCase = true) } ||
                cdnPaths.any { url.contains(it, ignoreCase = true) }
            if (!isCdn) return@Interceptor chain.proceed(request)

            Log.d("SoloLatino", "[intercept] CDN request: ${url.take(120)}")
            val newRequest = request.newBuilder()
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36")
                .header("Referer", extractorLink.referer)
                .header("Origin", "https://vidhidepro.com")
                .header("Accept", "*/*")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            val response = chain
                .withConnectTimeout(30, TimeUnit.SECONDS)
                .withReadTimeout(30, TimeUnit.SECONDS)
                .proceed(newRequest)
            Log.d("SoloLatino", "[intercept] CDN response: ${response.code} ${response.header("content-type","?")} url=${url.take(100)}")
            response
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        Log.d("SoloLatino", "DEBUG: Iniciando getMainPage, página: $page, solicitud: ${request.name}")
        val items = ArrayList<HomePageList>()
        val urls = listOf(
            Pair("Series Recientes", "$mainUrl/series"),
            Pair("Animes Recientes", "$mainUrl/animes"),
            Pair("Doramas Recientes", "$mainUrl/doramas"),
            Pair("Películas Recientes", "$mainUrl/peliculas")
        )

        val homePageLists = urls.map { (name, url) ->
            val tvType = when (name) {
                "Series" -> TvType.TvSeries
                "Animes" -> TvType.Anime
                "Películas" -> TvType.Movie
                else -> TvType.Others
            }
            val html = safeAppGet(url)
            if (html == null) {
                Log.e("SoloLatino", "getMainPage - No se pudo obtener HTML para $url")
                return@map null
            }
            val doc = Jsoup.parse(html)
            val homeItems = doc.select("div.card").mapNotNull { card ->
                val title = card.selectFirst("span.card__title")?.text()
                val link = card.selectFirst("a")?.attr("href")
                val img = card.selectFirst("img.card__poster")?.attr("src") ?: ""
                Log.d("SoloLatino", "DEBUG: título=$title, link=$link, img=$img")
                if (title != null && link != null) {
                    newAnimeSearchResponse(title, fixUrl(link)) {
                        this.type = tvType
                        this.posterUrl = img
                    }
                } else {
                    Log.w("SoloLatino", "ADVERTENCIA: Elemento incompleto para URL: $url")
                    null
                }
            }
            Log.d("SoloLatino", "DEBUG: $name -> ${homeItems.size} items encontrados")
            HomePageList(name, homeItems)
        }.filterNotNull()

        items.addAll(homePageLists)
        Log.d("SoloLatino", "DEBUG: getMainPage finalizado. ${items.size} listas añadidas.")
        return newHomePageResponse(items, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        Log.d("SoloLatino", "DEBUG: search para query: $query")
        val url = "$mainUrl/buscar?q=$query"
        val html = safeAppGet(url) ?: run {
            Log.e("SoloLatino", "search - No se pudo obtener HTML para: $url")
            return emptyList()
        }
        val doc = Jsoup.parse(html)
        return doc.select("div.card").mapNotNull { card ->
            val title = card.selectFirst("span.card__title")?.text()
            val link = card.selectFirst("a")?.attr("href")
            val img = card.selectFirst("img.card__poster")?.attr("src") ?: ""
            if (title != null && link != null) {
                val isMovie = link.contains("/pelicula/")
                newAnimeSearchResponse(title, fixUrl(link)) {
                    this.type = if (isMovie) TvType.Movie else TvType.TvSeries
                    this.posterUrl = img
                }
            } else null
        }
    }


    override suspend fun load(url: String): LoadResponse? {
        Log.d("SoloLatino", "load - URL: $url")

        var cleanUrl = url
        val urlJsonMatch = Regex("""\{"url":"(https?:\/\/[^"]+)"\}""").find(url)
        if (urlJsonMatch != null) {
            cleanUrl = urlJsonMatch.groupValues[1]
        } else if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            cleanUrl = "https://" + cleanUrl.removePrefix("//")
        }

        if (cleanUrl.isBlank()) {
            Log.e("SoloLatino", "load - ERROR: URL en blanco.")
            return null
        }

        val html = safeAppGet(cleanUrl) ?: run {
            Log.e("SoloLatino", "load - No se pudo obtener HTML para: $cleanUrl")
            return null
        }
        val doc = Jsoup.parse(html)

        val rawTitle = doc.selectFirst("div.flex-1 h1")?.text()
            ?: doc.selectFirst("title")?.text()?.substringBefore("—")?.trim()
            ?: doc.selectFirst("title")?.text()?.substringBefore("|")?.trim()
            ?: ""

        val title = rawTitle
            .replace(Regex("(?i)Ver\\s+"), "")
            .replace(Regex("(?i)\\s+online.*"), "")
            .replace(Regex("(?i)\\s+latino.*"), "")
            .replace(Regex("(?i)\\s+en\\s+español.*"), "")
            .replace(Regex("(?i)\\s+solo\\s+en.*"), "")
            .trim()

        Log.d("SoloLatino", "load - Título limpio: $title")

        val tvType = if (cleanUrl.contains("/pelicula/")) TvType.Movie else TvType.TvSeries

        val description = doc.selectFirst("p.text-sm.leading-relaxed")?.text() ?: ""
        val detail = doc.selectFirst("div.flex-1.min-w-0")
        val tags = detail?.select("a[href*='/genero/']")?.map { it.text().trim() } ?: emptyList()
        val averageScore = doc.selectFirst("span.rating-badge__val")?.text()?.toDoubleOrNull()
        val durationMain = doc.select("div.flex.flex-wrap.items-center.gap-4.text-sm span")
            .firstOrNull { it.text().contains(Regex("(?i)\\d+h|\\d+m|\\d+\\s?min")) }
            ?.text()
            ?.let { durText ->
                val hours = Regex("""(\d+)h""").find(durText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val minutes = Regex("""(\d+)m""").find(durText)?.groupValues?.get(1)?.toIntOrNull() ?: 0

                val pureMinutes = if (hours == 0 && minutes == 0) {
                    Regex("""(\d+)""").find(durText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                } else 0

                val total = (hours * 60) + minutes + pureMinutes
                if (total > 0) total else null
            }

        val year = doc.select("div.flex.flex-wrap.items-center.gap-4.text-sm span")
            .firstOrNull { it.text().matches(Regex("""\d{4}""")) }
            ?.text()?.toIntOrNull()

        val poster = doc.selectFirst("div.flex-shrink-0 img")?.attr("src") ?: ""
        val backgroundPoster = doc.selectFirst("div.detail-hero__bg")
            ?.attr("style")
            ?.let { Regex("""url\('([^']+)'\)""").find(it)?.groupValues?.get(1) }
            ?: poster

        val episodes = if (tvType == TvType.TvSeries) {
            doc.select("div[data-season-panel] a.ep-item").mapNotNull { element ->
                val epUrl = fixUrl(element.attr("href"))
                val epTitle = element.selectFirst("p.text-sm.font-semibold")?.text() ?: ""
                val epNum = element.selectFirst("p.ep-num")?.text()
                val episodeNumber = epNum?.removePrefix("E")?.toIntOrNull()
                val seasonPanel = element.parents().firstOrNull { it.hasAttr("data-season-panel") }
                val seasonNumber = seasonPanel?.attr("data-season-panel")?.toIntOrNull()
                val epPoster = element.selectFirst("img.ep-thumb")?.attr("src") ?: ""
                val epDesc = element.selectFirst("p.line-clamp-2")?.text() ?: ""
                val epDate = element.select("p.text-xs").lastOrNull()?.text() ?: ""
                val epReleaseDate = if (epDate.isNotBlank()) {
                    try {
                        SimpleDateFormat("dd/MM/yyyy", Locale.US).parse(epDate)?.time
                    } catch (_: Exception) { null }
                } else null
                if (epUrl.isNotBlank() && epTitle.isNotBlank()) {
                    newEpisode(epUrl) {
                        this.name = epTitle
                        this.season = seasonNumber
                        this.episode = episodeNumber
                        this.posterUrl = epPoster
                        this.description = epDesc.ifBlank { null }
                        if (epReleaseDate != null) {
                            this.addDate(java.util.Date(epReleaseDate))
                        }
                    }
                } else null
            }
        } else listOf()

        //Log.d("SoloLatino", "load - ${episodes.size} episodios encontrados para $cleanUrl")

        val recommendations = doc.select("div.scroll-row div.card").mapNotNull { card ->
            val recLink = card.selectFirst("a")?.attr("href")
            val recTitle = card.selectFirst("span.card__title")?.text()
                ?: card.selectFirst("p.card__title")?.text()
            val recImg = card.selectFirst("img.card__poster")?.attr("src") ?: ""
            if (recTitle != null && recLink != null) {
                newAnimeSearchResponse(recTitle, fixUrl(recLink)) {
                    this.posterUrl = recImg
                    this.type = if (recLink.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
                }
            } else null
        }

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesLoadResponse(name = title, url = cleanUrl, type = tvType, episodes = episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backgroundPoster
                this.plot = description
                this.tags = tags
                this.recommendations = recommendations
                this.year = year
                this.duration = durationMain
                this.score = averageScore?.let { Score.from10(it) }
            }
            TvType.Movie -> newMovieLoadResponse(name = title, url = cleanUrl, type = tvType, dataUrl = cleanUrl) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backgroundPoster
                this.plot = description
                this.tags = tags
                this.recommendations = recommendations
                this.year = year
                this.duration = durationMain
                this.score = averageScore?.let { Score.from10(it) }
            }
            else -> null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val targetUrl = data.trim()
        Log.d("SoloLatino", "loadLinks - Iniciando en: $targetUrl")

        if (targetUrl.isBlank()) return false

        var sessionCookies = mapOf<String, String>()

        try {
            app.get("$mainUrl/sanctum/csrf-cookie", headers = baseHeaders, timeout = 15L).also {
                Log.d("SoloLatino", "loadLinks - Sanctum GET HTTP ${it.code}, cookieNames=${it.cookies.keys}")
                if (it.cookies.isNotEmpty()) sessionCookies = sessionCookies + it.cookies
            }
        } catch (_: Exception) { }

        val pageResp = app.get(targetUrl, headers = baseHeaders, cookies = sessionCookies, timeout = 30L)
        Log.d("SoloLatino", "loadLinks - Page GET HTTP ${pageResp.code}, cookieNames=${pageResp.cookies.keys}")
        if (!pageResp.isSuccessful) return false
        if (pageResp.cookies.isNotEmpty()) sessionCookies = sessionCookies + pageResp.cookies
        Log.d("SoloLatino", "loadLinks - session cookieNames=${sessionCookies.keys}")

        val html = pageResp.text
        val doc = pageResp.document

        val xsrfToken = java.net.URLDecoder.decode(
            sessionCookies["XSRF-TOKEN"] ?: "", "UTF-8"
        )

        val slOffset = try {
            val d = pageResp.headers["Date"]
            if (d != null) {
                val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
                fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
                (fmt.parse(d)?.time ?: 0L) - System.currentTimeMillis()
            } else 0L
        } catch (_: Exception) { 0L }
        Log.d("SoloLatino", "loadLinks - _slOff=$slOffset ms")

        val apiHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "X-XSRF-TOKEN" to xsrfToken,
            "X-Requested-With" to "XMLHttpRequest",
            "Referer" to targetUrl,
            "Origin" to mainUrl,
            "sec-fetch-dest" to "empty",
            "sec-fetch-mode" to "cors",
            "sec-fetch-site" to "same-origin",
        )
        Log.d("SoloLatino", "loadLinks - X-XSRF-TOKEN presente=${xsrfToken.isNotBlank()} len=${xsrfToken.length}")

        val serverUrls = mutableListOf<String>()
        val tokens = mutableSetOf<String>()

        doc.select("[data-server-btn]").forEach { btn ->
            btn.attr("data-player-token").ifBlank { null }?.let { tokens.add(it) }
        }

        if (tokens.isEmpty()) {
            Regex("""data-player-token="([^"]+)""").findAll(html).forEach {
                tokens.add(it.groupValues[1])
            }
        }

        if (tokens.isEmpty()) {
            Regex("""eyJpdiI6I[A-Za-z0-9+/]{1,}={0,2}""").findAll(html).forEach {
                tokens.add(it.value)
            }
        }

        if (tokens.isNotEmpty()) {
            Log.d("SoloLatino", "loadLinks - ${tokens.size} tokens encontrados")
            tokens.toList().amap { token ->
                try {
                    val render = slRender(token, slOffset)
                    val apiResp = app.post(
                        "$mainUrl/api/player-url",
                        json = mapOf("t" to token),
                        headers = apiHeaders + ("X-SL-Render" to render),
                        cookies = sessionCookies,
                        timeout = 15L
                    )
                    Log.d("SoloLatino", "loadLinks - POST /api/player-url render=$render HTTP ${apiResp.code}, body=${apiResp.text.take(200)}")
                    val playerData = tryParseJson<PlayerUrlResponse>(apiResp.text)
                    if (playerData == null) {
                        Log.e("SoloLatino", "loadLinks - No se pudo parsear respuesta JSON")
                    } else {
                        Log.d("SoloLatino", "loadLinks - Respuesta parseada: url=${playerData.url}, type=${playerData.type}")
                        if (!playerData.url.isNullOrBlank()) serverUrls.add(playerData.url)
                    }
                } catch (e: Exception) {
                    Log.e("SoloLatino", "loadLinks - Error con token: ${e.message}")
                }
            }
        }

        var lazyToken: String? = null
        if (serverUrls.isEmpty()) {
            doc.selectFirst("#player-frame[data-lazy-embed]")?.attr("data-lazy-embed")?.ifBlank { null }?.let { tk ->
                lazyToken = tk
                try {
                    val render = slRender(tk, slOffset)
                    val apiResp = app.post(
                        "$mainUrl/api/player-embed",
                        json = mapOf("t" to tk),
                        headers = apiHeaders + ("X-SL-Render" to render),
                        cookies = sessionCookies,
                        timeout = 15L
                    )
                    Log.d("SoloLatino", "loadLinks - POST /api/player-embed HTTP ${apiResp.code}, body=${apiResp.text.take(200)}")
                    tryParseJson<PlayerUrlResponse>(apiResp.text)?.let { data ->
                        if (!data.url.isNullOrBlank()) serverUrls.add(data.url)
                    }
                } catch (e: Exception) {
                    Log.e("SoloLatino", "loadLinks - Error con lazy embed: ${e.message}")
                }
            }
        }

        if (serverUrls.isEmpty() && tokens.isNotEmpty()) {
            Log.w("SoloLatino", "loadLinks - POST bloqueado por Cloudflare, resolviendo ${tokens.size} tokens en WebView")
            val wvUrls = resolvePlayerUrlsViaWebView(targetUrl, tokens.toList(), lazyToken, mainUrl)
            if (wvUrls.isNotEmpty()) {
                Log.d("SoloLatino", "loadLinks - WebView devolvio ${wvUrls.size} servidores")
                serverUrls.addAll(wvUrls)
            } else {
                Log.e("SoloLatino", "loadLinks - WebView no devolvio servidores")
            }
        }

        if (serverUrls.isEmpty()) {
            Log.e("SoloLatino", "loadLinks - No se encontraron servidores en la página.")
            return false
        }

        Log.d("SoloLatino", "loadLinks - Total servidores detectados: ${serverUrls.size}")
        val emitted = java.util.concurrent.atomic.AtomicInteger(0)
        val countingCallback: (ExtractorLink) -> Unit = { link ->
            emitted.incrementAndGet()
            Log.d("SoloLatino", "loadLinks EMIT -> ${link.source} ${link.url.take(90)} q=${link.quality}")
            callback.invoke(link)
        }
        val countingSub: (SubtitleFile) -> Unit = { sub ->
            Log.d("SoloLatino", "loadLinks SUB -> ${sub.lang} ${sub.url.take(90)}")
            subtitleCallback.invoke(sub)
        }

        serverUrls.distinct().amap { rawUrl ->
            val fixedSrc = fixUrl(rawUrl)
            Log.d("SoloLatino", "loadLinks - Procesando: $fixedSrc")

            when {
                fixedSrc.contains("embed69.org") -> {
                    Log.d("SoloLatino", "BRANCH: embed69.org")
                    val embed69Headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                        "Accept" to "*/*",
                        "Referer" to fixedSrc,
                    )
                    val fetched = fetchBypassingAnubis(fixedSrc, embed69Headers)
                    if (fetched == null) {
                        Log.e("SoloLatino", "embed69 - fetch falló")
                        return@amap
                    }
                    var embedHtml = fetched.first
                    var embedDoc = fetched.second
                    Log.d("SoloLatino", "embed69 - length=${embedHtml.length}")
                    var dataLinkScript = embedDoc.select("script")
                        .firstOrNull { it.html().contains("dataLink =") }
                    if (dataLinkScript == null && (embedHtml.length < 10000 || embedHtml.contains("Just a moment", true) || embedHtml.contains("anubis_challenge"))) {
                        Log.w("SoloLatino", "embed69 - respuesta bloqueada; intentando recuperar HTML con WebView")
                        val browserHtml = renderViaWebView(
                            pageUrl = fixedSrc,
                            referer = targetUrl,
                            waitMs = 12000L,
                            readyJs = "h.includes('dataLink =')&&(h.includes('POW_CHALLENGE')||h.includes('LINK_CHALLENGE'))"
                        )
                        if (!browserHtml.isNullOrBlank()) {
                            embedHtml = browserHtml
                            embedDoc = Jsoup.parse(embedHtml, fixedSrc)
                            dataLinkScript = embedDoc.select("script")
                                .firstOrNull { it.html().contains("dataLink =") }
                            Log.d("SoloLatino", "embed69 - WebView HTML length=${embedHtml.length}, dataLink=${dataLinkScript != null}")
                        } else {
                            Log.w("SoloLatino", "embed69 - WebView no devolvió HTML")
                        }
                    }
                    if (dataLinkScript == null) {
                        Log.e("SoloLatino", "embed69 - No se encontró script con 'dataLink ='")
                        embedDoc.select("script").forEach { s ->
                            val h = s.html()
                            if (h.length in 50..500) Log.d("SoloLatino", "embed69 script: ${h.take(200)}")
                        }
                    } else {
                        Log.d("SoloLatino", "embed69 - script con dataLink encontrado")
                        val dataLinkJson = dataLinkScript.html()
                            .substringAfter("dataLink =")
                            .substringBefore(";")
                            .trim()
                        Log.d("SoloLatino", "embed69 - dataLink JSON: ${dataLinkJson.take(300)}")


                        val serversList = tryParseJson<List<ServersByLang>>(dataLinkJson)
                            ?: resolveDataLinkExpr(dataLinkJson)?.let { tryParseJson<List<ServersByLang>>(it) }

                        val pageHtml = embedHtml
                        val linkChallenge = Regex("""LINK_CHALLENGE\s*=\s*'([^']+)'""").find(pageHtml)?.groupValues?.get(1)
                        val linkSalt = Regex("""LINK_SALT\s*=\s*'([^']+)'""").find(pageHtml)?.groupValues?.get(1)
                        val legacyChallenge = Regex("""POW_CHALLENGE\s*=\s*'([^']+)'""").find(pageHtml)?.groupValues?.get(1)
                        val legacySalt = Regex("""POW_SALT\s*=\s*'([^']+)'""").find(pageHtml)?.groupValues?.get(1)
                        val embedChallenge = linkChallenge ?: legacyChallenge
                        val embedSalt = linkSalt ?: legacySalt
                        if (embedChallenge == null || embedSalt == null) {
                            Log.e("SoloLatino", "embed69 - No se pudo extraer LINK_CHALLENGE/SALT (ni POW_*) de la página")
                            return@amap
                        }
                        Log.d("SoloLatino", "embed69 - challenge=$embedChallenge salt=$embedSalt modo=${if (linkChallenge != null) "LINK" else "POW-legacy"}")

                        serversList?.amap { lang ->
                            val encryptedLinks = lang.sortedEmbeds.mapNotNull { it.link }
                            if (encryptedLinks.isEmpty()) return@amap
                            Log.d("SoloLatino", "embed69 - ${encryptedLinks.size} enlaces encriptados para ${lang.videoLanguage}")

                            val aesKey = if (linkChallenge != null) {

                                java.security.MessageDigest.getInstance("SHA-256")
                                    .digest((embedChallenge + embedSalt).toByteArray(Charsets.UTF_8))
                            } else {

                                withContext(Dispatchers.Default) { solveEmbed69PoW(embedChallenge, embedSalt) }
                            }
                            if (aesKey == null) {
                                Log.e("SoloLatino", "embed69 - fallo al derivar AES key (challenge=${embedChallenge.take(8)}...)")
                                return@amap
                            }
                            Log.d("SoloLatino", "embed69 - AES key derivada, decrypting ${encryptedLinks.size} links")
                            val langTag = when (lang.videoLanguage?.uppercase()) {
                                "LAT" -> "LATINO"
                                "SUB", "ENGLISH" -> "SUBTITULADO"
                                "ESP", "SPANISH" -> "CASTELLANO"
                                "ENG", "VOSE" -> "VOSE"
                                "JAP", "JAPANESE" -> "JAPONES"
                                else -> lang.videoLanguage ?: "??"
                            }
                            encryptedLinks.amap { encrypted ->
                                val decryptedUrl = decryptAESLocal(encrypted, aesKey)
                                if (decryptedUrl != null) {
                                    Log.d("SoloLatino", "embed69 - decrypted: ${decryptedUrl.take(100)}")
                                    val normalizedUrl = fixHostsLinks(decryptedUrl)
                                    val originalHost = try { java.net.URL(decryptedUrl).host.lowercase() } catch (_: Exception) { "" }
                                    val vidHideAliases = setOf("morencius.com", "minochinos.com", "mivalyo.com", "dinisglows.com", "dhtpre.com")

                                    val sourceUrl = if (originalHost in vidHideAliases) decryptedUrl else normalizedUrl
                                    loadSourceNameExtractor(langTag, sourceUrl, fixedSrc, countingSub, countingCallback)
                                } else {
                                    Log.w("SoloLatino", "embed69 - decrypt null para $encrypted")
                                }
                            }
                        } ?: Log.e("SoloLatino", "embed69 - No se pudo parsear dataLink JSON")
                    }
                }

                fixedSrc.contains("xupalace.org") -> {
                    Log.d("SoloLatino", "BRANCH: xupalace.org")
                    val xupalaceHtml = app.get(fixedSrc, headers = baseHeaders).text
                    val regex = Regex("""go_to_playerVast\s*\(\s*'([^']+)'""")
                    val foundLinks = regex.findAll(xupalaceHtml).map { it.groupValues[1] }.distinct().toList()

                    if (foundLinks.isNotEmpty()) {
                        Log.d("SoloLatino", "xupalace - ${foundLinks.size} links por go_to_playerVast")
                        foundLinks.amap { link ->
                            loadExtractor(fixHostsLinks(fixUrl(link)), fixedSrc, countingSub, countingCallback)
                        }
                    } else {
                        val docX = Jsoup.parse(xupalaceHtml)
                        val liLinks = docX.select("li[onclick*='http']").mapNotNull {
                            val clickAttr = it.attr("onclick")
                            Regex("'([^']+)'").find(clickAttr)?.groupValues?.get(1)
                        }
                        Log.d("SoloLatino", "xupalace - ${liLinks.size} links por li onclick")
                        liLinks.amap { loadExtractor(fixHostsLinks(fixUrl(it)), fixedSrc, countingSub, countingCallback) }
                    }
                }

                else -> {
                    Log.d("SoloLatino", "BRANCH: Direct/Generic: $fixedSrc")
                    val cleanUrl = fixHostsLinks(fixedSrc)
                    Log.d("SoloLatino", "generic - intentando loadExtractor con: $cleanUrl")
                    try {
                        val genResp = app.get(cleanUrl, headers = baseHeaders, timeout = 15L)
                        Log.d("SoloLatino", "generic - respuesta HTTP ${genResp.code}, length=${genResp.text.length}")
                        genResp.document.select("iframe").forEach { iframe ->
                            val iframeSrc = iframe.attr("src")
                            if (iframeSrc.isNotBlank()) {
                                Log.d("SoloLatino", "generic - iframe encontrado: $iframeSrc")
                                loadExtractor(fixUrl(iframeSrc), targetUrl, countingSub, countingCallback)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("SoloLatino", "generic - error: ${e.message}")
                    }
                    Log.d("SoloLatino", "generic - loadExtractor direct $cleanUrl")
                    loadExtractor(cleanUrl, targetUrl, countingSub, countingCallback)
                }
            }
        }
        Log.d("SoloLatino", "loadLinks FIN total emitidos=${emitted.get()} servidores=${serverUrls.size}")
        if (emitted.get() == 0) Log.e("SoloLatino", "loadLinks 0 links emitidos -> 'enlaces no encontrados'")

        return true
    }

    // ------------------------------------------------------------------
    // Anubis anti-bot (embed69.org)
    // ------------------------------------------------------------------

    private class TinyResp(
        val code: Int,
        val body: String,
        val headerFields: Map<String, List<String>>
    )

    private suspend fun tinyGet(
        url: String,
        headers: Map<String, String>,
        cookieHeader: String?,
        timeoutMs: Int = 30000
    ): TinyResp {
        return withContext(Dispatchers.IO) {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = false
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                for ((k, v) in headers) conn.setRequestProperty(k, v)
                if (cookieHeader != null) conn.setRequestProperty("Cookie", cookieHeader)
                val code = conn.responseCode
                val input = try {
                    conn.inputStream
                } catch (_: Exception) {
                    conn.errorStream
                }
                val body = input?.readBytes()?.toString(Charsets.UTF_8) ?: ""
                val fields = conn.headerFields ?: emptyMap()
                TinyResp(code, body, fields)
            } finally {
                try { conn.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun setCookieList(r: TinyResp): List<String> =
        (r.headerFields["Set-Cookie"] ?: r.headerFields["set-cookie"] ?: emptyList())

    private fun cookieMap(headerValues: List<String>, into: MutableMap<String, String>) {
        for (line in headerValues) {
            val assignment = line.substringBefore(";")
            val eq = assignment.indexOf('=')
            if (eq <= 0) continue
            val k = assignment.substring(0, eq).trim()
            val v = assignment.substring(eq + 1).trim()
            if (k.isNotBlank()) into[k] = v
        }
    }

    private fun buildCookieHeader(cookies: Map<String, String>): String =
        cookies.entries.joinToString("; ") { (k, v) -> "$k=$v" }

    private suspend fun fetchBypassingAnubis(
        pageUrl: String,
        headers: Map<String, String>
    ): Pair<String, org.jsoup.nodes.Document>? {
        return try {
            val r1 = tinyGet(pageUrl, headers, null, 30000)
            if (!r1.body.contains("anubis_challenge")) {
                Log.d("SoloLatino", "Anubis: no challenge (HTTP ${r1.code} len=${r1.body.length})")
                return r1.body to Jsoup.parse(r1.body, pageUrl)
            }
            Log.d("SoloLatino", "Anubis: challenge detectado en $pageUrl")

            val challengeJson = Regex(
                """<script id="anubis_challenge" type="application/json">(.*?)</script>""",
                RegexOption.DOT_MATCHES_ALL
            ).find(r1.body)?.groupValues?.get(1)
            if (challengeJson == null) {
                Log.e("SoloLatino", "Anubis: script de challenge no encontrado")
                return null
            }
            val challengeObj = try { org.json.JSONObject(challengeJson) } catch (_: Exception) { null }
            val challenge = challengeObj?.optJSONObject("challenge")
            val rules = challengeObj?.optJSONObject("rules")
            val id = challenge?.optString("id") ?: ""
            val randomData = challenge?.optString("randomData") ?: ""
            val difficulty = challenge?.optInt("difficulty", 0) ?: 0
            val algorithm = rules?.optString("algorithm", "fast") ?: "fast"
            if (id.isBlank() || randomData.isBlank() || difficulty <= 0) {
                Log.e("SoloLatino", "Anubis: challenge incompleto (id=$id diff=$difficulty)")
                return null
            }
            if (algorithm != "fast") {
                Log.e("SoloLatino", "Anubis: algoritmo no soportado: $algorithm")
                return null
            }
            Log.d("SoloLatino", "Anubis: PoW difficulty=$difficulty")
            val solved = withContext(Dispatchers.Default) { solveAnubisPow(randomData, difficulty) }
            if (solved == null) {
                Log.e("SoloLatino", "Anubis: PoW no resuelto")
                return null
            }
            Log.d("SoloLatino", "Anubis: resuelto nonce=${solved.second}")

            val cookies = linkedMapOf<String, String>()
            cookieMap(setCookieList(r1), cookies)
            Log.d("SoloLatino", "Anubis: verificación cookies=[${cookies.keys}]")

            val u = try { java.net.URL(pageUrl) } catch (_: Exception) { null } ?: return null
            val redir = (u.path ?: "/") + (u.query?.let { "?$it" } ?: "")
            val passUrl = "${u.protocol}://${u.host}/.within.website/x/cmd/anubis/api/pass-challenge?id=${java.net.URLEncoder.encode(id, "UTF-8")}&response=${java.net.URLEncoder.encode(solved.first, "UTF-8")}&nonce=${solved.second}&redir=${java.net.URLEncoder.encode(redir, "UTF-8")}&elapsedTime=1500"
            val passHeaders = headers + ("Referer" to pageUrl)
            val r2 = tinyGet(passUrl, passHeaders, buildCookieHeader(cookies), 20000)
            Log.d("SoloLatino", "Anubis: pass-challenge HTTP ${r2.code}")
            cookieMap(setCookieList(r2), cookies)
            Log.d("SoloLatino", "Anubis: cookies tras pass [${cookies.keys}]")

            val r3 = tinyGet(pageUrl, headers + ("Cookie" to buildCookieHeader(cookies)), null, 30000)
            val ok = r3.code in 200..299 && !r3.body.contains("anubis_challenge")
            Log.d("SoloLatino", "Anubis: FINAL HTTP ${r3.code} len=${r3.body.length} dataLink=${r3.body.contains("dataLink =")}")
            if (!ok) return null
            r3.body to Jsoup.parse(r3.body, pageUrl)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("SoloLatino", "Anubis: error ${e::class.simpleName}: ${e.message}")
            null
        }
    }

    private fun solveAnubisPow(randomData: String, difficulty: Int): Pair<String, Long>? {
        val fullBytes = difficulty / 2
        val halfNibble = difficulty % 2 == 1
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val t0 = System.currentTimeMillis()
        var nonce = 0L
        val data = randomData.toByteArray(Charsets.UTF_8)
        while (nonce < 100_000_000L) {
            if (System.currentTimeMillis() - t0 > 60_000L) return null
            val input = data + nonce.toString().toByteArray(Charsets.UTF_8)
            val hash = digest.digest(input)
            var ok = true
            for (i in 0 until fullBytes) {
                if (hash[i] != 0.toByte()) { ok = false; break }
            }
            if (ok && halfNibble && (hash[fullBytes].toInt() and 0xF0) != 0) ok = false
            if (ok) {
                val hex = hash.joinToString("") { "%02x".format(it) }
                return hex to nonce
            }
            nonce++
        }
        return null
    }
}

private val HEX_CHARS = "0123456789abcdef".toCharArray()

private fun ByteArray.toHexFast(): String {
    val c = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        c[i * 2] = HEX_CHARS[v ushr 4]
        c[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(c)
}

private suspend fun solveEmbed69PoW(challenge: String, salt: String): ByteArray? {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    var nonce = 0L
    val maxAttempts = 500000L
    powMutex.withLock {
    while (nonce < maxAttempts) {
        if (nonce % 4096 == 0L) yield()
        val input = "$challenge$nonce".toByteArray(Charsets.UTF_8)
        val hash = md.digest(input).toHexFast()
        if (hash.startsWith("000")) {
            Log.d("SoloLatino", "embed69 PoW - nonce=$nonce hash=${hash.take(8)}")
            return java.security.MessageDigest.getInstance("SHA-256")
                .digest("$challenge$nonce$salt".toByteArray(Charsets.UTF_8))
        }
        nonce++
    }
    }
    Log.e("SoloLatino", "embed69 PoW - no solution found after $maxAttempts attempts")
    return null
}


private fun resolveDataLinkExpr(rawExpression: String?): String? {
    if (rawExpression.isNullOrBlank()) return null
    var expr = rawExpression.trim().trimEnd(';')
    fun String.removeOuterCall(prefix: String): String? {
        if (!startsWith(prefix, ignoreCase = true) || !endsWith(')')) return null
        val start = indexOf('(')
        val end = lastIndexOf(')')
        if (start == -1 || end == -1 || end <= start) return null
        return substring(start + 1, end).trim()
    }
    fun String.trimMatchingQuotes(): String =
        if ((startsWith('"') && endsWith('"')) || (startsWith('\'') && endsWith('\''))) {
            substring(1, length - 1)
        } else this
    while (true) {
        val next = expr.removeOuterCall("window.JSON.parse")
            ?: expr.removeOuterCall("JSON.parse")
            ?: expr.removeOuterCall("window.decodeURIComponent")?.trimMatchingQuotes()?.let {
                runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull()
            }
            ?: expr.removeOuterCall("decodeURIComponent")?.trimMatchingQuotes()?.let {
                runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull()
            }
            ?: expr.removeOuterCall("window.atob")?.trimMatchingQuotes()?.let {
                runCatching { String(Base64.decode(it, Base64.DEFAULT)) }.getOrNull()
            }
            ?: expr.removeOuterCall("atob")?.trimMatchingQuotes()?.let {
                runCatching { String(Base64.decode(it, Base64.DEFAULT)) }.getOrNull()
            }
            ?: break
        expr = next
    }
    return expr.trim().trimMatchingQuotes().takeIf { it.isNotBlank() }
}

private fun decryptAESLocal(encryptedBase64: String, aesKey: ByteArray): String? {
    return try {
        val raw = Base64.decode(encryptedBase64, Base64.NO_WRAP)
        if (raw.size < 17) {
            Log.e("SoloLatino", "AES decryption: raw data too short (${raw.size} bytes)")
            return null
        }
        val iv = raw.copyOfRange(0, 16)
        val ciphertext = raw.copyOfRange(16, raw.size)
        if (ciphertext.size % 16 != 0) {
            Log.e("SoloLatino", "AES decryption: ciphertext not multiple of block size (${ciphertext.size})")
            return null
        }
        val keySpec = SecretKeySpec(aesKey.copyOfRange(0, 32), "AES")
        try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
            val decrypted = cipher.doFinal(ciphertext)
            return String(decrypted, Charsets.UTF_8)
        } catch (e1: Exception) {
            Log.w("SoloLatino", "AES PKCS5 failed: ${e1.message}, trying NoPadding")
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
            val decrypted = cipher.doFinal(ciphertext)
            val padByte = decrypted.last().toInt() and 0xFF
            var padLen = if (padByte in 1..16) padByte else 0
            if (padLen > 0) {
                for (i in decrypted.size - padLen until decrypted.size) {
                    if ((decrypted[i].toInt() and 0xFF) != padByte) {
                        padLen = 0
                        break
                    }
                }
            }
            return String(decrypted.copyOfRange(0, decrypted.size - padLen), Charsets.UTF_8)
        }
    } catch (e: Exception) {
        Log.e("SoloLatino", "AES decrypt error: ${e.message}")
        null
    }
}

private fun isCfChallenge(html: String): Boolean {
    val title = Regex("""<title[^>]*>([^<]*)</title>""", RegexOption.IGNORE_CASE)
        .find(html)?.groupValues?.get(1)?.lowercase().orEmpty()
    val challengeTitle = title.contains("just a moment") || title.contains("un momento") || title.contains("attention required")
    val challengeBox = html.contains("cf-challenge-running") || html.contains("challenge-error-text") || html.contains("cf_chl_opt")
    return challengeTitle && (challengeBox || html.length < 15000)
}

private const val SW_READY_JS = "h.includes('.m3u8')||h.includes('jwplayer')"
private const val DUMP_JS = "(function(){try{NativeBridge.onHtml(document.documentElement.outerHTML);}catch(e){NativeBridge.onHtml('ERR:'+e);}})()"

private val webViewMutex = Mutex()

private suspend fun renderViaWebView(pageUrl: String, referer: String?, waitMs: Long = 12000L, readyJs: String? = null): String? {
    webViewMutex.withLock {
        return withContext(Dispatchers.Main) {
        val appCtx = SoloLatinoProvider.pluginContext?.applicationContext ?: run {
            Log.w("SoloLatino", "[WebView] sin context")
            return@withContext null
        }
        var webView: WebView? = null
        val mainHandler = Handler(Looper.getMainLooper())
        try {
            webView = WebView(appCtx)
            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
            }
            val deferred = CompletableDeferred<String?>()
            val polls = java.util.concurrent.atomic.AtomicInteger(0)
            val maxPolls = (waitMs / 2000L).toInt().coerceAtLeast(1)
            fun dump() {
                if (deferred.isCompleted) return
                try {
                    webView?.evaluateJavascript(DUMP_JS, null)
                } catch (_: Exception) {
                    if (!deferred.isCompleted) deferred.complete(null)
                }
            }
            fun pollOnce() {
                if (deferred.isCompleted) return
                try {
                    webView?.evaluateJavascript(
                        "(function(){try{var h=document.documentElement.outerHTML;NativeBridge.onPoll(($readyJs));}catch(e){NativeBridge.onPoll(false);}})()",
                        null
                    )
                } catch (_: Exception) {
                    if (!deferred.isCompleted) deferred.complete(null)
                }
            }
            webView.addJavascriptInterface(object {
                @JavascriptInterface
                fun onHtml(html: String) {
                    if (!deferred.isCompleted) deferred.complete(html)
                }

                @JavascriptInterface
                fun onPoll(ready: Boolean) {

                    mainHandler.post {
                        if (deferred.isCompleted) return@post
                        if (ready) {
                            Log.d("SoloLatino", "[WebView] listo antes de tiempo, dumpeando")
                            dump()
                            return@post
                        }
                        if (polls.incrementAndGet() >= maxPolls) {
                            dump()
                        } else {
                            mainHandler.postDelayed({ pollOnce() }, 2000L)
                        }
                    }
                }
            }, "NativeBridge")
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    polls.set(0)
                    if (readyJs != null) {
                        mainHandler.postDelayed({ pollOnce() }, 2000L)
                    } else {
                        mainHandler.postDelayed({ dump() }, waitMs)
                    }
                }

                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    Log.w("SoloLatino", "[WebView] recurso fallo $errorCode ${failingUrl?.take(80)}")
                }
            }
            if (!referer.isNullOrBlank()) webView.loadUrl(pageUrl, mapOf("Referer" to referer))
            else webView.loadUrl(pageUrl)
            Log.d("SoloLatino", "[WebView] renderizando ${pageUrl.take(100)}")
            withTimeoutOrNull(waitMs + 15000L) { deferred.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {

            Log.w("SoloLatino", "[WebView] error grave: ${t::class.simpleName}: ${t.message}")
            null
        } finally {
            try { mainHandler.removeCallbacksAndMessages(null) } catch (_: Exception) {}
            try { webView?.destroy() } catch (_: Exception) {}
        }
    }
}
}

private suspend fun resolvePlayerUrlsViaWebView(
    pageUrl: String,
    tokens: List<String>,
    lazyToken: String?,
    mainUrl: String,
    timeoutMs: Long = 60000L,
): List<String> {
    if (tokens.isEmpty() && lazyToken.isNullOrBlank()) return emptyList()

    val tokensJs = tokens.joinToString(",") { t ->
        "'" + t.replace("\\", "\\\\").replace("'", "\\'") + "'"
    }
    val lazyJs = (lazyToken ?: "").replace("\\", "\\\\").replace("'", "\\'")

    val hookJs = """
        (function(){
          if (window.__slFetchHooked) return;
          window.__slFetchHooked = true;
          window.__slCapture = window.__slCapture || [];
          function isApi(u){ u = String(u || ''); return u.indexOf('/api/player-url') >= 0 || u.indexOf('/api/player-embed') >= 0; }
          function diag(msg){ try { if (typeof SlBridge !== 'undefined' && SlBridge.onDiag) SlBridge.onDiag(msg); } catch(e) {} }
          function grab(txt){
            try { var j = JSON.parse(txt); if (j && j.url) window.__slCapture.push(j.url); } catch(e) {}
          }
          // 1) fetch del sitio (el que calcula X-SL-Render)
          var orig = window.fetch;
          window.fetch = function(){
            var args = arguments;
            var u = String((args[0] && args[0].url) || args[0] || '');
            var p = orig.apply(this, args);
            try {
              if (isApi(u)) {
                diag('fetch api=' + u.split('?')[0]);
                p.then(function(r){
                  try { r.clone().text().then(grab).catch(function(){}); } catch(e) {}
                }).catch(function(){});
              }
            } catch(e) {}
            return p;
          };
          // 2) XMLHttpRequest, por si el player usa XHR en vez de fetch
          try {
            var OX = window.XMLHttpRequest;
            function WrappedXHR(){
              var x = new OX();
              var url = '';
              var oldOpen = x.open;
              x.open = function(){ url = String(arguments[1] || ''); return oldOpen.apply(this, arguments); };
              var oldSend = x.send;
              x.send = function(){
                var self = this;
                try { if (isApi(url)) { diag('xhr api=' + url.split('?')[0]); self.addEventListener('load', function(){ try { grab(self.responseText); } catch(e) {} }); } } catch(e) {}
                return oldSend.apply(this, arguments);
              };
              return x;
            }
            WrappedXHR.prototype = OX.prototype;
            window.XMLHttpRequest = WrappedXHR;
          } catch(e) {}
          // 3) diagnostico del escudo (sin tokens ni cookies)
          try {
            if (typeof SlBridge !== 'undefined' && SlBridge.onDiag)
              SlBridge.onDiag('off=' + typeof window._slOff + ':' + window._slOff + ' hashFn=' + typeof window._slH);
          } catch(e) {}
        })()
    """.trimIndent()

    val kickJs = """
        (function(){
          try{
            if (window.__slRun) return 'busy';
            var ready = document.querySelector('[data-server-btn]') || document.getElementById('player-frame');
            if (!ready) return 'wait';
            window.__slRun = true;
            window.__slTries = (window.__slTries || 0) + 1;
            // Primero: respuestas reales ya capturadas del fetch del propio sitio.
            var captured = window.__slCapture || [];
            if (captured.length) {
              try { SlBridge.onUrls(JSON.stringify(captured)); } catch(e) {}
              return 'captured';
            }
            // Disparar el boton real del sitio: su JS calcula x-sl-render y hace el POST.
            var btn = document.querySelector('[data-server-btn]') ||
                      document.querySelector('button[data-server-btn]') ||
                      document.querySelector('button.server-btn') ||
                      document.querySelector('button[submit]');
            try { if (typeof SlBridge !== 'undefined' && SlBridge.onDiag)
              SlBridge.onDiag('btns=' + document.querySelectorAll('button').length +
                ' server=' + document.querySelectorAll('[data-server-btn],button.server-btn,button[submit]').length +
                ' frame=' + !!document.getElementById('player-frame')); } catch(e) {}
            if (btn) { try { btn.click(); } catch(e) {} }
            var toks = [$tokensJs];
            var lazy = '$lazyJs';
            (async function(){
              var out = [];
              var errs = [];
              var tok = '';
              try {
                var m = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
                tok = m ? decodeURIComponent(m[1]) : '';
              } catch(e) {}
              var hdr = {'Content-Type':'application/json','Accept':'application/json','X-Requested-With':'XMLHttpRequest'};
              if (tok) hdr['X-XSRF-TOKEN'] = tok;
              for (var i=0;i<toks.length;i++){
                try {
                  var r = await fetch('/api/player-url', {method:'POST', credentials:'same-origin', headers:hdr, body: JSON.stringify({t: toks[i]})});
                  var txt = await r.text();
                  var u = '';
                  try { u = JSON.parse(txt).url || ''; } catch(e) {}
                  if (u) { out.push(u); }
                  else { errs.push('tok' + i + ' http=' + r.status + ' body=' + txt.slice(0,90)); }
                } catch(e) { errs.push('tok' + i + ' ex=' + e); }
              }
              if (lazy) {
                try {
                  var r2 = await fetch('/api/player-embed', {method:'POST', credentials:'same-origin', headers:hdr, body: JSON.stringify({t: lazy})});
                  var txt2 = await r2.text();
                  var u2 = '';
                  try { u2 = JSON.parse(txt2).url || ''; } catch(e) {}
                  if (u2) { out.push(u2); }
                  else { errs.push('lazy http=' + r2.status + ' body=' + txt2.slice(0,90)); }
                } catch(e) { errs.push('lazy ex=' + e); }
              }
              if (out.length) {
                try { SlBridge.onUrls(JSON.stringify(out)); } catch(e) {}
              } else {
                try { SlBridge.onErr(errs.join(' || ').slice(0,400)); } catch(e) {}
                // A 403 challenge is not fixed by replaying the same POST. Let the
                // native bridge decide whether to change UA / finish this attempt.
                if (window.__slTries < 2) { window.__slRun = false; }
                else { try { SlBridge.onUrls('[]'); } catch(e) {}
                }
              }
            })();
            return 'started';
          } catch(e) { return 'err:' + e; }
        })()
    """.trimIndent()

    return webViewMutex.withLock {
        withContext(Dispatchers.Main) {
            val appCtx = SoloLatinoProvider.pluginContext?.applicationContext
            if (appCtx == null) {
                Log.w("SoloLatino", "[WV] sin context")
                return@withContext emptyList<String>()
            }
            var webView: WebView? = null
            val mainHandler = Handler(Looper.getMainLooper())
            val deferred = CompletableDeferred<List<String>>()

            var phase = 0
            var lastErr = ""
            var clearanceTries = 0
            try {
                webView = WebView(appCtx)
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
                }
                webView.addJavascriptInterface(object {
                    @JavascriptInterface
                    fun onUrls(json: String) {
                        if (deferred.isCompleted) return
                        val list = try {
                            val arr = org.json.JSONArray(json)
                            (0 until arr.length()).mapNotNull { idx ->
                                arr.optString(idx, "").takeIf { u -> u.startsWith("http") }
                            }
                        } catch (t: Throwable) {
                            Log.w("SoloLatino", "[WV] JSON de servidores invalido: ${t.message}")
                            emptyList<String>()
                        }
                        if (list.isNotEmpty()) {
                            Log.d("SoloLatino", "[WV] servidores resueltos: ${list.size} -> $list")
                            deferred.complete(list)
                            return
                        }

                        if (phase < 2 && !lastErr.contains("http=403")) {
                            Log.w("SoloLatino", "[WV] 0 URLs en fase $phase (último error: ${lastErr.take(200)}) -> reintentando con UA Android")
                            mainHandler.post {
                                if (deferred.isCompleted) return@post
                                phase = 2
                                val wv = webView ?: return@post
                                try {
                                    wv.settings.userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Mobile Safari/537.36"
                                } catch (t: Throwable) { }
                                mainHandler.postDelayed({
                                    if (!deferred.isCompleted) {
                                        Log.d("SoloLatino", "[WV] fase 2: recargando página con UA Android")
                                        wv.loadUrl(pageUrl)
                                    }
                                }, 200L)
                            }
                        } else {
                            Log.e("SoloLatino", "[WV] 0 URLs tras las 2 variantes (último error: ${lastErr.take(200)})")
                            deferred.complete(emptyList())
                        }
                    }

                    @JavascriptInterface
                    fun onDiag(msg: String) {
                        Log.d("SoloLatino", "[WV] diag: ${msg.take(300)}")
                    }

                    @JavascriptInterface
                    fun onErr(msg: String) {
                        lastErr = msg
                        Log.w("SoloLatino", "[WV] player-url sin JSON (Cloudflare?): $msg")
                        if (msg.contains("http=403") && phase == 1) {

                            mainHandler.post {
                                if (deferred.isCompleted || phase != 1) return@post
                                phase = 2
                                webView?.settings?.userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Mobile Safari/537.36"
                                webView?.loadUrl(pageUrl)
                            }
                        } else if (msg.contains("http=403") && phase == 2) {
                            deferred.complete(emptyList())
                        }
                    }
                }, "SlBridge")

                fun kick() {
                    if (deferred.isCompleted) return
                    if (phase == 0) return
                    val wv = webView ?: return
                    try {
                        wv.evaluateJavascript(kickJs) { result ->
                            val r = (result ?: "").trim('"').replace("\\\"", "\"")
                            Log.d("SoloLatino", "[WV] kick(fase $phase) -> $r")

                            if (!deferred.isCompleted) mainHandler.postDelayed({ kick() }, 1500L)
                        }
                    } catch (t: Throwable) {
                        Log.w("SoloLatino", "[WV] kick error: ${t.message}")
                        if (!deferred.isCompleted) deferred.complete(emptyList())
                    }
                }

                fun gotoEpisode() {
                    if (phase != 0) return
                    phase = 1
                    mainHandler.postDelayed({
                        if (!deferred.isCompleted) webView?.loadUrl(pageUrl)
                    }, 200L)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        try { view?.evaluateJavascript(hookJs, null) } catch (_: Throwable) {}
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        try { view?.evaluateJavascript(hookJs, null) } catch (_: Throwable) {}
                        Log.d("SoloLatino", "[WV] página cargada (fase $phase): $url")
                        if (phase == 0) {

                            mainHandler.postDelayed({
                                val wv = webView ?: return@postDelayed
                                if (deferred.isCompleted) return@postDelayed
                                wv.evaluateJavascript("document.title") { t ->
                                    val title = (t ?: "").trim('"')
                                    val challenged = title.contains("Just a moment", true)
                                    val clearance = try {
                                        CookieManager.getInstance().getCookie(mainUrl)?.contains("cf_clearance") == true
                                    } catch (t2: Throwable) { false }
                                    Log.d("SoloLatino", "[WV] fase 0: challenge=$challenged cf_clearance=$clearance title=$title")
                                    when {
                                        !challenged -> gotoEpisode()
                                        clearanceTries++ < 12 -> {

                                            mainHandler.postDelayed({
                                                if (!deferred.isCompleted && phase == 0) wv.loadUrl("$mainUrl/api/player-url")
                                            }, 800L)
                                        }
                                        else -> {
                                            Log.w("SoloLatino", "[WV] challenge no resuelto en fase 0, probando igual")
                                            gotoEpisode()
                                        }
                                    }
                                }
                            }, 1000L)
                        } else {
                            mainHandler.postDelayed({ kick() }, 1500L)
                        }
                    }
                }

                mainHandler.postDelayed({
                    if (phase == 0 && !deferred.isCompleted) {
                        Log.w("SoloLatino", "[WV] timeout fase 0 -> página del episodio")
                        gotoEpisode()
                    }
                }, 20000L)
                Log.d("SoloLatino", "[WV] resolviendo ${tokens.size} tokens en WebView: ${pageUrl.take(100)}")
                phase = 0


                webView.loadUrl("$mainUrl/api/player-url")
                withTimeoutOrNull(timeoutMs) { deferred.await() } ?: emptyList<String>()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w("SoloLatino", "[WV] error grave: ${t::class.simpleName}: ${t.message}")
                emptyList<String>()
            } finally {
                try { mainHandler.removeCallbacksAndMessages(null) } catch (_: Exception) {}
                try { webView?.destroy() } catch (_: Exception) {}
            }
        }
    }
}

suspend fun loadSourceNameExtractor(
    source: String,
    url: String,
    referer: String? = null,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
) = kotlinx.coroutines.coroutineScope {
    var count = 0
    val outerScope = this

    launch { scanPageForSubs(url, subtitleCallback) }

    fun emitWrapped(link: ExtractorLink) {
        count++
        outerScope.launch {
            callback.invoke(
                newExtractorLink("SoloLatino", "$source[${link.source}]", link.url) {
                    this.quality = link.quality
                    this.type = link.type
                    this.referer = link.referer
                    this.headers = link.headers
                    this.extractorData = link.extractorData
                }
            )
        }
    }

    val domain = try { java.net.URL(url).host } catch (_: Exception) { "" }
    val vidHideHosts = setOf("vidhidepro.com", "morencius.com", "minochinos.com", "mivalyo.com", "dinisglows.com", "dhtpre.com")
    val customHandled = when {
        domain in vidHideHosts -> {
            val emitVidHide: (ExtractorLink) -> Unit = { link ->
                count++
                outerScope.launch { callback.invoke(link) }
            }
            val directOk = tryVidHideProExtraction(url, referer ?: url, source, subtitleCallback, emitVidHide)
            if (!directOk && domain != "vidhidepro.com") {
                val canonical = fixHostsLinks(url)
                Log.w("SoloLatino", "[VH-Pro] mirror falló; intentando host canónico: ${canonical.take(120)}")
                tryVidHideProExtraction(canonical, referer ?: url, source, subtitleCallback, emitVidHide)
            } else {
                directOk
            }
        }
        domain.contains("voe.sx") -> tryVoeExtraction(url, referer ?: url, subtitleCallback) { link ->
            count++
            outerScope.launch {
                callback.invoke(
                    newExtractorLink("SoloLatino", "$source[${link.name}]", link.url) {
                        this.quality = link.quality
                        this.type = link.type
                        this.referer = link.referer
                        this.headers = link.headers
                        this.extractorData = link.extractorData
                    }
                )
            }
        }
        domain.contains("streamwish") -> {
            val code = Regex("""/e/([^/?#]+)""").find(url)?.groupValues?.get(1)
            val turbovioOk = if (!code.isNullOrBlank()) {
                tryStreamwishTurbovio(code, source, callback)
            } else false
            if (turbovioOk) {
                true
            } else {
            loadExtractor(url, referer, subtitleCallback) { link -> emitWrapped(link) }
            if (count == 0) {
                Log.d("SoloLatino", "[SW] extractor 0 links, probando WebView: $url")
                val rendered = renderViaWebView(url, referer, readyJs = SW_READY_JS)
                if (rendered != null) {
                    SoloStreamWish().parseHtml(rendered, url, referer ?: url, "SoloLatino") { link ->
                        count++
                        outerScope.launch {
                            callback.invoke(
                                newExtractorLink("SoloLatino", "$source[StreamWish]", link.url) {
                                    this.quality = link.quality
                                    this.type = link.type
                                    this.referer = link.referer
                                    this.headers = link.headers
                                    this.extractorData = link.extractorData
                                }
                            )
                        }
                    }
                }
                if (count == 0) Log.w("SoloLatino", "[SW] WebView sin links: $url")
            }
            true
            }
        }
        domain.contains("vidhigh-") || domain.contains("filesunny") || domain.contains("playnixes") || domain.endsWith("-play.com") -> {
            val label = if (domain.contains("filesunny") || domain.contains("playnixes") || domain.endsWith("-play.com")) "StreamWish" else "VidHigh"
            val finalUrl = try {
                app.get(url, headers = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"),
                    timeout = 15L).url
            } catch (_: Exception) { url }
            val res = VidhighResolver.resolve(finalUrl)
            if (res == null) {
                false
            } else {
                res.sources.forEachIndexed { idx, u ->
                    count++
                    callback(newExtractorLink("SoloLatino", "$source[$label${if (idx == 0) "" else " Alt $idx"}]", u) {
                        this.type = if (u.contains(".m3u8") || u.contains(".txt")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        this.referer = res.referer
                        this.headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                            "Referer" to res.referer,
                            "Origin" to res.origin,
                            "Accept" to "*/*",
                        )
                        this.quality = Qualities.Unknown.value
                    })
                }
                true
            }
        }
        domain.contains("uqload.") -> {
            count += tryUqloadSl(url, source, callback)
            true
        }
        else -> false
    }

    if (!customHandled || count == 0) {
        if (domain.contains("voe.sx")) {

            Log.d("SoloLatino", "loadSourceNameExtractor [$source] directo a VoeExtractor: $url")
            VoeExtractor().getUrl(url, referer, subtitleCallback) { link ->
                count++
                outerScope.launch {
                    callback.invoke(
                        newExtractorLink("SoloLatino", "$source[${link.source}]", link.url) {
                            this.quality = link.quality
                            this.type = link.type
                            this.referer = link.referer
                            this.headers = link.headers
                            this.extractorData = link.extractorData
                        }
                    )
                }
            }
        } else {
            Log.d("SoloLatino", "loadSourceNameExtractor [$source] fallback to loadExtractor: $url")
            loadExtractor(url, referer, subtitleCallback) { link ->
                count++
                Log.d("SoloLatino", "loadSourceNameExtractor [$source] -> ${link.source} ${link.url.take(80)} q=${link.quality} type=${link.type}")
                outerScope.launch {
                    callback.invoke(
                        newExtractorLink("SoloLatino", "$source[${link.source}]", link.url) {
                            this.quality = link.quality
                            this.type = link.type
                            this.referer = link.referer
                            this.headers = link.headers
                            this.extractorData = link.extractorData
                        }
                    )
                }
            }
        }
    }

    launch {
        if (count == 0) Log.w("SoloLatino", "loadSourceNameExtractor [$source] 0 links para $url")
        else Log.d("SoloLatino", "loadSourceNameExtractor [$source] $count links para $url")
    }
}

private fun scanHtmlForSubs(html: String, baseUrl: String, subtitleCallback: (SubtitleFile) -> Unit, seen: MutableSet<String> = mutableSetOf()) {
    Regex("""["']([^"']*\.(?:vtt|srt)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE).findAll(html).forEach { match ->
        val subUrl = match.groupValues[1]
        val cleanSubUrl = if (subUrl.startsWith("http")) subUrl else "$baseUrl/$subUrl"
        if (seen.add(cleanSubUrl)) {
            Log.d("SoloLatino", "[PageSubs] Subtítulo: $cleanSubUrl")
            subtitleCallback.invoke(SubtitleFile("Español", cleanSubUrl))
        }
    }
}

private suspend fun scanPageForSubs(pageUrl: String, subtitleCallback: (SubtitleFile) -> Unit) {
    try {
        val scanHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        )
        val html = app.get(pageUrl, headers = scanHeaders, timeout = 20L).text
        scanHtmlForSubs(html, pageUrl.substringBeforeLast("/"), subtitleCallback)
    } catch (e: Exception) {
        Log.d("SoloLatino", "[PageSubs] Error al escanear $pageUrl: ${e.message}")
    }
}

private suspend fun tryExtractSubsFromM3u8(
    m3u8Url: String,
    referer: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
) {
    try {
        val subHeaders = mutableMapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        )
        if (referer != null) subHeaders["Referer"] = referer
        val manifest = app.get(m3u8Url, headers = subHeaders, timeout = 20L).text
        val baseUrl = m3u8Url.substringBeforeLast("/")
        var count = 0
        Regex("""#EXT-X-MEDIA:TYPE=SUBTITLES[^#]*""", RegexOption.IGNORE_CASE).findAll(manifest).forEach { mediaBlock ->
            val lang = Regex("""LANGUAGE\s*=\s*"([^"]*)""", RegexOption.IGNORE_CASE).find(mediaBlock.value)?.groupValues?.get(1) ?: "Español"
            val uri = Regex("""URI\s*=\s*"([^"]*)""", RegexOption.IGNORE_CASE).find(mediaBlock.value)?.groupValues?.get(1)
            if (uri != null) {
                val subUrl = if (uri.startsWith("http")) uri else "$baseUrl/$uri"
                Log.d("SoloLatino", "[M3u8Subs] lang=$lang, url=${subUrl.take(120)}")
                subtitleCallback.invoke(SubtitleFile(lang, subUrl))
                count++
            }
        }
        if (count == 0) Log.d("SoloLatino", "[M3u8Subs] sin subtítulos en manifest")
    } catch (e: Exception) {
        Log.d("SoloLatino", "[M3u8Subs] Error manifest: ${e.message}")
    }
}

private suspend fun tryVidHideProExtraction(
    url: String,
    referer: String,
    languageName: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    return try {
        Log.d("SoloLatino", "[VH-Pro] trying $url")
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Accept" to "*/*",
            "Referer" to referer,
        )
        var html: String? = null
        try {
            val res = app.get(url, headers = headers, timeout = 20L)
            if (res.isSuccessful) {
                html = res.text
                Log.d("SoloLatino", "[VH-Pro] HTTP 200 len=${html.length}")
            } else {
                Log.w("SoloLatino", "[VH-Pro] HTTP ${res.code}; probaré WebView")
            }
        } catch (e: Exception) {
            Log.w("SoloLatino", "[VH-Pro] GET nativo falló (${e.message}); probaré WebView")
        }

        var unpacked = html?.let { unpackPackedJS(it) }
        if (unpacked.isNullOrBlank()) {
            Log.d("SoloLatino", "[VH-Pro] WebView fallback para cargar el player")
            html = renderViaWebView(
                pageUrl = url,
                referer = referer,
                waitMs = 12000L,
                readyJs = "h.includes('hls2')||h.includes('hls3')||h.includes('hls4')||h.includes('.m3u8')"
            )
            unpacked = html?.let { unpackPackedJS(it) }
            Log.d("SoloLatino", "[VH-Pro] WebView len=${html?.length ?: 0}, unpacked=${!unpacked.isNullOrBlank()}")
        }
        val pageHtml = html
        if (pageHtml.isNullOrBlank() || unpacked.isNullOrBlank()) {
            Log.w("SoloLatino", "[VH-Pro] player no disponible por HTTP ni WebView")
            return false
        }
        Log.d("SoloLatino", "[VH-Pro] unpacked len=${unpacked.length} snippet=${unpacked.take(200)}")

        val linksMap = mutableMapOf<String, String>()
        Regex("""links\s*[=:]\s*\{([^}]+)\}""", RegexOption.DOT_MATCHES_ALL).find(unpacked)?.let { block ->
            val inner = block.groupValues[1]
            Regex(""""(hls\d)"\s*:\s*"([^"]+)"""").findAll(inner).forEach { m ->
                linksMap[m.groupValues[1]] = m.groupValues[2]
            }
        }

        if (linksMap.isEmpty()) {
            Regex(""""(hls\d)"\s*:\s*"([^"]+)"""").findAll(unpacked).forEach { m ->
                linksMap[m.groupValues[1]] = m.groupValues[2]
            }
        }

        if (linksMap.isEmpty()) {
            Log.w("SoloLatino", "[VH-Pro] no hls links in unpacked JS")
            return false
        }

        val preferOrder = listOf("hls2", "hls3", "hls4")
        val orderedKeys = preferOrder.filter { linksMap.containsKey(it) } + linksMap.keys.filter { it !in preferOrder }
        if (orderedKeys.isEmpty()) {
            Log.w("SoloLatino", "[VH-Pro] no hls links in unpacked JS")
            return false
        }

        val vidHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Referer" to url,
            "Origin" to runCatching { java.net.URL(url).let { "${it.protocol}://${it.host}" } }
                .getOrDefault("https://vidhidepro.com"),
        )

        data class Variant(val key: String, val url: String)
        val probeHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Referer" to url,
        )
        val resolved = orderedKeys.mapNotNull { key ->
            var u = linksMap[key] ?: return@mapNotNull null
            if (u.startsWith("/")) {
                val origin = runCatching { java.net.URL(url).let { "${it.protocol}://${it.host}" } }
                    .getOrDefault("https://vidhidepro.com")
                u = "$origin$u"
                Log.d("SoloLatino", "[VH-Pro] relative URL, prepended base: ${u.take(120)}")
            }
            Variant(key, u)
        }
        val reachable = java.util.Collections.synchronizedSet(mutableSetOf<Variant>())
        resolved.amap { v ->
            try {

                val code = withTimeoutOrNull(20000L) {
                    app.get(v.url, headers = probeHeaders, timeout = 20L).code
                } ?: -1
                Log.d("SoloLatino", "[VH-Pro] probe ${v.key} -> $code")
                if (code in 200..299) reachable.add(v)
            } catch (_: Exception) {}
        }
        val toEmit = if (reachable.isNotEmpty()) {
            orderedKeys.mapNotNull { k -> reachable.firstOrNull { it.key == k } }
        } else {
            Log.w("SoloLatino", "[VH-Pro] ningún master responde, emitiendo todos igual")
            resolved
        }

        var firstM3u8: String? = null
        for (v in toEmit) {
            if (firstM3u8 == null) firstM3u8 = v.url
            Log.d("SoloLatino", "[VH-Pro] emit ${v.key} url=${v.url.take(120)}")
            callback(newExtractorLink("SoloLatino", "VidHidePro - ${v.key} [$languageName]", v.url, ExtractorLinkType.M3U8) {
                this.referer = url
                this.headers = vidHeaders
            })
        }
        Log.d("SoloLatino", "[VH-Pro] emitted ${toEmit.size} variants")

        val seenSubs = mutableSetOf<String>()
        scanHtmlForSubs(pageHtml, url.substringBeforeLast("/"), subtitleCallback, seenSubs)
        scanHtmlForSubs(unpacked, url.substringBeforeLast("/"), subtitleCallback, seenSubs)
        firstM3u8?.let { tryExtractSubsFromM3u8(it, url, subtitleCallback) }
        true
    } catch (e: Exception) {
        Log.e("SoloLatino", "[VH-Pro] error: ${e.message}")
        false
    }
}

private fun unpackPackedJS(html: String): String? {
    val evalHeaderRegex = Regex("""eval\(function\(p,a,c,k,e,d\)\{.+?\}\('""", RegexOption.DOT_MATCHES_ALL)
    val evalHeader = evalHeaderRegex.find(html) ?: return null
    val argStart = evalHeader.range.last + 1

    val argsRegex = Regex("""',(\d+),(\d+),'([^']+)'\.split\('\|'\)""")
    val argsMatch = argsRegex.find(html, argStart) ?: return null

    val packedP = html.substring(argStart, argsMatch.range.first)
    val base = argsMatch.groupValues[1].toIntOrNull() ?: return null
    val count = argsMatch.groupValues[2].toIntOrNull() ?: return null
    val kRaw = argsMatch.groupValues[3]

    Log.d("SoloLatino", "unpackPackedJS: base=$base count=$count kLen=${kRaw.length} pLen=${packedP.length}")

    val k = kRaw.split("|").toTypedArray()

    val result = StringBuilder(packedP)
    for (idx in count - 1 downTo 0) {
        val key = idx.toString(base)
        val value = k.getOrElse(idx) { "" }
        if (key.isNotEmpty() && value.isNotEmpty()) {
            val pattern = Regex("\\b${Regex.escape(key)}\\b")
            val replacement = Regex.escapeReplacement(value)
            val replaced = pattern.replace(result, replacement)
            result.clear()
            result.append(replaced)
        }
    }

    val unescaped = result.toString().replace("\\'", "'")
    return unescaped
}

private suspend fun tryVoeExtraction(
    url: String,
    referer: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    return try {
        Log.d("SoloLatino", "[Voe] trying $url")
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to referer,
        )
        suspend fun tryMirrors(): Boolean {

            val hashPath = try { java.net.URL(url).path } catch (_: Exception) { "" }
            if (!hashPath.startsWith("/e/")) return false

            val mirrors = listOf("teresapoliticallearn.com", "yip.su", "tubelessceliolymph.com")
            val mirrorOk = java.util.concurrent.atomic.AtomicBoolean(false)
            withTimeoutOrNull(20000L) {
                mirrors.amap { mirror ->
                    if (mirrorOk.get()) return@amap
                    try {
                        val mUrl = "https://$mirror$hashPath"
                        Log.d("SoloLatino", "[Voe] probando mirror: $mUrl")
                        val mResp = app.get(mUrl, headers = headers + ("Referer" to url), timeout = 10L)
                        if (VoeExtractor().parseHtml(mResp.text, mUrl, "SoloLatino", subtitleCallback, callback, mResp.cookies)) {
                            Log.d("SoloLatino", "[Voe] mirror $mirror OK")
                            mirrorOk.set(true)
                        }
                    } catch (_: Exception) {}
                }
            }
            return mirrorOk.get()
        }
        val res = app.get(url, headers = headers, timeout = 15L, allowRedirects = false)
        val redirectUrl = res.headers["Location"] ?: res.url
        Log.d("SoloLatino", "[Voe] status=${res.code} redirect=$redirectUrl")

        var finalUrl = if (res.code in 301..303) {
            val h2 = headers + ("Referer" to url)
            val res2 = app.get(redirectUrl, headers = h2, timeout = 15L)
            res2.url
        } else {
            redirectUrl
        }

        val finalResp = app.get(finalUrl, headers = headers, timeout = 15L)
        var finalHtml = finalResp.text
        var finalCookies = finalResp.cookies

        val jsRedirectRegex = Regex("""window\.location\.href\s*=\s*['\"](https?://[^'\"]+)['\"]""")
        var voeHops = 0
        while (voeHops++ < 3) {
            val target = jsRedirectRegex.find(finalHtml)?.groupValues?.get(1)?.trim()
                ?.replace("\\/", "/")?.replace("\\u002F", "/")?.replace("\\u002f", "/")
            if (target.isNullOrBlank() || target == finalUrl) break
            Log.d("SoloLatino", "[Voe] JS redirect ($voeHops) -> $target")
            val rr = app.get(target, headers = headers + ("Referer" to finalUrl), timeout = 15L)
            finalCookies = finalCookies + rr.cookies
            finalUrl = rr.url
            finalHtml = rr.text
        }
        Log.d("SoloLatino", "[Voe] finalUrl=$finalUrl")

        if (finalHtml.contains("captcha") || finalHtml.contains("CAPTCHA") || finalHtml.contains("cf-challenge") || finalHtml.contains("altcha-widget")) {
            Log.w("SoloLatino", "[Voe] challenge detectado en $finalUrl")

            if (VoeExtractor().parseHtml(finalHtml, finalUrl, "SoloLatino", subtitleCallback, callback, finalCookies)) return true
            return tryMirrors()
        }

        val m3u8 = Regex("""(https?://[^"'\s]+\.m3u8[^"'\s]*)""").find(finalHtml)?.groupValues?.get(1)
        val mp4 = Regex("""(https?://[^"'\s]+\.mp4[^"'\s]*)""").find(finalHtml)?.groupValues?.get(1)

        val videoUrl = m3u8 ?: mp4
        if (videoUrl == null) {
            Log.w("SoloLatino", "[Voe] no m3u8/mp4 found in $finalUrl")

            if (VoeExtractor().parseHtml(finalHtml, finalUrl, "SoloLatino", subtitleCallback, callback, finalCookies)) return true
            return tryMirrors()
        }

        val type = ExtractorLinkType.M3U8
        Log.d("SoloLatino", "[Voe] found ${if (m3u8 != null) "m3u8" else "mp4"}: ${videoUrl.take(120)}")

        callback(newExtractorLink("SoloLatino", "Voe", videoUrl, type) {
            this.referer = finalUrl
            this.headers = headers
        })
        true
    } catch (e: Exception) {
        Log.e("SoloLatino", "[Voe] error: ${e.message}")
        false
    }
}

private suspend fun tryStreamwishTurbovio(
    code: String,
    source: String,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
    val candidates = listOf(
        "https://playnixes.com/e/$code",
        "https://streamwish.to/e/$code",
        "https://hglink.to/e/$code",
    )
    for (entry in candidates) {
        try {
            val resp = app.get(entry, headers = mapOf("User-Agent" to ua), timeout = 15L)
            val finalUrl = resp.url
            val res = VidhighResolver.resolve(finalUrl) ?: continue
            res.sources.forEachIndexed { idx, u ->
                callback(newExtractorLink("SoloLatino", "$source[StreamWish${if (idx == 0) "" else " Alt $idx"}]", u) {
                    this.type = if (u.contains(".m3u8") || u.contains(".txt")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    this.referer = res.referer
                    this.headers = mapOf(
                        "User-Agent" to ua,
                        "Referer" to res.referer,
                        "Origin" to res.origin,
                        "Accept" to "*/*",
                    )
                    this.quality = Qualities.Unknown.value
                })
            }
            Log.d("SoloLatino", "[SW] Turbovio OK entry=$entry final=${finalUrl.take(100)} urls=${res.sources.size}")
            return true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w("SoloLatino", "[SW] Turbovio fallo entry=$entry: ${e.message}")
        }
    }
    return false
}

private suspend fun tryUqloadSl(
    url: String,
    source: String,
    callback: (ExtractorLink) -> Unit
): Int {
    val host = runCatching { java.net.URL(url).host }.getOrDefault("uqload.vc")
    val origin = "https://$host/"
    val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
    return try {
        val html = app.get(url, headers = mapOf("User-Agent" to ua, "Referer" to "https://embed69.org/"), timeout = 15L).text
        val unpacked = unpackPackedJS(html) ?: html
        val urls = Regex("""https?://[^"'\s\\]+\.(?:m3u8|mp4)[^"'\s\\]*""")
            .findAll(unpacked).map { it.value }.distinct().toList()
        for (u in urls) {
            callback(newExtractorLink("SoloLatino", "$source[Uqload]", u) {
                this.type = if (u.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                this.referer = origin
                this.headers = mapOf("User-Agent" to ua, "Referer" to origin)
                this.quality = Qualities.Unknown.value
            })
        }
        Log.d("SoloLatino", "[Uqload] host=$host unpacked=${unpacked != html} urls=${urls.size}")
        urls.size
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        Log.w("SoloLatino", "[Uqload] fallo: ${e.message}")
        0
    }
}

fun fixHostsLinks(url: String): String {
    return url
        .replaceFirst("https://morencius.com", "https://vidhidepro.com")
        .replaceFirst("https://minochinos.com", "https://vidhidepro.com")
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
        .replaceFirst("https://do7go.com", "https://dood.la")
        .replaceFirst("https://doodstream.com", "https://dood.la")
        .replaceFirst("https://streamtape.com", "https://streamtape.cc")
}

data class PlayerUrlResponse(
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("type") val type: String? = null,
)

data class Server(
    @JsonProperty("servername") val servername: String? = null,
    @JsonProperty("link") val link: String? = null,
)

data class ServersByLang(
    @JsonProperty("file_id") val fileId: String? = null,
    @JsonProperty("video_language") val videoLanguage: String? = null,
    @JsonProperty("sortedEmbeds") val sortedEmbeds: List<Server> = emptyList(),
)

data class LinksRequest(val links: List<String>)

data class Loadlinks(
    val success: Boolean,
    val links: List<Link>,
    val reason: String? = null
)

data class Link(
    val index: Long,
    val link: String,
)
