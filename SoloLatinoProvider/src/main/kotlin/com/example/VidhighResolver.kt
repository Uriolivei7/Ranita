package com.example

import android.util.Log
import com.lagradost.cloudstream3.app
import org.json.JSONObject
import java.net.URL
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object VidhighResolver {
    private const val TAG = "VidhighResolver"
    private const val KEYBASE = "1d54a1d53c1d56e1d6811d53c1d6831d4da1d4d41d4e81d7d91d7da1d7db"
    private const val IVBASE = "1f5101f5dd1f5111f6aa1f6e126a1"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36"
    private val HEX = "0123456789abcdef".toCharArray()

    data class Result(val sources: List<String>, val referer: String, val origin: String)

    suspend fun resolve(inputUrl: String): Result? {
        val p = URL(inputUrl)
        val host = p.host.lowercase()
        val slug = p.path.trimEnd('/').substringAfterLast('/')
        if (slug.isBlank()) return null
        val origin = "https://$host"
        val headers = mapOf(
            "User-Agent" to UA,
            "Referer" to "$origin/",
            "Origin" to origin,
            "Accept" to "*/*",
        )
        val c = aesEncrypt(slug, host)
        val resp = app.get("$origin/api/stream/tracking?c=$c&transport=body", headers = headers, timeout = 25L)
        val xt = resp.headers["x-tracking"] ?: resp.headers["X-Tracking"]
        if (xt.isNullOrBlank()) {
            Log.w(TAG, "sin x-tracking http=${resp.code} host=$host slug=$slug")
            return null
        }
        val plain = aesDecrypt(xt, host)
        val obj = runCatching { JSONObject(plain) }.getOrNull() ?: return null
        val stream = obj.optJSONObject("stream") ?: obj
        val sources = listOf("hls", "hls_alt", "tiktok", "direct")
            .map { stream.optString(it, "") }
            .filter { it.startsWith("http") }
            .distinct()
        if (sources.isEmpty()) {
            Log.w(TAG, "stream sin fuentes keys=${stream.keys().asSequence().toList()}")
            return null
        }
        sources.forEach { Log.d(TAG, "src host=${runCatching { URL(it).host }.getOrDefault("?")}") }
        return Result(sources, "$origin/", origin)
    }

    private fun dayHex(): String = (System.currentTimeMillis() / 86_400_000L).toString(16)
    private fun buildKey(): String = (KEYBASE + dayHex()).take(32).padEnd(32, '0')
    private fun buildIv(host: String): String = (IVBASE + toHex(host.toByteArray(Charsets.UTF_8))).take(32).padEnd(32, '0')

    private fun aesEncrypt(text: String, host: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fromHex(buildKey()), "AES"), IvParameterSpec(fromHex(buildIv(host))))
        return toHex(cipher.doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    private fun aesDecrypt(hex: String, host: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(fromHex(buildKey()), "AES"), IvParameterSpec(fromHex(buildIv(host))))
        return String(cipher.doFinal(fromHex(hex)), Charsets.UTF_8)
    }

    private fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) { append(HEX[(b.toInt() shr 4) and 15]); append(HEX[b.toInt() and 15]) }
    }

    private fun fromHex(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        var i = 0
        while (i < out.size) {
            out[i] = ((Character.digit(s[i * 2], 16) shl 4) + Character.digit(s[i * 2 + 1], 16)).toByte()
            i++
        }
        return out
    }
}
