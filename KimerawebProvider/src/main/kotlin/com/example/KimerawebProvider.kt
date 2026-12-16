package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.app
import com.lagradost.api.Log
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.serialization.Serializable
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Response
import android.util.Base64
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class KimeraTitle(
    val id: Int,
    val name: String,
    val type: String,
    val slug: String,
    val url: String,
    val cover_url: String?,
    val horizontal_cover_url: String?,
    val trailer_url: String?,
    val release_date: String?,
    val description: String?,
    val tags: List<KimeraTag>,
    val status: KimeraStatus?,
    val alternate_names: List<KimeraAltName>?,
    val episodes_count: Int?,
)

@Serializable
data class KimeraStatus(val id: Int, val name: String?)
@Serializable
data class KimeraTag(val id: Int, val name: String)
@Serializable
data class KimeraAltName(val name: String)
@Serializable
data class KimeraContent(
    val seasons: List<KimeraSeason>?,
    val has_next: Boolean,
    val next_page: Int?,
)
@Serializable
data class KimeraSeason(
    val id: Int,
    val content_id: Int,
    val name: String?,
    val number: Double?,
    val short_tag: String?,
    val date: String?,
    val items: List<KimeraEpisode>?,
)
@Serializable
data class KimeraEpisodeImages(
    val thumbnail: String? = null,
)

@Serializable
data class TmdbSearchResult(val id: Int? = null, val poster_path: String? = null, val backdrop_path: String? = null)
@Serializable
data class TmdbSearchResponse(val results: List<TmdbSearchResult>? = null)
@Serializable
data class TmdbEpisode(val episode_number: Int? = null, val still_path: String? = null, val overview: String? = null)
@Serializable
data class TmdbSeason(val episodes: List<TmdbEpisode>? = null)

data class EpStill(val poster: String, val overview: String?)
data class TmdbInfo(val poster: String?, val backdrop: String?, val episodes: Map<Pair<Int, Int>, EpStill>)
data class KimeraAudioTrack(val name: String, val lang: String, val url: String)
data class KimeraAudioPlan(val videoUrl: String, val tracks: List<KimeraAudioTrack>)

@Serializable
data class KimeraEpisode(
    val created_at: String?,
    val id: Int,
    val name: String?,
    val number: Double?,
    val season_tag: String?,
    val season_id: Int?,
    val url: String?,
    val thumbnail_url: String?,
    val images: KimeraEpisodeImages? = null,
    val still_path: String? = null,
)

class KimerawebProvider : MainAPI() {
    override var mainUrl = "https://kimeraweb.com"
    override var name = "Kimera"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val usesWebView = false
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie, TvType.Anime, TvType.Cartoon, TvType.AsianDrama)

    override val mainPage = mainPageOf(
        "series" to "Series",
        "animes" to "Animes",
        "donghuas" to "Donghuas",
        "dramas" to "Dramas",
        "movies" to "Peliculas",
    )

    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36",
        "Accept-Language" to "es-ES,es;q=0.9",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
    )
    private val apiHeaders = browserHeaders + mapOf(
        "Accept" to "application/json",
        "X-Requested-With" to "XMLHttpRequest",
    )

    private suspend fun tmdbInfo(
        title: String,
        year: Int?,
        isMovie: Boolean,
        seasons: Set<Int>,
        altNames: List<String> = emptyList()
    ): TmdbInfo {
        val tmdbHeaders = browserHeaders + ("Accept" to "application/json")
        val key = "98ae14df2b8d8f8f8136499daf79f0e0"
        val empty = TmdbInfo(null, null, emptyMap())
        return try {
            val endpoint = if (isMovie) "movie" else "tv"

            val queries = linkedMapOf(title to year)
            altNames.map { it.trim() }.filter { it.isNotBlank() && !it.equals(title, ignoreCase = true) }
                .take(4).forEach { queries[it] = null }
            var first: TmdbSearchResult? = null
            var lastLen = 0
            for ((query, queryYear) in queries) {
                val q = URLEncoder.encode(query, "UTF-8")
                val y = queryYear?.let { "&year=$it" }.orEmpty()
                val searchUrl = "https://api.themoviedb.org/3/search/$endpoint?api_key=$key&language=es-MX&query=$q$y"
                val searchJson = app.get(searchUrl, headers = tmdbHeaders, timeout = 15L).text
                lastLen = searchJson.length
                first = tryParseJson<TmdbSearchResponse>(searchJson)?.results?.firstOrNull()
                if (first != null) {
                    if (query != title) Log.d("Kimera", "TMDB encontrado por alternativo '$query'")
                    break
                }
            }
            val tmdbId = first?.id ?: run {
                Log.w("Kimera", "TMDB sin id para '$title' alt=$altNames (len=$lastLen)")
                return empty
            }

            val tmdbPoster = first.poster_path?.takeIf { it.isNotBlank() }
                ?.let { "https://image.tmdb.org/t/p/original$it" }
            val tmdbBackdrop = first.backdrop_path?.takeIf { it.isNotBlank() }
                ?.let { "https://image.tmdb.org/t/p/original$it" }
            Log.d("Kimera", "TMDB id=$tmdbId title=$title year=$year poster=$tmdbPoster backdrop=$tmdbBackdrop")
            val out = mutableMapOf<Pair<Int, Int>, EpStill>()
            val wanted = seasons.filter { it > 0 }.sorted()
            if (!isMovie) for (s in wanted) {
                val seasonUrl = "https://api.themoviedb.org/3/tv/$tmdbId/season/$s?api_key=$key&language=es-MX"
                val seasonJson = app.get(seasonUrl, headers = tmdbHeaders, timeout = 15L).text
                val season = tryParseJson<TmdbSeason>(seasonJson)
                season?.episodes?.forEach { ep ->
                    val num = ep.episode_number ?: return@forEach
                    val path = ep.still_path?.takeIf { it.isNotBlank() }
                    val overview = ep.overview?.takeIf { it.isNotBlank() }
                    if (path != null || overview != null) {
                        out[s to num] = EpStill(
                            path?.let { "https://image.tmdb.org/t/p/original$it" }.orEmpty(),
                            overview
                        )
                    }
                }
            }
            Log.d("Kimera", "TMDB stills=${out.size} de $wanted temporadas")
            TmdbInfo(tmdbPoster, tmdbBackdrop, out)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Kimera", "TMDB info fallo: ${e.message}")
            empty
        }
    }

    private fun isInternal(href: String?): Boolean =
        href != null && href.startsWith("/") && !href.startsWith("//")

    private fun figureCard(el: Element): SearchResponse? {
        val a = el.selectFirst("a[href]") ?: return null
        val hrefAttr = a.attr("href")
        if (!isInternal(hrefAttr)) return null
        val kind = hrefAttr.trimStart('/').substringBefore("/", "series").ifBlank { "series" }
        val image = a.selectFirst("img[data-src]") ?: return null
        val poster = androidImageUrl(image.attr("data-src"))
        val caption = el.selectFirst("figcaption")?.text()?.trim()
            ?: image.attr("alt")?.trim()
            ?: return null
        val url = fixUrl(hrefAttr)
        return when (kind) {
            "movies" -> newMovieSearchResponse(caption, url, TvType.Movie) { this.posterUrl = poster }
            "series", "dramas" -> newTvSeriesSearchResponse(caption, url, TvType.TvSeries) { this.posterUrl = poster }
            "animes", "donghuas" -> newAnimeSearchResponse(caption, url, TvType.Anime) { this.posterUrl = poster }
            else -> newAnimeSearchResponse(caption, url, TvType.Anime) { this.posterUrl = poster }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data}/"
        val doc = app.get(url, headers = browserHeaders, timeout = 45L).document
        val items = doc.select("figure:has(> a[href]):has(img[data-src])").mapNotNull { figureCard(it) }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/catalog?q=$encoded"
        val doc = app.get(url, headers = browserHeaders, timeout = 30L).document
        val items = doc.select("figure:has(> a[href]):has(img[data-src])").mapNotNull { figureCard(it) }
            .distinctBy { it.url }
        return items.takeIf { it.isNotEmpty() }
    }

    private fun androidImageUrl(url: String?): String? {
        val u = fixUrlNull(url) ?: return null
        if (u.startsWith("https://kimeraweb.com/") || u.startsWith("//kimeraweb.com/")) return u
        return if (u.contains("cloudcdn.sbs/media/images")) "https://wsrv.nl/?url=${URLEncoder.encode(u, "UTF-8")}&w=420&h=720&fit=cover&output=png&q=90" else u
    }

    private fun fixUrlNull(href: String?): String? =
        href?.takeIf { it.startsWith("http") || it.startsWith("//") }
            ?: href?.takeIf { it.startsWith("/") }?.let { mainUrl + it }

    private fun fixUrl(href: String?): String = fixUrlNull(href) ?: href.orEmpty()

    override suspend fun load(url: String): LoadResponse? {
        return try {
        val doc = app.get(url, headers = browserHeaders, timeout = 45L).document
        val titleDataEl = doc.selectFirst("script[data-element='title-data']")
        val titleJson = titleDataEl?.html()?.let { tryParseJson<KimeraTitle>(it) }
        val titleElement = doc.selectFirst("h1") ?: return null
        val title = titleElement.text().trim()
        val isMovie = url.contains("/movies/")
        val id = Regex("""-(\d+)/?$""").find(url.removeSuffix("/"))?.groupValues?.get(1)?.toIntOrNull()
            ?: titleJson?.id ?: return null

        val poster = fixUrlNull(doc.selectFirst("div[data-action='view-image'] img[data-src]")?.attr("data-src"))
        val backdrop = fixUrlNull(doc.selectFirst("div.image-radial-gdr img[data-src]")?.attr("data-src"))
        val posterEl = doc.selectFirst("div[data-action='view-image'] img[data-src]")
        Log.d("Kimera", "load POSTER=$poster BACKDROP=$backdrop TITLE=$title")
        Log.d("Kimera", "load POSTER_RAW=${posterEl?.attr("data-src")?.take(160)} POSTER_EL=${posterEl?.outerHtml()?.take(200)}")
        val synopsis = doc.selectFirst("h2:containsOwn(Sinopsis)")?.nextElementSibling()?.selectFirst("p")?.text()?.trim()
            ?: doc.selectFirst("p.flex.column.wt-100.ht-100")?.text()?.trim()
        val tags = titleJson?.tags?.mapNotNull { it.name }?.takeIf { it.isNotEmpty() }
            ?: doc.select("a[href^='/catalog?tag=']").map { it.text().trim() }.filter { it.isNotBlank() }
        val status = when (titleJson?.status?.name?.lowercase()) {
            "completo", "finalizado" -> ShowStatus.Completed
            "en emision", "en emision", "emitiendo", "publicacion", "publicacion" -> ShowStatus.Ongoing
            else -> null
        }
        val year = parseYear(titleJson?.release_date)
        val trailerJson = titleJson?.trailer_url?.takeIf { it != "null" && it.isNotBlank() }
        val trailerUrl = trailerJson?.let { fixUrlNull(it) ?: it }
        var tmdbShow: TmdbInfo? = null
        val altNames = titleJson?.alternate_names?.mapNotNull { it.name } ?: emptyList()

        val episodesList = if (isMovie) null else try {
            val seasonsJson = app.get("$mainUrl/api/titles/$id/content?sort=asc&page=1", headers = apiHeaders, timeout = 45L).text
            val data = tryParseJson<KimeraContent>(seasonsJson) ?: run {
                Log.w("Kimera", "load seasons JSON invalido len=${seasonsJson.length}")
                return null
            }
            Log.d("Kimera", "load seasons JSON len=${seasonsJson.length} seasons=${data.seasons?.size ?: 0}")
            data class EpRaw(val season: Int, val number: Int, val url: String, val name: String, val poster: String?)
            val rawEps = mutableListOf<EpRaw>()
            for (season in data.seasons.orEmpty()) {
                val seasonNum = season.number?.toInt()
                    ?: Regex("""(\d+)""").find(season.short_tag ?: "")?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""(\d+)""").find(season.name ?: "")?.groupValues?.get(1)?.toIntOrNull()
                    ?: 1
                for (ep in season.items.orEmpty()) {
                    val epNum = ep.number?.toInt() ?: continue
                    val epUrl = ep.url?.let { mainUrl + it } ?: continue
                    val rawPoster = ep.thumbnail_url?.takeIf { it.isNotBlank() }
                        ?: ep.images?.thumbnail?.takeIf { it.isNotBlank() }
                        ?: ep.still_path?.takeIf { it.isNotBlank() }
                    if (rawEps.size < 4) {
                        Log.d("Kimera", "load EP S${seasonNum}E${epNum} thumb=${ep.thumbnail_url?.take(40)} imagesThumb=${ep.images?.thumbnail?.take(40)} still=${ep.still_path?.take(40)} raw=${rawPoster?.take(40)}")
                    }
                    rawEps.add(EpRaw(seasonNum, epNum, epUrl, ep.name ?: "Episodio $epNum", rawPoster))
                }
            }

            val missingSeasons = rawEps.filter { it.poster.isNullOrBlank() }.map { it.season }.toSet()

            val tmdb = tmdbInfo(title, year, false, missingSeasons, altNames)
            tmdbShow = tmdb
            val stills = tmdb.episodes
            val all = rawEps.mapIndexed { idx, e ->
                val info = stills[e.season to e.number]
                val posterUrl = androidImageUrl(e.poster ?: info?.poster?.takeIf { it.isNotBlank() })
                if (idx < 2) Log.d("Kimera", "load EP S${e.season}E${e.number} TMDB=${info?.poster?.take(50)} desc=${info?.overview?.take(60)} poster=$posterUrl")
                newEpisode(e.url) {
                    this.name = e.name
                    this.season = e.season
                    this.episode = e.number
                    this.posterUrl = posterUrl
                    this.description = info?.overview
                }
            }
            Log.d("Kimera", "load episodios=${all.size} conPoster=${all.count { !it.posterUrl.isNullOrBlank() }} conDesc=${all.count { !it.description.isNullOrBlank() }} TMDBstills=${stills.size}")
            all.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Kimera", "Error cargando episodios id=$id: ${e.message}")
            emptyList()
        }

        if (isMovie) {
            if (tmdbShow == null) tmdbShow = tmdbInfo(title, year, true, emptySet(), altNames)
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = tmdbShow?.poster ?: poster
                this.backgroundPosterUrl = tmdbShow?.backdrop ?: backdrop
                this.plot = synopsis
                this.tags = tags
                year?.let { this.year = it }
                trailerUrl?.let { addTrailer(it) }
            }
        }
        val eps = episodesList ?: return null
        if (eps.isEmpty()) return null
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
            this.posterUrl = tmdbShow?.poster ?: poster
            this.backgroundPosterUrl = tmdbShow?.backdrop ?: backdrop
            this.plot = synopsis
            this.tags = tags
            status?.let { this.showStatus = it }
            year?.let { this.year = it }
            trailerUrl?.let { addTrailer(it) }
        }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Kimera", "load error $url: ${e::class.simpleName}: ${e.message}")
            null
        }
    }

    private fun parseYear(releaseDate: String?): Int? {
        if (releaseDate.isNullOrBlank()) return null
        val match = Regex("""(\d{4})""").find(releaseDate)
        return match?.groupValues?.get(1)?.toIntOrNull()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val watchUrl = if (data.contains("/movies/") && !data.contains("/watch")) {
            data.removeSuffix("/") + "/watch"
        } else data
        val doc = try {
            app.get(watchUrl, headers = browserHeaders + ("Referer" to mainUrl), timeout = 45L).document
        } catch (_: Exception) {
            return false
        }
        val scriptEl = doc.selectFirst("script#content-data")
        val json = scriptEl?.html()?.let { JSONObject(it) } ?: return false
        val playback = json.optJSONArray("playback") ?: return false
        var count = 0
        for (i in 0 until playback.length()) {
            val catObj = playback.optJSONObject(i) ?: continue
            val langName = catObj.optString("name", "").trim().ifBlank { "Servidor" }
            val opts = catObj.optJSONArray("playback_options") ?: continue
            for (j in 0 until opts.length()) {
                val opt = opts.optJSONObject(j) ?: continue
                val failed = opt.optBoolean("failed", false)
                if (failed) continue
                val ready = opt.optBoolean("ready", true)
                if (!ready) continue
                val videoUrl = opt.optString("url")?.takeIf { it.isNotBlank() && it != "null" } ?: continue

                Regex("""/media/video/(\d+)""").find(videoUrl)?.groupValues?.get(1)?.let { vid ->
                    try {
                        val keyJson = app.get(
                            "$mainUrl/api/content/video/$vid/key",
                            headers = browserHeaders + ("Accept" to "application/json"),
                            timeout = 15L
                        ).text
                        val token = JSONObject(keyJson).optString("t").takeIf { it.isNotBlank() && it != "null" }
                        val derived = token?.let { deriveIgcfKey(it, vid) }
                        if (derived != null) igcfKeys[videoUrl] = derived
                        Log.d("Kimera", "IGCF key videoId=$vid token=${token != null} key=${derived?.size ?: 0}")
                    } catch (e: Exception) {
                        Log.w("Kimera", "IGCF key fallo videoId=$vid: ${e.message}")
                    }
                }

                var linkUrl = videoUrl
                val audioArr = opt.optJSONArray("audio_tracks")
                val tracks = mutableListOf<KimeraAudioTrack>()
                if (audioArr != null) for (k in 0 until audioArr.length()) {
                    val a = audioArr.optJSONObject(k) ?: continue
                    val pu = a.optString("playlist_url").takeIf { it.isNotBlank() && it != "null" } ?: continue
                    val an = a.optString("display_name").ifBlank { "Audio" }
                    val al = a.optString("language_code").ifBlank { "" }
                    tracks.add(KimeraAudioTrack(an, al, pu))
                }
                if (tracks.isNotEmpty() && videoUrl.contains("cloudcdn.sbs")) {
                    linkUrl = "$videoUrl?kaudio=1"
                    igcfAudio[linkUrl] = KimeraAudioPlan(videoUrl, tracks)
                    igcfKeys[videoUrl]?.let { igcfKeys[linkUrl] = it }
                    Log.d("Kimera", "IGCF audio tracks=${tracks.size} master=$linkUrl")
                }
                val serverName = opt.optString("name", "").trim().ifBlank { "Kmv" }
                val type = opt.optString("type", "hls_storage")
                val languageSuffix = if (langName != "Default") " ($langName)" else ""
                callback(newExtractorLink(
                    name,
                    "Kimera - $serverName$languageSuffix",
                    linkUrl,
                    if (type.contains("hls", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                ) {
                    this.referer = mainUrl
                    this.headers = mapOf(
                        "User-Agent" to browserHeaders["User-Agent"].orEmpty(),
                        "Referer" to mainUrl,
                    )
                    this.quality = Qualities.Unknown.value
                })
                count++
            }
        }
        Log.e("Kimera", "loadLinks $data -> emitidos=$count")
        return count > 0
    }

    companion object {
        private val igcfKeys = ConcurrentHashMap<String, ByteArray>()
        private val igcfAudio = ConcurrentHashMap<String, KimeraAudioPlan>()

        private fun audioMaster(plan: KimeraAudioPlan): String {
            val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n")
            plan.tracks.forEachIndexed { idx, t ->
                val def = if (t.lang.equals("es", ignoreCase = true) || idx == 0) "YES" else "NO"
                sb.append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"")
                    .append(t.name.replace("\"", "")).append("\",LANGUAGE=\"")
                    .append(t.lang.replace("\"", "")).append("\",DEFAULT=").append(def)
                    .append(",AUTOSELECT=YES")
                    .append(",URI=\"").append(t.url).append("\"\n")
            }
            sb.append("#EXT-X-STREAM-INF:BANDWIDTH=4000000,AUDIO=\"aud\"\n")
            sb.append(plan.videoUrl).append('\n')
            return sb.toString()
        }

        private fun deriveIgcfKey(token: String, videoId: String): ByteArray? = try {
            val obf = Base64.decode(token, Base64.DEFAULT)
            val mask = MessageDigest.getInstance("SHA-256")
                .digest(("kmr_sec_stream_v2_$videoId").toByteArray(Charsets.UTF_8))
            val out = ByteArray(obf.size)
            for (i in obf.indices) out[i] = (obf[i].toInt() xor mask[i].toInt()).toByte()
            out
        } catch (e: Exception) {
            Log.w("Kimera", "IGCF derive key fallo: ${e.message}")
            null
        }

        private fun cleanIgcfPlaylist(text: String): String =
            text.lineSequence().filterNot { it.trimStart().startsWith("#EXT-X-IGCF") }.joinToString("\n")

        private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

        private fun unwrapIgcf(bytes: ByteArray, key: ByteArray?): ByteArray? {
            val off = when {
                bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(PNG_SIG) -> 41
                bytes.size >= 2 && bytes[0] == (-1).toByte() && bytes[1] == (-40).toByte() -> 20
                bytes.size >= 4 && String(bytes, 0, 4, Charsets.UTF_8) == "<!--" -> 4
                else -> return null
            }
            if (bytes.size < off + 18) return null
            val magic = String(bytes, off, 5, Charsets.US_ASCII)
            if (magic != "IGCF1" && magic != "IGCF2") return null
            val index = ByteBuffer.wrap(bytes, off + 6, 4).int
            val length = ByteBuffer.wrap(bytes, off + 10, 4).int.toLong() and 0xffffffffL
            val start = off + 18
            if (length < 0 || start + length > bytes.size) return null
            val payload = bytes.copyOfRange(start, (start + length).toInt())
            if (magic == "IGCF1") return payload
            if (key == null) return null
            val iv = ByteArray(16)
            if (index < 0) for (i in 0 until 12) iv[i] = 0xff.toByte()
            ByteBuffer.wrap(iv).putInt(12, index)
            return try {
                val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                cipher.doFinal(payload)
            } catch (e: Exception) {
                Log.w("Kimera", "IGCF2 decrypt fallo: ${e.message}")
                null
            }
        }
    }

    @Suppress("ObjectLiteralToLambda")
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        return object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request()
                val url = request.url.toString()
                Log.d("Kimera", "[intercept] path=${request.url.encodedPath}")
                if (request.url.host == "cloudcdn.sbs" && request.url.queryParameter("kaudio") == "1") {
                    val plan = igcfAudio[extractorLink.url]
                    if (plan != null) {
                        val master = audioMaster(plan)
                        val mt = "application/vnd.apple.mpegurl".toMediaTypeOrNull()
                        Log.d("Kimera", "[intercept] audio master tracks=${plan.tracks.size} len=${master.length}")
                        val upstream = chain.proceed(request)
                        return upstream.newBuilder()
                            .removeHeader("Content-Length").removeHeader("Content-Encoding").removeHeader("Content-Type")
                            .header("Content-Length", master.toByteArray().size.toString())
                            .header("Content-Type", "application/vnd.apple.mpegurl")
                            .body(okhttp3.ResponseBody.create(mt, master))
                            .build()
                    }
                }
                if (request.url.host != "cloudcdn.sbs") { Log.d("Kimera", "[intercept] no es cloudcdn.sbs (${request.url.host})"); return chain.proceed(request) }
                val isPlaylist = request.url.encodedPath.startsWith("/media/video/") ||
                    request.url.encodedPath.startsWith("/media/stream/")
                if (!isPlaylist) { Log.d("Kimera", "[intercept] no es playlist"); return chain.proceed(request) }
                val response = chain.proceed(request)
                return try {
                    val body = response.body ?: return response
                    val bytes = body.bytes()
                    if (bytes.size < 25) { Log.w("Kimera", "[intercept] body too small len=${bytes.size}"); return response }

                    if (bytes[0] == '#'.toByte()) {
                        val text = String(bytes, Charsets.UTF_8)
                        val cleaned = cleanIgcfPlaylist(text)
                        if (cleaned.length != text.length) {
                            val mt = "application/vnd.apple.mpegurl".toMediaTypeOrNull()
                            Log.d("Kimera", "[intercept] playlist limpia len=${text.length}->${cleaned.length} path=${request.url.encodedPath}")
                            return response.newBuilder()
                                .removeHeader("Content-Length").removeHeader("Content-Encoding").removeHeader("Content-Type")
                                .header("Content-Length", cleaned.toByteArray().size.toString())
                                .header("Content-Type", "application/vnd.apple.mpegurl")
                                .body(okhttp3.ResponseBody.create(mt, cleaned))
                                .build()
                        }
                        return response
                    }
                    val key = igcfKeys[extractorLink.url] ?: igcfKeys[extractorLink.url.substringBefore("?")]
                    val unwrapped = unwrapIgcf(bytes, key)
                    if (unwrapped == null) {
                        Log.w("Kimera", "[intercept] sin IGCF head=${bytes.take(12).joinToString(",") { "%02X".format(it) }} key=${key != null} path=${request.url.encodedPath}")
                        return response
                    }
                    Log.d("Kimera", "[intercept] unwrap ok len=${bytes.size}->${unwrapped.size} key=${key != null} path=${request.url.encodedPath}")
                    val contentType = "application/octet-stream".toMediaTypeOrNull()
                    response.newBuilder()
                        .removeHeader("Content-Length")
                        .removeHeader("Content-Encoding")
                        .removeHeader("Content-Type")
                        .header("Content-Length", unwrapped.size.toString())
                        .header("Content-Type", "application/octet-stream")
                        .body(okhttp3.ResponseBody.create(contentType, unwrapped))
                        .build()
                } catch (e: Exception) {
                    Log.w("Kimera", "[intercept] error: ${e.message}")
                    response
                }
            }
        }
    }
}
