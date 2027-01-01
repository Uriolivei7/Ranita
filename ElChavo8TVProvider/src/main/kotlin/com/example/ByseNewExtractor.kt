package com.example

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec


class ByseNewExtractor {
    class ByseSource(val url: String, val label: String?, val subtitles: List<SubtitleFile>)

    private class CachedSession(val fp: NewFingerprint, val captchaToken: String, val expiresAt: Long)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun extract(embedUrl: String, embedParent: String, embedOrigin: String): List<ByseSource> {
        val uri = java.net.URI(embedUrl)
        val host = uri.host ?: throw Exception("ByseNew: sin host en $embedUrl")
        val origin = "https://$host"
        val code = uri.path.split("/").filter { it.isNotBlank() }.lastOrNull()?.takeIf { it.length > 3 }
            ?: throw Exception("ByseNew: sin code en $embedUrl")
        Log.d(TAG, "[ByseNew] host=$host code=$code")

        val now = System.currentTimeMillis()
        var sess = session?.takeIf { it.expiresAt > now }
        if (sess != null) {
            Log.d(TAG, "[ByseNew] sesion cacheada viewer=${sess.fp.viewerId} quedan=${(sess.expiresAt - now) / 1000}s")
        } else {
            sess = ensureSession(origin, code, embedParent, embedOrigin)
        }

        var pb = playback(origin, code, embedParent, embedOrigin, sess.fp, sess.captchaToken)
        if (pb.first == 428 || pb.second.contains("captcha_required")) {
            Log.d(TAG, "[ByseNew] captcha token rechazado (HTTP ${pb.first}), renovando sesion")
            session = null
            sess = ensureSession(origin, code, embedParent, embedOrigin)
            pb = playback(origin, code, embedParent, embedOrigin, sess.fp, sess.captchaToken)
        }
        if (pb.first != 200) throw Exception("ByseNew: playback HTTP ${pb.first}: ${pb.second.take(160)}")
        val encrypted = parseJson<NewPlaybackResponse>(pb.second).playback
            ?: throw Exception("ByseNew: sin playback (${pb.second.take(120)})")
        val decrypted = decrypt(encrypted)
        Log.d(TAG, "[ByseNew] decrypted len=${decrypted.length}")
        val data = parseJson<NewDecryptedPlayback>(decrypted)
        val subs = data.tracks.orEmpty().mapNotNull { track ->
            val file = track.file ?: track.url ?: return@mapNotNull null
            if (!file.startsWith("http")) return@mapNotNull null
            SubtitleFile(track.label ?: track.language ?: "Subtitle", file)
        }.distinctBy { it.lang + it.url }
        val out = ArrayList<ByseSource>()
        for (source in data.sources.orEmpty()) {
            val urls = listOfNotNull(source.url, source.file, source.backupUrl, source.spareUrl)
                .filter { it.startsWith("http") }
                .distinct()
            urls.forEachIndexed { idx, u ->
                val sec = masterSeconds(u)
                if (sec != null && sec < 180) {
                    Log.d(TAG, "[ByseNew] preview de ${sec}s omitido (CDN devuelve corte parcial): $source")
                    return@forEachIndexed
                }
                val lbl = if (idx == 0) source.label else listOfNotNull(source.label, "alt$idx").joinToString(" ")
                out.add(ByseSource(u, lbl, subs))
            }
        }
        return out
    }

    private fun masterSeconds(url: String): Int? {
        return try {
            fun fetch(u: String): String {
                val req = Request.Builder().url(u)
                    .header("User-Agent", CHROME_UA)
                    .header("Referer", "https://ahetxy.org/")
                    .header("Origin", "https://ahetxy.org")
                    .build()
                client.newCall(req).execute().use {
                    if (!it.isSuccessful) return ""
                    return it.body?.string().orEmpty()
                }
            }
            fun seconds(text: String): Float =
                Regex("#EXTINF:([0-9.]+)").findAll(text).mapNotNull { it.groupValues[1].toFloatOrNull() }.sum()
            val master = fetch(url)
            if (master.isBlank()) return null
            var total = seconds(master)
            if (total < 180f && master.contains("#EXT-X-STREAM-INF")) {
                val ref = master.lines().map { it.trim() }.firstOrNull {
                    it.isNotEmpty() && !it.startsWith("#")
                } ?: return total.toInt()
                val variant = java.net.URI(url).resolve(ref).toString()
                total = seconds(fetch(variant))
            }
            total.toInt()
        } catch (e: Exception) {
            null
        }
    }

    private fun ensureSession(origin: String, code: String, embedParent: String, embedOrigin: String): CachedSession {
        synchronized(sessionLock) {
            val now = System.currentTimeMillis()
            session?.takeIf { it.expiresAt > now }?.let { return it }
            val s = createSession(origin, code, embedParent, embedOrigin)
            session = s
            return s
        }
    }

    private fun createSession(origin: String, code: String, embedParent: String, embedOrigin: String): CachedSession {

        val ch = parseJson<NewChallenge>(
            postAuth("$origin/api/videos/access/challenge", "{}", "text/plain; charset=utf-8", origin)
        )
        val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }.generateKeyPair()
        val publicKey = keyPair.public as ECPublicKey
        fun padded32(v: ByteArray): ByteArray = when {
            v.size > 32 -> v.copyOfRange(v.size - 32, v.size)
            v.size < 32 -> ByteArray(32 - v.size) + v
            else -> v
        }
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(ch.nonce.toByteArray(StandardCharsets.UTF_8))
        }.sign()
        val attestBody = NewAttestRequest(
            purpose = "watch",
            viewerId = "",
            deviceId = "",
            challengeId = ch.challengeId,
            nonce = ch.nonce,
            signature = urlSafeBase64(signature),
            publicKey = NewJwk(
                kty = "EC",
                crv = "P-256",
                x = urlSafeBase64(padded32(publicKey.w.affineX.toByteArray())),
                y = urlSafeBase64(padded32(publicKey.w.affineY.toByteArray())),
            ),
            client = buildFingerprint(),
            storage = emptyMap(),
            attributes = emptyMap(),
        )
        val attest = parseJson<NewAttestResponse>(
            postAuth("$origin/api/videos/access/attest", attestBody.toJson(), "application/json; charset=utf-8", origin)
        )
        Log.d(TAG, "[ByseNew] attest ok confidence=${attest.confidence} viewer=${attest.viewerId}")
        val fp = NewFingerprint(attest.token, attest.viewerId, attest.deviceId, attest.confidence)
        val fpJson = fp.toJson()

        runCatching {
            val g = gateHeaders(origin, code, embedParent, embedOrigin, fp)
            val key = MessageDigest.getInstance("SHA-256")
                .digest("${fp.token}|${fp.viewerId}|${fp.deviceId}".toByteArray(Charsets.UTF_8))
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            val telemetry = """{"embed":true,"adBlock":false,"download":false,"width":800,"height":450,"device":"Windows/Windows 10","browser":"Chrome 159.0.0","gpuVendor":"Brave","gpuRenderer":"Brave","cpuCores":4,"cursorX":400,"cursorY":225}"""
            val ct = cipher.doFinal(telemetry.toByteArray(Charsets.UTF_8))
            val viewBody = """{"fingerprint":$fpJson,"encrypted":{"algorithm":"AES-GCM","iv":"${urlSafeBase64(iv)}","payload":"${urlSafeBase64(ct)}"}}"""
            val (vc, _) = postRawAllow("$origin/api/videos/$code/embed/view", g, viewBody)
            Log.d(TAG, "[ByseNew] view HTTP $vc")
        }

        val g = gateHeaders(origin, code, embedParent, embedOrigin, fp)
        val captcha = parseJson<NewCaptcha>(
            postRaw("$origin/api/videos/$code/embed/captcha", g, """{"fingerprint":$fpJson}""")
        )
        Log.d(TAG, "[ByseNew] captcha diff=${captcha.powDifficulty} pic=${captcha.pictureDifficulty}")
        val powStart = System.currentTimeMillis()
        val solution = solvePow(captcha.powNonce, captcha.powDifficulty)
        Log.d(TAG, "[ByseNew] pow solved counter=$solution in ${System.currentTimeMillis() - powStart}ms")
        val verifyRaw = postRaw(
            "$origin/api/videos/$code/embed/captcha/verify",
            g,
            """{"pow_token":"${captcha.powToken}","solution":"$solution","fingerprint":$fpJson}""",
        )
        val verify = parseJson<NewVerifyResponse>(verifyRaw)
        if (verify.status != "ok" || verify.token.isNullOrBlank()) {
            throw Exception("ByseNew: verify ${verify.status}: ${verifyRaw.take(140)}")
        }
        val ttlSec = ((verify.expiresIn ?: 1800) - 30).coerceAtLeast(60)
        Log.d(TAG, "[ByseNew] captcha ok; sesion valida ${ttlSec}s")
        return CachedSession(fp, verify.token, System.currentTimeMillis() + ttlSec * 1000L)
    }

    private fun playback(
        origin: String,
        code: String,
        embedParent: String,
        embedOrigin: String,
        fp: NewFingerprint,
        captchaToken: String,
    ): Pair<Int, String> {
        val g = gateHeaders(origin, code, embedParent, embedOrigin, fp, captchaToken)
        return postRawAllow(
            "$origin/api/videos/$code/embed/playback?pass=native",
            g,
            """{"fingerprint":${fp.toJson()}}""",
        )
    }

    private fun gateHeaders(
        origin: String,
        code: String,
        embedParent: String,
        embedOrigin: String,
        fp: NewFingerprint,
        captchaToken: String? = null,
    ): Map<String, String> {
        val oUri = runCatching { java.net.URI(embedOrigin) }.getOrNull()
        val originHost = oUri?.host ?: embedOrigin.removePrefix("https://").removePrefix("http://").trimEnd('/')
        val base = "https://$originHost"
        val baseMap = apiHeaders(originHeader = origin) + mapOf(
            "Cookie" to "byse_viewer_id=${fp.viewerId}; byse_device_id=${fp.deviceId}",
            "Referer" to "$origin/zo6/$code",
            "x-embed-origin" to originHost,
            "x-embed-referer" to "$base/",
            "x-embed-parent" to embedParent,
        )
        return if (captchaToken != null) baseMap + ("X-Captcha-Token" to captchaToken) else baseMap
    }

    // ============================ HTTP helpers ============================

    private fun postRaw(
        url: String,
        headers: Map<String, String>,
        body: String,
        contentType: String = "application/json; charset=utf-8",
    ): String {
        val (code, text) = postRawAllow(url, headers, body, contentType)
        if (code != 200) throw Exception("ByseNew POST $code for $url: ${text.take(160)}")
        return text
    }

    private fun postRawAllow(
        url: String,
        headers: Map<String, String>,
        body: String,
        contentType: String = "application/json; charset=utf-8",
    ): Pair<Int, String> {
        val builder = Request.Builder().url(url)
        for ((k, v) in headers) builder.header(k, v)
        builder.post(body.toRequestBody(contentType.toMediaType()))
        client.newCall(builder.build()).execute().use {
            return it.code to it.body?.string().orEmpty()
        }
    }

    private var authProfile = 0

    private fun postAuth(url: String, body: String, contentType: String, origin: String): String {
        val browser = apiHeaders(originHeader = origin) + ("Referer" to "$origin/")
        val candidates = listOf(
            mapOf("Content-Type" to contentType, "Referer" to "$origin/"),
            browser - "User-Agent",
            browser,
        )
        var lastCode = 0
        var lastText = ""
        val order = listOf(authProfile) + (candidates.indices).filter { it != authProfile }
        for (idx in order) {
            val (code, text) = postRawAllow(url, candidates[idx], body, contentType)
            if (code == 200) {
                authProfile = idx
                return text
            }
            lastCode = code
            lastText = text
            Log.d(TAG, "[ByseNew] auth perfil=$idx HTTP $code en ${url.substringAfter("/api/")} (reintentando con otro perfil)")
        }
        throw Exception("ByseNew POST $lastCode for $url: ${lastText.take(160)}")
    }

    private fun apiHeaders(extra: Map<String, String>? = null, originHeader: String = "https://ahetxy.org"): Map<String, String> = buildMap {
        put("Accept", "*/*")
        put("Accept-Language", "en-US,en;q=0.9")
        put("Cache-Control", "no-cache")
        put("Pragma", "no-cache")
        put("User-Agent", CHROME_UA)
        put("sec-ch-ua", "\"Brave\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"")
        put("sec-ch-ua-mobile", "?0")
        put("sec-ch-ua-platform", "\"Windows\"")
        put("Sec-Fetch-Site", "same-origin")
        put("Sec-Fetch-Mode", "cors")
        put("Sec-Fetch-Dest", "empty")
        put("Origin", originHeader)
        if (extra != null) putAll(extra)
    }

    // =============================== Crypto ===============================

    private fun decrypt(input: NewEncryptedPlayback): String {
        val parts = input.keyParts.filter { it.isNotEmpty() }
        val version = input.version?.trim()?.toIntOrNull()
        var selected = parts
        if (version != null) {
            val o = version
            val i = 31 - version
            if (o in 1..parts.size && i in 1..parts.size) {
                selected = listOf(parts[o - 1], parts[i - 1])
            }
        }
        val keyBytes = selected.fold(ByteArray(0)) { acc, part -> acc + urlSafeBase64Decode(part) }
        val payloadBytes = urlSafeBase64Decode(input.payload)
        if (payloadBytes.size < 16) throw Exception("ByseNew: payload too short")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, urlSafeBase64Decode(input.iv)),
        )
        return String(cipher.doFinal(payloadBytes), StandardCharsets.UTF_8)
    }

    private fun urlSafeBase64Decode(input: String): ByteArray {
        val base64 = input.replace('-', '+').replace('_', '/')
        val padding = when (base64.length % 4) {
            2 -> "=="
            3 -> "="
            else -> ""
        }
        return Base64.decode(base64 + padding, Base64.DEFAULT)
    }

    private fun urlSafeBase64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun buildFingerprint() = NewClientFingerprint(
        userAgent = CHROME_UA,
        pixelRatio = 1,
        screenWidth = 1920,
        screenHeight = 1080,
        colorDepth = 24,
        languages = listOf("en-US", "en"),
        timezone = "America/New_York",
        hardwareConcurrency = 16,
        touchPoints = 0,
        webglVendor = "Google Inc. (NVIDIA)",
        webglRenderer = "ANGLE (NVIDIA, NVIDIA GeForce RTX 3060 Direct3D11 vs_5_0 ps_5_0, D3D11)",
        canvasHash = STABLE_HASH,
        audioHash = STABLE_HASH,
        webglParamsHash = STABLE_HASH,
        fontsHash = STABLE_HASH,
        codecsHash = STABLE_HASH,
        mediaDevices = "aapp0vv0",
        pointerType = "fine,hover",
        extra = mapOf("vendor" to "Google Inc.", "appVersion" to CHROME_UA),
        environment = NewEnvironment(
            wd = "missing",
            gl = 0,
            pt = 0,
            pf = "Win32",
            ow = 1920,
            oh = 1080,
            av = true,
            sc = true,
            wk = NewWorkerEnv(ua = CHROME_UA, pf = "Win32"),
        ),
    )

    // ================================ PoW =================================

    private fun solvePow(nonce: String, difficulty: Int, timeoutMs: Long = 90_000L): String {
        if (difficulty <= 0) return "0"
        val diff = difficulty.coerceAtMost(32)
        val prefix = nonce.toByteArray(Charsets.ISO_8859_1)
        val i = prefix.size + 1
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val found = AtomicReference<String?>(null)
        val deadline = System.currentTimeMillis() + timeoutMs
        val workers = ArrayList<Thread>(threads)
        for (tid in 0 until threads) {
            val th = Thread {
                val ne = IntArray(512)
                val buf = ByteArray(i + 20)
                System.arraycopy(prefix, 0, buf, 0, prefix.size)
                buf[i - 1] = ':'.code.toByte()
                var c = tid.toLong()
                while (found.get() == null && System.currentTimeMillis() < deadline) {
                    for (k in 0 until 2048) {
                        val len = putCounter(buf, i, c)
                        val w0 = hashWord0(buf, i + len, ne)
                        if (Integer.numberOfLeadingZeros(w0) >= diff) {
                            found.compareAndSet(null, c.toString())
                            break
                        }
                        c += threads
                    }
                    if (Thread.currentThread().isInterrupted) break
                }
            }
            th.isDaemon = true
            th.start()
            workers.add(th)
        }
        for (th in workers) {
            try {
                th.join()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val sol = found.get()
        if (sol == null) {
            throw Exception("ByseNew: PoW timeout (${difficulty} bits, ${threads} hilos, ${timeoutMs}ms)")
        }
        return sol
    }

    private fun putCounter(buf: ByteArray, off: Int, c: Long): Int {
        if (c == 0L) {
            buf[off] = '0'.code.toByte()
            return 1
        }
        var v = c
        var len = 0
        while (v > 0L) {
            len++
            v /= 10L
        }
        var p = off + len
        v = c
        while (v > 0L) {
            buf[--p] = ('0'.code + (v % 10L).toInt()).toByte()
            v /= 10L
        }
        return len
    }

    private fun hashWord0(input: ByteArray, len: Int, ne: IntArray): Int {
        var r = 1779033703
        var n = -1150833019
        var o = 1013904242
        var i = -1521486534
        val e8 = len + 8
        for (c in 0 until e8) {
            if (c < len) {
                r += (input[c].toInt() and 0xFF)
                r = (r shl 7) or (r ushr 25)
            }
            r += n
            i = i xor r; i = (i shl 16) or (i ushr 16)
            o += i
            n = n xor o; n = (n shl 12) or (n ushr 20)
            r += n
            i = i xor r; i = (i shl 8) or (i ushr 24)
            o += i
            n = n xor o; n = (n shl 7) or (n ushr 25)
        }
        for (c in 0 until 512) {
            r += n
            i = i xor r; i = (i shl 16) or (i ushr 16)
            o += i
            n = n xor o; n = (n shl 12) or (n ushr 20)
            r += n
            i = i xor r; i = (i shl 8) or (i ushr 24)
            o += i
            n = n xor o; n = (n shl 7) or (n ushr 25)
            ne[c] = r xor o
        }
        for (c in 0 until 2) {
            for (u in 0 until 512) {
                val x = ne[u]
                var h = x + ne[x and 511]
                h = (h shl 13) or (h ushr 19)
                h = h xor (ne[(u + 1) and 511] * -1640531535)
                ne[u] = h
                r = r xor h
                r += n
                i = i xor r; i = (i shl 16) or (i ushr 16)
                o += i
                n = n xor o; n = (n shl 12) or (n ushr 20)
                r += n
                i = i xor r; i = (i shl 8) or (i ushr 24)
                o += i
                n = n xor o; n = (n shl 7) or (n ushr 25)
            }
        }
        r += n
        i = i xor r; i = (i shl 16) or (i ushr 16)
        o += i
        n = n xor o; n = (n shl 12) or (n ushr 20)
        r += n
        i = i xor r; i = (i shl 8) or (i ushr 24)
        o += i
        n = n xor o; n = (n shl 7) or (n ushr 25)
        var u = r
        for (l in 0 until 64) {
            val m = ne[l]
            u += m
            u = (u shl 5) or (u ushr 27)
            u = u xor (m * -2048144777)
        }
        return u xor o
    }

    // ================================ DTOs ================================

    class NewJwk(
        @JsonProperty("kty") val kty: String,
        @JsonProperty("crv") val crv: String,
        @JsonProperty("x") val x: String,
        @JsonProperty("y") val y: String,
    )

    class NewWorkerEnv(
        @JsonProperty("ua") val ua: String,
        @JsonProperty("pf") val pf: String,
    )

    class NewEnvironment(
        @JsonProperty("wd") val wd: String,
        @JsonProperty("gl") val gl: Int,
        @JsonProperty("pt") val pt: Int,
        @JsonProperty("pf") val pf: String,
        @JsonProperty("ow") val ow: Int,
        @JsonProperty("oh") val oh: Int,
        @JsonProperty("av") val av: Boolean,
        @JsonProperty("sc") val sc: Boolean,
        @JsonProperty("wk") val wk: NewWorkerEnv,
    )

    class NewClientFingerprint(
        @JsonProperty("user_agent") val userAgent: String,
        @JsonProperty("pixel_ratio") val pixelRatio: Int,
        @JsonProperty("screen_width") val screenWidth: Int,
        @JsonProperty("screen_height") val screenHeight: Int,
        @JsonProperty("color_depth") val colorDepth: Int,
        @JsonProperty("languages") val languages: List<String>,
        @JsonProperty("timezone") val timezone: String,
        @JsonProperty("hardware_concurrency") val hardwareConcurrency: Int,
        @JsonProperty("touch_points") val touchPoints: Int,
        @JsonProperty("webgl_vendor") val webglVendor: String,
        @JsonProperty("webgl_renderer") val webglRenderer: String,
        @JsonProperty("canvas_hash") val canvasHash: String,
        @JsonProperty("audio_hash") val audioHash: String,
        @JsonProperty("webgl_params_hash") val webglParamsHash: String,
        @JsonProperty("fonts_hash") val fontsHash: String,
        @JsonProperty("codecs_hash") val codecsHash: String,
        @JsonProperty("media_devices") val mediaDevices: String,
        @JsonProperty("pointer_type") val pointerType: String,
        @JsonProperty("extra") val extra: Map<String, String>,
        @JsonProperty("environment") val environment: NewEnvironment,
    )

    class NewChallenge(
        @JsonProperty("challenge_id") val challengeId: String,
        @JsonProperty("nonce") val nonce: String,
    )

    class NewAttestRequest(
        @JsonProperty("purpose") val purpose: String,
        @JsonProperty("viewer_id") val viewerId: String,
        @JsonProperty("device_id") val deviceId: String,
        @JsonProperty("challenge_id") val challengeId: String,
        @JsonProperty("nonce") val nonce: String,
        @JsonProperty("signature") val signature: String,
        @JsonProperty("public_key") val publicKey: NewJwk,
        @JsonProperty("client") val client: NewClientFingerprint,
        @JsonProperty("storage") val storage: Map<String, String>,
        @JsonProperty("attributes") val attributes: Map<String, String>,
    )

    class NewAttestResponse(
        @JsonProperty("token") val token: String,
        @JsonProperty("viewer_id") val viewerId: String,
        @JsonProperty("device_id") val deviceId: String,
        @JsonProperty("confidence") val confidence: Double,
    )

    class NewFingerprint(
        @JsonProperty("token") val token: String,
        @JsonProperty("viewer_id") val viewerId: String,
        @JsonProperty("device_id") val deviceId: String,
        @JsonProperty("confidence") val confidence: Double,
    )

    class NewCaptcha(
        @JsonProperty("pow_nonce") val powNonce: String,
        @JsonProperty("pow_difficulty") val powDifficulty: Int,
        @JsonProperty("pow_token") val powToken: String,
        @JsonProperty("picture_difficulty") val pictureDifficulty: Int? = null,
    )

    class NewVerifyResponse(
        @JsonProperty("status") val status: String,
        @JsonProperty("token") val token: String? = null,
        @JsonProperty("expires_in") val expiresIn: Int? = null,
    )

    class NewPlaybackResponse(val playback: NewEncryptedPlayback? = null)

    class NewEncryptedPlayback(
        @JsonProperty("iv") val iv: String,
        @JsonProperty("key_parts") val keyParts: List<String>,
        @JsonProperty("payload") val payload: String,
        @JsonProperty("version") val version: String? = null,
    )

    class NewDecryptedPlayback(
        @JsonProperty("sources") val sources: List<NewVideoSource>? = null,
        @JsonProperty("tracks") val tracks: List<NewSubtitle>? = null,
    )

    class NewVideoSource(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("file") val file: String? = null,
        @JsonProperty("backup_url") val backupUrl: String? = null,
        @JsonProperty("spare_url") val spareUrl: String? = null,
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("mime_type") val mimeType: String? = null,
    )

    class NewSubtitle(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("file") val file: String? = null,
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("language") val language: String? = null,
    )

    companion object {
        private const val TAG = "ElChavo8TV"
        private const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"
        private const val STABLE_HASH = "aS9kZjN4cTcyMDFhYmNkZWY0NTY3ODlhYmNkZWYwMTIzNDU2Nzg5MDEyMzQ1Njc4OQ"

        private val sessionLock = Any()

        @Volatile
        private var session: CachedSession? = null
    }
}
