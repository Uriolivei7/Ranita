package com.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull

open class LacartoonsVidHide : ExtractorApi() {
    override var name = "LACartoonsVidHide"
    override var mainUrl = "https://dhtpre.com"
    override val requiresReferer = false

    data class V(val key: String, val url: String)

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val origin = runCatching {
            java.net.URL(url).let { "${it.protocol}://${it.host}" }
        }.getOrDefault(mainUrl)
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36",
            "Referer" to url,
            "Origin" to origin,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        val html = try {
            app.get(url, headers = headers, timeout = 20L).text
        } catch (e: Exception) {
            Log.w("LACartoonsVidHide", "GET error: ${e.message}")
            return
        }

        val unpackedList = mutableListOf<String>()
        val packerRegex = Regex("""\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
        for (m in packerRegex.findAll(html)) {
            unpackPackedJs(m.groupValues[1], m.groupValues[2].toIntOrNull() ?: 36,
                m.groupValues[3].toIntOrNull() ?: 0, m.groupValues[4])?.let { unpackedList.add(it) }
        }
        val sources = unpackedList + html

        val linksMap = LinkedHashMap<String, String>()
        val blockRegex = Regex("""links\s*[=:]\s*\{([^}]+)\}""", RegexOption.DOT_MATCHES_ALL)
        val keyRegex = Regex("""(?:["'])?([A-Za-z0-9]+)(?:["'])?\s*:\s*"([^"]+)"""")
        val fallbackRegex = Regex("""(hls\d)"\s*:\s*"([^"]+)"""")
        for (src in sources) {
            blockRegex.find(src)?.let { block ->
                keyRegex.findAll(block.groupValues[1]).forEach { m ->
                    val k = m.groupValues[1]
                    if (k.startsWith("hls") && !linksMap.containsKey(k)) linksMap[k] = m.groupValues[2]
                }
            }
            fallbackRegex.findAll(src).forEach { m ->
                if (!linksMap.containsKey(m.groupValues[1])) linksMap[m.groupValues[1]] = m.groupValues[2]
            }
            if (linksMap.isNotEmpty()) break
        }

        val preferred = listOf("hls4", "hls3", "hls2")
        val order = preferred.filter { linksMap.containsKey(it) } + linksMap.keys.filter { it !in preferred }
        val resolved = order.mapNotNull { k ->
            var u = linksMap[k]?.replace("\\/", "/") ?: return@mapNotNull null
            if (u.startsWith("//")) u = "https:$u"
            if (u.startsWith("/")) u = origin + u
            if (!u.startsWith("http")) return@mapNotNull null
            V(k, u)
        }

        if (resolved.isNotEmpty()) {
            val good = mutableListOf<V>()
            for (v in resolved) {
                val probe = withTimeoutOrNull(9000L) {
                    try {
                        val r = app.get(v.url, headers = headers, timeout = 6L)
                        Triple(r.code, if (r.code in 200..299) r.text else "", r.url)
                    } catch (e: Exception) {
                        Log.w(name, "probe ${v.key} fallo: ${e.javaClass.simpleName}")
                        Triple(-1, "", v.url)
                    }
                }
                val code = probe?.first ?: -1
                var body = probe?.second.orEmpty()
                val finalUrl = probe?.third ?: v.url

                if (body.contains("#EXT-X-STREAM-INF")) {
                    val ref = body.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()
                    if (!ref.isNullOrBlank()) {
                        val child = runCatching { java.net.URL(java.net.URL(finalUrl), ref).toString() }.getOrNull()
                        if (child != null) {
                            val cp = withTimeoutOrNull(9000L) {
                                try {
                                    val r = app.get(child, headers = headers, timeout = 6L)
                                    if (r.code in 200..299) r.text else ""
                                } catch (_: Exception) { "" }
                            }
                            if (!cp.isNullOrBlank()) body = cp
                        }
                    }
                }
                val segments = body.lines().filter { it.isNotBlank() && !it.startsWith("#") }
                val adOnly = segments.isNotEmpty() && segments.all {
                    it.contains("tiktokcdn") || it.contains(".image") || it.contains(".jpg") || it.contains(".png")
                }
                val ok = code in 200..299 && body.trimStart().startsWith("#EXTM3U") && !adOnly
                Log.d(name, "probe ${v.key} -> code=$code len=${body.length} seg=${segments.size} adOnly=$adOnly ok=$ok")
                if (ok) good.add(V(v.key, finalUrl))
            }

            val emitted = linkedSetOf<V>()
            resolved.firstOrNull { it.key == "hls4" }?.let { emitted.add(it) }
            emitted.addAll(good)
            for (v in emitted) {
                Log.d(name, "emit ${v.key} -> ${v.url.take(120)}")
                callback(newExtractorLink(name, "VidHide ${v.key}", v.url, ExtractorLinkType.M3U8) {
                    this.referer = url
                    this.headers = headers
                })
            }
            if (emitted.isEmpty()) Log.w(name, "ninguna variante para emitir (len=$html.length)")
            return
        }

        val m3u8Regex = Regex("""https?://[^"'<>\s\\]+\.m3u8[^"'<>\s\\]*""")
        val mp4Regex = Regex("""https?://[^"'<>\s\\]+\.mp4[^"'<>\s\\]*""")
        for (src in sources) {
            val direct = m3u8Regex.find(src)?.value
            if (!direct.isNullOrBlank()) {
                Log.d(name, "M3U8: ${direct.take(110)}")
                callback(newExtractorLink(name, "VidHide", direct, ExtractorLinkType.M3U8) {
                    this.referer = url
                    this.headers = headers
                })
                return
            }
            for (m in mp4Regex.findAll(src)) {
                Log.d(name, "MP4: ${m.value.take(110)}")
                callback(newExtractorLink(name, "VidHide", m.value, ExtractorLinkType.VIDEO) {
                    this.referer = url
                    this.headers = headers
                })
                return
            }
        }
        Log.w(name, "sin m3u8/mp4 (len=${html.length} packed=${unpackedList.size})")
    }

    private fun unpackPackedJs(packed: String, base: Int, count: Int, dictRaw: String): String? = try {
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

class NinjaUqload : ExtractorApi() {
    override val name = "NinjaUqload"
    override val mainUrl = "https://uqload.com"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:151.0) Gecko/20100101 Firefox/151.0"
            val resp = app.get(
                url,
                referer = referer ?: mainUrl,
                headers = mapOf(
                    "User-Agent" to ua,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
                    "Upgrade-Insecure-Requests" to "1"
                )
            )
            val body = resp.text
            val cookieHeader = resp.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            Log.d(name, "[Uqload] URL=$url len=${body.length}")
            val unpacked = getAndUnpack(body)
            val m3u8Urls = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""").findAll(unpacked).map { it.value }.toList()
            val mp4Urls = Regex("""https?://[^\s"'<>\\]+\.mp4[^\s"'<>\\]*""").findAll(unpacked).map { it.value }.toList()
            Log.d(name, "[Uqload] m3u8=${m3u8Urls.size} mp4=${mp4Urls.size}")
            val videoUrl = m3u8Urls.firstOrNull() ?: mp4Urls.firstOrNull() ?: return
            val isM3u8 = videoUrl.contains(".m3u8")
            val streamHeaders = buildMap {
                put("User-Agent", ua)
                put("Accept", "*/*")
                put("Origin", mainUrl)
                put("Referer", "$mainUrl/")
                if (cookieHeader.isNotEmpty()) put("Cookie", cookieHeader)
            }
            callback(newExtractorLink(name, name, videoUrl, if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                this.referer = "$mainUrl/"
                this.quality = if (isM3u8) Qualities.Unknown.value else Qualities.P1080.value
                this.headers = streamHeaders
            })
        } catch (e: Exception) {
            Log.e(name, "[Uqload] error: ${e.message}")
        }
    }
}

class LacartoonsVidHideMorencius : LacartoonsVidHide() { override var mainUrl = "https://morencius.com" }
class LacartoonsVidHideMinochinos : LacartoonsVidHide() { override var mainUrl = "https://minochinos.com" }
class LacartoonsVidHideCallistanise : LacartoonsVidHide() { override var mainUrl = "https://callistanise.com" }
class LacartoonsVidHideMivalyo : LacartoonsVidHide() { override var mainUrl = "https://mivalyo.com" }
class LacartoonsVidHideDinisglows : LacartoonsVidHide() { override var mainUrl = "https://dinisglows.com" }
class LacartoonsVidHideVidhigh : LacartoonsVidHide() { override var mainUrl = "https://vidhigh-player.com" }
