package com.example

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class DoramasflixProvider : MainAPI() {
    companion object {
        private const val TAG = "DoramasFlix"
        private const val mainApi = "https://user-api.seriesapi.co/graphql"
        private const val appId = "com.asiapp.doramasgo"
        private val mediaType = "application/json; charset=utf-8".toMediaType()

        private const val Q_PAGE_DORAMA = """
query PaginationDorama(${'$'}sort: SortDorama, ${'$'}limit: Int, ${'$'}filter: FilterDoramasInput, ${'$'}page: Int) {
  paginationDorama(sort: ${'$'}sort, limit: ${'$'}limit, filter: ${'$'}filter, page: ${'$'}page) {
    count
    pageInfo { hasNextPage }
    items { _id name name_es slug isTVShow poster_path poster backdrop_path }
  }
}
"""
        private const val Q_PAGE_MOVIE = """
query PaginationMovie(${'$'}sort: SortMovie, ${'$'}limit: Int, ${'$'}filter: FilterMoviesInput, ${'$'}page: Int) {
  paginationMovie(sort: ${'$'}sort, limit: ${'$'}limit, filter: ${'$'}filter, page: ${'$'}page) {
    count
    pageInfo { hasNextPage }
    items { _id name name_es slug poster_path poster backdrop_path }
  }
}
"""
        private const val Q_SEARCH_DORAMA = """
query SearchFullDoramas(${'$'}input: String!, ${'$'}page: Int, ${'$'}perPage: Int, ${'$'}fuzzy: Boolean) {
  searchFullDoramas(input: ${'$'}input, page: ${'$'}page, perPage: ${'$'}perPage, fuzzy: ${'$'}fuzzy) {
    count
    pageInfo { hasNextPage }
    items { _id name name_es slug isTVShow poster_path poster }
  }
}
"""
        private const val Q_SEARCH_MOVIE = """
query SearchFullMovies(${'$'}input: String!, ${'$'}page: Int, ${'$'}perPage: Int, ${'$'}fuzzy: Boolean) {
  searchFullMovies(input: ${'$'}input, page: ${'$'}page, perPage: ${'$'}perPage, fuzzy: ${'$'}fuzzy) {
    count
    pageInfo { hasNextPage }
    items { _id name name_es slug poster_path poster }
  }
}
"""
        private const val Q_DETAIL_DORAMA = """
query DetailDorama(${'$'}_id: ID!) {
  detailDorama(id: ${'$'}_id) {
    _id name name_es slug overview poster_path poster backdrop_path backdrop
    rating first_air_date episode_time number_of_episodes number_of_seasons
    genres { name slug } labels { name slug }
  }
}
"""
        private const val Q_DETAIL_MOVIE = """
query DetailMovie(${'$'}_id: ID!) {
  detailMovie(id: ${'$'}_id) {
    _id name name_es slug overview poster_path poster backdrop_path backdrop
    rating release_date runtime genres { name slug } labels { name slug }
  }
}
"""
        private const val Q_SEASONS = """
query ListSeasons(${'$'}filter: FilterSeasonInput, ${'$'}sort: SortSeason, ${'$'}limit: Int) {
  listSeasons(filter: ${'$'}filter, sort: ${'$'}sort, limit: ${'$'}limit) {
    _id slug season_number name number_of_episodes poster_path poster
  }
}
"""
        private const val Q_EPISODES = """
query EpisodesPagination(${'$'}page: Int!, ${'$'}serie_id: ID!, ${'$'}season_number: Int!, ${'$'}limit: Int!, ${'$'}sort: SortEpisode) {
  paginationEpisode(page: ${'$'}page, limit: ${'$'}limit, sort: ${'$'}sort,
    filter: { serie_id: ${'$'}serie_id, season_number: ${'$'}season_number }) {
    items { _id slug name name_es episode_number season_number still_path overview count_links }
    count
    pageInfo { hasNextPage }
  }
}
"""
        private const val Q_EPISODE_LINKS = """
query EpisodeLinksOnline(${'$'}episode_id: ID!) {
  getEpisodeLinks(id: ${'$'}episode_id, app: "com.asiapp.doramasgo") {
    links_online { server lang link _id is_recommended }
  }
}
"""
        private const val Q_MOVIE_LINKS = """
query MovieLinks(${'$'}movie_id: ID!) {
  getMovieLinks(id: ${'$'}movie_id, app: "com.asiapp.doramasgo") {
    links_online { server lang link page is_recommended }
  }
}
"""
    }

    data class GqlError(@JsonProperty("message") val message: String? = null)
    data class Envelope<T>(
        @JsonProperty("data") val data: T? = null,
        @JsonProperty("errors") val errors: List<GqlError>? = null
    )
    data class PageInfo(@JsonProperty("hasNextPage") val hasNextPage: Boolean? = null)
    data class Item(
        @JsonProperty("_id") val id: String? = null,
        @JsonProperty("id") val loadedId: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("name_es") val nameEs: String? = null,
        @JsonProperty("isTVShow") val isTv: Boolean? = null,
        @JsonProperty("isTV") val loadedIsTv: Boolean? = null,
        @JsonProperty("type") val loadedType: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("backdrop") val backdrop: String? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("runtime") val runtime: Int? = null,
        @JsonProperty("episode_time") val episodeTime: Int? = null,
        @JsonProperty("rating") val rating: Double? = null,
        @JsonProperty("number_of_episodes") val numberOfEpisodes: Int? = null,
        @JsonProperty("number_of_seasons") val numberOfSeasons: Int? = null,
        @JsonProperty("season_number") val seasonNumber: Int? = null,
        @JsonProperty("episode_number") val episodeNumber: Int? = null,
        @JsonProperty("still_path") val stillPath: String? = null,
        @JsonProperty("count_links") val countLinks: Int? = null,
        @JsonProperty("genres") val genres: List<Item>? = null,
        @JsonProperty("labels") val labels: List<Item>? = null
    )
    data class Paged(
        @JsonProperty("items") val items: List<Item>? = null,
        @JsonProperty("pageInfo") val pageInfo: PageInfo? = null
    )
    data class DoramasData(@JsonProperty("paginationDorama") val page: Paged? = null)
    data class MoviesData(@JsonProperty("paginationMovie") val page: Paged? = null)
    data class SearchDoramasData(@JsonProperty("searchFullDoramas") val page: Paged? = null)
    data class SearchMoviesData(@JsonProperty("searchFullMovies") val page: Paged? = null)
    data class DetailDoramaData(@JsonProperty("detailDorama") val detail: Item? = null)
    data class DetailMovieData(@JsonProperty("detailMovie") val detail: Item? = null)
    data class SeasonsData(@JsonProperty("listSeasons") val seasons: List<Item>? = null)
    data class EpisodesData(@JsonProperty("paginationEpisode") val page: Paged? = null)
    data class EpisodeDetailData(@JsonProperty("detailEpisode") val detail: Item? = null)
    data class ServerLink(
        @JsonProperty("server") val server: String? = null,
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("link") val link: String? = null
    )
    data class LinkHolder(@JsonProperty("links_online") val links: List<ServerLink>? = null)
    data class EpisodeLinksData(@JsonProperty("getEpisodeLinks") val holder: LinkHolder? = null)
    data class MovieLinksData(@JsonProperty("getMovieLinks") val holder: LinkHolder? = null)
    data class LoadData(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("_id") val loadedId: String? = null,
        @JsonProperty("episode_id") val episodeId: String? = null,
        @JsonProperty("movie") val movie: Boolean? = null,
        @JsonProperty("slug") val slug: String? = null
    )

    override var mainUrl = "https://doramasflix.co"
    override var name = "DoramasFlix"
    override var lang = "mx"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.Movie)

    override val mainPage = mainPageOf(
        "dorama" to "Doramas",
        "movie" to "Películas"
    )

    private suspend inline fun <reified T> gql(
        op: String,
        query: String,
        vars: Map<String, Any?>
    ): T? {
        return try {
            val body = mapOf("operationName" to op, "variables" to vars, "query" to query).toJson()
            val resp = app.post(
                mainApi,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36",
                    "Origin" to mainUrl,
                    "Referer" to "$mainUrl/"
                ),
                requestBody = body.toRequestBody(mediaType),
                timeout = 20L
            )
            val text = resp.text
            if (resp.code != 200 || !text.trimStart().startsWith("{")) {
                Log.w(TAG, "gql $op HTTP ${resp.code}: ${text.take(120)}")
                return null
            }
            val env = tryParseJson<Envelope<T>>(text) ?: run {
                Log.w(TAG, "gql $op parse failed")
                return null
            }
            if (!env.errors.isNullOrEmpty()) Log.w(TAG, "gql $op errors=${env.errors.first().message}")
            env.data
        } catch (e: Exception) {
            Log.w(TAG, "gql $op error: ${e.message}")
            null
        }
    }

    private fun poster(item: Item): String? {
        val raw = item.poster.takeUnless { it.isNullOrBlank() }
            ?: item.posterPath.takeUnless { it.isNullOrBlank() }
            ?: item.stillPath
        return when {
            raw.isNullOrBlank() -> null
            raw.startsWith("http") -> raw
            raw.startsWith("/") -> "https://image.tmdb.org/t/p/w500$raw"
            else -> "https://image.tmdb.org/t/p/w500/$raw"
        }
    }

    private fun toCard(item: Item, isMovie: Boolean): SearchResponse? {
        val id = item.id ?: return null
        val title = item.nameEs?.takeIf { it.isNotBlank() } ?: item.name ?: return null

        val type = if (isMovie) TvType.Movie else TvType.AsianDrama
        val data = mapOf(
            "id" to id,
            "slug" to (item.slug ?: ""),
            "type" to if (type == TvType.Movie) "Movie" else "Dorama",
            "isTV" to (type != TvType.Movie)
        ).toJson()
        return newMovieSearchResponse(title, data, type) {
            this.posterUrl = poster(item)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val items = ArrayList<HomePageList>()
        if (request.data == "movie") {
            val data = gql<MoviesData>("PaginationMovie", Q_PAGE_MOVIE,
                mapOf("sort" to "CREATEDAT_DESC", "limit" to 32, "filter" to emptyMap<String, Any>(), "page" to page))
            val cards = data?.page?.items.orEmpty().mapNotNull { toCard(it, true) }
            if (cards.isNotEmpty()) items.add(HomePageList("Películas", cards))
            return newHomePageResponse(items, hasNext = data?.page?.pageInfo?.hasNextPage == true)
        }
        val data = gql<DoramasData>("PaginationDorama", Q_PAGE_DORAMA,
            mapOf("sort" to "CREATEDAT_DESC", "limit" to 32, "filter" to emptyMap<String, Any>(), "page" to page))
        val cards = data?.page?.items.orEmpty().mapNotNull { toCard(it, false) }
        if (cards.isNotEmpty()) items.add(HomePageList("Doramas", cards))
        Log.d(TAG, "getMainPage ${request.data} page=$page -> ${cards.size}")
        return if (items.isEmpty()) null else newHomePageResponse(items, hasNext = data?.page?.pageInfo?.hasNextPage == true)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val vars = mapOf("input" to query, "page" to 1, "perPage" to 20, "fuzzy" to true)
        val d = gql<SearchDoramasData>("SearchFullDoramas", Q_SEARCH_DORAMA, vars)
        val m = gql<SearchMoviesData>("SearchFullMovies", Q_SEARCH_MOVIE, vars)
        d?.page?.items.orEmpty().forEach { toCard(it, false)?.let { out.add(it) } }
        m?.page?.items.orEmpty().forEach { toCard(it, true)?.let { out.add(it) } }
        Log.d(TAG, "search '$query' -> ${out.size}")
        return out
    }

    private fun parseData(url: String): Item? = tryParseJson<Item>(url)

    override suspend fun load(url: String): LoadResponse? {
        Log.d(TAG, "load START data=$url")
        val meta = parseData(url) ?: run {
            Log.w(TAG, "load: datos invalidos (parseJson devolvio null)")
            return null
        }

        val id = meta.loadedId ?: meta.id
        Log.d(TAG, "load parsed id=$id type=${meta.loadedType} isTV=${meta.loadedIsTv} slug=${meta.slug}")
        if (id.isNullOrBlank()) {
            Log.w(TAG, "load: sin id en los datos")
            return null
        }
        val isMovie = meta.loadedType == "Movie" || meta.loadedIsTv == false
        Log.d(TAG, "load mode=${if (isMovie) "movie" else "dorama"} id=$id")
        val detail = if (isMovie) {
            gql<DetailMovieData>("DetailMovie", Q_DETAIL_MOVIE, mapOf("_id" to id))?.detail
        } else {
            gql<DetailDoramaData>("DetailDorama", Q_DETAIL_DORAMA, mapOf("_id" to id))?.detail
        } ?: run {
            Log.w(TAG, "load: sin detalle para $id (gql devolvio null o data vacio)")
            return null
        }
        val title = detail.nameEs?.takeIf { it.isNotBlank() } ?: detail.name ?: meta.name ?: "Dorama"
        val tags = (detail.genres.orEmpty() + detail.labels.orEmpty()).mapNotNull { it.name }.distinct()
        val posterUrl = poster(detail)
        Log.d(TAG, "load detail title=$title poster=${posterUrl != null} tags=${tags.size}")

        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, mapOf("id" to id, "movie" to true).toJson()) {
                this.posterUrl = posterUrl
                this.plot = detail.overview
                this.year = (detail.releaseDate ?: detail.firstAirDate)?.take(4)?.toIntOrNull()
                this.duration = detail.runtime ?: detail.episodeTime
                this.score = detail.rating?.let { Score.from10(it) }
                this.tags = tags
            }
        }

        val seasons = gql<SeasonsData>("ListSeasons", Q_SEASONS,
            mapOf("filter" to mapOf("serie_id" to id), "sort" to "NUMBER_ASC", "limit" to 100))
            ?.seasons.orEmpty().sortedBy { it.seasonNumber ?: 0 }
        Log.d(TAG, "load seasons=${seasons.size} numeros=${seasons.map { it.seasonNumber }}")
        val episodes = ArrayList<Episode>()
        seasons.forEach { season ->
            val sn = season.seasonNumber ?: run {
                Log.w(TAG, "load temporada sin seasonNumber, omitida")
                return@forEach
            }
            val page = gql<EpisodesData>("EpisodesPagination", Q_EPISODES,
                mapOf("page" to 1, "serie_id" to id, "season_number" to sn, "limit" to 1000, "sort" to "NUMBER_ASC"))
            val items = page?.page?.items.orEmpty()
            Log.d(TAG, "load temporada=$sn episodios=${items.size} hasNext=${page?.page?.pageInfo?.hasNextPage}")
            items.forEach { ep ->
                val epId = ep.id ?: return@forEach
                val data = mapOf("episode_id" to epId, "slug" to (ep.slug ?: "")).toJson()
                episodes.add(newEpisode(data = data) {

                    this.name = "Capítulo ${ep.episodeNumber}"
                    this.season = sn
                    this.episode = ep.episodeNumber ?: episodes.size + 1
                    this.posterUrl = poster(ep).takeUnless { it.isNullOrBlank() }
                        ?: poster(Item(stillPath = ep.stillPath))
                    this.description = ep.overview
                })
            }
        }
        Log.d(TAG, "load FIN id=$id seasons=${seasons.size} episodes=${episodes.size}")
        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            this.posterUrl = posterUrl
            this.plot = detail.overview
            this.year = detail.firstAirDate?.take(4)?.toIntOrNull()
            this.duration = detail.episodeTime
            this.score = detail.rating?.let { Score.from10(it) }
            this.tags = tags
        }
    }

    private fun fixHostsLinks(url: String): String = url
        .replaceFirst("https://uqload.vc", "https://uqload.com")
        .replaceFirst("https://uqload.io", "https://uqload.com")
        .replaceFirst("https://uqload.cx", "https://uqload.com")
        .replaceFirst("https://swdyu.com", "https://streamwish.to")
        .replaceFirst("https://hglink.to", "https://streamwish.to")
        .replaceFirst("https://dumbalag.com", "https://streamwish.to")

    private fun decodeEmbed(raw: String): String? = try {

        val jwt = if (raw.startsWith("http")) raw.substringAfterLast("/") else raw
        Log.d(TAG, "decodeEmbed rawIsUrl=${raw.startsWith("http")} jwtLen=${jwt.length} partsBeforeSplit")
        val parts = jwt.split(".")
        if (parts.size < 2) {
            Log.w(TAG, "decodeEmbed JWT sin 2 partes (len=${jwt.length})")
            return null
        }
        val payload = String(
            Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
            Charsets.UTF_8
        )
        val link = JSONObject(payload).optString("link")

        val url = String(Base64.decode(link, Base64.NO_WRAP), Charsets.UTF_8)
        Log.d(TAG, "decodeEmbed -> host=${runCatching { java.net.URL(url).host }.getOrDefault("?")} ok=${url.startsWith("http")}")
        url.takeIf { it.startsWith("http") }
    } catch (_: Exception) {
        null
    }

    private fun langName(code: String?): String = when (code) {
        "38", "es", "latino" -> "Latino"
        "13109", "ko", "sub" -> "Subtitulado"
        "37", "es-ES" -> "Castellano"
        else -> code ?: "Sub"
    }

    private fun serverName(host: String, lang: String?): String {
        val base = when {
            host.contains("primeload") -> "PrimeLoad"
            host.contains("voe.sx") -> "VOE"
            host.contains("streamtape") -> "StreamTape"
            host.contains("do7go") -> "DoodStream"
            host.contains("xdrop") || host.contains("mixdrop") -> "MixDrop"
            host.contains("uqload") -> "Uqload"
            host.contains("mp4upload") -> "Mp4Upload"
            host.contains("byse") -> "Byse"
            host.contains("ghbrisk") || host.contains("filelions") || host.contains("vidhide") -> "VidHide"
            host.contains("streamwish") || host.contains("hglink") -> "StreamWish"
            else -> host.substringBefore('.').replaceFirstChar { it.uppercase() }
        }
        return "${langName(lang)} $base"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val info = tryParseJson<LoadData>(data) ?: run {
            Log.w(TAG, "loadLinks: datos invalidos")
            return false
        }

        val targetId = info.episodeId ?: info.id ?: info.loadedId
        Log.d(TAG, "loadLinks data=$data targetId=$targetId movie=${info.movie}")
        val links = if (!targetId.isNullOrBlank()) {
            if (info.movie != true && info.episodeId != null) {
                gql<EpisodeLinksData>("EpisodeLinksOnline", Q_EPISODE_LINKS,
                    mapOf("episode_id" to targetId))?.holder?.links.orEmpty()
            } else {
                gql<MovieLinksData>("MovieLinks", Q_MOVIE_LINKS,
                    mapOf("movie_id" to targetId))?.holder?.links.orEmpty()
            }
        } else emptyList()

        var found = false
        links.forEach { item ->
            val jwt = item.link ?: return@forEach
            val url = decodeEmbed(jwt) ?: run {
                Log.w(TAG, "link sin URL decodificada: ${jwt.take(40)}")
                return@forEach
            }
            val fixed = fixHostsLinks(url)
            val collected = mutableListOf<ExtractorLink>()
            val host = runCatching { java.net.URL(fixed).host.lowercase() }.getOrDefault("")
            val name = serverName(host, item.lang)
            Log.d(TAG, "loadLinks server=${item.server} host=$host name=$name fixed=${fixed != url}")
            when {
                host.contains("uqload") -> {
                    DoramasiaUqload().getUrl(fixed, "$mainUrl/", subtitleCallback) { link ->
                        if (link.url.isNotBlank()) collected.add(link)
                    }
                }
                host.contains("byse") || host.contains("callistanise") || fixed.contains("bysefujedu") -> {
                    try {
                        ByseExtractor().extract(fixed, "$mainUrl/", "https://$host")
                            .forEach { src ->
                                collected.add(newExtractorLink("DoramasiaByse", src.label ?: "Byse", src.url, com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8) {
                                    this.referer = fixed
                                })
                                src.subtitles.forEach { subtitleCallback.invoke(it) }
                            }
                    } catch (e: Exception) {
                        Log.w(TAG, "Byse error: ${e.message}")
                    }
                }
                host.contains("ghbrisk") || host.contains("filelions") || host.contains("vidhide") -> {
                    DoramasiaVidHide().getUrl(fixed, "$mainUrl/", subtitleCallback) { link ->
                        if (link.url.isNotBlank()) collected.add(link)
                    }
                    Log.d(TAG, "loadLinks VidHide -> ${collected.size} enlaces (variantes probadas)")
                }
                else -> {
                    loadExtractor(fixed, "$mainUrl/", subtitleCallback) { link ->
                        if (link.url.isNotBlank()) collected.add(link)
                    }
                }
            }
            for (link in collected) {
                callback(newExtractorLink(name, name, link.url, link.type) {
                    this.quality = link.quality
                    this.referer = link.referer
                    this.headers = link.headers
                })
                found = true
            }
        }
        Log.d(TAG, "loadLinks servidores=${links.size} found=$found")
        return found
    }
}
