package com.algermusic.player.player

import android.content.Context
import android.net.Uri
import com.algermusic.player.data.local.SettingsRepository
import com.algermusic.player.data.nas.NasAuthRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局域网轻量 HTTP 1.1 流媒体转发代理（服务于 UPnP / DLNA 投屏）：
 * - 自动将带 Referer / Cookie / NAS 自签证书或本地 content:// / file:// 的音频流暴露为纯 HTTP 局域网 URL，
 *   支持 HEAD 与 Range 断点拖拽，让音箱 / 电视 / 数播 100% 稳定播放在线与 NAS 无损流。
 */
class DlnaLocalHttpProxy(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    baseClient: OkHttpClient
) {
    data class ProxiedStream(
        val sourceUrl: String,
        val mimeType: String,
        val localFilePath: String? = null,
        val localContentUri: String? = null
    )

    private val normalClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val selfSignedClient: OkHttpClient = NasAuthRegistry
        .configureSelfSignedSsl(normalClient.newBuilder())
        .build()

    private val streams = ConcurrentHashMap<String, ProxiedStream>()
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = 0

    fun ensureStarted(): Int {
        if (running.get() && boundPort > 0) return boundPort
        synchronized(this) {
            if (running.get() && boundPort > 0) return boundPort
            val ss = ServerSocket(0)
            ss.reuseAddress = true
            serverSocket = ss
            boundPort = ss.localPort
            running.set(true)
            executor.execute { acceptLoop(ss) }
            PlaybackFlightRecorder.record("DLNA", "本地音频代理已启动 port=$boundPort")
            return boundPort
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = 0
        streams.clear()
    }

    fun registerStream(
        sourceUrl: String,
        ext: String = "mp3",
        localFilePath: String? = null,
        localContentUri: String? = null
    ): String? {
        val lanIp = detectLanIpv4() ?: return null
        val port = ensureStarted()
        val safeExt = ext.lowercase().filter { it.isLetterOrDigit() }.ifBlank { "mp3" }
        val token = "${UUID.randomUUID().toString().replace("-", "").take(12)}.$safeExt"
        val mime = mimeTypeForExt(safeExt)
        // 仅保留最新 8 条映射防止内存累积
        if (streams.size >= 8) {
            streams.keys.take(4).forEach { streams.remove(it) }
        }
        streams[token] = ProxiedStream(
            sourceUrl = sourceUrl,
            mimeType = mime,
            localFilePath = localFilePath,
            localContentUri = localContentUri
        )
        return "http://$lanIp:$port/stream/$token"
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val client = runCatching { ss.accept() }.getOrNull() ?: break
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 20_000
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())
                val requestLine = readLineAscii(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore('?')

                val reqHeaders = linkedMapOf<String, String>()
                while (true) {
                    val line = readLineAscii(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        reqHeaders[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }

                val token = path.removePrefix("/stream/").trim()
                val entry = streams[token]
                if (entry == null) {
                    writeSimpleStatus(output, "404 Not Found")
                    return
                }
                val rangeHeader = reqHeaders["range"]

                when {
                    !entry.localFilePath.isNullOrBlank() && File(entry.localFilePath).exists() ->
                        serveLocalFile(File(entry.localFilePath), entry.mimeType, method == "HEAD", rangeHeader, output)
                    !entry.localContentUri.isNullOrBlank() ->
                        serveContentUri(Uri.parse(entry.localContentUri), entry.mimeType, method == "HEAD", output)
                    entry.sourceUrl.startsWith("http", ignoreCase = true) ->
                        serveRemoteHttp(entry, method == "HEAD", rangeHeader, output)
                    else -> writeSimpleStatus(output, "404 Not Found")
                }
            }
        }
    }

    private fun serveLocalFile(
        file: File,
        mimeType: String,
        headOnly: Boolean,
        rangeHeader: String?,
        out: BufferedOutputStream
    ) {
        val total = file.length()
        val (start, end, isPartial) = parseByteRange(rangeHeader, total)
        val contentLen = (end - start + 1L).coerceAtLeast(0L)

        val headers = buildString {
            append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mimeType\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $contentLen\r\n")
            if (isPartial) {
                append("Content-Range: bytes $start-$end/$total\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        if (!headOnly && contentLen > 0L) {
            FileInputStream(file).use { fis ->
                if (start > 0L) fis.skip(start)
                copyBounded(fis, out, contentLen)
            }
        }
        out.flush()
    }

    private fun serveContentUri(
        uri: Uri,
        mimeType: String,
        headOnly: Boolean,
        out: BufferedOutputStream
    ) {
        val stream = context.contentResolver.openInputStream(uri)
        if (stream == null) {
            writeSimpleStatus(out, "404 Not Found")
            return
        }
        stream.use { input ->
            val headers = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: $mimeType\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(StandardCharsets.US_ASCII))
            if (!headOnly) {
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            out.flush()
        }
    }

    private fun serveRemoteHttp(
        entry: ProxiedStream,
        headOnly: Boolean,
        rangeHeader: String?,
        out: BufferedOutputStream
    ) {
        val rb = Request.Builder().url(entry.sourceUrl)
        val url = rb.build().url
        val host = url.host.lowercase()
        rb.header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36")
        if (!rangeHeader.isNullOrBlank()) {
            rb.header("Range", rangeHeader)
        }
        NasAuthRegistry.applyAuthHeaders(rb, rb.build())
        when {
            host.contains("bilivideo") || host.contains("bilibili") || host.contains("hdslb.com") -> {
                rb.header("Referer", "https://www.bilibili.com/")
                val ck = settingsRepo.currentSettings.bilibiliCookie
                if (ck.isNotBlank()) rb.header("Cookie", ck)
            }
            host.contains("qq.com") || host.contains("qqmusic") -> rb.header("Referer", "https://y.qq.com/")
            host.contains("kuwo.cn") -> rb.header("Referer", "https://www.kuwo.cn/")
            host.contains("douyin") || host.contains("bytedance") -> {
                rb.header("Referer", "https://music.douyin.com/")
                rb.header("User-Agent", "LunaOpenSDK/1.0.10")
            }
            host.contains("126.net") || host.contains("163.com") -> rb.header("Referer", "https://music.163.com/")
        }
        if (headOnly) rb.head() else rb.get()

        val client = if (url.isHttps && NasAuthRegistry.isSelfSignedAllowed(url)) selfSignedClient else normalClient
        client.newCall(rb.build()).execute().use { resp ->
            val statusLine = "HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n"
            val contentType = resp.header("Content-Type")?.takeIf { it.isNotBlank() } ?: entry.mimeType
            val contentLen = resp.header("Content-Length")
            val contentRange = resp.header("Content-Range")
            val headers = buildString {
                append(statusLine)
                append("Content-Type: $contentType\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (!contentLen.isNullOrBlank()) append("Content-Length: $contentLen\r\n")
                if (!contentRange.isNullOrBlank()) append("Content-Range: $contentRange\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(StandardCharsets.US_ASCII))
            if (!headOnly) {
                resp.body?.byteStream()?.use { bodyStream ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = bodyStream.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            out.flush()
        }
    }

    private fun copyBounded(input: InputStream, out: BufferedOutputStream, maxBytes: Long) {
        val buf = ByteArray(16 * 1024)
        var remaining = maxBytes
        while (remaining > 0L) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
    }

    private fun writeSimpleStatus(out: BufferedOutputStream, status: String) {
        val resp = "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    private fun readLineAscii(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 4096) break
        }
        return sb.toString()
    }

    companion object {
        fun parseByteRange(rangeHeader: String?, totalLength: Long): Triple<Long, Long, Boolean> {
            if (totalLength <= 0L) return Triple(0L, 0L, false)
            val clean = rangeHeader?.trim().orEmpty()
            if (!clean.startsWith("bytes=", ignoreCase = true)) {
                return Triple(0L, totalLength - 1L, false)
            }
            val spec = clean.substring(6).substringBefore(',').trim()
            val parts = spec.split('-', limit = 2)
            val start = parts.getOrNull(0)?.trim()?.toLongOrNull() ?: 0L
            val end = parts.getOrNull(1)?.trim()?.toLongOrNull()?.coerceAtMost(totalLength - 1L)
                ?: (totalLength - 1L)
            return if (start in 0L..end) {
                Triple(start, end, true)
            } else {
                Triple(0L, totalLength - 1L, false)
            }
        }

        fun mimeTypeForExt(ext: String): String = when (ext.lowercase()) {
            "flac" -> "audio/flac"
            "m4a", "mp4", "m4s", "aac" -> "audio/mp4"
            "wav" -> "audio/wav"
            "ogg", "opus" -> "audio/ogg"
            "aiff", "aif" -> "audio/aiff"
            "dsf", "dff" -> "audio/dsd"
            else -> "audio/mpeg"
        }

        fun detectLanIpv4(): String? {
            return runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
                var fallback: String? = null
                for (ni in interfaces.toList()) {
                    if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                    val name = ni.name.lowercase()
                    val isWifi = name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")
                    for (addr in ni.inetAddresses.toList()) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (isWifi) return@runCatching ip
                            if (fallback == null) fallback = ip
                        }
                    }
                }
                fallback
            }.getOrNull()
        }
    }
}
