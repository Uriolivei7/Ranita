package com.example

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup

class VimeosAlt : ExtractorApi() {
    companion object {
        val creds = java.util.concurrent.ConcurrentHashMap<String, String>()
    }
    override val name = "Vimeos"
    override val mainUrl = "https://vimeos.net"
    override val requiresReferer = true
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = if (!url.contains("/embed-")) "$mainUrl/embed-${url.substringAfterLast("/")}" else url

        val parentRef = referer?.takeIf { it.startsWith("http") } ?: "$mainUrl/"
        var res = app.get(embedUrl, referer = parentRef, headers = mapOf("User-Agent" to ua),
            timeout = 20L).text
        if (res.contains("name=\"pg_challenge\"") || res.contains("Loading video")) {
            val fields = Regex("""name="([^"]+)"\s+value="([^"]*)"""")
                .findAll(res).associate { it.groupValues[1] to it.groupValues[2] }
            if (fields["pg_challenge"] != null) {
                try {
                    val post = app.post(embedUrl, referer = parentRef, headers = mapOf(
                        "Origin" to mainUrl, "User-Agent" to ua,
                        "Content-Type" to "application/x-www-form-urlencoded"
                    ), data = fields, timeout = 20L)
                    res = post.text
                    Log.d("RepelisHD", "Vimeos challenge code=${post.code} len=${res.length}")
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w("RepelisHD", "Vimeos challenge fallo: ${e.message}")
                }
            }
        }
        val masterUrl = Regex(""""url":"(https?:[^"]+\.m3u8[^"]*)"""").find(res)
            ?.groupValues?.get(1)?.replace("\\/", "/")
        val credential = Regex(""""credential":"([^"]+)"""").find(res)?.groupValues?.get(1)
        if (!masterUrl.isNullOrBlank() && !credential.isNullOrBlank()) {
            creds[masterUrl] = credential
            callback(newExtractorLink(name, name, masterUrl, ExtractorLinkType.M3U8) {
                this.referer = "$mainUrl/"
                this.headers = mapOf("User-Agent" to ua, "X-XVS-Playback" to credential)
                this.quality = Qualities.Unknown.value
            })
            Log.d("RepelisHD", "Vimeos master len=${masterUrl.length} cred=${credential.take(8)}")
        } else {
            Log.w("RepelisHD", "Vimeos sin master len=${res.length} xvs=${res.contains("data-xvs-file-id")}")
        }
        Regex("""\{"code":"[^"]*","lang":"([^"]*)","url":"([^"]+)"\}""").findAll(res).forEach { m ->
            val subUrl = m.groupValues[2].replace("\\/", "/")
            if (!subUrl.startsWith("http")) return@forEach
            subtitleCallback(newSubtitleFile(m.groupValues[1], subUrl) {
                this.headers = mapOf("Referer" to "$mainUrl/", "User-Agent" to ua)
            })
        }
        val unpacked = runCatching { getAndUnpack(Jsoup.parse(res, embedUrl).select("script")
            .firstOrNull { it.data().contains("eval(function(p,a,c,k,e,d)") }?.data().orEmpty()) }.getOrNull() ?: res
        Regex("""["'](https?://[^"']+\.vtt)["']""").findAll(unpacked).forEach { m ->
            val subUrl = m.groupValues[1].replace("\\/", "/")
            subtitleCallback(newSubtitleFile("Subtitle", subUrl) {
                this.headers = mapOf("Referer" to "$mainUrl/", "User-Agent" to ua)
            })
        }
    }
}
