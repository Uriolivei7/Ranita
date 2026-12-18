package com.example

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale
import android.util.Log
import com.lagradost.cloudstream3.newSubtitleFile

class AnizoneProvider : MainAPI() {

    override var mainUrl = "https://anizone.to"
    override var name = "AniZone"
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
    )

    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val mainPage = mainPageOf(
        "2" to "Animes",
        "4" to "Películas",
        "6" to "Más Contenido"
    )
    private var cookies = mutableMapOf<String, String>()
    private var wireData = mutableMapOf(
        "wireSnapshot" to "",
        "token" to ""
    )
    private suspend fun initializeLiveWire(force: Boolean = false): Boolean {
        if (!force && !wireData["wireSnapshot"].isNullOrBlank()) return true

        try {
            val initReq = app.get("$mainUrl/anime?sort=title-asc", timeout = 45L)

            val doc = initReq.document

            val csrfToken = doc.select("script[data-csrf]").attr("data-csrf")
            val snapshot = getSnapshot(doc)

            if (csrfToken.isBlank() || snapshot.isBlank()) {
                Log.e("AniZone Init", "Fallo la inicialización: token o snapshot vacíos. Esto puede ser un error de HTML/CAPTCHA en la página inicial.")
                return false
            }

            this.cookies = initReq.cookies.toMutableMap()
            wireData["token"] = csrfToken
            wireData["wireSnapshot"] = snapshot

            return true

        } catch (e: Exception) {
            Log.e("AniZone Init", "Error fatal durante initializeLiveWire: ${e.message}")
            return false
        }
    }

    private suspend fun sortAnimeLatest() {
        try {
            liveWireBuilder(mapOf("sort" to "release-desc"), mutableListOf(), this.cookies, this.wireData, true)
        } catch (e: Exception) {
            Log.e("AniZone Init", "Error al ejecutar sortAnimeLatest (Livewire): ${e.message}")
        }
    }


    private fun getSnapshot(doc : Document) : String {
        return doc.selectFirst("main")?.getElementsByAttribute("wire:snapshot")?.attr("wire:snapshot")?.replace("&quot;", "\"") ?: ""
    }
    private fun getSnapshot(json : JSONObject) : String {
        return json.getJSONArray("components")
            .getJSONObject(0).getString("snapshot")
    }

    private fun findEpisodesSnapshot(doc: Document): String {
        val mainEl = doc.selectFirst("main") ?: return getSnapshot(doc)
        val candidates = mainEl.getElementsByAttribute("wire:snapshot")
        for (el in candidates) {
            val raw = el.attr("wire:snapshot").replace("&quot;", "\"")
            if (raw.isBlank()) continue
            try {
                val snapJson = JSONObject(raw)
                val name = snapJson.optJSONObject("memo")?.optString("name", "") ?: ""
                if (name == "pages.anime-detail") {
                    Log.d("AniZone", "Found episodes snapshot: name=$name")
                    return raw
                }
            } catch (_: Exception) {}
        }
        val fallback = getSnapshot(doc)
        Log.d("AniZone", "Using fallback snapshot (${candidates.count()} candidates)")
        return fallback
    }

    private fun findEpisodesXData(doc: Document): String? {
        val mainEl = doc.selectFirst("main") ?: return null
        val candidates = mainEl.getElementsByAttribute("wire:snapshot")
        for (el in candidates) {
            val raw = el.attr("wire:snapshot").replace("&quot;", "\"")
            if (raw.isBlank()) continue
            try {
                val snapJson = JSONObject(raw)
                val name = snapJson.optJSONObject("memo")?.optString("name", "") ?: ""
                if (name == "pages.anime-detail") {
                    return el.attr("x-data")
                }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun parseEpisodesFromXData(xData: String): List<JSONObject> {
        val raw = Regex("""items:\s*JSON\.parse\('(.*?)'\)""", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(xData)?.groupValues?.getOrNull(1) ?: return emptyList()
        val jsonText = unescapeJsString(raw)
        return try {
            val arr = JSONArray(jsonText)
            (0 until arr.length()).map { arr.getJSONObject(it) }
        } catch (e: Exception) {
            Log.e("AniZone", "parseEpisodesFromXData error: ${e.message}")
            emptyList()
        }
    }

    private fun parseEpisodesHasMore(xData: String): Boolean {
        return Regex("""hasMore:\s*(true|false)""").find(xData)
            ?.groupValues?.getOrNull(1) == "true"
    }

    private fun parseEpisodesNextCursor(xData: String): String {
        return Regex("""nextCursor:\s*('([^']*)'|null)""").find(xData)
            ?.groupValues?.getOrNull(2) ?: ""
    }

    private  fun getHtmlFromWire(json: JSONObject): Document {
        return Jsoup.parse(json.getJSONArray("components")
            .getJSONObject(0).getJSONObject("effects")
            .getString("html"))
    }

    private suspend fun liveWireBuilder (
        updates : Map<String,String>, calls: List<Map<String, Any>>,
        biscuit : MutableMap<String, String>,
        wireCreds : MutableMap<String,String>,
        remember : Boolean): JSONObject {

        val payload = mapOf(
            "_token" to wireCreds["token"], "components" to listOf(
                mapOf("snapshot" to wireCreds["wireSnapshot"], "updates" to updates,
                    "calls" to calls
                )
            )
        )

        val req = try {
            app.post(
                url = "$mainUrl/livewire/update",
                json = payload,
                headers = mapOf(
                    "Accept" to "*/*",
                    "Content-Type" to "application/json",
                    "X-Livewire" to "",
                    "Origin" to mainUrl,
                    "X-CSRF-TOKEN" to (wireCreds["token"] ?: "")
                ),
                cookies = biscuit,
                referer = "$mainUrl/anime",
                timeout = 45L
            )
        } catch (e: Exception) {
            Log.w("AniZone", "liveWireBuilder POST fallo: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }

        if (req.code == 419) {
            Log.w("AniZone", "liveWireBuilder 419, renovando token/snapshot")
            wireData["token"] = ""
            wireData["wireSnapshot"] = ""
            if (initializeLiveWire(force = true)) {
                val retryPayload = mapOf(
                    "_token" to wireData["token"], "components" to listOf(
                        mapOf(
                            "snapshot" to wireData["wireSnapshot"], "updates" to updates,
                            "calls" to calls
                        )
                    )
                )
                val retry = app.post(
                    url = "$mainUrl/livewire/update", json = retryPayload,
                    headers = mapOf(
                        "Accept" to "*/*", "Content-Type" to "application/json",
                        "X-Livewire" to "", "Origin" to mainUrl,
                        "X-CSRF-TOKEN" to (wireData["token"] ?: "")
                    ),
                    cookies = this@AnizoneProvider.cookies, referer = "$mainUrl/anime", timeout = 45L
                )
                if (retry.code == 200 && retry.text.isNotBlank()) {
                    val j = JSONObject(retry.text)
                    if (remember) {
                        wireData["wireSnapshot"] = getSnapshot(j)
                        this@AnizoneProvider.cookies.putAll(retry.cookies)
                    }
                    return j
                }
            }
            throw Exception("Livewire 419 tras renovar (HTTP ${req.code})")
        }

        val bodyString = req.text

        if (bodyString.isBlank()) {
            throw Exception("Respuesta Livewire vacía o en blanco (HTTP ${req.code}).")
        }

        if (bodyString.trim().startsWith("<!DOCTYPE", ignoreCase = true) ||
            bodyString.trim().startsWith("<html", ignoreCase = true)) {
            Log.e("AniZone", "Respuesta inesperada: Recibido HTML/<!DOCTYPE en lugar de JSON. El sitio podría estar bloqueando el acceso o mostrando un CAPTCHA/error.")

            throw Exception("Livewire no devolvió JSON. Código de estado HTTP: ${req.code}. URL: ${req.url}")
        }

        val responseJson = JSONObject(bodyString)

        if (remember) {
            wireCreds["wireSnapshot"] = getSnapshot(responseJson)
            biscuit.putAll(req.cookies)
        }

        return responseJson
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest
    ): HomePageResponse {

        val initialized = initializeLiveWire()
        var liveItems: List<JSONObject> = emptyList()
        var liveHasNext = false
        if (initialized) {
            try {
                var responseJson = liveWireBuilder(
                    mapOf("type" to request.data), mutableListOf(), this.cookies, this.wireData, true
                )
                var doc = getHtmlFromWire(responseJson)
                liveItems = parseItemsJson(findItemsXData(doc) ?: "")

                for (i in 1 until page) {
                    val xData = findItemsXData(doc)
                    val nextCursor = extractNextCursor(xData)
                    if (nextCursor.isBlank() || !extractHasMore(xData)) break

                    responseJson = liveWireBuilder(
                        mutableMapOf(), mutableListOf(
                            mapOf("path" to "", "method" to "loadPage", "params" to listOf(nextCursor))
                        ), this.cookies, this.wireData, true
                    )
                    val dispatchParams = getItemsLoadedParams(responseJson) ?: break
                    val newItems = dispatchParams.optJSONArray("items")
                    liveItems = if (newItems != null) {
                        (0 until newItems.length()).map { newItems.getJSONObject(it) }
                    } else break
                }
                liveHasNext = extractHasMore(findItemsXData(doc))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("AniZone", "Fallo al procesar LiveWire en getMainPage: ${e.message}")
            }
        }

        val items = if (liveItems.isNotEmpty()) liveItems
                    else {
                        val plain = fetchPlainItems("$mainUrl/anime", "home fallback")

                        val byType = when (request.data) {
                            "2" -> plain.filter { it.optString("type") == "TV Series" }
                            "4" -> plain.filter { it.optString("type") == "Movie" }
                            "6" -> plain.filter {
                                val t = it.optString("type")
                                t != "TV Series" && t != "Movie"
                            }
                            else -> plain
                        }
                        if (byType.isNotEmpty()) byType else plain
                    }
        Log.d("AniZone", "getMainPage ${request.name} -> ${items.size} items (live=${liveItems.isNotEmpty()})")
        return newHomePageResponse(
            HomePageList(request.name, items.mapNotNull { toResult(it) }, isHorizontalImages = false),
            if (liveItems.isNotEmpty()) liveHasNext else false
        )
    }

    private fun foldAz(s: String): String =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")

    private suspend fun fetchPlainItems(url: String, label: String): List<JSONObject> {
        return try {
            val resp = app.get(url, timeout = 45L)
            if (resp.code !in 200..299) {
                Log.w("AniZone", "$label HTTP ${resp.code} len=${resp.text.length}")
                return emptyList()
            }
            val xd = findItemsXData(resp.document) ?: run {
                Log.w("AniZone", "$label sin x-data de items")
                return emptyList()
            }
            parseItemsJson(xd)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("AniZone", "$label fallo: ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        }
    }

    private fun unescapeJsString(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    '\\' -> { sb.append('\\'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    '\'' -> { sb.append('\''); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < s.length) {
                            val hex = s.substring(i + 2, i + 6)
                            try { sb.append(hex.toInt(16).toChar()) } catch (e: Exception) { sb.append(n) }
                            i += 6
                        } else { sb.append(n); i += 2 }
                    }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    private fun parseItemsJson(xData: String): List<JSONObject> {
        val raw = Regex("items:\\s*JSON\\.parse\\('(.*?)'\\)", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(xData)?.groupValues?.getOrNull(1) ?: return emptyList()
        val jsonText = unescapeJsString(raw)
        return try {
            val arr = JSONArray(jsonText)
            (0 until arr.length()).map { arr.getJSONObject(it) }
        } catch (e: Exception) {
            Log.e("AniZone", "parseItemsJson error: ${e.message}")
            emptyList()
        }
    }

    private fun findItemsXData(doc: Document): String? {
        return doc.select("[x-data]").firstOrNull { it.attr("x-data").contains("items: JSON.parse") }
            ?.attr("x-data")
    }

    private fun extractNextCursor(xData: String?): String {
        if (xData.isNullOrBlank()) return ""
        return Regex("nextCursor:\\s*'([^']*)'").find(xData)?.groupValues?.getOrNull(1) ?: ""
    }

    private fun extractHasMore(xData: String?): Boolean {
        if (xData.isNullOrBlank()) return false
        return Regex("hasMore:\\s*(true|false)").find(xData)?.groupValues?.getOrNull(1) == "true"
    }

    private fun getItemsLoadedParams(json: JSONObject): JSONObject? {
        return try {
            val effects = json.getJSONArray("components").getJSONObject(0).optJSONObject("effects") ?: return null
            val dispatches = effects.optJSONArray("dispatches") ?: return null
            for (i in 0 until dispatches.length()) {
                val d = dispatches.getJSONObject(i)
                if (d.optString("name") == "items-loaded") return d.optJSONObject("params")
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun containsCjk(s: String): Boolean {
        for (c in s) {
            val code = c.code
            if (code in 0x3040..0x30FF || code in 0x4E00..0x9FFF ||
                code in 0x3400..0x4DBF || code in 0xAC00..0xD7AF ||
                code in 0x0E00..0x0E7F || code in 0xFF66..0xFF9D
            ) return true
        }
        return false
    }

    private fun cleanTitleText(s: String): String = s.trim().trim('"').trim()

    private fun pickTitle(item: JSONObject): String? {
        val titleList = item.optJSONObject("title_list")
        titleList?.optString("1")?.let { cleanTitleText(it) }
            ?.takeIf { it.isNotBlank() }?.let { return it }
        cleanTitleText(item.optString("main_title"))
            .takeIf { it.isNotBlank() && !containsCjk(it) }?.let { return it }
        if (titleList != null) {
            val keys = titleList.keys()
            while (keys.hasNext()) {
                val v = cleanTitleText(titleList.optString(keys.next()))
                if (v.isNotBlank() && !containsCjk(v)) return v
            }
        }
        cleanTitleText(item.optString("main_title"))
            .takeIf { it.isNotBlank() }?.let { return it }
        if (titleList != null) {
            val keys = titleList.keys()
            while (keys.hasNext()) {
                val v = cleanTitleText(titleList.optString(keys.next()))
                if (v.isNotBlank()) return v
            }
        }
        return null
    }
    
    private suspend fun findEnglishTitle(detailUrl: String, queryTitle: String): String? {
        return try {
            val slug = detailUrl.trimEnd('/').substringAfterLast("/")
            val q = queryTitle.substringBefore(" — ").trim().trim('"').trim()
            if (q.isBlank()) return null
            val doc = app.get("$mainUrl/anime?search=${java.net.URLEncoder.encode(q, "UTF-8")}", timeout = 45L).document
            val items = findItemsXData(doc)?.let { parseItemsJson(it) } ?: return null
            val target = detailUrl.trimEnd('/')
                .removePrefix("https://").removePrefix("http://")
            val hit = items.firstOrNull { item ->
                val u = item.optString("url").trimEnd('/')
                    .removePrefix("https://").removePrefix("http://")
                (u.isNotBlank() && u == target) ||
                    (item.optString("slug").isNotBlank() && item.optString("slug") == slug)
            } ?: return null
            pickTitle(hit)
        } catch (_: Exception) { null }
    }

    private fun toResult(item: JSONObject): SearchResponse? {
        val url = item.optString("url").ifBlank { return null }
        val title = pickTitle(item) ?: return null
        val type = if (item.optString("type") == "Movie") TvType.AnimeMovie else TvType.Anime
        return newMovieSearchResponse(title, url, type) {
            this.posterUrl = item.optString("cover").ifBlank { null }
            this.year = item.optInt("start_year", 0).takeIf { it > 0 }
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        Log.d("AniZone", "search: query='$query'")
        val enc = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        var items: List<JSONObject> = emptyList()
        for (attempt in 1..1) {
            try {
                val resp = app.get("$mainUrl/anime?search=$enc", timeout = 12L)
                val parsed = findItemsXData(resp.document)?.let { parseItemsJson(it) } ?: emptyList()
                Log.d("AniZone", "search: intento $attempt HTTP=${resp.code} len=${resp.text.length} items=${parsed.size}")
                if (parsed.isNotEmpty()) {
                    items = parsed
                    break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AniZone", "search intento $attempt fallo: ${e.javaClass.simpleName}: ${e.message}")
            }
            if (attempt < 2) kotlinx.coroutines.delay(1500L)
        }
        if (items.isEmpty()) {
            val catalog = fetchPlainItems("$mainUrl/anime", "search fallback")
            val tokens = query.trim().split(Regex("\\s+")).map { foldAz(it) }.filter { it.length >= 2 }
            items = catalog.filter { item ->
                val text = foldAz(
                    listOfNotNull(pickTitle(item), item.optJSONObject("title_list")?.toString())
                        .joinToString(" ")
                )
                tokens.all { tok -> text.contains(tok) }
            }
            Log.d("AniZone", "search: fallback catalogo -> ${items.size}")
        }
        Log.d("AniZone", "search: found ${items.size} items via URL x-data")
        return items.mapNotNull { toResult(it) }
    }

    override suspend fun load(url: String): LoadResponse {
        Log.d("AniZone", "load: url='$url'")
        val req = app.get(url, timeout = 45L)
        val doc = req.document
        val cookie = req.cookies.toMutableMap()
        Log.d("AniZone", "load: HTTP ${req.code}, doc title='${doc.title()}'")

        val episodesSnapshot = findEpisodesSnapshot(doc)
        val wireData = mutableMapOf(
            "wireSnapshot" to episodesSnapshot,
            "token" to doc.select("script[data-csrf]").attr("data-csrf")
        )
        val title = doc.title()
            .substringBefore(" — ")
            .ifBlank { doc.title() }
        Log.d("AniZone", "load: extracted title='$title'")
        val englishTitle = findEnglishTitle(url, title)
        if (englishTitle != null) Log.d("AniZone", "load: english title='$englishTitle'")
        val bgImage = doc.selectFirst("main img")?.attr("src")
        val synopsis = doc.selectFirst(".sr-only + div")?.text() ?: ""
        val rowLines = doc.select("span.inline-block").map { it.text() }
        val releasedYear = rowLines.getOrNull(3)
        val status = if (rowLines.getOrNull(1) == "Completed") ShowStatus.Completed
        else if (rowLines.getOrNull(1) == "Ongoing") ShowStatus.Ongoing else null
        val genres = doc.select("a[wire:navigate][wire:key]").map { it.text() }

        val imdbLink = doc.selectFirst("a[href*='imdb.com']")

        val imdbId = imdbLink?.attr("href")
            ?.substringAfter("title/")
            ?.trimEnd('/', ' ', '?')
            ?.let {
                if (it.startsWith("tt") && it.length > 2) it else "tt0000000"
            }
            ?: "tt0000000"

        Log.d("AniZoneIMDB", "IMDB ID encontrado en LOAD: $imdbId")

        var currentDoc = doc
        val maxAttempts = 100
        var page = 1

        val allEpiItems = mutableListOf<JSONObject>()
        val allEpiElms = mutableListOf<Element>()

        val xData = findEpisodesXData(doc)
        if (xData != null) {
            allEpiItems.addAll(parseEpisodesFromXData(xData))
            Log.d("AniZone", "load: found ${allEpiItems.size} episodes from x-data")

            var hasMore = parseEpisodesHasMore(xData)
            var nextCursor = parseEpisodesNextCursor(xData)

            while (hasMore && nextCursor.isNotBlank() && page < maxAttempts) {
                val responseJson = try {
                    liveWireBuilder(
                        mutableMapOf(), mutableListOf(
                            mapOf("path" to "", "method" to "loadPage", "params" to listOf(nextCursor))
                        ), cookie, wireData, true
                    )
                } catch (e: Exception) {
                    Log.e("AniZone Load", "Error paginating episodes (page ${page + 1}): ${e.message}")
                    break
                }
                val dispatchParams = getItemsLoadedParams(responseJson) ?: break
                val newItems = dispatchParams.optJSONArray("items")
                if (newItems != null) {
                    for (i in 0 until newItems.length()) {
                        allEpiItems.add(newItems.getJSONObject(i))
                    }
                }
                hasMore = dispatchParams.optBoolean("hasMore", false)
                nextCursor = dispatchParams.optString("nextCursor", "")
                Log.d("AniZone", "load: page ${page + 1} got ${newItems?.length() ?: 0} episodes, hasMore=$hasMore")
                page++
            }
        } else {
            Log.w("AniZone", "load: no episodes x-data found, trying DOM fallback")
            allEpiElms.addAll(currentDoc.select("li[x-data]"))
            while (page < maxAttempts) {
                val responseJson = try {
                    liveWireBuilder(
                        mapOf("paginators.page" to "${page + 1}"), mutableListOf(), cookie, wireData, true
                    )
                } catch (e: Exception) {
                    Log.e("AniZone Load", "Error paginating (page ${page + 1}): ${e.message}")
                    break
                }
                val nextDoc = getHtmlFromWire(responseJson)
                val newEpiElms = nextDoc.select("li[x-data]")
                if (newEpiElms.isEmpty()) break
                allEpiElms.addAll(newEpiElms)
                currentDoc = nextDoc
                page++
            }
        }

        val episodes = if (allEpiItems.isNotEmpty()) {
            allEpiItems.map { item ->
                val slug = item.optString("slug", "")
                val url = item.optString("url", "").replace("http://", "https://")
                val titleList = item.optJSONObject("title_list")
                val epTitle = titleList?.optString("1")?.takeIf { it.isNotBlank() }
                    ?: item.optString("title", "").ifBlank { null }
                val airDate = item.optString("air_date", "").ifBlank { null }
                val snapshot = item.optString("snapshot", "").ifBlank { null }

                newEpisode(data = url) {
                    this.name = epTitle ?: "Episode $slug"
                    this.season = 0
                    this.posterUrl = snapshot
                    this.data = "$url|||$imdbId"
                    this.date = airDate?.let {
                        try {
                            SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse(it)?.time
                        } catch (_: Exception) { null }
                    } ?: 0L
                }
            }
        } else {
            allEpiElms.map { elt ->
                newEpisode(
                    data = elt.selectFirst("a")?.attr("href") ?: "") {
                    this.name = elt.selectFirst("h3")?.text()
                        ?.substringAfter(":")?.trim()
                    this.season = 0
                    this.posterUrl = elt.selectFirst("img")?.attr("src")
                    this.data = "${elt.selectFirst("a")?.attr("href")}|||$imdbId"
                    this.date = elt.selectFirst("span[title]")
                        ?.selectFirst("span.line-clamp-1")
                        ?.text()?.trim()
                        ?.replace(Regex("\\s+"), "")
                        ?.ifEmpty { null }
                        ?.let { dateText ->
                            try {
                                SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse(dateText)?.time
                            } catch (_: Exception) { null }
                        } ?: 0L
                }
            }
        }

        return newAnimeLoadResponse(englishTitle ?: title, url, TvType.Anime) {
            this.posterUrl = bgImage
            this.plot = synopsis
            this.tags = genres
            this.year = releasedYear?.toIntOrNull()
            this.showStatus = status
            addEpisodes(DubStatus.None, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|||")

        val episodeUrl = parts[0].trim().replace(
            Regex("^http://", RegexOption.IGNORE_CASE), "https://"
        )

        Log.d("AniZoneSub", "-> loadLinks START data=$data episode=$episodeUrl")

        val webReq = try {
            app.get(episodeUrl, timeout = 45L)
        } catch (e: Exception) {
            Log.e("AniZoneSub", "loadLinks GET fallo: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        val html = webReq.text
        val web = webReq.document
        val cookie = webReq.cookies
        val isChallenge = html.contains("Just a moment", true) ||
            html.contains("challenge-platform", true) || html.contains("cf-chl", true)
        Log.d("AniZoneSub", "loadLinks HTTP=${webReq.code} len=${html.length} challenge=$isChallenge cookies=${cookie.size}")

        val sourceName = web.selectFirst("div:containsOwn(Source:)")?.nextElementSibling()?.text() ?: "Web"
        val xdCandidates = web.select("[x-data]").map { it.attr("x-data") }
        val playerData = xdCandidates.firstOrNull { it.contains("vidstackPlayer") }
            ?: xdCandidates.firstOrNull { it.contains("JSON.parse(") }
        if (playerData.isNullOrBlank()) {
            Log.w("AniZoneSub", "loadLinks SIN player: xdata=${xdCandidates.size} " +
                "muestras=${xdCandidates.take(3).map { it.take(80) }}")
            return false
        }
        val rawJson = Regex("vidstackPlayer\\(JSON\\.parse\\('(.*?)'\\)\\)", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(playerData)?.groupValues?.getOrNull(1)
            ?: Regex("JSON\\.parse\\('(.*?)'\\)", setOf(RegexOption.DOT_MATCHES_ALL))
                .find(playerData)?.groupValues?.getOrNull(1)
        if (rawJson.isNullOrBlank()) {
            Log.w("AniZoneSub", "loadLinks regex JSON no matcheo (playerData len=${playerData.length}): ${playerData.take(120)}")
            return false
        }
        val parsed = try {
            JSONObject(unescapeJsString(rawJson))
        } catch (e: Exception) {
            Log.e("AniZoneSub", "loadLinks JSON parse fallo: ${e.javaClass.simpleName}: ${e.message}")
            null
        } ?: return false
        val masterUrl = parsed.optString("src").trim()
        Log.d("AniZoneSub", "loadLinks Source=$sourceName master=${masterUrl.take(90)}")
        if (masterUrl.isBlank()) {
            Log.w("AniZoneSub", "loadLinks master vacío (keys=${parsed.keys().asSequence().take(8).toList()})")
            return false
        }

        var subsCount = 0
        try {
            val subs = parsed.optJSONArray("subtitles")
            if (subs != null) {
                for (i in 0 until subs.length()) {
                    val s = subs.getJSONObject(i)
                    val file = s.optString("file").ifBlank { continue }
                    subtitleCallback.invoke(
                        newSubtitleFile(
                            s.optString("title").ifBlank { s.optString("language") },
                            file
                        )
                    )
                    subsCount++
                }
            }
        } catch (e: Exception) {
            Log.w("AniZoneSub", "loadLinks subs error: ${e.javaClass.simpleName}: ${e.message}")
        }

        val baseHeaders = mapOf(
            "Origin" to mainUrl,
            "Accept" to "*/*",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            "Cookie" to cookie.map { "${it.key}=${it.value}" }.joinToString("; ")
        )

        callback.invoke(
            newExtractorLink(
                sourceName,
                name,
                masterUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = episodeUrl
                this.quality = 0
                this.headers = baseHeaders
            }
        )
        Log.d("AniZoneSub", "loadLinks FIN emitidos=1 subs=$subsCount")
        return true
    }
}