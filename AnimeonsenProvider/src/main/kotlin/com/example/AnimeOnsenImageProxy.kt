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
                var s: ServerSocket? = null
                for (p in FIXED_PORT until FIXED_PORT + 8) {
                    try {
                        s = ServerSocket(p, 32, loopback)
                        port = p
                        break
                    } catch (_: Exception) {
                    }
                }
                if (s == null) {
                    s = ServerSocket(0, 32, loopback)
                    port = s.localPort
                }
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
            val req = Request.Builder()
                .url("https://api.animeonsen.xyz/v4/image/210x300/$id")
                .header("User-Agent", "okhttp/4.12.0")
                .header("Accept", "image/webp,image/*,*/*;q=0.8")
                .build()
            client.newCall(req).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful || bytes.isEmpty()) {
                    write(sock, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    return
                }
                val ct = resp.header("Content-Type") ?: "image/webp"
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
            }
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
