package com.example

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

object CfBypass {

    private const val TAG = "AnimeOnsen"

    private const val CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36"

    private val bypassMutex = Mutex()
    private val jsonMutex = Mutex()
    private val jsonCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var cachedClearance: Pair<String, Long>? = null
    private var cachedHost: String = ""
    private const val CACHE_TTL = 20 * 60 * 1000L
    private var renderedHtml: String? = null
    private var renderedText: String? = null
    private var challengeUnresolved = false
    private var cacheToken: String = ""

    fun wasChallengeUnresolved(): Boolean = challengeUnresolved

    private fun isValidApiJson(s: String): Boolean {
        val t = s.trim()
        if (!t.startsWith("{") || !t.endsWith("}")) return false
        if (t.contains("\"error\"", true) || t.contains("\"status\":false", true)) return false
        return t.length >= 100 || t.contains("\"result\"") || t == "{}"
    }

    fun resetCacheIfTokenChanged(authHeader: String?) {
        val t = authHeader?.removePrefix("Bearer ")?.trim().orEmpty()
        if (t != cacheToken) {
            cacheToken = t
            jsonCache.clear()
            Log.d(TAG, "caché WebView limpiada por cambio de token")
        }
    }

    fun cachedJson(url: String): String? = jsonCache[url]?.takeIf { isValidApiJson(it) }

    private fun cacheJson(url: String, text: String) {
        if (isValidApiJson(text)) jsonCache[url] = text
        else Log.w(TAG, "respuesta descartada (no es JSON de contenido, len=${text.length})")
    }

    fun takeRenderedHtml(): String? {
        val h = renderedHtml
        renderedHtml = null
        return h
    }

    fun takeRenderedText(): String? {
        val t = renderedText
        renderedText = null
        return t
    }

    private const val PROBE_JS = """
(function(){
  try {
    var t = ((document.body && document.body.innerText) || '').toLowerCase();
    var title = (document.title || '').toLowerCase();
    var has = function(list){ return list.some(function(p){ return t.indexOf(p)>=0 || title.indexOf(p)>=0; }); };
    if (has(['access denied','you have been blocked','error 1020','error 1015','sorry, you have been blocked'])) return 'blocked';
    var click = has(['completing the action below','verify you are human by','click to verify','click the checkbox','confirm you are human','press and hold',"i'm not a robot",'i am not a robot','select all images','solve the challenge','tick the box']);
    var visibleWidget = false;
    var nodes = document.querySelectorAll('iframe[src*="challenges.cloudflare.com"], iframe[src*="hcaptcha.com"], iframe[src*="recaptcha"], .cf-turnstile, .h-captcha, .g-recaptcha, #turnstile-wrapper');
    for (var i=0;i<nodes.length;i++){ var r=nodes[i].getBoundingClientRect(); if(r.width>=100&&r.height>=40){ visibleWidget=true; break; } }
    var auto = has(['verifying you are human','this may take a few seconds','checking your browser','checking if the site connection is secure','please wait','ddos-guard','performing security verification','just a moment']);
    if (click) return 'click';
    if (visibleWidget && !auto) return 'click';
    if (auto) return 'auto';
    return 'none';
  } catch(e) { return 'none'; }
})()
"""

    private const val CLICK_JS = """
(function(){
  var sels=['.cf-turnstile iframe','#turnstile-wrapper iframe','iframe[src*="challenges.cloudflare.com"]','.cf-turnstile','.h-captcha','.g-recaptcha','#challenge-stage input[type="checkbox"]','input[type="checkbox"]'];
  for (var s=0;s<sels.length;s++){
    var n=document.querySelector(sels[s]);
    if(n){ try{ n.click(); return 'clicked:'+sels[s]; }catch(e){} }
  }
  return 'no-target';
})()
"""

    private fun cleanUa(wv: WebView): String = wv.settings.userAgentString.orEmpty()
        .ifBlank { "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36" }

    suspend fun fetchJson(url: String, appCtx: Context, headers: Map<String, String>, waitMs: Long = 20000L): String? {
        resetCacheIfTokenChanged(headers["Authorization"])
        jsonCache[url]?.let { return it }
        jsonMutex.lock()
        try {
            jsonCache[url]?.let { return it }
            val result: String? = withContext(Dispatchers.Main) {
            var wv: WebView? = null
            try {
                val state = CompletableDeferred<String?>()
                wv = WebView(appCtx)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
                val token = headers["Authorization"]?.removePrefix("Bearer ")?.replace("'", "\\'") ?: ""
                val fetchJs = """
(function(){
  if (window.__pmRes) return;
  (async function(){
    try {
      var r = await fetch(location.href, {headers:{'Authorization':'Bearer $token'}});
      var t = await r.text();
      window.__pmRes = JSON.stringify(t);
    } catch(e) { window.__pmRes = '""'; }
  })();
})()
"""
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, u: String?) {
                        wv.evaluateJavascript(fetchJs, null)
                    }
                }
                wv.loadUrl(url, headers)
                repeat((waitMs / 300L).toInt().coerceAtLeast(1)) {
                    wv.evaluateJavascript("window.__pmRes || null") { raw ->
                        if (raw != null && raw != "null") {
                            val text = try {
                                JSONObject("{\"d\":$raw}").getString("d")
                            } catch (_: Exception) {
                                ""
                            }
                            if (text.startsWith("{") || text.startsWith("[")) {
                                if (!state.isCompleted) state.complete(text)
                            }
                        }
                    }
                    withTimeoutOrNull(300L) { state.await() }?.let { return@withContext it }
                }
                null
            } catch (t: Throwable) {
                null
            } finally {
                try { wv?.destroy() } catch (_: Exception) {}
            }
            }
            if (!result.isNullOrBlank()) cacheJson(url, result)
            return result
        } finally {
            jsonMutex.unlock()
        }
    }

    suspend fun prefetchJson(
        urls: List<String>,
        appCtx: Context,
        headers: Map<String, String>,
        waitMs: Long = 25000L
    ) {
        resetCacheIfTokenChanged(headers["Authorization"])
        if (urls.all { jsonCache.containsKey(it) }) return
        jsonMutex.lock()
        try {
            val todo = urls.filterNot { jsonCache.containsKey(it) }
            if (todo.isEmpty()) return
            for (attempt in 1..2) {
                val remaining = todo.filterNot { jsonCache.containsKey(it) }
                if (remaining.isEmpty()) break
                withContext(Dispatchers.Main) {
                    var wv: WebView? = null
                    try {
                        val state = CompletableDeferred<Map<String, String>>()
                        wv = WebView(appCtx)
                        wv.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            cacheMode = WebSettings.LOAD_NO_CACHE
                        }
                        val token = headers["Authorization"]?.removePrefix("Bearer ")?.replace("'", "\\'") ?: ""
                        val arr = org.json.JSONArray(remaining).toString()
                        val js = """
(function(){
  if (window.__pmMap) return;
  (async function(){
    var out = {};
    var urls = $arr;
    await Promise.all(urls.map(async function(u){
      try {
        var r = await fetch(u, {headers:{'Authorization':'Bearer $token'}});
        out[u] = await r.text();
      } catch(e) { out[u] = ''; }
    }));
    window.__pmMap = JSON.stringify(out);
  })();
})()
"""
                        wv.webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, u: String?) {
                                wv.evaluateJavascript(js, null)
                            }
                        }
                        wv.loadUrl(remaining.first(), headers)
                        repeat((waitMs / 300L).toInt().coerceAtLeast(1)) {
                            wv.evaluateJavascript("window.__pmMap || null") { raw ->
                                if (raw != null && raw != "null") {
                                    try {
                                        val decoded = JSONObject("{\"d\":$raw}").getString("d")
                                        val o = JSONObject(decoded)
                                        val m = mutableMapOf<String, String>()
                                        for (k in o.keys()) m[k] = o.optString(k)
                                        if (!state.isCompleted) state.complete(m)
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                            withTimeoutOrNull(300L) { state.await() }?.let { return@withContext it }
                        }
                        null
                    } catch (t: Throwable) {
                        Log.w(TAG, "prefetchJson intento $attempt fallo: ${t.message}")
                        null
                    } finally {
                        try { wv?.destroy() } catch (_: Exception) {}
                    }
                }?.let { map ->
                    var saved = 0
                    for ((k, v) in map) {
                        if (jsonCache.containsKey(k)) continue
                        if (isValidApiJson(v)) {
                            jsonCache[k] = v
                            saved++
                        }
                    }
                    Log.d(TAG, "prefetchJson intento $attempt guardados=$saved de ${remaining.size}")
                    if (saved > 0) break
                }
            }
            Log.d(TAG, "prefetchJson total=${todo.count { jsonCache.containsKey(it) }}/${todo.size}")
        } finally {
            jsonMutex.unlock()
        }
    }

    private suspend fun solveWithDialog(activity: Activity, pageUrl: String, waitMs: Long, extraHeaders: Map<String, String> = emptyMap(), validate: (suspend (String) -> Boolean)? = null): String? =
        withContext(Dispatchers.Main) {
            var dialog: Dialog? = null
            var webView: WebView? = null
            try {
                val wv = WebView(activity)
                webView = wv
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(wv, true)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    loadsImagesAutomatically = true
                    userAgentString = cleanUa(wv)
                }
                val ua = wv.settings.userAgentString.orEmpty()

                wv.visibility = View.INVISIBLE
                var revealed = false
                val overlay = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setBackgroundColor(Color.parseColor("#E6212129"))
                    addView(ProgressBar(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(96, 96)
                    })
                    addView(TextView(activity).apply {
                        text = "Verificando Cloudflare…"
                        setTextColor(Color.WHITE)
                        textSize = 16f
                        gravity = Gravity.CENTER
                        setPadding(0, 24, 0, 0)
                    })
                }
                val holder = FrameLayout(activity).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    addView(wv, ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    ))
                    addView(overlay, ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    ))
                }
                dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_Dialog).apply {
                    setContentView(holder)
                    setTitle("Verificación de Cloudflare")
                    setCancelable(false)
                    setOnDismissListener { Log.d(TAG, "CF dialog cerrado") }
                }
                dialog.window?.setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                var htmlReady = false
                var challengeSeen = false
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        Log.d(TAG, "dialog page finished=$url")
                        wv.evaluateJavascript(PROBE_JS) { raw ->
                            Log.d(TAG, "dialog probe=" + raw)
                            val state = raw?.trim('"') ?: ""
                            if (state == "click" || state == "blocked") {
                                revealed = true
                                wv.visibility = View.VISIBLE
                                overlay.visibility = View.GONE
                                Log.d(TAG, "CF dialog: WebView visible para intervencion ($state)")
                            }
                        }
                        wv.evaluateJavascript("JSON.stringify(document.documentElement.outerHTML)") { raw ->
                            val html = try {
                                JSONObject("{\"h\":$raw}").getString("h")
                            } catch (_: Exception) {
                                ""
                            }
                            renderedHtml = html
                            wv.evaluateJavascript("JSON.stringify(document.body ? document.body.innerText : '')") { txt ->
                                renderedText = try {
                                    JSONObject("{\"t\":$txt}").getString("t")
                                } catch (_: Exception) {
                                    null
                                }
                            }
                            val challenge = html.contains("Just a moment") ||
                                html.contains("challenge-platform") || html.contains("cf_chl") ||
                                html.contains("Attention Required")
                            Log.d(TAG, "dialog html len=${html.length} challenge=$challenge")
                            if (html.isNotBlank() && !challenge &&
                                (html.contains("<html", true) || html.contains("<!doctype", true))
                            ) htmlReady = true
                            if (challenge) challengeSeen = true
                        }
                    }
                }
                Log.d(TAG, "CF dialog visible: ${pageUrl.take(90)} UA=${ua.take(50)}")
                dialog.show()
                wv.loadUrl(pageUrl, extraHeaders)

                val deadline = System.currentTimeMillis() + waitMs
                val startedAt = deadline - waitMs
                while (System.currentTimeMillis() < deadline) {
                    if (!revealed && System.currentTimeMillis() - startedAt > 5000L) {
                        revealed = true
                        wv.visibility = View.VISIBLE
                        overlay.visibility = View.GONE
                        Log.d(TAG, "CF dialog: mostrando WebView tras 5s (challenge interactivo)")
                    }
                    val cookies = cm.getCookie(pageUrl).orEmpty()
                    if (Regex("cf_clearance=[^;]{15,}").containsMatchIn(cookies)) {

                        val ok = validate == null || withContext(Dispatchers.IO) {
                            runCatching { validate(cookies) }.getOrDefault(false)
                        }
                        if (ok) {
                            Log.d(TAG, "cf_clearance obtenida y validada en dialog (${cookies.length} chars)")
                            return@withContext cookies
                        }
                        Log.w(TAG, "cf_clearance presente pero aun no sirve, esperando...")
                    }
                    if (htmlReady) {
                        Log.d(TAG, "CF dialog: contenido listo, reutilizando respuesta del WebView")
                        val allCookies = cm.getCookie(pageUrl).orEmpty()
                        delay(400L)
                        if (allCookies.isNotBlank()) return@withContext allCookies
                        break
                    }

                    delay(1000L)
                }
                if (!htmlReady) {
                    challengeUnresolved = true
                    Log.w(TAG, "CF dialog timeout sin cf_clearance ni HTML")
                }
                null
            } catch (t: Throwable) {
                Log.w(TAG, "CF dialog error: ${t::class.simpleName}: ${t.message}")
                null
            } finally {
                try { dialog?.dismiss() } catch (_: Exception) {}
                try { webView?.destroy() } catch (_: Exception) {}
            }
        }

    suspend fun solve(pageUrl: String, appCtx: Context, waitMs: Long = 45000L, extraHeaders: Map<String, String> = emptyMap(), validate: (suspend (String) -> Boolean)? = null): String? {
        challengeUnresolved = false
        val host = pageUrl.substringAfter("//").substringBefore("/")
        cachedClearance?.let { (cookies, ts) ->
            if (System.currentTimeMillis() - ts < CACHE_TTL && cachedHost == host) {
                Log.d(TAG, "CF clearance reutilizada de cache (${cookies.length} chars)")
                return cookies
            }
        }
        val activity = appCtx as? Activity
        if (activity != null && !activity.isFinishing) {
            bypassMutex.lock()
            return try {
                val cached = cachedClearance
                if (cached != null && System.currentTimeMillis() - cached.second < CACHE_TTL && cachedHost == host) {
                    return cached.first
                }
                val result = withContext<String?>(Dispatchers.Main) {
                    solveWithDialog(activity, pageUrl, 30000L, extraHeaders, validate)
                }
                if (!result.isNullOrBlank()) {
                    cachedClearance = result to System.currentTimeMillis()
                    cachedHost = host
                }
                result
            } finally {
                bypassMutex.unlock()
            }
        }
        bypassMutex.lock()
        return try {
            val cached = cachedClearance
            if (cached != null && System.currentTimeMillis() - cached.second < CACHE_TTL && cachedHost == host) {
                return cached.first
            }
            val result = withContext<String?>(Dispatchers.Main) {
        var webView: WebView? = null
        try {
            webView = WebView(appCtx)
            val wv = webView
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                loadsImagesAutomatically = true
                userAgentString = cleanUa(wv)
            }
            val ua = wv.settings.userAgentString.orEmpty()
            val handler = Handler(Looper.getMainLooper())
            val state = CompletableDeferred<String?>()
            var done = false
            fun finish(value: String?) {
                if (done) return
                done = true
                if (!state.isCompleted) state.complete(value)
            }
            fun probe() {
                if (done) return
                try {
                    wv.evaluateJavascript(PROBE_JS) { raw ->
                        val st = raw?.trim('"') ?: "none"
                        Log.d(TAG, "probe=$st")
                        when (st) {
                            "blocked" -> finish(null)
                            "click" -> wv.evaluateJavascript(CLICK_JS) { r -> Log.d(TAG, "click=$r") }
                            "auto", "none" -> {
                                val cookies = cm.getCookie(pageUrl).orEmpty()
                                if (Regex("cf_clearance=[^;]{15,}").containsMatchIn(cookies)) {
                                    Log.d(TAG, "cf_clearance obtenida (${cookies.length} chars)")
                                    finish(cookies)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "probe error: ${e.message}")
                }
            }
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    Log.d(TAG, "page finished=$url")
                    probe()
                }
            }
            Log.d(TAG, "renderizando ${pageUrl.take(100)} UA=${ua.take(60)}")
            wv.loadUrl(pageUrl, extraHeaders + mapOf("User-Agent" to ua))
            val ticks = (waitMs / 800L).toInt().coerceAtLeast(1)
            repeat(ticks) {
                if (done) return@repeat
                handler.post { probe() }
                val got = withTimeoutOrNull(800L) { state.await() }
                if (got != null) return@withContext got
            }
            Log.w(TAG, "timeout esperando cf_clearance")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "error grave: ${t::class.simpleName}: ${t.message}")
            null
        } finally {
            try { webView?.destroy() } catch (_: Exception) {}
            }
        }
        if (!result.isNullOrBlank()) {
            cachedClearance = result to System.currentTimeMillis()
            cachedHost = host
        }
        result
    } finally {
        bypassMutex.unlock()
    }
}
}
