package com.example

import android.content.Context
import android.util.Log
import androidx.coordinatorlayout.R.id.async
import androidx.core.R.id.async
import com.lagradost.cloudstream3.*
import kotlinx.coroutines.CancellationException
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.coroutineScope
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class AnimeonsenProvider : MainAPI() {
    companion object {
        var pluginContext: Context? = null
    }

    override var mainUrl = "https://animeonsen.xyz"
    override var name = "AnimeOnsen"
    override val hasMainPage = true
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val apiUrl = "https://api.animeonsen.xyz/v4"

    private fun jsonFromRendered(html: String?): String? {
        if (html.isNullOrBlank()) return null
        val m = Regex("""<pre[^>]*>([\s\S]*?)</pre>""", RegexOption.IGNORE_CASE).find(html)
        return (m?.groupValues?.get(1) ?: html)
            .replace("&quot;", "\"").replace("&amp;", "&")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'")
            .replace("\\\"", "\"").replace("\\/", "/")
            .trim().takeIf { it.startsWith("{") || it.startsWith("[") }
    }

    private fun sanitizeJson(s: String): String = s.replace("\\\\\"", "\\\"")

    private suspend fun apiText(url: String, headers: Map<String, String>, timeoutSec: Long = 12L): String? {
        CfBypass.cachedJson(url)?.let { cached ->
            Log.d(TAG, "Logs: apiText caché WebView $url (${cached.length} chars)")
            return sanitizeJson(cached)
        }
        fun isBlocked(code: Int, body: String): Boolean =
            code != 200 || body.contains("Just a moment", true) ||
                body.contains("challenge-platform", true) || body.trimStart().startsWith("<")

        var code = 0
        var body = ""
        try {
            val resp = app.get(url, headers = headers, timeout = timeoutSec)
            code = resp.code
            body = resp.text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Logs: API GET fallo ${e.javaClass.simpleName}: ${e.message} url=$url")
        }

        if (isBlocked(code, body)) {
            val ctx = pluginContext
            val authHeaders = getAuthToken()?.let { mapOf("Authorization" to "Bearer $it") } ?: emptyMap()
            val validate: suspend (String) -> Boolean = { c ->
                try {
                    val r = app.get(url, headers = headers + ("Cookie" to c), timeout = timeoutSec)
                    r.code == 200 && r.text.trimStart().startsWith("{")
                } catch (e: Exception) {
                    false
                }
            }
            val clearance = if (ctx != null && !CfBypass.wasChallengeUnresolved())
                CfBypass.solve(url, ctx, extraHeaders = authHeaders, validate = validate) else null
            if (!clearance.isNullOrBlank()) {
                Log.d(TAG, "Logs: reintentando API con cf_clearance (${clearance.length} chars)")
                try {
                    val retry = app.get(url, headers = headers + ("Cookie" to clearance), timeout = timeoutSec)
                    code = retry.code
                    body = retry.text
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Logs: reintento con clearance fallo: ${e.message}")
                }
            }
            if (isBlocked(code, body)) {
                val rendered = jsonFromRendered(CfBypass.takeRenderedHtml())
                    ?: CfBypass.takeRenderedText()?.trim()?.takeIf { it.startsWith("{") || it.startsWith("[") }
                val json = if (ctx != null)
                    (CfBypass.fetchJson(url, ctx, headers + authHeaders) ?: rendered)
                           else rendered
                if (!json.isNullOrBlank()) {
                    Log.d(TAG, "Logs: usando JSON del WebView para $url (${json.length} chars)")
                    if (json.length > 2000) {
                        Log.d(TAG, "Logs: JSON[2000..2300]=" + json.substring(2000, minOf(2300, json.length)).replace("\n", " "))
                    }
                    body = json
                    code = 200
                }
            }
        }
        if (isBlocked(code, body)) {
            Log.w(TAG, "Logs: API bloqueada HTTP=$code challenge=${body.contains("challenge-platform", true)} url=$url")
            return null
        }
        return sanitizeJson(body)
    }
    private var accessToken: String? = null
    private val userAgent = "Aniyomi/App (mobile)"
    private val TAG = "AnimeOnsen"

    private val homeGenres = listOf(
        "Acción" to "action",
        "Aventura" to "adventure",
        "Comedia" to "comedy",
        "Shounen" to "shounen",
        "Recuentos de la vida" to "slice-of-life",
        "Super Poderes" to "super-power",
    )

    private suspend fun getAuthToken(): String? {
        if (accessToken != null) {
            Log.d(TAG, "Logs: Usando Token almacenado")
            return accessToken
        }

        val bodyJson = """{
            "client_id":"f296be26-28b5-4358-b5a1-6259575e23b7",
            "client_secret":"349038c4157d0480784753841217270c3c5b35f4281eaee029de21cb04084235",
            "grant_type":"client_credentials"
        }""".trimIndent()

        for (attempt in 1..3) {
            try {
                Log.d(TAG, "Logs: Solicitando nuevo token a auth.animeonsen.xyz... (intento $attempt/3)")
                val response = app.post(
                    "https://auth.animeonsen.xyz/oauth/token",
                    headers = mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "application/json",
                        "User-Agent" to userAgent
                    ),
                    requestBody = bodyJson.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()),
                    timeout = 20
                )
                Log.d(TAG, "Logs: Respuesta Auth Code: ${response.code}")
                if (response.code == 200 && response.text.startsWith("{")) {
                    val json = AppUtils.parseJson<TokenResponse>(response.text)
                    accessToken = json.access_token
                    Log.d(TAG, "Logs: Token obtenido correctamente")
                    return accessToken
                }
                Log.w(TAG, "Logs Error Token intento $attempt: HTTP ${response.code}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Logs Error Token intento $attempt: ${e.localizedMessage}")
            }
            if (attempt < 3) kotlinx.coroutines.delay(800L * attempt)
        }
        Log.e(TAG, "Logs Error Token Crítico: sin token tras 3 intentos")
        return null
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val token = getAuthToken()
        if (token == null) {
            Log.w(TAG, "Logs: getMainPage sin token, no se prefetchea")
            return newHomePageResponse(emptyList(), false)
        }
        val pages = java.util.concurrent.CopyOnWriteArrayList<HomePageList>()

        val requestHeaders = mapOf(
            "Authorization" to "Bearer $token",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Origin" to "https://www.animeonsen.xyz",
            "Referer" to "https://www.animeonsen.xyz/",
            "Accept" to "application/json, text/plain, */*"
        )

        val mainEndpoint = "$apiUrl/content/index?start=${(page - 1) * 30}&limit=30"
        val genreEndpoints = if (page == 1)
            homeGenres.map { (_, slug) -> "$apiUrl/content/index/genre/$slug?start=0&limit=20" }
        else emptyList()
        val all = listOf(mainEndpoint) + genreEndpoints
        pluginContext?.let { ctx ->
            CfBypass.prefetchJson(all, ctx, requestHeaders)
        }

        try {
            val response = apiText(mainEndpoint, requestHeaders
            ) ?: throw Exception("API bloqueada por Cloudflare")
            val latestRes = AppUtils.parseJson<AnimeListResponse>(response)
            val items = latestRes.content ?: latestRes.result

            if (!items.isNullOrEmpty()) {
                pages.add(HomePageList("Recién agregados", items.map { it.toSearchResponse() }))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Logs Error Principal: ${e.message}")
        }

        if (page == 1) {
            homeGenres.amap { (name, slug) ->
                try {
                    val genreUrl = "$apiUrl/content/index/genre/$slug?start=0&limit=20"
                    val genreBody = apiText(genreUrl, requestHeaders, 20L)
                        ?: throw Exception("API bloqueada por Cloudflare")
                    val genreRes = AppUtils.parseJson<AnimeListResponse>(genreBody)
                    val items = genreRes.result ?: genreRes.content

                    if (!items.isNullOrEmpty()) {
                        pages.add(HomePageList(name, items.map { it.toSearchResponse() }))
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Logs Error Género $name: ${e.message}")
                }
            }
        }

        return newHomePageResponse(pages.toList(), pages.isNotEmpty())
    }

    private fun AnimeListItem.toSearchResponse(): SearchResponse {
        return newAnimeSearchResponse(this.getTitle(), this.content_id) {
            this.posterUrl = AnimeOnsenImageProxy.poster(this@toSearchResponse.content_id)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val token = getAuthToken() ?: return emptyList()
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrl = "$apiUrl/search/$encodedQuery"
        val searchHeaders = mapOf(
            "Authorization" to "Bearer $token",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Origin" to "https://www.animeonsen.xyz",
            "Referer" to "https://www.animeonsen.xyz/",
            "Accept" to "application/json, text/plain, */*"
        )
        pluginContext?.let { CfBypass.prefetchJson(listOf(searchUrl), it, searchHeaders) }
        return try {
            val response = apiText(searchUrl, searchHeaders) ?: return emptyList()
            val res = AppUtils.parseJson<SearchResponseDto>(response)
            res.result?.map { it.toSearchResponse() } ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "Logs Error Search: ${e.message}")
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        Log.d(TAG, "Logs: Obteniendo token...")
        val token = getAuthToken() ?: run {
            Log.w(TAG, "Logs: load sin token")
            return null
        }

        val contentId = if (url.startsWith("http")) url.split("/").last() else url
        Log.d(TAG, "Logs: === Iniciando Load para ID: $contentId ===")

        val requestHeaders = mapOf(
            "Authorization" to "Bearer $token",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "Origin" to "https://www.animeonsen.xyz",
            "Referer" to "https://www.animeonsen.xyz/"
        )

        val detailUrl = "$apiUrl/content/$contentId/extensive"
        val subsUrl = "$apiUrl/subtitles/$contentId/languages"
        val epsUrl = "$apiUrl/content/$contentId/episodes"
        pluginContext?.let { CfBypass.prefetchJson(listOf(detailUrl, subsUrl, epsUrl), it, requestHeaders) }

        val details = try {
            val res = apiText(detailUrl, requestHeaders)
                ?: throw Exception("API bloqueada por Cloudflare")
            Log.d(TAG, "Logs: Detalles obtenidos")
            AppUtils.parseJson<AnimeDetailsDto>(res)
        } catch (e: Exception) {
            Log.e(TAG, "Logs Error Crítico en detalles: ${e.message}")
            throw Exception("Error en detalles: ${e.message}")
        }

        val displayTitle = details.getTitle()
        val posterImg = AnimeOnsenImageProxy.poster(contentId)

        var plotText = details.mal_data?.synopsis ?: ""
        try {
            val subResp = apiText(
                subsUrl,
                mapOf(
                    "Authorization" to "Bearer $token",
                    "Accept" to "application/json, text/plain, */*",
                    "Origin" to "https://www.animeonsen.xyz",
                    "Referer" to "https://www.animeonsen.xyz/",
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
                ),
                10L
            ) ?: throw Exception("API bloqueada por Cloudflare")
            val subMap = AppUtils.parseJson<Map<String, String>>(subResp)
            val subList = subMap.values.joinToString(", ")
            if (subList.isNotBlank()) {
                plotText += "\n\n-- Subtítulos Disponibles: $subList"
            }
            Log.d(TAG, "Logs: Subtitle API OK - $subList")
        } catch (e: Exception) {
            Log.d(TAG, "Logs: Subtitle API falló: ${e.message}")
        }

        val episodesList = try {
            Log.d(TAG, "Logs: Pidiendo episodios para $contentId")
            val epResponse = apiText(epsUrl, requestHeaders, 25L)
                ?: throw Exception("API bloqueada por Cloudflare")
            val epMap = AppUtils.parseJson<Map<String, EpisodeDto>>(epResponse)

            epMap.map { (epKey, item) ->
                newEpisode("$contentId/video/$epKey") {
                    this.name = item.contentTitle_episode_en ?: item.contentTitle_episode_jp ?: "Episode $epKey"
                    this.episode = epKey.toIntOrNull()
                    this.posterUrl = posterImg
                }
            }.sortedBy { it.episode }
        } catch (e: Exception) {
            Log.e(TAG, "Logs Error en episodios: ${e.message}")
            emptyList<Episode>()
        }

        return newAnimeLoadResponse(displayTitle, url, TvType.Anime) {
            this.posterUrl = posterImg
            this.plot = plotText.takeIf { it.isNotBlank() }

            this.score = Score.from10(details.mal_data?.mean_score)
            this.year = details.content_year

            val seasons = mutableListOf<SearchResponse>()

            details.previous_season?.takeIf { it.isNotBlank() && it != "null" }?.let { prevId ->
                seasons.add(newAnimeSearchResponse("⏪ Temporada Anterior", prevId, TvType.Anime) {
                    this.posterUrl = AnimeOnsenImageProxy.poster(prevId)
                })
            }

            details.next_season?.takeIf { it.isNotBlank() && it != "null" }?.let { nextId ->
                seasons.add(newAnimeSearchResponse("⏩ Siguiente Temporada", nextId, TvType.Anime) {
                    this.posterUrl = AnimeOnsenImageProxy.poster(nextId)
                })
            }
            this.recommendations = seasons

            val tagsList = mutableListOf<String>()
            details.mal_data?.rating?.let { tagsList.add(it.uppercase()) }
            details.mal_data?.genres?.forEach { genre: Genre ->
                tagsList.add(genre.name)
            }
            this.tags = tagsList

            this.showStatus = when (details.mal_data?.status) {
                "finished_airing" -> ShowStatus.Completed
                "currently_airing" -> ShowStatus.Ongoing
                else -> null
            }

            addEpisodes(DubStatus.Subbed, episodesList)
            Log.d(TAG, "Logs: === Load completo para $displayTitle ===")
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanPath = if (data.contains("animeonsen.xyz/"))
            data.substringAfter("animeonsen.xyz/") else data
        val token = getAuthToken() ?: return false

        return try {
            val client = OkHttpClient.Builder().build()

            val request = Request.Builder()
                .url("$apiUrl/content/$cleanPath")
                .addHeader("Authorization", "Bearer $token")
                .addHeader("Referer", "https://www.animeonsen.xyz/")
                .addHeader("Origin", "https://www.animeonsen.xyz")
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36")
                .addHeader("Accept", "application/json, text/plain, */*")
                .addHeader("Accept-Language", "en-US,en;q=0.9")
                .build()

            fun fetch(req: Request): Pair<Int, String> = client.newCall(req).execute().use {
                it.code to (it.body?.string().orEmpty())
            }
            fun isBlocked(code: Int, body: String) = code != 200 ||
                body.contains("challenge-platform", true) || body.trimStart().startsWith("<")

            val videoEndpoint = "$apiUrl/content/$cleanPath"
            pluginContext?.let { ctx ->
                CfBypass.prefetchJson(listOf(videoEndpoint), ctx, mapOf(
                    "Authorization" to "Bearer $token",
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                            "(KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
                    "Origin" to "https://www.animeonsen.xyz",
                    "Referer" to "https://www.animeonsen.xyz/",
                    "Accept" to "application/json, text/plain, */*"
                ))
            }
            val cachedVideo = CfBypass.cachedJson(videoEndpoint)
            var (code, body) = if (!cachedVideo.isNullOrBlank()) {
                Log.d(TAG, "Logs: loadLinks caché WebView (${cachedVideo.length} chars)")
                200 to cachedVideo
            } else {
                fetch(request)
            }
            if (isBlocked(code, body)) {
                val ctx = pluginContext
                val validate: suspend (String) -> Boolean = { c ->
                    try {
                        val r = app.get("$apiUrl/content/$cleanPath", headers = mapOf(
                            "Authorization" to "Bearer $token", "Cookie" to c,
                            "Referer" to "https://www.animeonsen.xyz/"
                        ), timeout = 15L)
                        r.code == 200 && r.text.trimStart().startsWith("{")
                    } catch (e: Exception) {
                        false
                    }
                }
                val clearance = if (ctx != null) CfBypass.solve(
                    "$apiUrl/content/$cleanPath", ctx,
                    extraHeaders = mapOf("Authorization" to "Bearer $token"), validate = validate
                ) else null
                if (!clearance.isNullOrBlank()) {
                    Log.d(TAG, "Logs: loadLinks reintentando con cf_clearance")
                    val retry = fetch(request.newBuilder().header("Cookie", clearance).build())
                    code = retry.first
                    body = retry.second
                }
                if (isBlocked(code, body)) {
                    val rendered = jsonFromRendered(CfBypass.takeRenderedHtml())
                        ?: CfBypass.takeRenderedText()?.trim()?.takeIf { it.startsWith("{") || it.startsWith("[") }
                    val json = if (ctx != null) (CfBypass.fetchJson(
                        "$apiUrl/content/$cleanPath", ctx,
                        mapOf("Authorization" to "Bearer $token", "Referer" to "https://www.animeonsen.xyz/")
                    ) ?: rendered) else rendered
                    if (!json.isNullOrBlank()) {
                        Log.d(TAG, "Logs: loadLinks usando JSON del WebView (${json.length} chars)")
                        if (json.length > 2000) {
                            Log.d(TAG, "Logs: loadLinks JSON[2000..2300]=" + json.substring(2000, minOf(2300, json.length)).replace("\n", " "))
                        }
                        body = json
                        code = 200
                    }
                }
            }
            if (isBlocked(code, body)) {
                Log.w(TAG, "Logs: loadLinks API bloqueada HTTP=$code challenge=${body.contains("challenge-platform", true)} url=$videoEndpoint")
                return false
            }
            Log.d(TAG, "Logs: loadLinks API OK code=$code")
            val rawText = body

            Log.d(TAG, "Logs: Primeros chars: ${rawText.take(50)}")

            val res = AppUtils.parseJson<VideoDataDto>(sanitizeJson(rawText))
            val videoUrl = res.uri.stream

            if (videoUrl.isNotEmpty()) {
                val cdnHeaders = mapOf(
                    "Authorization" to "Bearer $token",
                    "Referer" to "https://www.animeonsen.xyz/",
                    "Origin" to "https://www.animeonsen.xyz",
                    "User-Agent" to userAgent,
                    "Accept" to "*/*"
                )

                res.uri.subtitles?.forEach { (langPrefix, subUrl) ->
                    val langName = res.metadata.subtitles?.get(langPrefix) ?: langPrefix
                    val finalSubUrl = "${subUrl}?format=vtt&t=${System.currentTimeMillis()}"
                    subtitleCallback.invoke(
                        newSubtitleFile(langName, finalSubUrl) {
                            this.headers = mapOf(
                                "Authorization" to "Bearer $token",
                                "Origin" to "https://www.animeonsen.xyz",
                                "Referer" to "https://www.animeonsen.xyz/",
                                "User-Agent" to userAgent
                            )
                        }
                    )
                    Log.d(TAG, "Logs: Subtítulo: $langName")
                }

                callback(
                    newExtractorLink(
                        source = this.name,
                        name = this.name,
                        url = videoUrl,
                        type = ExtractorLinkType.DASH
                    ) {
                        this.quality = Qualities.P720.value
                        this.referer = "https://www.animeonsen.xyz/"
                        this.headers = cdnHeaders
                    }
                )

                Log.d(TAG, "Logs: Stream DASH: $videoUrl")
                true
            } else {
                Log.e(TAG, "Logs: videoUrl vacío")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Logs Error Crítico loadLinks: ${e.message}")
            false
        }
    }

    data class TokenResponse(
        val access_token: String,
        val token_type: String? = null,
        val expires_in: Int? = null
    )

    data class SearchResponseDto(val result: List<AnimeListItem>? = null)

    data class AnimeListResponse(
        val content: List<AnimeListItem>? = null,
        val result: List<AnimeListItem>? = null
    )

    data class AnimeListItem(
        val content_id: String,
        val content_title: Any? = null,
        val content_title_en: String? = null,
        val total_episodes: Int? = null
    )

    private fun AnimeListItem.getTitle(): String {
        if (!this.content_title_en.isNullOrBlank()) return this.content_title_en

        return when (val title = this.content_title) {
            is String -> title
            is List<*> -> title.lastOrNull()?.toString() ?: "Unknown"
            else -> "Unknown"
        }
    }

    private fun AnimeDetailsDto.getTitle(): String {
        if (!this.content_title_en.isNullOrBlank()) return this.content_title_en

        return when (val title = this.content_title) {
            is String -> title
            is List<*> -> title.lastOrNull()?.toString() ?: "Unknown"
            else -> "Unknown"
        }
    }

    data class EpisodeDto(
        val contentTitle_episode_en: String? = null,
        val contentTitle_episode_jp: String? = null
    )

    data class AnimeDetailsDto(
        val content_id: String,
        val content_title: Any? = null,
        val content_title_en: String? = null,
        val content_year: Int? = null,
        val previous_season: String? = null,
        val next_season: String? = null,
        val mal_data: MalDataDto? = null
    )

    data class MalDataDto(
        val synopsis: String? = null,
        val status: String? = null,
        val mean_score: Double? = null,
        val rating: String? = null,
        val genres: List<Genre>? = null
    )

    data class Genre(val name: String)

    data class VideoDataDto(
        val metadata: MetaDataDto,
        val uri: StreamDataDto
    )

    data class MetaDataDto(
        val content_title: Any? = null,
        val subtitles: Map<String, String>? = null
    )

    data class StreamDataDto(
        val stream: String,
        val subtitles: Map<String, String>? = null
    )
}