package com.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class Vimeos : ExtractorApi() {
    companion object {
        val creds = java.util.concurrent.ConcurrentHashMap<String, String>()
    }
    override val name = "Vimeos"
    override val mainUrl = "https://vimeos.net"
    override val requiresReferer = true
    private val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = getEmbedUrl(url)
        val first = app.get(embedUrl, referer = "$mainUrl/", headers = mapOf("User-Agent" to UA))
        var res = first.text

        if (res.contains("name=\"pg_challenge\"") || res.contains("Loading video")) {
            val fields = Regex("""name="([^"]+)"\s+value="([^"]*)"""")
                .findAll(res).associate { it.groupValues[1] to it.groupValues[2] }
            if (fields["pg_challenge"] != null) {
                try {
                    val post = app.post(
                        embedUrl,
                        referer = embedUrl,
                        headers = mapOf(
                            "Origin" to mainUrl,
                            "User-Agent" to UA,
                            "Content-Type" to "application/x-www-form-urlencoded",
                        ),
                        data = fields
                    )
                    res = post.text
                    Log.d("LaMovie", "Logs: Vimeos challenge code=${post.code} len=${res.length}")
                } catch (e: Exception) {
                    Log.e("LaMovie", "Logs: Vimeos challenge fallo: ${e.message}")
                }
            }
        }

        val unpackedJs = unpackJs(org.jsoup.Jsoup.parse(res, embedUrl)) ?: res
        if (!unpackedJs.contains("file:") && !unpackedJs.contains("m3u8")) {
            Log.w("LaMovie", "Logs: Vimeos sin m3u8 en HTML len=${res.length} eval=${unpackedJs.contains("eval(function")} xvs=${res.contains("data-xvs-file-id")}")
        }

        extractSubsFromUnpacked(unpackedJs, subtitleCallback)

        val masterUrl = Regex(""""url":"(https?:[^"]+\.m3u8[^"]*)"""").find(res)
            ?.groupValues?.get(1)?.replace("\\/", "/")
        val credential = Regex(""""credential":"([^"]+)"""").find(res)
            ?.groupValues?.get(1)
        if (!masterUrl.isNullOrBlank() && !credential.isNullOrBlank()) {
            Log.d("LaMovie", "Logs: Vimeos master len=${masterUrl.length} cred=${credential.take(8)}")

            creds[masterUrl] = credential
            callback(newExtractorLink(name, name, masterUrl, ExtractorLinkType.M3U8) {
                this.referer = "$mainUrl/"
                this.headers = mapOf("User-Agent" to UA, "X-XVS-Playback" to credential)
                this.quality = Qualities.Unknown.value
            })
        } else if (!unpackedJs.contains("file:") && !unpackedJs.contains("m3u8")) {
            Log.w("LaMovie", "Logs: Vimeos sin master ni m3u8 len=${res.length} xvs=${res.contains("data-xvs-file-id")}")
        }

        val sources = mutableSetOf<String>()
        Regex("""file:\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""").findAll(unpackedJs)
            .forEach { sources.add(it.groupValues[1].replace("\\/", "/")) }
        Regex("""https?://[^"'\s<>]+?\.m3u8[^"'\s<>]*""").findAll(unpackedJs)
            .forEach { sources.add(it.value.replace("\\/", "/")) }
        sources.filter { it.isNotBlank() }.forEach { link ->
            val finalLink = if (link.startsWith("http")) link else "https:$link"
            M3u8Helper.generateM3u8(this.name, finalLink, "$mainUrl/").forEach(callback)
        }
    }

    private fun unpackJs(document: org.jsoup.nodes.Document): String? {
        return document.select("script").find { it.data().contains("eval(function(p,a,c,k,e,d)") }
            ?.data()?.let { getAndUnpack(it) }
    }

    private fun getEmbedUrl(url: String): String {
        return if (!url.contains("/embed-")) "$mainUrl/embed-${url.substringAfterLast("/")}" else url
    }

    private suspend fun extractSubsFromUnpacked(
        js: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val vttRegex = Regex("""["'](https?://[^"']+\.vtt)["']""")
        vttRegex.findAll(js).forEach { match ->
            val rawUrl = match.groupValues[1].replace("\\/", "/")
            Log.d("LaMovie", "Logs: VTT encontrado en JS desempaquetado -> $rawUrl")

            val label = when {
                rawUrl.endsWith("_spa.vtt") || rawUrl.endsWith("_lat.vtt") -> "Latino"
                rawUrl.endsWith("_sli.vtt") -> "Spanish"
                rawUrl.endsWith("_eng.vtt") -> "English"
                rawUrl.endsWith("_und.vtt") -> "Subtitle"
                else -> "Subtitle"
            }

            invokeSubtitle(label, rawUrl, subtitleCallback)
        }
    }
}

class GoodstreamExtractor : ExtractorApi() {
    override var name = "Goodstream"
    override val mainUrl = "https://goodstream.one"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val response = app.get(url)
        val res = response.text

        Regex("""file:\s*"([^"]+\.m3u8[^"]*)"""").find(res)?.groupValues?.get(1)?.let { link ->
            val cleanLink = link.replace("\\/", "/")
            val finalLink = if (cleanLink.startsWith("http")) cleanLink else "https:$cleanLink"

            M3u8Helper.generateM3u8(this.name, finalLink, "$mainUrl/").forEach(callback)
        }
    }
}

private suspend fun invokeSubtitle(label: String, url: String, callback: (SubtitleFile) -> Unit) {
    val subFile = newSubtitleFile(label, url) {
        this.headers = mapOf(
            "Referer" to "https://vimeos.net/",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36",
            "sec-ch-ua" to "\"Chromium\";v=\"146\", \"Not-A.Brand\";v=\"24\", \"Brave\";v=\"146\"",
            "sec-ch-ua-mobile" to "?0",
            "sec-ch-ua-platform" to "\"Windows\""
        )
    }
    Log.d("LaMovie", "LOG: Registrando Sub -> $label: $url")
    callback.invoke(subFile)
}