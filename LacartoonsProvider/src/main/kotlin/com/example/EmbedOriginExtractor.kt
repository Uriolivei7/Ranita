package com.example

import android.content.Context
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import okhttp3.Interceptor
import okhttp3.Response
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.coroutines.resume

class EmbedOrigin : ExtractorApi() {
    override var name = "EmbedOrigin"
    override var mainUrl = "https://embedorigin.cc"
    override val requiresReferer = true

    private val tag = "EmbedOrigin"
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
    private val headers = mapOf(
        "User-Agent" to ua,
        "sec-ch-ua" to "\"Chromium\";v=\"146\", \"Not.A/Brand\";v=\"24\", \"Google Chrome\";v=\"146\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Accept" to "*/*"
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val code = Regex("""/e/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
        if (code.isNullOrBlank()) {
            Log.w(tag, "sin code en $url")
            return
        }
        var master = tryFastHttp(code)
        if (master == null) master = tryWebView(code, referer)
        if (master.isNullOrBlank()) {
            Log.w(tag, "sin master para code=$code")
            return
        }
        Log.d(tag, "master code=$code host=${try { java.net.URL(master).host } catch (_: Exception) { "?" }}")
        callback(newExtractorLink("LACartoons", name, master, ExtractorLinkType.M3U8) {
            this.referer = ""
            this.headers = mapOf("User-Agent" to ua)
            this.quality = Qualities.Unknown.value
        })
    }

    private suspend fun tryFastHttp(code: String): String? {
        return try {
            val pageUrl = "$mainUrl/e/$code"
            val doc = app.get(pageUrl, headers = headers, timeout = 15L).text
            val initial = soPlay(doc)?.optJSONObject("data") ?: return null
            val tok = listOf("ad", "rn", "fb").map { initial.optString(it, "") }.firstOrNull { it.isNotBlank() }
                ?: return null
            val f = initial.optString("f", "")
            if (f.isBlank()) return null
            val k = evalF(tok, f)
            val resp = app.get(
                "$pageUrl?ad=${URLEncoder.encode(tok, "UTF-8")}&k=$k",
                headers = headers,
                timeout = 15L
            ).text
            val data = soPlay(resp)?.optJSONObject("data")
            val hls = data?.optString("hls", "").orEmpty()
            val mp4 = data?.optString("mp4", "").orEmpty()
            val out = hls.ifBlank { mp4 }
            Log.d(tag, "fast http code=$code k=$k hls=${hls.isNotBlank()} error=${soPlay(resp)?.optString("error", "")}")
            out.takeIf { it.startsWith("http") }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.d(tag, "fast http fallo: ${e::class.simpleName}: ${e.message}")
            null
        }
    }

    private suspend fun tryWebView(code: String, referer: String?): String? {
        val ctx = LacartoonsProvider.pluginContext ?: return null
        webViewMutex.lock()
        var createdWv: WebView? = null
        val start = System.currentTimeMillis()
        return try {
            val result = withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<String?> { cont ->
                    var wv: WebView? = null
                    var done = false
                    val handler = android.os.Handler(android.os.Looper.getMainLooper())
                    fun finish(value: String?) {
                        if (done) return
                        done = true
                        handler.removeCallbacksAndMessages(null)
                        Log.d(tag, "WebView finish value=${!value.isNullOrBlank()} elapsed=${System.currentTimeMillis() - start}ms")

                        handler.post {
                            try { cont.resume(value) } catch (_: Throwable) {}
                        }
                    }
                    val poll = object : Runnable {
                        override fun run() {
                            if (done) return
                            runCatching {
                                wv?.evaluateJavascript(
                                    """(function(){var e=document.getElementById('so-play');return e?e.textContent:''})()""",
                                    null
                                )
                            }
                            if (!done) handler.postDelayed(this, 700L)
                        }
                    }
                    try {
                        Log.d(tag, "WebView init start")
                        wv = WebView(ctx.applicationContext).apply {
                            createdWv = this
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.userAgentString = ua
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: android.webkit.WebResourceRequest?
                                ): android.webkit.WebResourceResponse? {
                                    val u = request?.url?.toString().orEmpty()
                                    if (u.contains("master.m3u8") &&
                                        !u.contains("jwpltx.com") &&
                                        !u.contains("google-analytics") &&
                                        !u.contains("yandex")
                                    ) {
                                        val host = runCatching { java.net.URL(u).host }.getOrElse { "?" }
                                        android.util.Log.d("EmbedOrigin", "WebView capturo master host=$host")
                                        handler.post { finish(u) }

                                        return android.webkit.WebResourceResponse(
                                            "application/vnd.apple.mpegurl", "UTF-8",
                                            java.io.ByteArrayInputStream(ByteArray(0))
                                        )
                                    }
                                    return null
                                }
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    view?.evaluateJavascript(
                                        """(function(){var b=document.querySelector('button[aria-label=Play],button');if(b)b.click();})()""",
                                        null
                                    )
                                }
                            }
                            loadUrl("$mainUrl/e/$code")
                        }
                        Log.d(tag, "WebView init done elapsed=${System.currentTimeMillis() - start}ms")
                        poll.run()
                        handler.postDelayed({ finish(null) }, 25_000L)
                        cont.invokeOnCancellation { finish(null) }
                    } catch (e: Exception) {
                        Log.w(tag, "WebView error: ${e.message}")
                        finish(null)
                    }
                }
            }
            result
        } finally {

            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { createdWv?.destroy() }
            }, 2000L)
            webViewMutex.unlock()
        }
    }

    private fun soPlay(html: String): JSONObject? {
        val m = Regex("""<script id="so-play"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL).find(html)
            ?: return null
        return runCatching { JSONObject(m.groupValues[1].replace("&quot;", "\"").replace("\\u003c", "<")) }.getOrNull()
    }


    private fun evalF(input: String, js: String): String {
        val init = Regex("""var\s+\w+=(\d+)""").find(js)?.groupValues?.get(1)?.toLongOrNull() ?: return ""
        var p = init and MASK
        val charVar = Regex("""(\w+)=t\.charCodeAt\(""").find(js)?.groupValues?.get(1) ?: return ""
        val loopMatch = Regex("""for\([^)]*\)\{(.*?)\}""", RegexOption.DOT_MATCHES_ALL).find(js) ?: return ""
        val stmts = loopMatch.groupValues[1].split(";").filter { it.isNotBlank() && !it.contains("charCodeAt") }
        val after = js.substring(loopMatch.range.last + 1).substringBefore("return").split(";").filter { it.isNotBlank() }
        val len = input.length
        fun apply(stmtRaw: String, i: Int, char: Int, totalLen: Int) {
            val s = stmtRaw.trim().trimEnd(';')
            if (s.isBlank()) return
            Regex("""Math\.imul\(\w+,(\d+)\)""").find(s)?.let {
                p = (p * it.groupValues[1].toLong()) and MASK
                return
            }
            Regex("""\($charVar&1\?\w+\^(\d+):\w+\+(\d+)\)""").find(s)?.let {
                p = if ((char and 1) == 1) (p xor it.groupValues[1].toLong()) and MASK
                else (p + it.groupValues[2].toLong()) and MASK
                return
            }
            Regex("""\(\w+&1\?\w+\^(\d+):\w+\+(\d+)\)""").find(s)?.let {
                p = if ((totalLen and 1) == 1) (p xor it.groupValues[1].toLong()) and MASK
                else (p + it.groupValues[2].toLong()) and MASK
                return
            }
            Regex("""\(\w+\+$charVar\*\(\w+\+(\d+)\)\)""").find(s)?.let {
                p = (p + char.toLong() * (i + it.groupValues[1].toLong())) and MASK
                return
            }
            Regex("""\(\w+\^\($charVar\+(\d+)\)\)""").find(s)?.let {
                p = (p xor (char + it.groupValues[1].toLong())) and MASK
                return
            }
            Regex("""\(\w+\^\w+>>>(\d+)\)""").find(s)?.let {
                p = (p xor (p ushr it.groupValues[1].toInt())) and MASK
                return
            }
            Regex("""\(\w+<<(\d+)\|\w+>>>(?:32-(\d+)|(\d+))\)""").find(s)?.let {
                val a = it.groupValues[1].toInt()
                val b = it.groupValues[2].ifBlank { it.groupValues[3] }.toInt()
                p = (((p shl a) or (p ushr b)) and MASK)
                return
            }
            Regex("""\(?\w+([+\-^])(\d+)\)?""").find(s)?.let {
                val v = it.groupValues[2].toLong()
                p = when (it.groupValues[1]) {
                    "+" -> (p + v) and MASK
                    "-" -> (p - v) and MASK
                    else -> (p xor v) and MASK
                }
            }
        }
        for (i in input.indices) for (st in stmts) apply(st, i, input[i].code, len)
        for (st in after) apply(st, len, 0, len)
        var n = p
        if (n == 0L) return "0"
        val sb = StringBuilder()
        while (n > 0) {
            val r = (n % 36).toInt()
            sb.insert(0, "0123456789abcdefghijklmnopqrstuvwxyz"[r])
            n /= 36
        }
        return sb.toString()
    }

    companion object {
        private const val MASK = 0xFFFFFFFFL
        private val webViewMutex = Mutex()
    }
}
