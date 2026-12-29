package com.example

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

object AnimeOnsenImageProxy {
    private const val TAG = "AnimeOnsen"
    private const val FIXED_PORT = 17866
    private var server: ServerSocket? = null
    private var port: Int = 0

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun ensureStarted() = start()

    fun poster(id: String): String {
        start()
        return if (port > 0) "http://127.0.0.1:$port/i/$id"
               else "https://api.animeonsen.xyz/v4/image/210x300/$id"
    }

    private fun start() {
        if (server != null) return
        synchronized(this) {
            if (server != null) return
            try {
                val loopback = InetAddress.getByName("127.0.0.1")

                if (isFixedPortAlive(loopback)) {
                    port = FIXED_PORT
                    Log.d(TAG, "ImageProxy reutiliza puerto fijo $FIXED_PORT")
                    return
                }
                val s = ServerSocket(FIXED_PORT, 32, loopback)
                port = FIXED_PORT
                server = s
                Thread {
                    while (!s.isClosed) {
                        try {
                            val sock = s.accept()
                            Thread { handle(sock) }.apply { isDaemon = true }.start()
                        } catch (_: Exception) {
                            break
                        }
                    }
                }.apply { isDaemon = true }.start()
                Log.d(TAG, "ImageProxy escuchando en $port")
            } catch (e: Exception) {
                Log.w(TAG, "ImageProxy no pudo iniciar: ${e.message}")
            }
        }
    }

    private fun isFixedPortAlive(loopback: InetAddress): Boolean {
        var probe: java.net.Socket? = null
        return try {
            probe = java.net.Socket()
            probe.connect(java.net.InetSocketAddress(loopback, FIXED_PORT), 250)
            true
        } catch (_: Exception) {
            false
        } finally {
            try { probe?.close() } catch (_: Exception) {}
        }
    }

    private fun handle(sock: Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), "UTF-8"))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1).orEmpty()
            val id = path.substringAfterLast("/i/").substringBefore("?").substringBefore("/")
            if (id.isBlank()) {
                write(sock, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val url = "https://api.animeonsen.xyz/v4/image/210x300/$id"
            var bytes = ByteArray(0)
            var ct = "image/webp"
            for (ua in listOf("okhttp/4.12.0", "Aniyomi/App (mobile)", "Mozilla/5.0 (Linux; Android 13)")) {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", ua)
                    .header("Accept", "image/webp,image/*,*/*;q=0.8")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        bytes = resp.body?.bytes() ?: ByteArray(0)
                        ct = resp.header("Content-Type") ?: "image/webp"
                    }
                }
                if (bytes.isNotEmpty()) break
            }
            if (bytes.isEmpty()) {
                write(sock, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val head = (
                "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $ct\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: public, max-age=86400\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray()
            val out = ByteArrayOutputStream(head.size + bytes.size)
            out.write(head)
            out.write(bytes)
            write(sock, out.toByteArray())
        } catch (e: Exception) {
            try {
                write(sock, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            } catch (_: Exception) {
            }
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun write(sock: Socket, bytes: ByteArray) {
        val os = sock.getOutputStream()
        os.write(bytes)
        os.flush()
    }
}
