package com.algermusic.player.data.api

import com.algermusic.player.model.PlaylistItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

enum class ImportedPlaylistPlatform(val displayName: String) {
    NETEASE("网易云音乐"),
    QQ("QQ 音乐"),
    QISHUI("汽水音乐"),
    KUWO("酷我音乐")
}

data class ImportedPlaylistRef(
    val platform: ImportedPlaylistPlatform,
    val playlistId: String
)

/**
 * 在线歌单链接导入解析器（对标 iOS v1.8.36）：
 * - 严格 ASCII URL 提取（彻底防止分享文案中文粘连）
 * - 精确 query + fragment 参数键匹配（绝不将 userid/appid 误判为 id）
 * - OkHttp 禁用自动重定向手动逐跳跟踪（最多 8 跳），捕获自定义 Scheme（orpheus/qqmusic/luna）与 HTML 全量扫描
 * - 四平台（网易云 / QQ / 汽水 / 酷我）公开兜底接口拉取完整歌单
 */
class PlaylistLinkImportService(
    private val apiClient: NeteaseApiClient,
    private val qqMusicService: QqMusicService,
    private val thirdPartyMusicService: ThirdPartyMusicService,
    baseClient: OkHttpClient
) {
    private val noRedirectClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    companion object {
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        private val ASCII_HTTP_URL_REGEX =
            Regex("""https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""", RegexOption.IGNORE_CASE)
        private val CUSTOM_SCHEME_URL_REGEX =
            Regex("""(?:orpheus|qqmusic|luna)://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""", RegexOption.IGNORE_CASE)
        private val BARE_DOMAIN_URL_REGEX = Regex(
            """(?:music\.163\.com|y\.music\.163\.com|163cn\.tv|y\.qq\.com|c6\.y\.qq\.com|i\.y\.qq\.com|qishui\.douyin\.com|music\.douyin\.com|www\.kuwo\.cn|m\.kuwo\.cn|kuwo\.cn)/[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""",
            RegexOption.IGNORE_CASE
        )
        private val TRAILING_PUNCT = charArrayOf('.', ',', ';', '!', '?', ')', ']', '}', '\'', '"')
        private val HTML_JSON_ID_PATTERNS = listOf(
            ImportedPlaylistPlatform.QISHUI to Regex(""""playlist_id"\s*:\s*"?(\d{6,24})"?"""),
            ImportedPlaylistPlatform.QQ to Regex(""""(?:disstid|dissid|tid)"\s*:\s*"?(\d{5,20})"?""", RegexOption.IGNORE_CASE),
            ImportedPlaylistPlatform.NETEASE to Regex(""""playlistId"\s*:\s*"?(\d{5,20})"?""", RegexOption.IGNORE_CASE)
        )

        /**
         * 从任意分享文案中提取全部合法链接（严格 ASCII，避免末尾中文粘连）。
         */
        fun extractAllUrls(rawText: String): List<String> {
            val cleaned = unescapeHtmlAndJs(rawText)
            val found = linkedSetOf<String>()
            ASCII_HTTP_URL_REGEX.findAll(cleaned).forEach { m ->
                val u = m.value.trimEnd(*TRAILING_PUNCT)
                if (u.length > 10) found.add(u)
            }
            CUSTOM_SCHEME_URL_REGEX.findAll(cleaned).forEach { m ->
                val u = m.value.trimEnd(*TRAILING_PUNCT)
                if (u.length > 10) found.add(u)
            }
            if (found.isEmpty()) {
                BARE_DOMAIN_URL_REGEX.findAll(cleaned).forEach { m ->
                    val u = "https://" + m.value.trimEnd(*TRAILING_PUNCT)
                    found.add(u)
                }
            }
            return found.toList()
        }

        fun unescapeHtmlAndJs(raw: String): String {
            return raw
                .replace("""\/""", "/")
                .replace("""\u002F""", "/", ignoreCase = true)
                .replace("""\u0026""", "&", ignoreCase = true)
                .replace("&amp;", "&", ignoreCase = true)
        }

        /**
         * 精确解析 URL query + fragment 内 `?` 后参数为全小写键 Map，
         * 杜绝 regex 误将 userid= / appid= 截断成 id=。
         */
        fun parseQueryParamsExact(url: String): Map<String, String> {
            val result = linkedMapOf<String, String>()
            fun parseQueryPart(q: String?) {
                if (q.isNullOrBlank()) return
                for (pair in q.split('&')) {
                    val eqIdx = pair.indexOf('=')
                    if (eqIdx <= 0) continue
                    val k = pair.substring(0, eqIdx).trim().lowercase()
                    val rawV = pair.substring(eqIdx + 1).trim()
                    val v = runCatching { URLDecoder.decode(rawV, "UTF-8") }.getOrDefault(rawV)
                    if (k.isNotEmpty() && v.isNotEmpty() && k !in result) {
                        result[k] = v
                    }
                }
            }

            val hashIdx = url.indexOf('#')
            val beforeHash = if (hashIdx >= 0) url.substring(0, hashIdx) else url
            val afterHash = if (hashIdx >= 0) url.substring(hashIdx + 1) else ""

            val qIdx = beforeHash.indexOf('?')
            if (qIdx >= 0) {
                parseQueryPart(beforeHash.substring(qIdx + 1))
            }
            val fragQIdx = afterHash.indexOf('?')
            if (fragQIdx >= 0) {
                parseQueryPart(afterHash.substring(fragQIdx + 1))
            }
            return result
        }

        private fun digitsOnly(v: String?): String? =
            v?.trim()?.takeIf { it.length in 5..24 && it.all(Char::isDigit) }

        /**
         * 识别单个 URL 是否已经直接包含歌单平台与精确 ID。
         */
        fun identifyPlaylistRef(url: String): ImportedPlaylistRef? {
            val clean = url.trim()
            if (clean.isEmpty()) return null
            val lower = clean.lowercase()
            val params = parseQueryParamsExact(clean)

            // 1. 自定义客户端协议（短链跳转常直接 302 到这里）
            if (lower.startsWith("orpheus://")) {
                val id = digitsOnly(params["id"])
                    ?: Regex("""orpheus://playlist/(\d{5,20})""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
                if (id != null) return ImportedPlaylistRef(ImportedPlaylistPlatform.NETEASE, id)
            }
            if (lower.startsWith("qqmusic://")) {
                val id = digitsOnly(params["disstid"])
                    ?: digitsOnly(params["tid"])
                    ?: digitsOnly(params["id"])
                    ?: Regex("""(?:disstid|tid|playlist_id|id)[=:/"]+["']?(\d{5,20})""", RegexOption.IGNORE_CASE)
                        .find(runCatching { URLDecoder.decode(clean, "UTF-8") }.getOrDefault(clean))
                        ?.groupValues?.get(1)
                if (id != null) return ImportedPlaylistRef(ImportedPlaylistPlatform.QQ, id)
            }
            if (lower.startsWith("luna://")) {
                val id = digitsOnly(params["playlist_id"])
                    ?: digitsOnly(params["id"])
                    ?: Regex("""playlist/(\d{6,24})""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
                if (id != null) return ImportedPlaylistRef(ImportedPlaylistPlatform.QISHUI, id)
            }

            // 2. 网易云音乐
            if (lower.contains("163.com") && (lower.contains("playlist") || lower.contains("songlist"))) {
                val id = digitsOnly(params["id"])
                    ?: Regex("""/playlist/(\d{5,20})""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
                if (id != null) return ImportedPlaylistRef(ImportedPlaylistPlatform.NETEASE, id)
            }

            // 3. QQ 音乐
            if (lower.contains("qq.com")) {
                val isPlaylistPath = lower.contains("playlist") ||
                    lower.contains("taoge") ||
                    lower.contains("details/") ||
                    lower.contains("disstid=") ||
                    lower.contains("tid=")
                if (isPlaylistPath) {
                    val id = digitsOnly(params["disstid"])
                        ?: digitsOnly(params["tid"])
                        ?: digitsOnly(params["id"])
                        ?: Regex("""/(?:details|playlist)/(\d{5,20})""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
                    if (id != null) return ImportedPlaylistRef(ImportedPlaylistPlatform.QQ, id)
                }
            }

            // 4. 汽水音乐
            if (lower.contains("qishui") || (lower.contains("douyin.com") && lower.contains("playlist"))) {
                val id = digitsOnly(params["playlist_id"])
                    ?: digitsOnly(params["id"])
                    ?: Regex("""/playlist/(\d{6,24})""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
                if (id != null) return ImportedPlaylistRef(ImportedPlaylistPlatform.QISHUI, id)
            }

            // 5. 酷我音乐
            if (lower.contains("kuwo.cn")) {
                val id = digitsOnly(params["pid"])
                    ?: digitsOnly(params["id"])
                    ?: Regex("""/playlist_detail/(\d{5,20})""", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
                if (id != null) return ImportedPlaylistRef(ImportedPlaylistPlatform.KUWO, id)
            }

            return null
        }

        /**
         * 按大括号平衡从 HTML 中提取指定标记后的 JSON 对象（用于汽水分享页 _ROUTER_DATA）。
         */
        fun extractBalancedJsonObject(html: String, marker: String): String? {
            val idx = html.indexOf(marker)
            if (idx < 0) return null
            val braceStart = html.indexOf('{', idx + marker.length)
            if (braceStart < 0) return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in braceStart until html.length) {
                val ch = html[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                return html.substring(braceStart, i + 1)
                            }
                        }
                    }
                }
            }
            return null
        }
    }

    suspend fun resolvePlaylistRef(rawInput: String): ImportedPlaylistRef? = withContext(Dispatchers.IO) {
        val urls = extractAllUrls(rawInput)
        // 先尝试直接匹配（零网络请求）
        for (u in urls) {
            identifyPlaylistRef(u)?.let { return@withContext it }
        }
        // 短链或页面链接逐跳跟踪（先移动端 UA，未解出自动重试桌面 UA）
        val httpCandidates = urls.filter {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }
        for (startUrl in httpCandidates) {
            followAndInspectUrl(startUrl, MOBILE_UA)?.let { return@withContext it }
            followAndInspectUrl(startUrl, DESKTOP_UA)?.let { return@withContext it }
        }
        null
    }

    private fun followAndInspectUrl(startUrl: String, userAgent: String): ImportedPlaylistRef? {
        var currentUrl = startUrl
        repeat(8) {
            identifyPlaylistRef(currentUrl)?.let { return it }
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .get()
                .build()
            val (code, location, bodyText) = runCatching {
                noRedirectClient.newCall(req).execute().use { resp ->
                    val loc = resp.header("Location")?.trim().orEmpty()
                    val body = if (resp.code in 300..399) "" else resp.body?.string()?.take(250_000).orEmpty()
                    Triple(resp.code, loc, body)
                }
            }.getOrNull() ?: return null

            if (code in 300..399 && location.isNotEmpty()) {
                val resolvedLoc = resolveLocation(currentUrl, location)
                // 命中歌单 ID 或自定义协议立刻返回，绝不让 OkHttp 对自定义协议抛异常
                identifyPlaylistRef(resolvedLoc)?.let { return it }
                if (!resolvedLoc.startsWith("http://", ignoreCase = true) &&
                    !resolvedLoc.startsWith("https://", ignoreCase = true)
                ) {
                    return null
                }
                currentUrl = resolvedLoc
            } else {
                if (bodyText.isNotEmpty()) {
                    val unescaped = unescapeHtmlAndJs(bodyText)
                    for (embedded in extractAllUrls(unescaped)) {
                        identifyPlaylistRef(embedded)?.let { return it }
                    }
                    val lowerUrl = currentUrl.lowercase()
                    for ((plat, regex) in HTML_JSON_ID_PATTERNS) {
                        val m = regex.find(unescaped)?.groupValues?.getOrNull(1) ?: continue
                        val hostMatches = when (plat) {
                            ImportedPlaylistPlatform.QISHUI -> lowerUrl.contains("douyin") || lowerUrl.contains("qishui")
                            ImportedPlaylistPlatform.QQ -> lowerUrl.contains("qq.com")
                            ImportedPlaylistPlatform.NETEASE -> lowerUrl.contains("163.com") || lowerUrl.contains("163cn")
                            ImportedPlaylistPlatform.KUWO -> lowerUrl.contains("kuwo.cn")
                        }
                        if (hostMatches) return ImportedPlaylistRef(plat, m)
                    }
                }
                return null
            }
        }
        return null
    }

    private fun resolveLocation(baseUrl: String, location: String): String {
        val loc = location.trim()
        if (loc.startsWith("http://", ignoreCase = true) ||
            loc.startsWith("https://", ignoreCase = true) ||
            loc.contains("://")
        ) {
            return loc
        }
        if (loc.startsWith("//")) return "https:$loc"
        return runCatching { URI(baseUrl).resolve(loc).toString() }.getOrDefault(loc)
    }

    suspend fun importPlaylistFromText(rawInput: String): Result<PlaylistItem> = withContext(Dispatchers.IO) {
        val clean = rawInput.trim()
        if (clean.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("请粘贴歌单分享链接或文案"))
        }
        val ref = resolvePlaylistRef(clean)
            ?: return@withContext Result.failure(
                IllegalArgumentException("未识别到有效的网易云 / QQ 音乐 / 汽水音乐 / 酷我歌单链接")
            )

        val playlist = when (ref.platform) {
            ImportedPlaylistPlatform.NETEASE -> {
                val idLong = ref.playlistId.toLongOrNull()
                    ?: return@withContext Result.failure(IllegalArgumentException("网易云歌单 ID 无效"))
                apiClient.getPlaylistDetail(idLong)
            }
            ImportedPlaylistPlatform.QQ -> {
                qqMusicService.getPlaylistDetail(ref.playlistId)
            }
            ImportedPlaylistPlatform.QISHUI -> {
                thirdPartyMusicService.getQishuiPlaylistDetailWithFallback(ref.playlistId)
            }
            ImportedPlaylistPlatform.KUWO -> {
                thirdPartyMusicService.getPlaylistDetail(
                    PlaylistItem(
                        id = ref.playlistId.toLongOrNull() ?: ref.playlistId.hashCode().toLong(),
                        thirdPartyId = ref.playlistId,
                        source = "kuwo",
                        name = "酷我歌单"
                    )
                )
            }
        }

        if (playlist == null || playlist.tracks.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("未能从${ref.platform.displayName}拉取到歌单曲目（ID: ${ref.playlistId}），请检查歌单是否公开")
            )
        }
        Result.success(playlist)
    }
}
