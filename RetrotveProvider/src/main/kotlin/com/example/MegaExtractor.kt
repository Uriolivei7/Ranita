package com.example

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object MegaExtractor {

    private const val TAG = "MegaExtractor"
    private const val MEGA_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36"
    private const val CHUNK_SIZE = 4L * 1024 * 1024
    private const val FIVE_ZERO_NINE_DELAY_MS = 15000L
    private const val WAIT_INTERVAL_MS = 100L
    private const val MAX_WAIT_MS = 30000L
    private const val MAX_CACHED_FILES = 3
    private const val MAX_CACHED_BYTES = 3L * 1024 * 1024 * 1024

    private val cacheDir: File by lazy {
        val root = File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        (File(root, "mega_stream_cache")).also { if (!it.exists()) it.mkdirs() }
    }
    private val cachedFiles = ConcurrentHashMap<String, File>()
    private val fileLocks = ConcurrentHashMap<String, Any>()
    private val activeDownloaders = ConcurrentHashMap<String, Thread>()

    private fun cacheFile(fileId: String): File = File(cacheDir, "mega_$fileId.mp4")

    data class MegaUrlInfo(val fileId: String, val key: String)

    fun parseMegaUrl(url: String): MegaUrlInfo? {
        val cleanUrl = url.trim()
        val newFormat = Regex("""mega\.nz/(?:embed|file)/([A-Za-z0-9_-]+)#([A-Za-z0-9_-]+)""")
        newFormat.find(cleanUrl)?.let { return MegaUrlInfo(it.groupValues[1], it.groupValues[2]) }
        val oldFormat = Regex("""mega\.nz/#!([A-Za-z0-9_-]+)!([A-Za-z0-9_-]+)""")
        oldFormat.find(cleanUrl)?.let { return MegaUrlInfo(it.groupValues[1], it.groupValues[2]) }
        Log.w(TAG, "Cannot parse MEGA URL: $url")
        return null
    }

    private fun base64UrlDecode(input: String): ByteArray {
        var padded = input.replace('-', '+').replace('_', '/')
        while (padded.length % 4 != 0) padded += "="
        return Base64.decode(padded, Base64.DEFAULT)
    }

    private fun deriveKeyAndIv(keyBytes: ByteArray): Pair<ByteArray, ByteArray> {
        require(keyBytes.size >= 32)
        val aesKey = ByteArray(16)
        for (i in 0 until 16) aesKey[i] = (keyBytes[i].toInt() xor keyBytes[i + 16].toInt()).toByte()
        val iv = ByteArray(16)
        System.arraycopy(keyBytes, 16, iv, 0, 8)
        return Pair(aesKey, iv)
    }

    private fun getFileLock(path: String): Any {
        fileLocks[path]?.let { return it }
        val lock = Any()
        val prev = fileLocks.putIfAbsent(path, lock)
        return prev ?: lock
    }

    private fun isMp4Signature(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val sig = String(bytes, 4, minOf(4, bytes.size - 4), Charsets.US_ASCII)
        val validSignatures = listOf("ftyp", "moov", "mdat", "free", "wide", "skip", "junk", "uuid", "pdat", "stbl", "mvhd", "trak", "mdia")
        return validSignatures.any { sig.startsWith(it) }
    }

    private fun validateMp4File(file: File, expectedSize: Long): Boolean {
        return try {
            if (!file.exists() || file.length() <= 0) return false
            if (expectedSize > 0 && file.length() != expectedSize) {
                Log.w(TAG, "validate: tamaño ${file.length()} != $expectedSize")
                return false
            }
            val raf = RandomAccessFile(file, "r")
            val head = ByteArray(16)
            try {
                raf.readFully(head)
            } finally {
                raf.close()
            }
            val ok = isMp4Signature(head)
            if (!ok) Log.w(TAG, "validate: cabecera no MP4 valida en ${file.name}")
            ok
        } catch (e: Exception) {
            Log.w(TAG, "validate error: ${e.message}")
            false
        }
    }

    data class MegaFileInfo(val downloadUrl: String, val fileSize: Long, val fileName: String, val faHash: String?, val ufaUrl: String? = null)

    suspend fun getFileInfo(fileId: String, keyBytes: ByteArray): MegaFileInfo? {
        return withContext(Dispatchers.IO) {
            try {
                val apiUrl = "https://g.api.mega.co.nz/cs?"
                Log.d(TAG, "MEGA Step 1: get metadata for $fileId")
                var step1: org.json.JSONObject? = null
                for (attempt in 1..3) {
                    step1 = megaApiPost(apiUrl, """[{"a":"g","ad":1,"p":"$fileId"}]""", 0)
                    if (step1 != null && step1.optLong("s", 0L) > 0) break
                    Log.w(TAG, "MEGA metadata fallo (intento $attempt/3), reintentando en ${attempt * 1500}ms")
                    Thread.sleep(attempt * 1500L)
                }
                if (step1 == null || step1.optLong("s", 0L) <= 0) {
                    Log.e(TAG, "MEGA metadata fallo permanente para $fileId (sin enlace)")
                    return@withContext null
                }
                val fileSize = step1.optLong("s", 0L)
                val encryptedAttrs = step1.optString("at", "")
                val fa = step1.optString("fa", "")
                Log.d(TAG, "MEGA metadata: size=$fileSize, fa=$fa")

                var ufaUrl: String? = null
                val faHash = extractFaHash(fa)
                faHash?.let { hash ->
                    Log.d(TAG, "MEGA Step 2: ufa fah=$hash")
                    ufaUrl = performUfaUnlock(hash, 1)
                    if (ufaUrl != null) Log.d(TAG, "MEGA UFA URL: ${ufaUrl!!.take(60)}...")
                }

                val fileName = if (encryptedAttrs.isNotEmpty()) decryptFileName(encryptedAttrs, keyBytes) ?: "mega_file" else "mega_file"
                MegaFileInfo("", fileSize, fileName, faHash, ufaUrl)
            } catch (e: Exception) { Log.e(TAG, "MEGA API error: ${e.message}"); null }
        }
    }

    private fun extractFaHash(fa: String): String? {
        if (fa.isEmpty()) return null
        for (entry in fa.split("/")) {
            val p = entry.split("*")
            if (p.size == 2 && p[0].startsWith("111:")) return p[1]
        }
        val last = fa.split("/").lastOrNull()?.split("*")
        return if (last?.size == 2) last[1] else null
    }

    private fun megaApiPost(apiUrl: String, body: String, sessionId: Int = 0): org.json.JSONObject? {
        try {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 10000; readTimeout = 20000
                setRequestProperty("Content-Type", "text/plain;charset=UTF-8")
                setRequestProperty("User-Agent", MEGA_UA)
                setRequestProperty("Origin", "https://mega.nz")
                setRequestProperty("Referer", "https://mega.nz/")
                setRequestProperty("MEGA-Chrome-Antileak", "/cs?id=$sessionId&v=3&lang=es&wcv=7.1.2&domain=meganz")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Sec-Fetch-Dest", "empty")
                setRequestProperty("Sec-Fetch-Mode", "cors")
                setRequestProperty("Sec-Fetch-Site", "cross-site")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = if (code in 200..299) conn.inputStream.bufferedReader().readText() else conn.errorStream?.bufferedReader()?.readText() ?: ""
            conn.disconnect()
            Log.d(TAG, "MEGA API[$sessionId] ($code): ${text.take(200)}")
            if (code !in 200..299) return null
            val trimmed = text.trim()
            if (!trimmed.startsWith("[")) return null
            val arr = org.json.JSONArray(trimmed)
            if (arr.length() == 0) return null
            val first = arr.get(0)
            return if (first is org.json.JSONObject) first else null
        } catch (e: Exception) { Log.e(TAG, "MEGA API fail: ${e.message}"); return null }
    }

    private fun decryptFileName(encryptedAttrs: String, keyBytes: ByteArray): String? {
        return try {
            val (aesKey, _) = deriveKeyAndIv(keyBytes)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(ByteArray(16)))
            val plain = cipher.doFinal(base64UrlDecode(encryptedAttrs))
            if (plain.size >= 4 && plain[0] == 'M'.code.toByte() && plain[1] == 'E'.code.toByte()
                && plain[2] == 'G'.code.toByte() && plain[3] == 'A'.code.toByte()
            ) org.json.JSONObject(String(plain, 4, plain.size - 4, Charsets.UTF_8)).optString("n", null) else null
        } catch (e: Exception) { null }
    }

    // ===== Disk-Based Streaming =====

    class DiskStream(val fileSize: Long, val tempFile: File, val rawKeyBytes: ByteArray? = null, val ufaUrl: String? = null, val fromCache: Boolean = false) {
        val writtenBytes = AtomicLong(0L)
        val downloadComplete = AtomicBoolean(false)
        val availableChunks = Collections.synchronizedSet(mutableSetOf<Int>())
        val fileLock: Any = MegaExtractor.getFileLock(tempFile.absolutePath)
        @Volatile var cdnUrl: String? = null
        @Volatile var failed = false
        @Volatile var errorMsg: String? = null
        @Volatile var resolvedAesKey: ByteArray? = null
        @Volatile var resolvedBaseIv: ByteArray? = null
        @Volatile var firstEncryptedBytes: ByteArray? = null
        @Volatile var useUfaUrl: Boolean = false
        @Volatile var cdnUrls: List<String> = emptyList()
        @Volatile var cdnUrlIndex: Int = 0
        @Volatile var shardOffsets: LinkedHashMap<String, Long> = linkedMapOf()
        @Volatile var serveAesKey: ByteArray? = null
        @Volatile var serveBaseIv: ByteArray? = null
        val ondemandFetching = Collections.synchronizedSet(mutableSetOf<Int>())

        fun totalChunks() = ((fileSize + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()
        fun chunkStart(ci: Int) = ci.toLong() * CHUNK_SIZE
        fun chunkEnd(ci: Int) = ((ci + 1).toLong() * CHUNK_SIZE - 1).coerceAtMost(fileSize - 1)
        fun chunkIndexForByte(bytePos: Long) = (bytePos / CHUNK_SIZE).toInt()

        fun waitForChunk(ci: Int, timeoutMs: Long = MAX_WAIT_MS): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!availableChunks.contains(ci) && !downloadComplete.get() && !failed) {
                if (System.currentTimeMillis() >= deadline) return false
                Thread.sleep(WAIT_INTERVAL_MS)
            }
            return availableChunks.contains(ci) || downloadComplete.get()
        }

        fun fetchChunkOnDemand(ci: Int): Boolean {
            if (!ondemandFetching.add(ci)) {

                return waitForChunk(ci, 20000L)
            }
            try {
                return fetchChunkOnDemandUnlocked(ci)
            } finally {
                ondemandFetching.remove(ci)
            }
        }

        private fun fetchChunkOnDemandUnlocked(ci: Int): Boolean {
            val aesKey = resolvedAesKey ?: serveAesKey ?: return false
            val baseIv = resolvedBaseIv ?: serveBaseIv ?: return false
            return try {
                val start = chunkStart(ci)
                val end = chunkEnd(ci)

                data class SubChunk(val filePos: Long, val fileSize: Long, val cdnUrl: String, val relStart: Long, val relEnd: Long)
                val subChunks = mutableListOf<SubChunk>()
                if (shardOffsets.size <= 1 && cdnUrls.size > 1) {
                    Log.d(TAG, "On-demand chunk $ci: esperando mapa de shards (${shardOffsets.size} listos)...")
                    val mapDeadline = System.currentTimeMillis() + 20000L
                    while (shardOffsets.size <= 1 && System.currentTimeMillis() < mapDeadline && !failed) {
                        Thread.sleep(300L)
                    }
                    Log.d(TAG, "On-demand chunk $ci: mapa de shards = ${shardOffsets.size}")
                }
                val shards = shardOffsets
                if (shards.size > 1) {
                    val sortedShards = shards.entries.sortedBy { it.value }
                    var pos = start
                    for (i in sortedShards.indices) {
                        if (pos > end) break
                        val shardStart = sortedShards[i].value
                        val shardEnd = if (i + 1 < sortedShards.size) sortedShards[i + 1].value - 1 else Long.MAX_VALUE
                        val overlapStart = pos.coerceAtLeast(shardStart)
                        val overlapEnd = end.coerceAtMost(shardEnd)
                        if (overlapStart <= overlapEnd) {
                            subChunks.add(SubChunk(overlapStart, overlapEnd - overlapStart + 1, sortedShards[i].key, overlapStart - shardStart, overlapEnd - shardStart))
                            pos = overlapEnd + 1
                        }
                    }
                }
                if (subChunks.isEmpty()) {
                    val cdn = cdnUrl ?: cdnUrls.firstOrNull() ?: return false
                    subChunks.add(SubChunk(start, end - start + 1, cdn, start, end))
                }
                if (subChunks.isEmpty()) return false

                Log.d(TAG, "On-demand CDN fetch chunk $ci ($start-$end) via ${subChunks.size} sub-chunk(s)...")
                var totalWritten = 0L
                RandomAccessFile(tempFile, "rw").use { raf ->
                    for ((si, sc) in subChunks.withIndex()) {
                        val subChunkUrl = "${sc.cdnUrl}/${sc.relStart}-${sc.relEnd}"
                        val conn = (URL(subChunkUrl).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 15000; readTimeout = 60000
                            setRequestProperty("User-Agent", MEGA_UA)
                            setRequestProperty("Origin", "https://mega.nz")
                            setRequestProperty("Referer", "https://mega.nz/")
                            instanceFollowRedirects = true
                        }
                        val code = conn.responseCode
                        if (code !in listOf(200, 206)) {
                            conn.disconnect()
                            Log.w(TAG, "On-demand CDN sub[$si] chunk $ci: HTTP $code (not 200/206)")
                            return false
                        }
                        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                        val ivForSub = baseIv.copyOf()
                        setIvBlockCounter(ivForSub, sc.filePos)
                        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(ivForSub))

                        var subWritten = 0L
                        var writePos = sc.filePos
                        conn.inputStream.use { enc ->
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                val n = enc.read(buf)
                                if (n == -1) break
                                val dec = cipher.update(buf, 0, n) ?: continue
                                synchronized(fileLock) {
                                    raf.seek(writePos)
                                    raf.write(dec)
                                }
                                writePos += dec.size
                                subWritten += dec.size
                            }
                        }
                        conn.disconnect()
                        if (subWritten < sc.fileSize) {
                            Log.w(TAG, "On-demand CDN sub[$si] chunk $ci incomplete: got $subWritten/${sc.fileSize}")
                            return false
                        }
                        totalWritten += subWritten
                    }
                }
                if (totalWritten <= 0) {
                    Log.w(TAG, "On-demand CDN chunk $ci: 0 bytes")
                    return false
                }
                writtenBytes.addAndGet(totalWritten)
                availableChunks.add(ci)
                Log.d(TAG, "On-demand CDN chunk $ci OK: $totalWritten bytes")
                true
            } catch (e: Exception) {
                Log.w(TAG, "On-demand CDN chunk $ci error: ${e.message}")
                false
            }
        }

        fun cleanup() {
            try { if (tempFile.exists()) tempFile.delete() } catch (_: Exception) {}
        }
    }

    private fun backgroundDownloader(stream: DiskStream, aesKey: ByteArray, baseIv: ByteArray, fileId: String, faHash: String?) {
        Thread {
            try {
                val startTime = System.currentTimeMillis()

                if (faHash != null) performUfaUnlock(faHash, 0)

                if (stream.ufaUrl != null) {
                    Log.d(TAG, "UFA URL available as fallback: ${stream.ufaUrl!!.take(60)}...")
                }

                val raf = RandomAccessFile(stream.tempFile, "rw")
                try {
                    val totalChunks = stream.totalChunks()
                    Log.d(TAG, "Background download: $totalChunks chunks (${stream.fileSize / 1024 / 1024}MB) to disk")

                    val lastChunk = totalChunks - 1

                    Log.d(TAG, "Phase 1: fetching CDN URLs + downloading chunk 0 immediately")
                    downloadChunkWithFreshUrl(stream, raf, 0, aesKey, baseIv, fileId, faHash)

                    if (stream.failed) {
                        Log.e(TAG, "Phase 1 failed, aborting download")
                        return@Thread
                    }
                    Log.d(TAG, "Phase 1 OK: ${stream.writtenBytes.get()}/${stream.fileSize} bytes")

                    var probeResult: LinkedHashMap<String, Long>? = null
                    val probeThread = if (stream.cdnUrls.size > 1 && stream.shardOffsets.isEmpty()) {
                        Log.d(TAG, "Phase 2: starting parallel probe for ${stream.cdnUrls.size} CDN URLs...")
                        Thread {
                            try {
                                probeResult = probeShardOffsets(stream.cdnUrls, aesKey, baseIv, stream.fileSize)
                                if (probeResult != null && probeResult!!.isNotEmpty()) {
                                    stream.shardOffsets = probeResult!!
                                    Log.d(TAG, "Phase 2 probe complete: ${probeResult!!.size} shards (mapa publicado)")
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Phase 2 probe failed: ${e.message}")
                            }
                        }.also { it.start() }
                    } else null

                    val earlyChunkLimit = minOf(15, lastChunk)
                    Log.d(TAG, "Phase 1b: downloading chunks 1..$earlyChunkLimit from CDN#1 (within 66MB shard)")
                    for (ci in 1..earlyChunkLimit) {
                        if (stream.failed) break
                        if (stream.availableChunks.contains(ci)) continue
                        downloadChunkWithFreshUrl(stream, raf, ci, aesKey, baseIv, fileId, faHash)
                    }
                    Log.d(TAG, "Phase 1b OK: ${stream.writtenBytes.get()}/${stream.fileSize} bytes, chunks available=${stream.availableChunks.size}/${stream.totalChunks()}")

                    if (probeThread != null) {
                        Log.d(TAG, "Phase 2: waiting for probe thread to finish...")

                        probeThread.join(90_000)
                        if (probeResult != null && probeResult!!.isNotEmpty()) {
                            stream.shardOffsets = probeResult!!
                            Log.d(TAG, "Phase 2 OK: shard offsets=${stream.shardOffsets}")
                        } else {
                            Log.w(TAG, "Phase 2: probe incomplete/failed, retrying inline synchronously...")
                            stream.shardOffsets = probeShardOffsets(stream.cdnUrls, aesKey, baseIv, stream.fileSize)
                            if (stream.shardOffsets.isNotEmpty()) {
                                Log.d(TAG, "Phase 2 inline probe OK: ${stream.shardOffsets}")
                            } else {
                                Log.w(TAG, "Phase 2: shards still not mapped after inline probe")
                            }
                        }
                    }

                    if (lastChunk > 0) {
                        Log.d(TAG, "Phase 3: downloading last chunk $lastChunk (moov atom)")
                        downloadChunkWithFreshUrl(stream, raf, lastChunk, aesKey, baseIv, fileId, faHash)
                    }

                    if (!stream.failed) {
                        Log.d(TAG, "Phase 3 OK: ${stream.writtenBytes.get()}/${stream.fileSize} bytes")
                    }

                    val phase4Start = earlyChunkLimit + 1
                    val phase4End = lastChunk
                    if (phase4Start < phase4End) {
                        if (stream.cdnUrls.size > 1 && stream.shardOffsets.isNotEmpty()) {
                            Log.d(TAG, "Phase 4: parallel download chunks $phase4Start..${phase4End - 1} across ${stream.cdnUrls.size} CDN shards")
                            val sortedShards = stream.shardOffsets.entries.sortedBy { it.value }
                            val shardRanges = sortedShards.mapIndexed { i, e ->
                                val nextOffset = if (i + 1 < sortedShards.size) sortedShards[i + 1].value else stream.fileSize
                                Triple(e.key, e.value, nextOffset)
                            }
                            val latch = java.util.concurrent.CountDownLatch(shardRanges.size)
                            for ((shardUrl, shardStart, shardEndExclusive) in shardRanges) {
                                Thread {
                                    try {
                                        val shardHost = shardUrl.removePrefix("https://").takeWhile { it != '/' }
                                        Log.d(TAG, "  Shard thread: $shardHost range=${shardStart / 1024 / 1024}MB-${shardEndExclusive / 1024 / 1024}MB")
                                        var shardChunkCount = 0
                                        for (ci in phase4Start until phase4End) {
                                            if (stream.failed) break
                                            if (stream.availableChunks.contains(ci)) continue
                                            val chunkStartByte = stream.chunkStart(ci)
                                            if (chunkStartByte < shardStart) continue
                                            if (chunkStartByte >= shardEndExclusive) break
                                            downloadChunkFromShard(stream, raf, ci, shardUrl, shardStart, aesKey, baseIv, fileId, faHash)
                                            shardChunkCount++
                                        }
                                        Log.d(TAG, "  Shard thread $shardHost done: $shardChunkCount chunks")
                                    } catch (e: Exception) {
                                        Log.e(TAG, "  Shard thread error: ${e.message}")
                                    } finally {
                                        latch.countDown()
                                    }
                                }.also { it.start() }
                            }
                            Log.d(TAG, "Phase 4: waiting for ${shardRanges.size} shard threads...")
                            latch.await()
                            Log.d(TAG, "Phase 4 parallel done")
                        } else {
                            Log.d(TAG, "Phase 4: sequential download chunks $phase4Start..${phase4End - 1}")
                            for (ci in phase4Start until phase4End) {
                                if (stream.failed) break
                                if (stream.availableChunks.contains(ci)) continue
                                downloadChunkWithFreshUrl(stream, raf, ci, aesKey, baseIv, fileId, faHash)
                            }
                        }
                    }

                    if (!stream.failed) {
                        stream.downloadComplete.set(true)
                        Log.d(TAG, "Download complete: ${stream.writtenBytes.get()}/${stream.fileSize}")
                    } else {
                        Log.e(TAG, "Download failed: ${stream.errorMsg} (${stream.writtenBytes.get()}/${stream.fileSize} bytes)")
                    }
                } finally {
                    raf.close()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Background download error: ${e.message}")
                stream.failed = true
                stream.errorMsg = e.message
            } finally {
                activeDownloaders.remove(fileId)
            }
        }.also { thread ->
            activeDownloaders[fileId] = thread
            thread.start()
        }
    }

    private fun downloadChunkWithFreshUrl(stream: DiskStream, raf: RandomAccessFile, ci: Int, aesKey: ByteArray, baseIv: ByteArray, fileId: String, faHash: String?) {
        var retries = 0
        val maxRetries = 30
        while (retries < maxRetries && !stream.failed) {
            try {

                if (stream.cdnUrls.isEmpty()) {
                    Log.d(TAG, "Fetching CDN URLs for $fileId")
                    val urls = getDownloadUrls(fileId)
                    if (urls.isEmpty()) {
                        if (stream.cdnUrl == null) {

                            if (stream.ufaUrl != null) {
                                Log.d(TAG, "No CDN URLs, using UFA URL as fallback")
                                stream.cdnUrls = listOf(stream.ufaUrl!!)
                                stream.cdnUrlIndex = 0
                                stream.cdnUrl = stream.ufaUrl
                            } else {
                                stream.failed = true
                                stream.errorMsg = "No CDN URLs available"
                                return
                            }
                        }
                    } else {
                        stream.cdnUrls = urls
                        stream.cdnUrlIndex = if (urls.size > 1) 1 else 0
                        stream.cdnUrl = urls[stream.cdnUrlIndex]
                        Log.d(TAG, "Got ${urls.size} CDN URL(s), starting at CDN #${stream.cdnUrlIndex}: ${stream.cdnUrl!!.removePrefix("https://").take(40)}")
                    }
                }

                if (retries > 0) {
                    var freshFetched = false
                    if (retries % 5 == 0) {
                        Log.d(TAG, "Getting fresh CDN URLs (attempt $retries)")
                        val freshUrls = getDownloadUrls(fileId)
                    if (freshUrls.isNotEmpty()) {
                        stream.cdnUrls = freshUrls
                        stream.cdnUrlIndex = 0
                        stream.cdnUrl = freshUrls[0]
                        freshFetched = true
                        Log.d(TAG, "Fresh URLs (${freshUrls.size}):")
                        freshUrls.forEachIndexed { i, u ->
                            val h = u.removePrefix("https://").takeWhile { it != '/' }
                            Log.d(TAG, "  Fresh #$i: $h")
                        }

                            if (freshUrls.size > 1) {
                                stream.shardOffsets = probeShardOffsets(freshUrls, aesKey, baseIv, stream.fileSize)
                            }
                        }
                    }
                    if (!freshFetched && stream.cdnUrls.isNotEmpty()) {
                        stream.cdnUrlIndex = (stream.cdnUrlIndex + 1) % stream.cdnUrls.size
                        stream.cdnUrl = stream.cdnUrls[stream.cdnUrlIndex]
                        Log.d(TAG, "Trying CDN URL #${stream.cdnUrlIndex}: ${stream.cdnUrl!!.removePrefix("https://").take(40)}")
                    }
                }

                if (stream.availableChunks.contains(ci)) {
                    Log.d(TAG, "Chunk $ci already available (resume), skipping download")
                    return
                }

                val start = stream.chunkStart(ci)
                val end = stream.chunkEnd(ci)
                val shardOffsets = stream.shardOffsets

                data class SubChunk(val filePos: Long, val fileSize: Long, val cdnUrl: String, val relStart: Long, val relEnd: Long)
                val subChunks = mutableListOf<SubChunk>()

                if (shardOffsets.size > 1) {

                    val sortedShards = shardOffsets.entries.sortedBy { it.value }
                    var pos = start
                    for (i in sortedShards.indices) {
                        if (pos > end) break
                        val shardStart = sortedShards[i].value
                        val shardEnd = if (i + 1 < sortedShards.size) sortedShards[i + 1].value - 1 else Long.MAX_VALUE

                        val overlapStart = pos.coerceAtLeast(shardStart)
                        val overlapEnd = end.coerceAtMost(shardEnd)
                        if (overlapStart <= overlapEnd) {
                            subChunks.add(SubChunk(overlapStart, overlapEnd - overlapStart + 1, sortedShards[i].key, overlapStart - shardStart, overlapEnd - shardStart))
                            pos = overlapEnd + 1
                        }
                    }
                }

                if (subChunks.isEmpty()) {
                    subChunks.add(SubChunk(start, end - start + 1, stream.cdnUrl!!, start, end))
                }

                if (subChunks.size > 1) {
                    Log.d(TAG, "Chunk $ci: CROSS-SHARD split into ${subChunks.size} sub-chunks")
                    for (sc in subChunks) {
                        val h = sc.cdnUrl.removePrefix("https://").takeWhile { it != '/' }
                        Log.d(TAG, "  file=${sc.filePos}-${sc.filePos + sc.fileSize - 1} via ${h.take(30)}... rel=${sc.relStart}-${sc.relEnd}")
                    }
                }

                var totalWritten = 0L
                var firstBytes: ByteArray? = null
                var failedSubChunk = false
                val useAesKey = stream.resolvedAesKey ?: aesKey
                val useBaseIv = stream.resolvedBaseIv ?: baseIv

                for ((si, sc) in subChunks.withIndex()) {
                    val subChunkUrl = "${sc.cdnUrl}/${sc.relStart}-${sc.relEnd}"
                    val hostname = sc.cdnUrl.removePrefix("https://").takeWhile { it != '/' }
                    if (subChunks.size > 1) {
                        Log.d(TAG, "Sub[$si]: downloading from $hostname (${sc.relStart}-${sc.relEnd}, ${sc.fileSize}B)")
                    } else {
                        Log.d(TAG, "Chunk $ci: downloading from $hostname (${sc.relStart}-${sc.relEnd}, ${sc.fileSize}B) (attempt $retries)")
                    }

                    val conn = (URL(subChunkUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000; readTimeout = 60000
                        setRequestProperty("User-Agent", MEGA_UA)
                        setRequestProperty("Origin", "https://mega.nz")
                        setRequestProperty("Referer", "https://mega.nz/")
                        instanceFollowRedirects = true
                    }
val code = conn.responseCode
                if (code == 509) {
                    conn.disconnect()
                    Log.w(TAG, "509 from CDN for chunk $ci (attempt $retries) - trying UFA URL (different rate-limit bucket)...")
                    if (subChunks.size == 1 && tryDownloadFromUfa(stream, raf, ci, start, end, aesKey, baseIv)) {
                        return
                    }
                    retries++

                    val delay = when {
                        retries <= 2 -> FIVE_ZERO_NINE_DELAY_MS
                        retries <= 5 -> FIVE_ZERO_NINE_DELAY_MS + (retries - 2) * 5000L
                        retries <= 8 -> 30000L + (retries - 5) * 10000L
                        else -> (120000L).coerceAtMost(FIVE_ZERO_NINE_DELAY_MS * retries)
                    }
                    Log.w(TAG, "509 chunk $ci ($retries/$maxRetries), waiting ${delay / 1000}s (IP bandwidth throttle)...")
                    Thread.sleep(delay)
                    failedSubChunk = true
                    break
                }
                    if (code == 416) {
                        conn.disconnect()
                        if (subChunks.size == 1) {
                            stream.availableChunks.add(ci)
                            return
                        }
                        continue
                    }
                    if (code !in listOf(200, 206)) {
                        conn.disconnect()

                        if (code == 302 || code == 301) {
                            Log.w(TAG, "Chunk $ci: HTTP $code from CDN (wrong shard), trying next immediately")
                            failedSubChunk = true
                            break
                        }
                        retries++
                        Thread.sleep(3000L * retries.coerceAtMost(5))
                        failedSubChunk = true
                        break
                    }

                    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                    val ivForSub = useBaseIv.copyOf()
                    setIvBlockCounter(ivForSub, sc.filePos)
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(useAesKey, "AES"), IvParameterSpec(ivForSub))

                    var subWritten = 0L
                    var writePos = sc.filePos
                    conn.inputStream.use { enc ->
                        val buf = ByteArray(256 * 1024)
                        var firstEncBuf: java.io.ByteArrayOutputStream? = null
                        if (ci == 0 && si == 0) firstEncBuf = java.io.ByteArrayOutputStream()
                        while (true) {
                            val n = enc.read(buf)
                            if (n == -1) break
                            firstEncBuf?.let { eb ->
                                if (eb.size() < 64 * 1024) eb.write(buf, 0, minOf(n, (64 * 1024 - eb.size())))
                            }
                            val dec = cipher.update(buf, 0, n) ?: continue
                            synchronized(stream.fileLock) {
                                raf.seek(writePos)
                                raf.write(dec)
                            }
                            writePos += dec.size
                            if (firstBytes == null && dec.isNotEmpty()) {
                                firstBytes = dec.copyOf(minOf(32, dec.size))
                            }
                            subWritten += dec.size
                        }
                        if (ci == 0 && si == 0) {
                            stream.firstEncryptedBytes = firstEncBuf?.toByteArray()
                        }
                        totalWritten += subWritten


                        if (subChunks.size > 1 && subWritten < sc.fileSize) {
                            Log.w(TAG, "Sub[$si] incomplete: got $subWritten/${sc.fileSize} bytes")
                            retries++
                            Thread.sleep(1000L)
                            failedSubChunk = true
                        }
                    }
                    conn.disconnect()
                    if (failedSubChunk) break
                }
                if (failedSubChunk) continue

                stream.writtenBytes.addAndGet(totalWritten)
                if (ci == 0 && firstBytes != null) {
                    val hex = firstBytes.joinToString("") { "%02x".format(it) }
                    val ascii = firstBytes.map { b -> if (b in 32..126) b.toInt().toChar() else '.' }.joinToString("")
                    Log.d(TAG, "Chunk 0 first 32 bytes: $hex | $ascii")
                }

                if (ci > 0) {
                    val expectedSize = end - start + 1
                    if (totalWritten == 0L) {
                        Log.w(TAG, "Chunk $ci got 0 bytes (range=$start-$end, expected=$expectedSize)")

                        if (stream.cdnUrls.size > 1) {
                            retries++
                            break
                        }
                        retries++
                        Thread.sleep(1000L)
                        continue
                    } else if (totalWritten < expectedSize) {
                        Log.w(TAG, "Chunk $ci incomplete: got $totalWritten/$expectedSize bytes, retrying")
                        stream.writtenBytes.addAndGet(-totalWritten)

                        if (totalWritten < 1024 && stream.cdnUrls.size > 1) {
                            retries++
                            break
                        }
                        retries++
                        Thread.sleep(1000L)
                        continue
                    }
                }

                if (ci == 0 && firstBytes != null && !isMp4Signature(firstBytes)) {
                    stream.writtenBytes.addAndGet(-totalWritten)
                    if (stream.cdnUrls.size > 1 && stream.cdnUrlIndex < stream.cdnUrls.size - 1) {
                        Log.w(TAG, "Chunk 0 garbage from CDN #${stream.cdnUrlIndex}, trying next CDN URL immediately")
                        retries++
                        continue
                    }
                    Log.w(TAG, "All CDN URLs failed standard derivation, trying fallback key derivations...")
                    stream.writtenBytes.addAndGet(totalWritten)
                    val rawKey = stream.rawKeyBytes
                    if (rawKey == null || rawKey.size < 32) {
                        Log.e(TAG, "No raw key bytes available for fallback")
                        stream.availableChunks.add(ci)
                        return
                    }

                    stream.firstEncryptedBytes?.let { enc ->
                        val encHex = enc.take(64).joinToString("") { "%02x".format(it) }
                        Log.d(TAG, "First 64 encrypted bytes: $encHex")
                    }

                    data class FallbackDeriv(val name: String, val aesKey: ByteArray, val baseIv: ByteArray, val additiveCounter: Boolean)

                    val fallbacks = listOf(

                        FallbackDeriv("sdk-fulliv", rawKey.copyOf(16), rawKey.copyOfRange(16, 32), true),

                        FallbackDeriv("xor-fulliv", ByteArray(16).also { for (i in 0 until 16) it[i] = (rawKey[i].toInt() xor rawKey[i + 16].toInt()).toByte() }, rawKey.copyOfRange(16, 32), true),

                        FallbackDeriv("sdk-nonceonly", rawKey.copyOf(16), ByteArray(16).also { System.arraycopy(rawKey, 16, it, 0, 8) }, false),

                        FallbackDeriv("xor-nonceonly", ByteArray(16).also { for (i in 0 until 16) it[i] = (rawKey[i].toInt() xor rawKey[i + 16].toInt()).toByte() }, ByteArray(16).also { System.arraycopy(rawKey, 16, it, 0, 8) }, false),

                        FallbackDeriv("sdk-zerosIv", rawKey.copyOf(16), ByteArray(16), false),

                        FallbackDeriv("xor-reversedNonce", ByteArray(16).also { for (i in 0 until 16) it[i] = (rawKey[i].toInt() xor rawKey[i + 16].toInt()).toByte() }, ByteArray(16).also { System.arraycopy(rawKey, 0, it, 0, 8) }, false),

                        FallbackDeriv("sdk-reversedNonceFull", rawKey.copyOf(16), ByteArray(16).also { System.arraycopy(rawKey, 0, it, 0, 8); System.arraycopy(rawKey, 24, it, 8, 8) }, true),

                        FallbackDeriv("xor-reversedNonceFull", ByteArray(16).also { for (i in 0 until 16) it[i] = (rawKey[i].toInt() xor rawKey[i + 16].toInt()).toByte() }, ByteArray(16).also { System.arraycopy(rawKey, 0, it, 0, 8); System.arraycopy(rawKey, 24, it, 8, 8) }, true),

                        FallbackDeriv("full32to16-fulliv", rawKey.copyOf(16), rawKey.copyOfRange(16, 32), false)
                    )

                    for (fb in fallbacks) {
                        Log.d(TAG, "Trying: ${fb.name}, key=${fb.aesKey.joinToString("") { "%02x".format(it) }}, iv=${fb.baseIv.joinToString("") { "%02x".format(it) }}, additive=${fb.additiveCounter}")

                        val fallbackShardOffset = stream.shardOffsets[stream.cdnUrl] ?: 0L
                        val fallbackRelStart = start - fallbackShardOffset
                        val fallbackRelEnd = end - fallbackShardOffset
                        val chunkUrl = "${stream.cdnUrl}/$fallbackRelStart-$fallbackRelEnd"
                        val retryConn = (URL(chunkUrl).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 15000; readTimeout = 60000
                            setRequestProperty("User-Agent", MEGA_UA)
                            setRequestProperty("Origin", "https://mega.nz")
                            setRequestProperty("Referer", "https://mega.nz/")
                            instanceFollowRedirects = true
                        }
                        val retryCode = retryConn.responseCode
                        if (retryCode !in listOf(200, 206)) {
                            retryConn.disconnect()
                            continue
                        }

                        val retryCipher = Cipher.getInstance("AES/CTR/NoPadding")
                        val retryIv = fb.baseIv.copyOf()
                        val retryBlockNum = start / 16
                        if (fb.additiveCounter) {

                            var carry = retryBlockNum
                            for (i in 15 downTo 8) {
                                val sum = (retryIv[i].toInt() and 0xFF) + (carry and 0xFF)
                                retryIv[i] = (sum and 0xFF).toByte()
                                carry = (carry shr 8) + (sum shr 8)
                            }
                        } else {

                            retryIv[8] = ((retryBlockNum shr 56) and 0xFF).toByte()
                            retryIv[9] = ((retryBlockNum shr 48) and 0xFF).toByte()
                            retryIv[10] = ((retryBlockNum shr 40) and 0xFF).toByte()
                            retryIv[11] = ((retryBlockNum shr 32) and 0xFF).toByte()
                            retryIv[12] = ((retryBlockNum shr 24) and 0xFF).toByte()
                            retryIv[13] = ((retryBlockNum shr 16) and 0xFF).toByte()
                            retryIv[14] = ((retryBlockNum shr 8) and 0xFF).toByte()
                            retryIv[15] = (retryBlockNum and 0xFF).toByte()
                        }
                        retryCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(fb.aesKey, "AES"), IvParameterSpec(retryIv))

                        retryConn.inputStream.use { retryEnc ->
                            raf.seek(start)
                            val retryBuf = ByteArray(256 * 1024)
                            var retryTotalWritten = 0L
                            var retryFirstBytes: ByteArray? = null
                            while (true) {
                                val n = retryEnc.read(retryBuf)
                                if (n == -1) break
                                val dec = retryCipher.update(retryBuf, 0, n) ?: continue
                                raf.write(dec)
                                if (retryFirstBytes == null && dec.isNotEmpty()) {
                                    retryFirstBytes = dec.copyOf(minOf(32, dec.size))
                                }
                                retryTotalWritten += dec.size
                            }
                            if (retryFirstBytes != null) {
                                val hex = retryFirstBytes.joinToString("") { "%02x".format(it) }
                                Log.d(TAG, "${fb.name} first 32: $hex")
                                if (isMp4Signature(retryFirstBytes)) {
                                    Log.d(TAG, "FOUND WORKING DERIVATION: ${fb.name}")
                                    stream.resolvedAesKey = fb.aesKey
                                    stream.resolvedBaseIv = fb.baseIv
                                    stream.writtenBytes.addAndGet(retryTotalWritten)
                                    stream.availableChunks.add(ci)
                                    Log.d(TAG, "Chunk $ci -> disk via ${fb.name} (${stream.writtenBytes.get()}/${stream.fileSize})")
                                    retryConn.disconnect()
                                    return
                                }
                            }
                        }
                        retryConn.disconnect()
                    }
                    Log.e(TAG, "All fallback key derivations failed for chunk 0, trying next CDN URL")
                    retries++
                    Thread.sleep(2000L)
                    continue
                }

                stream.availableChunks.add(ci)
                Log.d(TAG, "Chunk $ci -> disk (${stream.writtenBytes.get()}/${stream.fileSize})")
                return
            } catch (e: Exception) {
                retries++
                Log.w(TAG, "Chunk $ci error ($retries/$maxRetries): ${e.message}")

                val isConnectionError = e.message?.contains("302") == true || e.message?.contains("Connect") == true
                val delay = if (isConnectionError && stream.cdnUrls.size > 1) 1000L else (3000L * retries.coerceAtMost(5))
                Thread.sleep(delay)
            }
        }

        if (!stream.failed) {
            stream.failed = true
            stream.errorMsg = "Chunk $ci failed after $maxRetries retries"
        }
    }

    private class StreamState(val stream: DiskStream)

    private fun tryDownloadFromUfa(stream: DiskStream, raf: RandomAccessFile, ci: Int, start: Long, end: Long, aesKey: ByteArray, baseIv: ByteArray): Boolean {
        val ufa = stream.ufaUrl ?: return false
        return try {
            Log.d(TAG, "UFA fallback: requesting bytes $start-$end from ${ufa.take(60)}...")
            val conn = (URL(ufa).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 60000
                setRequestProperty("User-Agent", MEGA_UA)
                setRequestProperty("Origin", "https://mega.nz")
                setRequestProperty("Referer", "https://mega.nz/")
                setRequestProperty("Range", "bytes=$start-$end")
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            if (code !in listOf(200, 206)) {
                conn.disconnect()
                Log.w(TAG, "UFA fallback chunk $ci: HTTP $code (not 200/206)")
                return false
            }
            val useAesKey = stream.resolvedAesKey ?: aesKey
            val useBaseIv = stream.resolvedBaseIv ?: baseIv
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val ivForChunk = useBaseIv.copyOf()
            setIvBlockCounter(ivForChunk, start)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(useAesKey, "AES"), IvParameterSpec(ivForChunk))

            var ufaWritten = 0L
            var ufaFirstBytes: ByteArray? = null
            var ufaWritePos = start
            conn.inputStream.use { enc ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = enc.read(buf)
                    if (n == -1) break
                    val dec = cipher.update(buf, 0, n) ?: continue
                    synchronized(stream.fileLock) {
                        raf.seek(ufaWritePos)
                        raf.write(dec)
                    }
                    ufaWritePos += dec.size
                    if (ufaFirstBytes == null && dec.isNotEmpty()) ufaFirstBytes = dec.copyOf(minOf(32, dec.size))
                    ufaWritten += dec.size
                }
            }
            conn.disconnect()
            if (ufaWritten <= 0) {
                Log.w(TAG, "UFA fallback chunk $ci: 0 bytes")
                return false
            }
            stream.writtenBytes.addAndGet(ufaWritten)
            stream.availableChunks.add(ci)
            Log.d(TAG, "UFA fallback chunk $ci OK: $ufaWritten bytes (${stream.writtenBytes.get()}/${stream.fileSize})")
            if (ci == 0 && ufaFirstBytes != null) {
                Log.d(TAG, "UFA chunk 0 first bytes: ${ufaFirstBytes!!.joinToString("") { "%02x".format(it) }}")
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "UFA fallback chunk $ci error: ${e.message}")
            false
        }
    }

    private fun startStreamProxy(fileSize: Long, aesKey: ByteArray, iv: ByteArray, fileId: String, faHash: String?, rawKeyBytes: ByteArray?, ufaUrl: String? = null, cachedFile: File? = null, partialFile: File? = null, partialChunks: Set<Int>? = null): StreamProxyResult? {
        return try {
            val serverSocket = ServerSocket(0)
            serverSocket.soTimeout = 600000
            val port = serverSocket.localPort

            val tempFile = cachedFile ?: partialFile ?: cacheFile(fileId).also { if (it.exists()) it.delete() }
            Log.d(TAG, "Temp file: ${tempFile.absolutePath} (${fileSize / 1024 / 1024}MB)${if (cachedFile != null) " [CACHE]" else if (partialFile != null) " [RESUME]" else ""}")

            val stream = DiskStream(fileSize, tempFile, rawKeyBytes, ufaUrl, cachedFile != null)
            stream.serveAesKey = aesKey
            stream.serveBaseIv = iv
            if (cachedFile != null) {
                stream.downloadComplete.set(true)
                val totalChunks = stream.totalChunks()
                for (ci in 0 until totalChunks) stream.availableChunks.add(ci)
                Log.d(TAG, "Serving from cache: $totalChunks chunks available, no download needed")
            } else if (partialFile != null && !partialChunks.isNullOrEmpty()) {
                val chunks = partialChunks!!
                for (ci in chunks) stream.availableChunks.add(ci)
                var partialBytes = 0L
                for (ci in chunks) partialBytes += (stream.chunkEnd(ci) - stream.chunkStart(ci) + 1)
                stream.writtenBytes.addAndGet(partialBytes)
                if (chunks.size >= stream.totalChunks()) {
                    stream.downloadComplete.set(true)
                    Log.d(TAG, "Partial file fully chunk-complete (${chunks.size}/${stream.totalChunks()}), no download needed")
                } else {
                    Log.d(TAG, "Resuming partial: ${chunks.size}/${stream.totalChunks()} chunks (~${partialBytes / 1024 / 1024}MB on disk), continuing in background")
                    backgroundDownloader(stream, aesKey, iv, fileId, faHash)
                }
            } else {
                backgroundDownloader(stream, aesKey, iv, fileId, faHash)
            }

            val state = StreamState(stream)

            Thread {
                try {
                    Log.d(TAG, "Proxy server loop started on port $port, waiting for connections...")
                    while (!serverSocket.isClosed) {
                        val cs = serverSocket.accept()
                        Log.d(TAG, "Proxy accepted connection from ${cs.inetAddress?.hostAddress}:${cs.port} (local=$port)")
                        Thread { handleStreamClient(cs, state) }.start()
                    }
                } catch (e: Exception) {
                    if (!serverSocket.isClosed) Log.e(TAG, "Server err: ${e.message}")
                }
            }.start()

            Log.d(TAG, "Stream proxy started on port $port")

            Thread {
                try {
                    while (!serverSocket.isClosed && !stream.downloadComplete.get() && !stream.failed) {
                        Thread.sleep(5000)
                        writeChunkBitmap(stream)
                        if (!serverSocket.isClosed) {
                            Log.d(TAG, "HEARTBEAT port=$port chunks=${stream.availableChunks.size}/${stream.totalChunks()} bytes=${stream.writtenBytes.get()}/${stream.fileSize} failed=${stream.failed}")
                        }
                    }
                    writeChunkBitmap(stream)
                    Log.d(TAG, "HEARTBEAT stopped: closed=${serverSocket.isClosed} complete=${stream.downloadComplete.get()} failed=${stream.failed}")
                } catch (_: Exception) {}
            }.start()

            StreamProxyResult("http://127.0.0.1:$port/video", port, stream, serverSocket)
        } catch (e: Exception) { Log.e(TAG, "Proxy start fail: ${e.message}"); null }
    }

    private data class StreamProxyResult(val url: String, val port: Int, val stream: DiskStream, val serverSocket: ServerSocket?)

    private fun performUfaUnlock(faHash: String, sessionId: Int): String? {
        return try {
            Log.d(TAG, "MEGA UFA: fah=$faHash")
            val resp = megaApiPost("https://g.api.mega.co.nz/cs?", """[{"a":"ufa","fah":"$faHash","r":1,"ssl":1}]""", sessionId)
            Log.d(TAG, "MEGA UFA response: ${resp?.toString()?.take(100)}")
            resp?.optString("p", null)
        } catch (e: Exception) {
            Log.w(TAG, "MEGA UFA error: ${e.message}")
            null
        }
    }

    private fun downloadChunkFromShard(stream: DiskStream, raf: RandomAccessFile, ci: Int, shardUrl: String, shardOffset: Long, aesKey: ByteArray, baseIv: ByteArray, fileId: String, faHash: String?) {
        var retries = 0
        val maxRetries = 30
        while (retries < maxRetries && !stream.failed) {
            val start = stream.chunkStart(ci)
            val end = stream.chunkEnd(ci)
            try {
                val useAesKey = stream.resolvedAesKey ?: aesKey
                val useBaseIv = stream.resolvedBaseIv ?: baseIv

                data class SubChunk(val filePos: Long, val fileSize: Long, val cdnUrl: String, val relStart: Long, val relEnd: Long)
                val subChunks = mutableListOf<SubChunk>()
                val sortedShards = stream.shardOffsets.entries.sortedBy { it.value }

                if (sortedShards.size > 1) {
                    var pos = start
                    for (i in sortedShards.indices) {
                        if (pos > end) break
                        val sStart = sortedShards[i].value
                        val sEnd = if (i + 1 < sortedShards.size) sortedShards[i + 1].value - 1 else Long.MAX_VALUE
                        val overlapStart = pos.coerceAtLeast(sStart)
                        val overlapEnd = end.coerceAtMost(sEnd)
                        if (overlapStart <= overlapEnd) {
                            subChunks.add(SubChunk(overlapStart, overlapEnd - overlapStart + 1, sortedShards[i].key, overlapStart - sStart, overlapEnd - sStart))
                            pos = overlapEnd + 1
                        }
                    }
                }

                if (subChunks.isEmpty()) {
                    subChunks.add(SubChunk(start, end - start + 1, shardUrl, start - shardOffset, end - shardOffset))
                }

                if (subChunks.size > 1) {
                    Log.d(TAG, "Chunk $ci: CROSS-SHARD split into ${subChunks.size} sub-chunks (shard path)")
                    for (sc in subChunks) {
                        val h = sc.cdnUrl.removePrefix("https://").takeWhile { it != '/' }
                        Log.d(TAG, "  file=${sc.filePos}-${sc.filePos + sc.fileSize - 1} via ${h.take(30)}... rel=${sc.relStart}-${sc.relEnd}")
                    }
                }

                var totalWritten = 0L
                var failedSubChunk = false
                for ((si, sc) in subChunks.withIndex()) {
                    val subChunkUrl = "${sc.cdnUrl}/${sc.relStart}-${sc.relEnd}"
                    val hostname = sc.cdnUrl.removePrefix("https://").takeWhile { it != '/' }
                    if (subChunks.size > 1) {
                        Log.d(TAG, "Sub[$si]: downloading from $hostname (${sc.relStart}-${sc.relEnd}, ${sc.fileSize}B) shard (attempt $retries)")
                    } else {
                        Log.d(TAG, "Chunk $ci: downloading from $hostname (${sc.relStart}-${sc.relEnd}, ${sc.fileSize}B) shard (attempt $retries)")
                    }

                    val conn = (URL(subChunkUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000; readTimeout = 60000
                        setRequestProperty("User-Agent", MEGA_UA)
                        setRequestProperty("Origin", "https://mega.nz")
                        setRequestProperty("Referer", "https://mega.nz/")
                        instanceFollowRedirects = true
                    }
                    val code = conn.responseCode
                    if (code == 509) {
                        conn.disconnect()
                        Log.w(TAG, "509 from shard CDN for chunk $ci (attempt $retries) - trying UFA URL (different rate-limit bucket)...")
                        if (tryDownloadFromUfa(stream, raf, ci, start, end, aesKey, baseIv)) {
                            return
                        }
                        retries++
                        val delay = when {
                            retries <= 2 -> FIVE_ZERO_NINE_DELAY_MS
                            retries <= 5 -> FIVE_ZERO_NINE_DELAY_MS + (retries - 2) * 5000L
                            retries <= 8 -> 30000L + (retries - 5) * 10000L
                            else -> (120000L).coerceAtMost(FIVE_ZERO_NINE_DELAY_MS * retries)
                        }
                        Log.w(TAG, "509 chunk $ci ($retries/$maxRetries), waiting ${delay / 1000}s (shard)...")
                        Thread.sleep(delay)
                        failedSubChunk = true
                        break
                    }
                    if (code == 416) {
                        conn.disconnect()
                        stream.availableChunks.add(ci)
                        return
                    }
                    if (code !in listOf(200, 206)) {
                        conn.disconnect()
                        retries++
                        Log.w(TAG, "Chunk $ci: HTTP $code from shard CDN (attempt $retries) - trying UFA URL (different rate-limit bucket)...")
                        if (retries >= 2 && tryDownloadFromUfa(stream, raf, ci, start, end, aesKey, baseIv)) {
                            return
                        }
                        Thread.sleep(3000L * retries.coerceAtMost(5))
                        failedSubChunk = true
                        break
                    }

                    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                    val ivForSub = useBaseIv.copyOf()
                    setIvBlockCounter(ivForSub, sc.filePos)
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(useAesKey, "AES"), IvParameterSpec(ivForSub))

                    var subWritten = 0L
                    conn.inputStream.use { enc ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = enc.read(buf)
                            if (n == -1) break
                            val dec = cipher.update(buf, 0, n) ?: continue
                            synchronized(stream.fileLock) {
                                raf.seek(sc.filePos)
                                raf.write(dec)
                            }
                            subWritten += dec.size
                        }
                    }
                    conn.disconnect()
                    totalWritten += subWritten

                    if (subChunks.size > 1 && subWritten < sc.fileSize) {
                        Log.w(TAG, "Sub[$si] incomplete: got $subWritten/${sc.fileSize} bytes")
                        stream.writtenBytes.addAndGet(-totalWritten)
                        retries++
                        Thread.sleep(1000L)
                        failedSubChunk = true
                    }
                    if (failedSubChunk) break
                }
                if (failedSubChunk) continue

                val expectedSize = end - start + 1
                if (totalWritten == 0L) {
                    retries++
                    if (retries >= 2 && tryDownloadFromUfa(stream, raf, ci, start, end, aesKey, baseIv)) {
                        return
                    }
                    Thread.sleep(1000L)
                    continue
                } else if (totalWritten < expectedSize) {
                    Log.w(TAG, "Chunk $ci incomplete: $totalWritten/$expectedSize")
                    stream.writtenBytes.addAndGet(-totalWritten)
                    retries++
                    if (retries >= 2 && tryDownloadFromUfa(stream, raf, ci, start, end, aesKey, baseIv)) {
                        return
                    }
                    Thread.sleep(1000L)
                    continue
                }

                stream.writtenBytes.addAndGet(totalWritten)
                stream.availableChunks.add(ci)
                Log.d(TAG, "Chunk $ci -> disk (${stream.writtenBytes.get()}/${stream.fileSize})")
                return
            } catch (e: Exception) {
                retries++
                Log.w(TAG, "Shard CDN error chunk $ci attempt $retries: ${e.message} - trying UFA URL...")
                if (tryDownloadFromUfa(stream, raf, ci, start, end, aesKey, baseIv)) {
                    return
                }
                Thread.sleep(2000L * retries.coerceAtMost(5))
            }
        }
    }

    private fun getDownloadUrls(fileId: String): List<String> {
        val resp = megaApiPost("https://g.api.mega.co.nz/cs?", """[{"a":"g","v":2,"g":1,"ssl":1,"p":"$fileId"}]""", 2) ?: return emptyList()

        val responseKeys = mutableListOf<String>()
        val iter = resp.keys()
        while (iter.hasNext()) responseKeys.add(iter.next())
        Log.d(TAG, "a=g response keys: $responseKeys")
        responseKeys.forEach { key ->
            val value = resp.opt(key)
            val preview = when (value) {
                is org.json.JSONArray -> "JSONArray(${value.length()} items)"
                is String -> if (value.length > 100) "String(${value.length}B): ${value.take(80)}..." else "String: $value"
                else -> value?.toString()?.take(80) ?: "null"
            }
            Log.d(TAG, "  [$key] = $preview")
        }

        val g = resp.opt("g") ?: return emptyList()
        val urls = when (g) {
            is org.json.JSONArray -> {
                Log.d(TAG, "g field is JSONArray with ${g.length()} items")
                (0 until g.length()).mapNotNull { g.optString(it, null) }
            }
            is String -> {
                Log.d(TAG, "g field is String: ${g.take(80)}")
                listOf(g)
            }
            else -> {
                Log.d(TAG, "g field is unknown type: ${g?.javaClass?.simpleName}")
                emptyList()
            }
        }

        urls.forEachIndexed { i, url ->
            val hostname = url.removePrefix("https://").takeWhile { it != '/' }
            Log.d(TAG, "CDN #$i: $hostname")
        }
        Log.d(TAG, "MEGA got ${urls.size} CDN URL(s)")
        return urls
    }

    private fun setIvBlockCounter(iv: ByteArray, bytePosition: Long) {
        val blockNum = bytePosition / 16
        iv[8] = ((blockNum shr 56) and 0xFF).toByte()
        iv[9] = ((blockNum shr 48) and 0xFF).toByte()
        iv[10] = ((blockNum shr 40) and 0xFF).toByte()
        iv[11] = ((blockNum shr 32) and 0xFF).toByte()
        iv[12] = ((blockNum shr 24) and 0xFF).toByte()
        iv[13] = ((blockNum shr 16) and 0xFF).toByte()
        iv[14] = ((blockNum shr 8) and 0xFF).toByte()
        iv[15] = (blockNum and 0xFF).toByte()
    }

    private fun tryDecryptAtOffset(aesKey: ByteArray, baseIv: ByteArray, fileOffset: Long, sample: ByteArray): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val iv = baseIv.copyOf()
            setIvBlockCounter(iv, fileOffset)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))

            val partialBlockBytes = (fileOffset % 16).toInt()
            if (partialBlockBytes > 0) {

                cipher.update(ByteArray(partialBlockBytes))
            }
            cipher.doFinal(sample)
        } catch (e: Exception) {
            null
        }
    }

    private fun httpGetRange(url: String, start: Long, end: Long): Pair<Int, ByteArray?> {
        return try {
            val conn = (URL("$url/$start-$end").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000; readTimeout = 20000
                setRequestProperty("User-Agent", MEGA_UA)
                setRequestProperty("Origin", "https://mega.nz")
                setRequestProperty("Referer", "https://mega.nz/")
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            if (code !in listOf(200, 206)) {
                conn.disconnect()
                return code to null
            }
            val data = conn.inputStream.readBytes()
            conn.disconnect()
            code to data
        } catch (e: Exception) {
            0 to null
        }
    }

    private fun beInt(b: ByteArray, off: Int): Long {
        if (off + 4 > b.size) return -1
        return ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
                ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)
    }

    private fun detectTruncatedMega(fileId: String, fileSize: Long, keyBytes: ByteArray): String? {
        return try {
            val urls = getDownloadUrls(fileId)
            if (urls.isEmpty()) return null
            val (aesKey, baseIv) = deriveKeyAndIv(keyBytes)
            val order = (listOf(1, 0) + (2 until urls.size).toList()).filter { it in urls.indices }
            for (idx in order) {
                val u = urls[idx]
                val (code, raw) = httpGetRange(u, 0, 127)
                if (code == 509) {
                    Log.w(TAG, "MEGA 509: cuota de transferencia agotada para esta IP (no se emite el enlace)")
                    return "quota"
                }
                if (raw == null || raw.size < 16) continue
                val head = tryDecryptAtOffset(aesKey, baseIv, 0, raw) ?: continue
                if (head.size < 16) continue
                val ftypSize = beInt(head, 0)
                if (ftypSize <= 0 || ftypSize > 4096) continue
                if (head[4] != 'f'.code.toByte() || head[5] != 't'.code.toByte() ||
                    head[6] != 'y'.code.toByte() || head[7] != 'p'.code.toByte()
                ) continue
                val box2 = beInt(head, ftypSize.toInt())
                if (box2 <= 0) continue
                Log.d(TAG, "MEGA head: ftyp=$ftypSize nextBox=$box2 fileSize=$fileSize")
                if (ftypSize + box2 > fileSize) {
                    Log.w(TAG, "MEGA truncado: el archivo declara ${ftypSize + box2} B pero solo hay $fileSize B (falta el moov)")
                    return "truncado"
                }
                return null
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "detectTruncatedMega fallo: ${e.message}")
            null
        }
    }

    private fun probeShardOffsets(cdnUrls: List<String>, aesKey: ByteArray, baseIv: ByteArray, fileSize: Long): LinkedHashMap<String, Long> {
        val result = linkedMapOf<String, Long>()
        if (cdnUrls.size <= 1) return result

        val numUrls = cdnUrls.size
        val SHARD_SIZE = 66L * 1024 * 1024
        val PROBE_START_SIZE = 512L
        val PROBE_END_SIZE = 512L
                Log.d(TAG, "Probing $numUrls CDN URLs (fileSize=${fileSize / 1024 / 1024}MB, probe=512B x2 per URL)")

        var measuredWindowSize = 0L

        try {
            val testUrl = cdnUrls.first()
            val conn = (URL(testUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 30000
                setRequestProperty("User-Agent", MEGA_UA)
                setRequestProperty("Origin", "https://mega.nz")
                setRequestProperty("Referer", "https://mega.nz/")
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            val contentLength = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
            Log.d(TAG, "No-range test: HTTP $code, Content-Length=$contentLength (${contentLength / 1024 / 1024}MB)")
            conn.disconnect()
            if (code in 200..299 && contentLength in 1 until fileSize) {
                measuredWindowSize = contentLength
            }

            if (code == 200 && contentLength >= fileSize - 1024) {
                Log.d(TAG, "URLs are MIRRORS (full file). Single URL mode.")
                result[cdnUrls.first()] = 0L
                val sorted = linkedMapOf<String, Long>()
                result.entries.sortedBy { it.value }.forEach { sorted[it.key] = it.value }
                return sorted
            }
            if (code in 200..299 && contentLength < fileSize) {
                Log.d(TAG, "No-range serves $contentLength bytes (~${contentLength / 1024 / 1024}MB) — shard confirmed")
            }
        } catch (e: Exception) {
            Log.d(TAG, "No-range test failed: ${e.message}")
        }

        val shardSize = if (measuredWindowSize > 0 && measuredWindowSize < fileSize) measuredWindowSize else SHARD_SIZE
        val candidateOffsets = mutableListOf<Long>()
        var off = 0L
        while (off < fileSize) {
            candidateOffsets.add(off)
            off += shardSize
        }
        Log.d(TAG, "Candidate offsets: ${candidateOffsets.map { "${it / 1024 / 1024}MB" }} (shard=${shardSize / 1024 / 1024}MB)")

        data class ProbeResult(val url: String, val foundOffset: Long, val boxName: String)
        val identified = mutableListOf<ProbeResult>()
        val unidentified = mutableListOf<String>()

        for ((index, url) in cdnUrls.withIndex()) {
            try {
                val startProbeUrl = "$url/0-${PROBE_START_SIZE - 1}"
                Log.d(TAG, "Shard #$index: probing start 1MB from ${url.removePrefix("https://").take(35)}...")
                val conn = (URL(startProbeUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000; readTimeout = 30000
                    setRequestProperty("User-Agent", MEGA_UA)
                    setRequestProperty("Origin", "https://mega.nz")
                    setRequestProperty("Referer", "https://mega.nz/")
                    instanceFollowRedirects = true
                }
                val code = conn.responseCode
                if (code !in listOf(200, 206)) {
                    conn.disconnect()
                    Log.d(TAG, "Shard #$index: HTTP $code on start probe, skipping")
                    unidentified.add(url)
                    continue
                }
                val data = conn.inputStream.readBytes()
                conn.disconnect()

                if (data.size < 32) {
                    Log.d(TAG, "Shard #$index: too small (${data.size}B)")
                    unidentified.add(url)
                    continue
                }

                var foundOffset = -1L
                var boxName = ""
                for (candidate in candidateOffsets) {
                    val sampleSize = minOf(512, data.size)
                    val dec = tryDecryptAtOffset(aesKey, baseIv, candidate, data.copyOf(sampleSize))
                    if (dec != null && isMp4Signature(dec)) {
                        foundOffset = candidate
                        boxName = String(dec, 4, minOf(4, dec.size - 4), Charsets.US_ASCII)
                        break
                    }
                }

                if (foundOffset >= 0) {
                    identified.add(ProbeResult(url, foundOffset, boxName))
                    Log.d(TAG, "Shard #$index: MATCH at ${foundOffset / 1024 / 1024}MB (box=$boxName)")
                } else {

                    val endProbeUrl = "$url/${SHARD_SIZE - PROBE_END_SIZE}-${SHARD_SIZE - 1}"
                    val endConn = (URL(endProbeUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000; readTimeout = 30000
                        setRequestProperty("User-Agent", MEGA_UA)
                        setRequestProperty("Origin", "https://mega.nz")
                        setRequestProperty("Referer", "https://mega.nz/")
                        instanceFollowRedirects = true
                    }
                    val endCode = endConn.responseCode
                    if (endCode in listOf(200, 206)) {
                        val endData = endConn.inputStream.readBytes()
                        for (candidate in candidateOffsets) {
                            val sampleSize = minOf(512, endData.size)
                            val dec = tryDecryptAtOffset(aesKey, baseIv, candidate, endData.copyOf(sampleSize))
                            if (dec != null && isMp4Signature(dec)) {
                                foundOffset = candidate
                                boxName = String(dec, 4, minOf(4, dec.size - 4), Charsets.US_ASCII)
                                break
                            }
                        }
                    }
                    endConn.disconnect()

                    if (foundOffset >= 0) {
                        identified.add(ProbeResult(url, foundOffset, boxName))
                        Log.d(TAG, "Shard #$index: MATCH at end → ${foundOffset / 1024 / 1024}MB (box=$boxName)")
                    } else {
                        unidentified.add(url)
                        Log.d(TAG, "Shard #$index: no MP4 signature (start+end scan)")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Shard probe #$index error: ${e.message}")
                unidentified.add(url)
            }
        }

        for (r in identified) {
            result[r.url] = r.foundOffset
        }

        val usedOffsets = identified.map { it.foundOffset }.toSet()
        val remainingOffsets = candidateOffsets.filter { it !in usedOffsets }

        Log.d(TAG, "Identified: ${identified.size}/${cdnUrls.size}, remaining offsets: ${remainingOffsets.map { "${it / 1024 / 1024}MB" }}")

        if (unidentified.isNotEmpty() && remainingOffsets.isNotEmpty()) {
            Log.d(TAG, "Phase 3: boundary probe for ${unidentified.size} unidentified URLs...")
            val stillUnidentified = mutableListOf<String>()
            val boundaryAssigned = mutableListOf<Pair<String, Long>>()

            for (url in unidentified) {
                var assigned = false
                for (offset in remainingOffsets) {
                    if (offset in boundaryAssigned.map { it.second }) continue

                    val probeUrl = "$url/$offset-$offset"
                    try {
                        val probeConn = (URL(probeUrl).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 10000; readTimeout = 15000
                            setRequestProperty("User-Agent", MEGA_UA)
                            setRequestProperty("Origin", "https://mega.nz")
                            setRequestProperty("Referer", "https://mega.nz/")
                            instanceFollowRedirects = true
                        }
                        val probeCode = probeConn.responseCode
                        probeConn.disconnect()
                        if (probeCode in listOf(200, 206)) {
                            boundaryAssigned.add(url to offset)
                            result[url] = offset
                            Log.d(TAG, "Boundary probe: ${url.removePrefix("https://").take(30)}... → ${offset / 1024 / 1024}MB (HTTP $probeCode)")
                            assigned = true
                            break
                        } else {
                            Log.d(TAG, "Boundary probe: ${url.removePrefix("https://").take(30)}... ≠ ${offset / 1024 / 1024}MB (HTTP $probeCode)")
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Boundary probe error: ${url.removePrefix("https").take(20)}... @${offset / 1024 / 1024}MB: ${e.message}")
                    }
                }
                if (!assigned) stillUnidentified.add(url)
            }

            val claimedByBoundary = boundaryAssigned.map { it.second }.toSet()
            val finalRemaining = remainingOffsets.filter { it !in claimedByBoundary }
            for ((i, url) in stillUnidentified.withIndex()) {
                if (i < finalRemaining.size) {
                    result[url] = finalRemaining[i]
                    Log.d(TAG, "Elimination: ${url.removePrefix("https://").take(30)}... → ${finalRemaining[i] / 1024 / 1024}MB")
                }
            }
        } else {

            for ((i, url) in unidentified.withIndex()) {
                if (i < remainingOffsets.size) {
                    result[url] = remainingOffsets[i]
                    Log.d(TAG, "Assigned ${url.removePrefix("https://").take(30)}... → ${remainingOffsets[i] / 1024 / 1024}MB (elimination)")
                }
            }
        }

        val sorted = linkedMapOf<String, Long>()
        result.entries.sortedBy { it.value }.forEach { sorted[it.key] = it.value }

        Log.d(TAG, "Shard map: ${sorted.size}/${cdnUrls.size} URLs")
        for ((url, offset) in sorted) {
            Log.d(TAG, "  ${url.removePrefix("https://").take(40)}... → ${offset / 1024 / 1024}MB ($offset)")
        }

        return sorted
    }

    private fun handleStreamClient(socket: Socket, state: StreamState) {
        try {
            val input = BufferedReader(java.io.InputStreamReader(socket.getInputStream()))
            val output = socket.getOutputStream()
            val requestLine = input.readLine() ?: return

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    headers[line.substring(0, colonIdx).trim().lowercase()] = line.substring(colonIdx + 1).trim()
                }
            }

            val method = requestLine.split(" ").firstOrNull() ?: ""
            val path = requestLine.split(" ").getOrElse(1) { "?" }
            Log.d(TAG, "$method $path range=${headers["range"] ?: "none"} chunks=${state.stream.availableChunks.size}/${state.stream.totalChunks()}")

            if (method == "HEAD") {
                val resp = "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Length: ${state.stream.fileSize}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n"
                output.write(resp.toByteArray()); output.flush(); socket.close()
                return
            }

            val stream = state.stream
            if (stream.failed) {
                val msg = stream.errorMsg ?: "MEGA download failed"
                Log.e(TAG, "Stream failed, returning 503: $msg")
                sendError(socket, 503, msg)
                return
            }

            var startByte = 0L
            var endByte = stream.fileSize - 1
            var hasRangeHeader = false

            headers["range"]?.let { rangeValue ->
                Regex("""bytes=(\d+)-(\d*)""").find(rangeValue)?.let {
                    startByte = it.groupValues[1].toLong()
                    if (it.groupValues[2].isNotEmpty()) endByte = it.groupValues[2].toLong()
                    hasRangeHeader = true
                }
            }

            handleStreamRange(socket, output, startByte, endByte, hasRangeHeader, state)
        } catch (e: Exception) {
            Log.e(TAG, "Client err: ${e.message}")
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleStreamRange(socket: Socket, output: java.io.OutputStream, startByteIn: Long, endByteIn: Long, hasRangeHeader: Boolean, state: StreamState) {
        val stream = state.stream
        try {
            if (startByteIn >= stream.fileSize) {

                Log.d(TAG, "Stale range $startByteIn >= fileSize ${stream.fileSize}, closing (no response)")
                try { socket.close() } catch (_: Exception) {}
                return
            }

            val startByte = startByteIn
            val endByte = endByteIn.coerceAtMost(stream.fileSize - 1)
            val actualEnd = if (hasRangeHeader) endByte else stream.fileSize - 1
            val contentLength = actualEnd - startByte + 1

            val resp = buildString {
                if (hasRangeHeader) {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $startByte-$actualEnd/${stream.fileSize}\r\n")
                } else {
                    append("HTTP/1.1 200 OK\r\n")
                }
                append("Content-Type: video/mp4\r\n")
                append("Content-Length: $contentLength\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(resp.toByteArray()); output.flush()

            Log.d(TAG, "Serve: $startByte-$actualEnd ($contentLength bytes) range=$hasRangeHeader")

            val raf = RandomAccessFile(stream.tempFile, "r")
            try {
                var pos = startByte
                val buf = ByteArray(64 * 1024)

                while (pos <= actualEnd) {
                    if (stream.failed) {
                        Log.e(TAG, "Stream failed during serve")
                        break
                    }

                    val ci = stream.chunkIndexForByte(pos)
                    if (!stream.availableChunks.contains(ci) && !stream.downloadComplete.get()) {

                        if (!stream.waitForChunk(ci, 5000L)) {
                            val deadline = System.currentTimeMillis() + MAX_WAIT_MS
                            var nextOnDemandAttempt = System.currentTimeMillis()
                            Log.d(TAG, "Chunk $ci not ready after 5s, fetching on-demand from CDN (pos=$pos)")
                            while (!stream.availableChunks.contains(ci) && !stream.downloadComplete.get() && !stream.failed) {
                                if (System.currentTimeMillis() >= deadline) {
                                    Log.w(TAG, "Timeout waiting for chunk $ci (pos=$pos)")
                                    break
                                }
                                if (System.currentTimeMillis() >= nextOnDemandAttempt) {
                                    stream.fetchChunkOnDemand(ci)
                                    nextOnDemandAttempt = System.currentTimeMillis() + 5000L
                                }
                                Thread.sleep(WAIT_INTERVAL_MS)
                            }
                        }
                    }

                    if (!stream.availableChunks.contains(ci)) {
                        Log.w(TAG, "Serve abort: chunk $ci no disponible (pos=$pos, disponibles=${stream.availableChunks.size}/${stream.totalChunks()}, mapa=${stream.shardOffsets.size})")
                        break
                    }

                    raf.seek(pos)
                    val toRead = minOf(buf.size.toLong(), stream.chunkEnd(ci) - pos + 1, actualEnd - pos + 1).toInt()
                    val n = raf.read(buf, 0, toRead)
                    if (n <= 0) {
                        Thread.sleep(50)
                        continue
                    }
                    output.write(buf, 0, n)
                    output.flush()
                    pos += n
                }

                Log.d(TAG, "Serve done: $startByte-${pos - 1} (${pos - startByte} bytes)")
            } finally {
                raf.close()
                socket.close()
            }
        } catch (e: Exception) {
            Log.d(TAG, "Serve end: ${e.message}")
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun sendError(socket: Socket, code: Int, message: String) {
        try {
            val body = "{\"error\":\"$message\"}"
            socket.getOutputStream().write("HTTP/1.1 $code $message\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
            socket.close()
        } catch (_: Exception) {}
    }

    // ===== Entry Point =====

    data class MegaProxyResult(val url: String, val port: Int, val stream: DiskStream, val serverSocket: ServerSocket?)

    private val activeProxies = ConcurrentHashMap<String, MegaProxyResult>()
    @Volatile private var currentFileId: String? = null

    fun cleanup(fileId: String) {
        activeProxies.remove(fileId)?.let { result ->
            Log.d(TAG, "Cleaning up proxy for $fileId (port ${result.port})")
            result.stream.failed = true
            try { result.serverSocket?.close() } catch (_: Exception) {}
            activeDownloaders.remove(fileId)?.let { dl ->
                try { dl.join(3000L) } catch (_: Exception) {}
                Log.d(TAG, "Downloader anterior para $fileId detenido (alive=${dl.isAlive})")
            }
            if (result.stream.fromCache) {
                Log.d(TAG, "Stream served from cache, file kept: ${result.stream.tempFile.name}")
            } else if (result.stream.downloadComplete.get() && result.stream.tempFile.length() >= result.stream.fileSize) {
                if (validateMp4File(result.stream.tempFile, result.stream.fileSize)) {
                    cachedFiles[fileId] = result.stream.tempFile
                    evictCache(fileId)
                    Log.d(TAG, "Completed download cached for $fileId: ${result.stream.tempFile.name} (${result.stream.tempFile.length() / 1024 / 1024}MB)")
                } else {
                    Log.w(TAG, "Archivo corrupto al cachear $fileId, se borra y se re-descarga")
                    try { result.stream.tempFile.delete() } catch (_: Exception) {}
                    val bad = progressFile(result.stream)
                    if (bad.exists()) try { bad.delete() } catch (_: Exception) {}
                }
            } else {
                writeChunkBitmap(result.stream)
                if (result.stream.tempFile.length() > 0) {
                    Log.d(TAG, "Partial download kept for resume: ${result.stream.tempFile.name} (${result.stream.tempFile.length() / 1024 / 1024}MB, ${result.stream.availableChunks.size} chunks)")
                } else {
                    try { result.stream.tempFile.delete() } catch (_: Exception) {}
                    val pc = progressFile(result.stream)
                    if (pc.exists()) try { pc.delete() } catch (_: Exception) {}
                    Log.d(TAG, "Empty download deleted for $fileId")
                }
                enforceCacheLimits(fileId)
            }
        }
    }

    private fun evictCache(keepFileId: String) {
        try {
            val entries = cachedFiles.entries.sortedBy { it.value.lastModified() }
            var totalBytes = entries.sumOf { it.value.length() }
            var count = entries.size
            for (e in entries) {
                if (count <= MAX_CACHED_FILES && totalBytes <= MAX_CACHED_BYTES) break
                if (e.key == keepFileId) continue
                val removed = cachedFiles.remove(e.key) ?: continue
                val size = removed.length()
                try { removed.delete() } catch (_: Exception) {}
                totalBytes -= size
                count--
                Log.d(TAG, "Evicted cached ${removed.name} (${size / 1024 / 1024}MB)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cache evict error: ${e.message}")
        }
    }

    private fun progressFile(stream: DiskStream) = File(stream.tempFile.absolutePath + ".chunks")

    private fun writeChunkBitmap(stream: DiskStream) {
        if (stream.fromCache) return
        try {
            val chunks = synchronized(stream.availableChunks) { stream.availableChunks.toList() }
            if (chunks.isEmpty()) return
            if (chunks.size >= stream.totalChunks()) {
                stream.downloadComplete.set(true)
                val f = progressFile(stream)
                if (f.exists()) f.delete()
                return
            }
            if (stream.tempFile.length() > 0) {
                progressFile(stream).writeText(chunks.sorted().joinToString(","))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bitmap write error: ${e.message}")
        }
    }

    private fun loadChunkBitmap(fileId: String): Set<Int> {
        return try {
            val f = File(cacheFile(fileId).absolutePath + ".chunks")
            if (!f.exists()) return emptySet()
            f.readText().trim().split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it >= 0 }.toSet()
        } catch (e: Exception) { emptySet() }
    }

    private fun enforceCacheLimits(keepFileId: String) {
        try {
            val keepPaths = cachedFiles.values.map { it.absolutePath }.toSet()
            val files = (cacheDir.listFiles() ?: emptyArray())
                .filter { it.isFile && it.name.startsWith("mega_") && it.name.endsWith(".mp4") && it.absolutePath !in keepPaths }
                .sortedBy { it.lastModified() }
            var total = files.sumOf { it.length() }
            var count = files.size
            for (f in files) {
                if (count <= MAX_CACHED_FILES && total <= MAX_CACHED_BYTES) break
                if (f.name == "mega_$keepFileId.mp4") continue
                val len = f.length()
                if (f.delete()) { total -= len; count--; Log.d(TAG, "Evicted cached/partial ${f.name}") }
                val c = File(f.absolutePath + ".chunks")
                if (c.exists()) c.delete()
            }
        } catch (e: Exception) { Log.w(TAG, "Cache limit error: ${e.message}") }
    }

    fun cleanupAll() {
        activeProxies.forEach { (fileId, result) ->
            Log.d(TAG, "Cleaning up proxy for $fileId")
            result.stream.failed = true
            try { result.serverSocket?.close() } catch (_: Exception) {}
            if (result.stream.fromCache) {

            } else if (result.stream.downloadComplete.get() && result.stream.tempFile.length() >= result.stream.fileSize) {
                cachedFiles[fileId] = result.stream.tempFile
            } else {
                writeChunkBitmap(result.stream)
                if (result.stream.tempFile.length() <= 0) {
                    try { result.stream.tempFile.delete() } catch (_: Exception) {}
                }
            }
        }
        activeProxies.clear()
        currentFileId = null
    }

    suspend fun extractMegaUrl(megaUrl: String): MegaProxyResult? {
        return withContext(Dispatchers.IO) {
            try {
                Log.d(TAG, "=== extractMegaUrl called: $megaUrl ===")
                Log.d(TAG, "Active proxies: ${activeProxies.size}, currentFileId=$currentFileId")
                val urlInfo = parseMegaUrl(megaUrl) ?: return@withContext null
                Log.d(TAG, "Parsed: fileId=${urlInfo.fileId}, key=${urlInfo.key.take(20)}...")

                if (urlInfo.fileId != currentFileId) {
                    Log.d(TAG, "Episode changed: $currentFileId -> ${urlInfo.fileId}")
                    Log.d(TAG, "Active proxies before cleanup: ${activeProxies.keys}")
                    val oldId = currentFileId
                    currentFileId = urlInfo.fileId
                    oldId?.let { cleanup(it) }
                    Log.d(TAG, "Active proxies after cleanup: ${activeProxies.keys}")
                }

                activeProxies[urlInfo.fileId]?.let { existing ->
                    if (!existing.stream.failed) {
                        Log.d(TAG, "Reusing existing proxy for ${urlInfo.fileId}: ${existing.url}")
                        return@withContext existing
                    }
                    Log.d(TAG, "Existing proxy for ${urlInfo.fileId} failed, creating new one")
                    cleanup(urlInfo.fileId)
                }

                val cached = cachedFiles[urlInfo.fileId]
                if (cached != null && cached.exists() && cached.length() > 0) {
                    if (!validateMp4File(cached, 0L)) {
                        Log.w(TAG, "Cache corrupto para ${urlInfo.fileId}, se borra y se re-descarga")
                        val bad = cachedFiles.remove(urlInfo.fileId)
                        try { bad?.delete() } catch (_: Exception) {}
                        val badSidecar = File((bad?.absolutePath ?: cacheFile(urlInfo.fileId).absolutePath) + ".chunks")
                        if (badSidecar.exists()) try { badSidecar.delete() } catch (_: Exception) {}
                    } else {
                        Log.d(TAG, "Opening proxy from completed cache for ${urlInfo.fileId} (${cached.length() / 1024 / 1024}MB)")
                        val cachedResult = startStreamProxy(cached.length(), ByteArray(16), ByteArray(16), urlInfo.fileId, null, null, null, cached)
                            ?: return@withContext null
                        val proxyResult = MegaProxyResult(cachedResult.url, cachedResult.port, cachedResult.stream, cachedResult.serverSocket)
                        activeProxies[urlInfo.fileId] = proxyResult
                        return@withContext proxyResult
                    }
                } else if (cached != null) {
                    val stale = cachedFiles.remove(urlInfo.fileId)
                    try { stale?.delete() } catch (_: Exception) {}
                    val staleSidecar = File((stale?.absolutePath ?: cacheFile(urlInfo.fileId).absolutePath) + ".chunks")
                    if (staleSidecar.exists()) try { staleSidecar.delete() } catch (_: Exception) {}
                    Log.w(TAG, "Cached file for ${urlInfo.fileId} missing/invalid, re-downloading")
                }

                val partialFile = cacheFile(urlInfo.fileId)
                val partialChunks = loadChunkBitmap(urlInfo.fileId)
                val canResume = partialFile.exists() && partialFile.length() > 0 && partialChunks.isNotEmpty()
                if (partialFile.exists() && !canResume) {
                    Log.d(TAG, "Stale partial for ${urlInfo.fileId} (no bitmap), deleting")
                    try { partialFile.delete() } catch (_: Exception) {}
                    val staleSidecar = File(partialFile.absolutePath + ".chunks")
                    if (staleSidecar.exists()) try { staleSidecar.delete() } catch (_: Exception) {}
                }

                val keyBytes = base64UrlDecode(urlInfo.key)
                val fileInfo = getFileInfo(urlInfo.fileId, keyBytes) ?: return@withContext null
                val (aesKey, iv) = deriveKeyAndIv(keyBytes)
                Log.d(TAG, "AES=${aesKey.size}B IV=${iv.size}B, size=${fileInfo.fileSize / 1024 / 1024}MB")
                Log.d(TAG, "keyHex=${aesKey.joinToString("") { "%02x".format(it) }}")
                Log.d(TAG, "ivHex=${iv.joinToString("") { "%02x".format(it) }}")
                Log.d(TAG, "keyBytesLen=${keyBytes.size}, keyBytesHex=${keyBytes.take(32).joinToString("") { "%02x".format(it) }}")

                when (detectTruncatedMega(urlInfo.fileId, fileInfo.fileSize, keyBytes)) {
                    "truncado" -> {
                        Log.e(TAG, "MEGA ${urlInfo.fileId} esta truncado (subida parcial): no se emite el enlace")
                        return@withContext null
                    }
                    "quota" -> {
                        Log.e(TAG, "MEGA ${urlInfo.fileId} bloqueado por cuota de transferencia (509): no se emite el enlace")
                        return@withContext null
                    }
                }

                val result = startStreamProxy(
                    fileInfo.fileSize, aesKey, iv, urlInfo.fileId, fileInfo.faHash, keyBytes, fileInfo.ufaUrl,
                    partialFile = if (canResume) partialFile else null,
                    partialChunks = if (canResume) partialChunks else null
                ) ?: return@withContext null
                Log.d(TAG, "Stream proxy ready: ${result.url}")

                val proxyResult = MegaProxyResult(result.url, result.port, result.stream, result.serverSocket)
                activeProxies[urlInfo.fileId] = proxyResult
                proxyResult
            } catch (e: Exception) { Log.e(TAG, "Extract fail: ${e.message}", e); null }
        }
    }
}
