package com.algermusic.player.data.unblock

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.algermusic.player.data.api.JsonHelper
import com.algermusic.player.data.api.QqMusicService
import com.algermusic.player.data.api.arr
import com.algermusic.player.data.api.asObjOrNull
import com.algermusic.player.data.api.int
import com.algermusic.player.data.api.long
import com.algermusic.player.data.api.obj
import com.algermusic.player.data.api.primitiveStrOrEmpty
import com.algermusic.player.data.api.str
import com.algermusic.player.model.AlbumItem
import com.algermusic.player.model.ArtistItem
import com.algermusic.player.model.LxScriptItem
import com.algermusic.player.model.SongItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class LxMatchedUrl(
    val url: String?,
    val quality: String,
    val scriptName: String
)

sealed interface LxScriptProbeStatus {
    data class Success(val latencyMs: Long) : LxScriptProbeStatus
    data class Failed(val reason: String) : LxScriptProbeStatus
}

data class LxScriptUpdateAlert(
    val log: String,
    val updateUrl: String,
    val detectedAt: Long = System.currentTimeMillis()
)

class LxScriptUpdateNeedsBrowserException(
    val fallbackWebUrl: String,
    message: String = "该更新地址指向网页下载页，请前往浏览器下载新版脚本"
) : IllegalStateException(message)

data class LxScriptUpdateResult(
    val updatedScript: LxScriptItem,
    val previousVersion: String,
    val newVersion: String,
    val contentChanged: Boolean
)

/**
 * 落雪音源 (LX Music) JS 脚本宿主：
 * 使用独立离屏 WebView（虚拟源 https://lxhost.local/ + Web Worker 沙盒）执行自定义音源脚本，
 * lx.request 网络请求由原生 OkHttpClient 代理以绕过 CORS 限制。
 */
class LxScriptHostService(
    private val context: Context,
    private val qqMusicService: QqMusicService,
    baseClient: OkHttpClient
) {
    companion object {
        private const val HOST_URL = "https://lxhost.local/lx-host.html"
        // 与官方 lx-music-desktop / lx-music-mobile lx.request 默认 User-Agent 保持一致
        private const val LX_USER_AGENT = "lx-music-request/2.0.0"
        private const val BROWSER_PROBE_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private val KNOWN_AUDIO_CDN_HOSTS = listOf(
            "music.126.net", "stream.qqmusic.qq.com", "aqqmusic.tc.qq.com", "ws.stream.qqmusic.qq.com",
            "dl.stream.qqmusic.qq.com", "sycdn.kuwo.cn", "kuwo.cn", "kugou.com", "migu.cn",
            "aliyuncs.com", "myqcloud.com", "bilivideo.com", "ksyuncdn.com", "volces.com"
        )
        private val SCRIPT_ENDPOINT_URL_REGEX = Regex("""https?://[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+""")

        private val KNOWN_PLATFORMS = listOf("tx", "kg", "kw", "mg", "wy")
        val ALL_LX_QUALITIES = listOf(
            "master", "atmos_plus", "atmos", "hires", "flac24bit", "flac", "320k", "128k"
        )
        private val KNOWN_QUALITIES = ALL_LX_QUALITIES
        private val HTML_TAG_CLEAN = Regex("""<[^>]+>""")
        private val API_KEY_CONST_REGEX =
            Regex("""(?:const|let|var)\s+(?:API_KEY|apiKey|SECRET_KEY)\s*=\s*["']([^"']*)["']""")
        private val API_KEY_ERROR_KEYWORDS = listOf(
            "卡密", "密钥", "赞助", "鉴权", "授权", "apikey", "api_key", "token", "401", "403"
        )
        private val HEADER_TAG_URL_PATTERNS = listOf(
            "updateUrl" to Regex("""@updateUrl\s+(\S+)""", RegexOption.IGNORE_CASE),
            "downloadUrl" to Regex("""@downloadUrl\s+(\S+)""", RegexOption.IGNORE_CASE),
            "scriptUrl" to Regex("""@scriptUrl\s+(\S+)""", RegexOption.IGNORE_CASE),
            "homepage" to Regex("""@homepage\s+(\S+)""", RegexOption.IGNORE_CASE)
        )

        fun isValidHttpUrl(url: String?): Boolean {
            val clean = url?.trim().orEmpty()
            if (clean.isEmpty()) return false
            val parsed = clean.toHttpUrlOrNull() ?: return false
            return parsed.scheme.equals("http", ignoreCase = true) ||
                parsed.scheme.equals("https", ignoreCase = true)
        }

        private fun looksLikeDirectScriptUrl(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            val lower = url.lowercase()
            val path = parsed.encodedPath.lowercase()
            if (path.endsWith(".js") || path.endsWith(".mjs") || path.endsWith(".txt")) return true
            if (path.contains("/script/") || path.contains("/raw/")) return true
            val host = parsed.host.lowercase()
            if (host == "raw.githubusercontent.com" || host == "cdn.jsdelivr.net") return true
            val queryNames = parsed.queryParameterNames.map { it.lowercase() }
            if (queryNames.any { it == "key" || it == "apikey" || it == "api_key" || it == "token" }) return true
            return lower.contains(".js?") || lower.contains(".mjs?")
        }

        /**
         * 从脚本头部注释提取更新链接：依次匹配 @updateUrl、@downloadUrl、@scriptUrl、@homepage。
         * 仅对 @homepage 做直链特征校验，避免把普通项目介绍页当成脚本直链。
         */
        fun extractHeaderUpdateURL(scriptContent: String): String {
            val header = scriptContent.take(2_500)
            for ((tag, regex) in HEADER_TAG_URL_PATTERNS) {
                val matched = regex.find(header)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                    .trimEnd('*', '/', ')', ']', ',', ';')
                if (!isValidHttpUrl(matched)) continue
                if (tag == "homepage" && !looksLikeDirectScriptUrl(matched)) continue
                return matched
            }
            return ""
        }

        /**
         * 更新链接优先级（对标 iOS v1.8.35）：
         * sourceUrl > 头部注释 @updateUrl/@downloadUrl/@scriptUrl/@homepage > updateAlert.updateUrl（不做后缀预过滤）
         */
        fun effectiveUpdateURL(
            sourceUrl: String,
            scriptContent: String,
            updateAlert: LxScriptUpdateAlert?
        ): String {
            sourceUrl.trim().takeIf { isValidHttpUrl(it) }?.let { return it }
            extractHeaderUpdateURL(scriptContent).takeIf { it.isNotEmpty() }?.let { return it }
            updateAlert?.updateUrl?.trim()?.takeIf { isValidHttpUrl(it) }?.let { return it }
            return ""
        }

        fun isHtmlWebPage(text: String): Boolean {
            val head = text.trimStart().take(300).lowercase()
            return head.contains("<!doctype html") || head.contains("<html") || head.contains("<head")
        }

        fun extractInlineApiKey(scriptContent: String): String? {
            return API_KEY_CONST_REGEX.find(scriptContent)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { it.isNotEmpty() }
        }

        /**
         * 原地更新/覆盖时自动保留原有卡密：
         * 1. 旧 sourceUrl 带 ?key= 且新 URL 未带时自动拼接；
         * 2. 旧脚本存在非空内联 API_KEY 且新脚本为空占位符时自动正则回填。
         */
        fun preserveApiKeyInUpdatedScript(
            oldScript: LxScriptItem,
            newContent: String,
            newSourceUrl: String
        ): Pair<String, String> {
            var finalUrl = newSourceUrl.trim()
            val oldKeyParam = oldScript.sourceUrl.toHttpUrlOrNull()?.queryParameter("key")?.trim()
            if (!oldKeyParam.isNullOrEmpty() && finalUrl.isNotEmpty()) {
                val parsedNew = finalUrl.toHttpUrlOrNull()
                if (parsedNew != null && parsedNew.queryParameter("key").isNullOrBlank()) {
                    finalUrl = parsedNew.newBuilder()
                        .setQueryParameter("key", oldKeyParam)
                        .build()
                        .toString()
                }
            }
            var finalContent = newContent
            val oldInlineKey = extractInlineApiKey(oldScript.scriptContent)
            if (!oldInlineKey.isNullOrEmpty()) {
                finalContent = API_KEY_CONST_REGEX.replace(finalContent) { m ->
                    val existingVal = m.groupValues.getOrNull(1)?.trim().orEmpty()
                    if (existingVal.isNotEmpty()) {
                        m.value
                    } else {
                        val full = m.value
                        val quote = if (full.endsWith("'")) "'" else "\""
                        val prefix = full.substringBefore('=') + "= "
                        "$prefix$quote$oldInlineKey$quote"
                    }
                }
            }
            return finalContent to finalUrl
        }

        /**
         * 智能解码本地 SAF 导入的 .js 脚本字节（UTF-8 -> UTF-16 -> GB18030 -> ISO-8859-1），并剥离 UTF-8 BOM。
         */
        fun decodeScriptBytes(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            if (bytes.size >= 2) {
                if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                    return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE).removePrefix("\uFEFF")
                }
                if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                    return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE).removePrefix("\uFEFF")
                }
            }
            val utf8 = runCatching {
                val dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                dec.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            }.getOrNull()
            if (utf8 != null) return utf8.removePrefix("\uFEFF")
            val gb = runCatching {
                String(bytes, java.nio.charset.Charset.forName("GB18030"))
            }.getOrNull()
            return (gb ?: String(bytes, StandardCharsets.ISO_8859_1)).removePrefix("\uFEFF")
        }

        /**
         * 判断是否应为该脚本显示「填卡密 / 改卡密」按钮（免卡密公益脚本隐藏该按钮）。
         */
        fun scriptSupportsOrNeedsApiKey(script: LxScriptItem, failReason: String? = null): Boolean {
            if (API_KEY_CONST_REGEX.containsMatchIn(script.scriptContent)) return true
            val srcUrl = script.sourceUrl.lowercase()
            if (srcUrl.isNotBlank() &&
                (srcUrl.contains("key=") || srcUrl.contains("apikey=") ||
                    srcUrl.contains("api_key=") || srcUrl.contains("token="))
            ) {
                return true
            }
            val reason = failReason?.lowercase().orEmpty()
            if (reason.isNotBlank() && API_KEY_ERROR_KEYWORDS.any { reason.contains(it) }) {
                return true
            }
            return false
        }

        private val staticPlatformsCache = ConcurrentHashMap<String, List<String>>()

        /**
         * 静态提取脚本声明的平台列表（按内容指纹内存缓存，在 UI 渲染与切页时零重复正则/字符串扫描）。
         */
        fun extractStaticDeclaredPlatforms(scriptContent: String): List<String> {
            val cacheKey = "${scriptContent.length}|${scriptContent.take(64).hashCode()}|${scriptContent.takeLast(64).hashCode()}"
            return staticPlatformsCache.getOrPut(cacheKey) {
                val found = mutableListOf<String>()
                for (key in KNOWN_PLATFORMS) {
                    if (scriptContent.contains("\"$key\"", ignoreCase = true) ||
                        scriptContent.contains("'$key'", ignoreCase = true) ||
                        scriptContent.contains("$key:", ignoreCase = true)
                    ) {
                        found.add(key)
                    }
                }
                found
            }
        }

        /**
         * 计算完整音频体积下限（过滤 6s ~171KB 语音广告与 30s 试听片段）。
         */
        fun computeMinAudioBytes(expectedDurationMs: Long): Long {
            val scaledFloor = ((expectedDurationMs / 1000.0) * 4_000.0).toLong()
            return minOf(600_000L, maxOf(320_000L, scaledFloor))
        }

        fun parseLxScriptHeader(
            scriptContent: String,
            fallbackName: String = "落雪自定义音源"
        ): LxScriptItem {
            fun extractTag(tag: String, def: String): String {
                val regex = Regex("""@$tag\s+([^\r\n*]+)""", RegexOption.IGNORE_CASE)
                return regex.find(scriptContent)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { def } ?: def
            }
            return LxScriptItem(
                id = "lx_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}",
                name = extractTag("name", fallbackName),
                version = extractTag("version", "1.0.0"),
                author = extractTag("author", "LX Community"),
                description = extractTag("description", "落雪音源脚本"),
                scriptContent = scriptContent,
                enabled = true
            )
        }

        fun mapSongSourceToLxKey(songSource: String?): String = when (songSource?.lowercase().orEmpty()) {
            "qq", "tx" -> "tx"
            "kugou", "kg" -> "kg"
            "kuwo", "kw" -> "kw"
            "migu", "mg" -> "mg"
            else -> "wy"
        }

        fun mapNativeLxKeyOrNull(songSource: String?): String? = when (songSource?.lowercase().orEmpty()) {
            "netease", "wy", "" -> "wy"
            "qq", "tx" -> "tx"
            "kugou", "kg" -> "kg"
            "kuwo", "kw" -> "kw"
            "migu", "mg" -> "mg"
            else -> null
        }

        fun formatPlatformDisplayName(key: String): String = when (key.lowercase()) {
            "tx" -> "QQ音乐(tx)"
            "wy" -> "网易云(wy)"
            "kg" -> "酷狗(kg)"
            "kw" -> "酷我(kw)"
            "mg" -> "咪咕(mg)"
            else -> key
        }
    }

    private class RunnerState {
        @Volatile
        var initDeferred: CompletableDeferred<JsonElement>? = null
        @Volatile
        var sources: JsonObject? = null
        @Volatile
        var initialized: Boolean = false
        @Volatile
        var lastMusicUrl: String? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        })
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val hostInitMutex = Mutex()
    private val scriptInitMutex = Mutex()
    private val callSeq = AtomicLong(0L)

    @Volatile
    private var webView: WebView? = null
    @Volatile
    private var hostReadyDeferred: CompletableDeferred<Boolean>? = null

    private val runners = ConcurrentHashMap<String, RunnerState>()
    private val pendingCalls = ConcurrentHashMap<String, CompletableDeferred<JsonElement>>()

    fun preWarmScripts(scripts: List<LxScriptItem>) {
        val list = scripts.filter { it.enabled && it.scriptContent.isNotBlank() }
        if (list.isEmpty()) return
        scope.launch {
            if (!ensureHostReady()) return@launch
            for (script in list) {
                runCatching {
                    withTimeoutOrNull(12_000L) {
                        ensureScriptInitialized(script)
                    }
                    delay(120L)
                }
            }
        }
    }

    fun removeScriptRunner(scriptId: String) {
        if (scriptId.isBlank()) return
        runners.remove(scriptId)
        _scriptUpdateAlerts.update { it - scriptId }
        _verifiedPlatformsByScript.update { it - scriptId }
        _lastFailureReasonByScript.update { it - scriptId }
        if (webView != null) {
            postToHost(buildJsonObject {
                put("cmd", "dispose")
                put("scriptId", scriptId)
            })
        }
    }

    fun dismissUpdateAlert(scriptId: String) {
        if (scriptId.isBlank()) return
        _scriptUpdateAlerts.update { it - scriptId }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureHostReady(): Boolean {
        val currentReady = hostReadyDeferred
        if (currentReady != null && currentReady.isCompleted) {
            return runCatching { currentReady.await() }.getOrDefault(false)
        }

        val deferred = hostInitMutex.withLock {
            val existing = hostReadyDeferred
            if (existing != null) {
                existing
            } else {
                val created = CompletableDeferred<Boolean>()
                hostReadyDeferred = created
                withContext(Dispatchers.Main) {
                    runCatching {
                        val wv = WebView(context.applicationContext)
                        wv.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            allowContentAccess = false
                            allowFileAccess = false
                            @Suppress("DEPRECATION")
                            databaseEnabled = false
                        }
                        wv.addJavascriptInterface(LxJsBridge(), "AlgerLxBridge")
                        wv.webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val uri = request?.url ?: return super.shouldInterceptRequest(view, request)
                                if (!uri.host.equals("lxhost.local", ignoreCase = true)) {
                                    return super.shouldInterceptRequest(view, request)
                                }
                                val path = uri.path.orEmpty()
                                val cors = mapOf("Access-Control-Allow-Origin" to "*")
                                return when (path) {
                                    "/lx-host.html" -> WebResourceResponse(
                                        "text/html",
                                        "UTF-8",
                                        200,
                                        "OK",
                                        cors,
                                        context.assets.open("lxhost/lx-host.html")
                                    )
                                    "/lx-worker.js" -> WebResourceResponse(
                                        "application/javascript",
                                        "UTF-8",
                                        200,
                                        "OK",
                                        cors,
                                        context.assets.open("lxhost/lx-worker.js")
                                    )
                                    else -> WebResourceResponse(
                                        "text/plain",
                                        "UTF-8",
                                        404,
                                        "Not Found",
                                        cors,
                                        ByteArrayInputStream(ByteArray(0))
                                    )
                                }
                            }
                        }
                        webView = wv
                        wv.loadUrl(HOST_URL)
                    }.onFailure { ex ->
                        created.completeExceptionally(ex)
                    }
                }
                created
            }
        }

        return runCatching {
            withTimeout(15_000L) { deferred.await() }
        }.getOrDefault(false)
    }

    private inner class LxJsBridge {
        @JavascriptInterface
        fun postMessage(jsonText: String?) {
            if (jsonText.isNullOrBlank()) return
            val root = JsonHelper.parseObjectOrNull(jsonText) ?: return
            val type = root.str("type")
            val scriptId = root.str("scriptId")

            when (type) {
                "host-ready" -> {
                    hostReadyDeferred?.complete(true)
                }
                "initialized" -> {
                    val state = runners[scriptId] ?: return
                    val sourcesEl: JsonElement = root.obj("data")?.get("sources") ?: JsonObject(emptyMap())
                    state.initDeferred?.complete(sourcesEl)
                }
                "script-error" -> {
                    val state = runners[scriptId] ?: return
                    val msg = root.str("message", "脚本错误")
                    state.initDeferred?.completeExceptionally(IllegalStateException(msg))
                }
                "invoke-result" -> {
                    val callId = root.str("callId")
                    pendingCalls[callId]?.complete(root["result"] ?: JsonNull)
                }
                "invoke-error" -> {
                    val callId = root.str("callId")
                    val msg = root.str("message", "调用失败")
                    pendingCalls[callId]?.completeExceptionally(IllegalStateException(msg))
                }
                "http-request" -> {
                    scope.launch {
                        handleHttpRequest(scriptId, root)
                    }
                }
                "update-alert" -> {
                    if (scriptId.isNotBlank()) {
                        val logText = root.str("log").trim()
                        val updateUrl = root.str("updateUrl").trim()
                        if (logText.isNotEmpty() || updateUrl.isNotEmpty()) {
                            _scriptUpdateAlerts.update {
                                it + (scriptId to LxScriptUpdateAlert(
                                    log = logText.ifEmpty { "检测到新版本可用" },
                                    updateUrl = updateUrl
                                ))
                            }
                        }
                    }
                }
            }
        }
    }

    private fun postToHost(msg: JsonObject) {
        val jsonStr = msg.toString()
        val quoted = JSONObject.quote(jsonStr)
        scope.launch(Dispatchers.Main) {
            runCatching {
                webView?.evaluateJavascript(
                    "window.__algerReceiveFromHost && window.__algerReceiveFromHost($quoted);",
                    null
                )
            }
        }
    }

    private suspend fun ensureScriptInitialized(script: LxScriptItem): RunnerState? {
        if (!ensureHostReady()) return null
        val state = runners.getOrPut(script.id) { RunnerState() }
        if (state.initialized) return state

        val initDeferred: CompletableDeferred<JsonElement> = scriptInitMutex.withLock {
            if (state.initialized) return state
            val existing = state.initDeferred
            if (existing != null) {
                existing
            } else {
                val created = CompletableDeferred<JsonElement>()
                state.initDeferred = created
                val initMsg = buildJsonObject {
                    put("cmd", "init")
                    put("scriptId", script.id)
                    put("script", script.scriptContent)
                    put("scriptInfo", buildJsonObject {
                        put("name", script.name)
                        put("description", script.description)
                        put("version", script.version)
                        put("author", script.author)
                        put("homepage", script.sourceUrl)
                        put("rawScript", script.scriptContent)
                    })
                }
                postToHost(initMsg)
                created
            }
        }

        return try {
            val sourcesEl = withTimeout(10_000L) { initDeferred.await() }
            state.sources = sourcesEl.asObjOrNull()
            state.initialized = true
            state
        } catch (_: Throwable) {
            state.initDeferred = null
            null
        }
    }

    suspend fun testInitializeScript(script: LxScriptItem): Result<Pair<List<String>, String>> {
        if (script.scriptContent.isBlank()) {
            return Result.failure(IllegalArgumentException("脚本内容为空"))
        }
        removeScriptRunner(script.id)
        if (!ensureHostReady()) {
            return Result.failure(IllegalStateException("WebView JS 宿主初始化超时"))
        }
        val state = runners.getOrPut(script.id) { RunnerState() }
        val deferred = CompletableDeferred<JsonElement>()
        state.initDeferred = deferred
        postToHost(buildJsonObject {
            put("cmd", "init")
            put("scriptId", script.id)
            put("script", script.scriptContent)
            put("scriptInfo", buildJsonObject {
                put("name", script.name)
                put("description", script.description)
                put("version", script.version)
                put("author", script.author)
                put("homepage", script.sourceUrl)
                put("rawScript", script.scriptContent)
            })
        })
        return try {
            val sourcesEl = withTimeout(10_000L) { deferred.await() }
            state.sources = sourcesEl.asObjOrNull()
            state.initialized = true
            Result.success(getScriptCapabilitiesSummary(script))
        } catch (ex: Throwable) {
            state.initDeferred = null
            Result.failure(ex)
        }
    }

    private data class StaticScriptDeclaration(
        val platforms: List<String>,
        val qualities: List<String>
    )

    private val staticDeclarationCache = ConcurrentHashMap<String, StaticScriptDeclaration>()

    private fun parseStaticDeclarationCached(script: LxScriptItem): StaticScriptDeclaration {
        val content = script.scriptContent
        val cacheKey = "${script.id}|${content.length}|${content.take(64).hashCode()}|${content.takeLast(64).hashCode()}"
        return staticDeclarationCache.getOrPut(cacheKey) {
            val platforms = mutableListOf<String>()
            val qualities = mutableListOf<String>()
            for (key in KNOWN_PLATFORMS) {
                if (content.contains("\"$key\"", ignoreCase = true) ||
                    content.contains("'$key'", ignoreCase = true) ||
                    content.contains("$key:", ignoreCase = true)
                ) {
                    platforms.add(key)
                }
            }
            for (q in ALL_LX_QUALITIES) {
                if (content.contains("\"$q\"", ignoreCase = true) ||
                    content.contains("'$q'", ignoreCase = true)
                ) {
                    qualities.add(q)
                }
            }
            StaticScriptDeclaration(
                platforms = platforms.ifEmpty { listOf("tx", "wy", "kg", "kw", "mg") },
                qualities = qualities
            )
        }
    }

    fun getScriptCapabilitiesSummary(script: LxScriptItem): Pair<List<String>, String> {
        val platforms = mutableListOf<String>()
        val qualities = linkedSetOf<String>()

        val state = runners[script.id]
        val sources = if (state != null && state.initialized) state.sources else null
        if (sources != null) {
            for (key in KNOWN_PLATFORMS) {
                val cfg = sources.obj(key) ?: continue
                if (!hasArrayValue(cfg, "actions", "musicUrl")) continue
                platforms.add(key)
                for (q in KNOWN_QUALITIES) {
                    if (hasArrayValue(cfg, "qualitys", q)) qualities.add(q)
                }
            }
        } else {
            val cached = parseStaticDeclarationCached(script)
            platforms.addAll(cached.platforms)
            qualities.addAll(cached.qualities)
        }

        if (platforms.isEmpty()) {
            platforms.addAll(listOf("tx", "wy", "kg", "kw", "mg"))
        }

        val verified = _verifiedPlatformsByScript.value[script.id]
        val finalPlatforms = if (!verified.isNullOrEmpty()) verified else platforms
        val summary = when {
            "master" in qualities -> "最高超清母带 Master / Hi-Res"
            "atmos_plus" in qualities || "atmos" in qualities -> "最高杜比全景声 / Hi-Res"
            "hires" in qualities || "flac24bit" in qualities -> "最高 24bit Hi-Res / FLAC"
            "flac" in qualities -> "最高无损 FLAC / 320k"
            "320k" in qualities -> "最高极高 320k"
            else -> "Hi-Res / FLAC / 320k"
        }
        return finalPlatforms to summary
    }

    /**
     * 直接返回脚本声明的音质列表（静态声明已内存缓存，绝不在 UI 渲染帧重复扫描正则或拉起 WebView）。
     */
    fun getDeclaredQualities(script: LxScriptItem, song: SongItem? = null): List<String> {
        val state = runners[script.id]
        val sources = if (state != null && state.initialized) state.sources else null
        if (sources != null) {
            val nativeKey = song?.let { mapNativeLxKeyOrNull(it.source) }
            if (nativeKey != null) {
                val cfg = sources.obj(nativeKey)
                val qList = cfg?.arr("qualitys")?.mapNotNull { it.primitiveStrOrEmpty().takeIf(String::isNotBlank) }.orEmpty()
                if (qList.isNotEmpty()) return qList
            }
            val merged = linkedSetOf<String>()
            for (key in KNOWN_PLATFORMS) {
                sources.obj(key)?.arr("qualitys")?.forEach { el ->
                    el.primitiveStrOrEmpty().takeIf(String::isNotBlank)?.let(merged::add)
                }
            }
            if (merged.isNotEmpty()) return merged.toList()
        }
        return parseStaticDeclarationCached(script).qualities
            .ifEmpty { listOf("flac24bit", "flac", "320k", "128k") }
    }

    private val scriptHealthScore = ConcurrentHashMap<String, Int>()
    private val scriptFailStreak = ConcurrentHashMap<String, Int>()
    private val scriptCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val _scriptLatencyMs = MutableStateFlow<Map<String, Long>>(emptyMap())
    val scriptLatencyMs: StateFlow<Map<String, Long>> = _scriptLatencyMs.asStateFlow()

    private val _scriptProbeStatus = MutableStateFlow<Map<String, LxScriptProbeStatus>>(emptyMap())
    val scriptProbeStatus: StateFlow<Map<String, LxScriptProbeStatus>> = _scriptProbeStatus.asStateFlow()

    private val _scriptUpdateAlerts = MutableStateFlow<Map<String, LxScriptUpdateAlert>>(emptyMap())
    val scriptUpdateAlerts: StateFlow<Map<String, LxScriptUpdateAlert>> = _scriptUpdateAlerts.asStateFlow()

    private val _verifiedPlatformsByScript = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val verifiedPlatformsByScript: StateFlow<Map<String, List<String>>> = _verifiedPlatformsByScript.asStateFlow()

    private val _lastFailureReasonByScript = MutableStateFlow<Map<String, String>>(emptyMap())
    val lastFailureReasonByScript: StateFlow<Map<String, String>> = _lastFailureReasonByScript.asStateFlow()

    private val scriptPreferredPlatform = ConcurrentHashMap<String, String>()

    fun recordScriptLatency(scriptId: String, latencyMs: Long) {
        if (scriptId.isBlank()) return
        _scriptLatencyMs.update { it + (scriptId to latencyMs) }
    }

    /**
     * 轻量防短语音广告 / 试听拦截（OkHttp GET + Range: bytes=0-0，只读响应头后立即 close）。
     * 返回 null 表示放行；返回非空字符串表示拦截原因。
     */
    fun validateAudioStreamSize(url: String, expectedDurationMs: Long): String? {
        if (url.isBlank() || !url.startsWith("http", ignoreCase = true)) {
            return "音频链接无效"
        }
        val lower = url.lowercase()
        val probeClient = httpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_PROBE_UA)
            .header("Range", "bytes=0-0")
            .apply {
                when {
                    lower.contains("126.net") || lower.contains("163.com") -> header("Referer", "https://music.163.com/")
                    lower.contains("qq.com") || lower.contains("qqmusic") -> header("Referer", "https://y.qq.com/")
                    lower.contains("bilivideo") || lower.contains("bilibili") -> header("Referer", "https://www.bilibili.com/")
                    lower.contains("kuwo.cn") -> header("Referer", "https://www.kuwo.cn/")
                    lower.contains("kugou.com") -> header("Referer", "https://www.kugou.com/")
                    lower.contains("migu.cn") -> header("Referer", "https://music.migu.cn/")
                }
            }
            .get()
            .build()

        return try {
            probeClient.newCall(req).execute().use { resp ->
                if (resp.code == 405 || resp.code == 416) return null
                if (resp.code >= 400) return "音频链接不可用 (HTTP ${resp.code})"
                val ctype = resp.header("Content-Type").orEmpty().lowercase()
                if (ctype.contains("text/html") || ctype.contains("application/json") || ctype.startsWith("text/plain")) {
                    return "返回了错误页面而非音频流"
                }
                if (expectedDurationMs < 60_000L) return null
                val contentRange = resp.header("Content-Range")
                val rangeTotal = contentRange?.substringAfter('/')?.trim()?.toLongOrNull()
                val totalBytes = rangeTotal
                    ?: if (resp.code == 200) resp.header("Content-Length")?.toLongOrNull() ?: 0L else 0L
                if (totalBytes <= 0L) return null
                val minBytes = computeMinAudioBytes(expectedDurationMs)
                if (totalBytes < minBytes) {
                    val kb = maxOf(1L, totalBytes / 1024L)
                    return "返回了短提示音频/试听（仅 ${kb} KB），可能公益额度已用完或需赞助版卡密"
                }
                null
            }
        } catch (_: Throwable) {
            // 网络超时/严格 CDN 不误杀
            null
        }
    }

    /**
     * 全平台并发双曲探活（对标 iOS v1.8.31）：
     * 对脚本声明的所有平台（kw/kg/mg/tx/wy）并发执行双参考曲目探活并经 validateAudioStreamSize 过滤短语音广告，
     * 记录 verifiedPlatformsByScript[scriptId] 仅向 UI 暴露实测通过的平台。
     */
    suspend fun probeScriptLatency(script: LxScriptItem): Long = withContext(Dispatchers.IO) {
        clearCircuitBreaker(script.id)
        val t0 = System.currentTimeMillis()
        val state = try {
            withTimeoutOrNull(8_000L) { ensureScriptInitialized(script) }
        } catch (ex: Throwable) {
            val reason = ex.message?.takeIf(String::isNotBlank) ?: "脚本初始化失败"
            _scriptProbeStatus.update { it + (script.id to LxScriptProbeStatus.Failed(reason)) }
            _verifiedPlatformsByScript.update { it - script.id }
            recordScriptLatency(script.id, -1L)
            return@withContext -1L
        }
        val sources = state?.sources
        if (state == null || sources == null) {
            val reason = "脚本初始化超时或未声明音源"
            _scriptProbeStatus.update { it + (script.id to LxScriptProbeStatus.Failed(reason)) }
            _verifiedPlatformsByScript.update { it - script.id }
            recordScriptLatency(script.id, -1L)
            return@withContext -1L
        }

        val declaredPlatforms = KNOWN_PLATFORMS.filter { key ->
            val cfg = sources.obj(key)
            cfg != null && hasArrayValue(cfg, "actions", "musicUrl")
        }
        if (declaredPlatforms.isEmpty()) {
            val reason = "脚本未声明可用 musicUrl 平台"
            _scriptProbeStatus.update { it + (script.id to LxScriptProbeStatus.Failed(reason)) }
            _verifiedPlatformsByScript.update { it - script.id }
            recordScriptLatency(script.id, -1L)
            return@withContext -1L
        }

        val referenceSongs = listOf(
            SongItem(
                id = "186016",
                name = "晴天",
                artists = listOf(ArtistItem(name = "周杰伦")),
                album = AlbumItem(name = "叶惠美"),
                durationMs = 269_000L,
                source = "netease",
                qqSongMid = "0039MnYb0qxYhV",
                kuwoRid = "228908"
            ),
            SongItem(
                id = "185811",
                name = "稻香",
                artists = listOf(ArtistItem(name = "周杰伦")),
                album = AlbumItem(name = "魔杰座"),
                durationMs = 223_000L,
                source = "netease",
                qqSongMid = "003aAYrm3GE0Ac",
                kuwoRid = "440613"
            )
        )

        data class PlatformProbeOutcome(val platform: String, val passed: Boolean, val reason: String?)
        val outcomes = coroutineScope {
            declaredPlatforms.map { plat ->
                async(Dispatchers.IO) {
                    val cfg = sources.obj(plat) ?: return@async PlatformProbeOutcome(plat, false, "无配置")
                    var lastErr: String? = null
                    for (refSong in referenceSongs) {
                        val enriched = withTimeoutOrNull(4_500L) { ensurePlatformMeta(refSong, plat) } ?: continue
                        val qOrder = buildQualityFallbackChain(cfg, enriched, plat, "320k").take(2)
                        for (q in qOrder) {
                            val u = withTimeoutOrNull(5_500L) {
                                invokeMusicUrlOnce(script.id, state, enriched, plat, q)
                            }
                            if (u.isNullOrBlank()) {
                                lastErr = "接口返回空链接（可能需卡密或接口失效）"
                                continue
                            }
                            val reject = validateAudioStreamSize(u, refSong.durationMs)
                            if (reject == null) {
                                return@async PlatformProbeOutcome(plat, true, null)
                            } else {
                                lastErr = reject
                            }
                        }
                    }
                    PlatformProbeOutcome(plat, false, lastErr ?: "探活未通过")
                }
            }.map { it.await() }
        }

        val verified = outcomes.filter { it.passed }.map { it.platform }
        if (verified.isEmpty()) {
            val reason = outcomes.firstNotNullOfOrNull { it.reason }
                ?: "全平台探活未通过（可能接口异常或需要卡密）"
            _verifiedPlatformsByScript.update { it - script.id }
            _scriptProbeStatus.update { it + (script.id to LxScriptProbeStatus.Failed(reason)) }
            _lastFailureReasonByScript.update { it + (script.id to reason) }
            recordScriptLatency(script.id, -1L)
            return@withContext -1L
        }

        val cost = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        scriptPreferredPlatform[script.id] = verified.first()
        _verifiedPlatformsByScript.update { it + (script.id to verified) }
        _scriptProbeStatus.update { it + (script.id to LxScriptProbeStatus.Success(cost)) }
        _lastFailureReasonByScript.update { it - script.id }
        recordScriptLatency(script.id, cost)
        cost
    }

    /**
     * 在线直连更新落雪脚本（对标 iOS v1.8.35）：
     * 1. 直连目标 URL（UA: lx-music-desktop/2.0.0，FORCE_NETWORK）；
     * 2. 若主链接源码无变化且 updateAlert.updateUrl 是另一有效 URL，自动再探测一次；
     * 3. 仅当响应为 HTML 网页时抛出 LxScriptUpdateNeedsBrowserException 供 UI 弹窗跳浏览器；
     * 4. 合法 JS 原地替换，保留 id / enabled / 卡密 / 首选状态，清 alert 并重建沙盒。
     */
    suspend fun updateScriptFromUrl(
        script: LxScriptItem,
        overrideUrl: String? = null
    ): Result<LxScriptUpdateResult> = withContext(Dispatchers.IO) {
        val alert = _scriptUpdateAlerts.value[script.id]
        val primaryUrl = overrideUrl?.trim()?.takeIf { isValidHttpUrl(it) }
            ?: effectiveUpdateURL(script.sourceUrl, script.scriptContent, alert)
        if (primaryUrl.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("该脚本未绑定在线更新链接，请先绑定链接或选择本地 .js 文件覆盖"))
        }

        fun fetchScriptText(url: String): String {
            val req = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", "lx-music-desktop/2.0.0")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val rawBytes = resp.body?.bytes() ?: ByteArray(0)
                if (rawBytes.size > 5 * 1024 * 1024) {
                    throw IllegalStateException("远程脚本超过 5MB 上限")
                }
                val text = decodeScriptBytes(rawBytes)
                if (isHtmlWebPage(text)) {
                    throw LxScriptUpdateNeedsBrowserException(url)
                }
                val trimmed = text.trimStart()
                if (resp.code >= 400 || trimmed.startsWith("{")) {
                    val errMsg = JsonHelper.parseObjectOrNull(text)?.let { obj ->
                        obj.str("message").ifBlank { obj.str("msg") }
                    }?.takeIf(String::isNotBlank)
                        ?: "更新请求失败 (HTTP ${resp.code})"
                    throw IllegalStateException(errMsg)
                }
                if (trimmed.isBlank()) {
                    throw IllegalStateException("远程脚本内容为空")
                }
                return text
            }
        }

        runCatching {
            var usedUrl = primaryUrl
            var fetched = fetchScriptText(primaryUrl)
            val alertUrl = alert?.updateUrl?.trim().orEmpty()
            if (fetched.trim() == script.scriptContent.trim() &&
                isValidHttpUrl(alertUrl) &&
                !alertUrl.equals(primaryUrl, ignoreCase = true)
            ) {
                fetched = fetchScriptText(alertUrl)
                usedUrl = alertUrl
            }
            buildInPlaceUpdatedScript(script, fetched, usedUrl)
        }
    }

    /**
     * 原地覆盖更新本地/粘贴脚本内容，自动保留 id、启用态与卡密。
     */
    fun overwriteScriptContent(
        oldScript: LxScriptItem,
        rawNewContent: String,
        newSourceUrl: String? = null
    ): Result<LxScriptUpdateResult> {
        val clean = rawNewContent.trim()
        if (clean.isBlank()) {
            return Result.failure(IllegalArgumentException("新脚本内容不能为空"))
        }
        if (isHtmlWebPage(clean)) {
            return Result.failure(IllegalArgumentException("文件内容为 HTML 网页而非有效 JS 音源脚本"))
        }
        return runCatching {
            buildInPlaceUpdatedScript(oldScript, rawNewContent, newSourceUrl ?: oldScript.sourceUrl)
        }
    }

    private fun buildInPlaceUpdatedScript(
        oldScript: LxScriptItem,
        rawNewContent: String,
        candidateSourceUrl: String
    ): LxScriptUpdateResult {
        val (preservedContent, preservedUrl) = preserveApiKeyInUpdatedScript(
            oldScript = oldScript,
            newContent = rawNewContent,
            newSourceUrl = candidateSourceUrl
        )
        val parsed = parseLxScriptHeader(preservedContent, oldScript.name)
        val changed = preservedContent.trim() != oldScript.scriptContent.trim() ||
            parsed.version != oldScript.version ||
            preservedUrl != oldScript.sourceUrl
        val updated = oldScript.copy(
            name = parsed.name.ifBlank { oldScript.name },
            version = parsed.version,
            author = parsed.author,
            description = parsed.description,
            sourceUrl = preservedUrl,
            scriptContent = preservedContent
        )
        removeScriptRunner(oldScript.id)
        return LxScriptUpdateResult(
            updatedScript = updated,
            previousVersion = oldScript.version,
            newVersion = updated.version,
            contentChanged = changed
        )
    }

    /**
     * 保存/更新脚本卡密：
     * - 在线脚本：拼接 ?key= 并带官方 UA 拉取赞助版脚本（拒绝 JSON/HTML 报错响应）
     * - 本地脚本：正则替换内联 API_KEY 常量
     */
    suspend fun updateScriptApiKey(script: LxScriptItem, rawKey: String): Result<LxScriptItem> = withContext(Dispatchers.IO) {
        val trimmedKey = rawKey.trim()
        if (trimmedKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("卡密不能为空"))
        }
        if (script.sourceUrl.isNotBlank()) {
            val parsedUrl = script.sourceUrl.toHttpUrlOrNull()
                ?: return@withContext Result.failure(IllegalArgumentException("脚本来源 URL 无效"))
            val newUrl = parsedUrl.newBuilder()
                .setQueryParameter("key", trimmedKey)
                .build()
                .toString()
            return@withContext runCatching {
                val req = Request.Builder()
                    .url(newUrl)
                    .header("User-Agent", "lx-music-desktop/2.0.0")
                    .get()
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val rawBytes = resp.body?.bytes() ?: ByteArray(0)
                    val bodyText = decodeScriptBytes(rawBytes)
                    val trimmed = bodyText.trimStart()
                    if (!resp.isSuccessful || trimmed.startsWith("{") || trimmed.startsWith("<")) {
                        val errMsg = JsonHelper.parseObjectOrNull(bodyText)?.str("message")
                            ?.takeIf(String::isNotBlank)
                            ?: "服务端拒绝（HTTP ${resp.code}），请检查卡密是否有效"
                        throw IllegalStateException(errMsg)
                    }
                    val parsedHeader = parseLxScriptHeader(bodyText, script.name)
                    script.copy(
                        name = parsedHeader.name,
                        version = parsedHeader.version,
                        author = parsedHeader.author,
                        description = parsedHeader.description,
                        sourceUrl = newUrl,
                        scriptContent = bodyText
                    )
                }
            }
        }
        // 本地脚本：替换内联 API_KEY / apiKey / SECRET_KEY
        val updatedContent = API_KEY_CONST_REGEX.replace(script.scriptContent) { m ->
            val full = m.value
            val quote = if (full.endsWith("'")) "'" else "\""
            val prefix = full.substringBefore('=') + "= "
            "$prefix$quote$trimmedKey$quote"
        }
        Result.success(script.copy(scriptContent = updatedContent))
    }

    fun clearCircuitBreaker(scriptId: String) {
        if (scriptId.isBlank()) return
        scriptCooldownUntilMs.remove(scriptId)
        scriptFailStreak[scriptId] = 0
    }

    fun isCircuitBroken(scriptId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        return (scriptCooldownUntilMs[scriptId] ?: 0L) > nowMs
    }

    private fun lxQualityRank(quality: String, url: String): Int {
        val q = quality.lowercase()
        return when {
            q == "master" -> 7
            q == "atmos_plus" || q == "atmos" -> 6
            q == "hires" || q == "flac24bit" -> 5
            q == "flac" || url.contains(".flac", ignoreCase = true) -> 4
            q == "320k" || url.contains("M800", ignoreCase = true) -> 3
            q == "192k" -> 2
            else -> 1
        }
    }

    internal fun recordScriptOutcome(scriptId: String, success: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (success) {
            scriptFailStreak[scriptId] = 0
            scriptCooldownUntilMs.remove(scriptId)
            val prev = scriptHealthScore[scriptId] ?: 0
            scriptHealthScore[scriptId] = (prev + 2).coerceAtMost(20)
        } else {
            val streak = (scriptFailStreak[scriptId] ?: 0) + 1
            scriptFailStreak[scriptId] = streak
            val prev = scriptHealthScore[scriptId] ?: 0
            scriptHealthScore[scriptId] = (prev - 2).coerceAtLeast(-20)
            // 10 分钟熔断器（600s）：脚本报错、超时、返回试听语音广告或不可用时立即熔断，避免切歌重复撞墙
            scriptCooldownUntilMs[scriptId] = nowMs + 600_000L
        }
    }

    internal fun selectWaveCandidates(
        allScripts: List<LxScriptItem>,
        activeScriptId: String?,
        nowMs: Long = System.currentTimeMillis()
    ): List<LxScriptItem> {
        val enabled = allScripts.filter { it.enabled && it.scriptContent.isNotBlank() }
        if (enabled.isEmpty()) return emptyList()
        val comparator = compareByDescending<LxScriptItem> { !activeScriptId.isNullOrBlank() && it.id == activeScriptId }
            .thenByDescending { scriptHealthScore[it.id] ?: 0 }
            .thenBy { _scriptLatencyMs.value[it.id] ?: Long.MAX_VALUE }
        val healthy = enabled.filter { !isCircuitBroken(it.id, nowMs) }.sortedWith(comparator)
        if (healthy.isNotEmpty()) return healthy
        // 仅当全部脚本均处于熔断期时，放行排序前 2 名作为兜底重试
        return enabled.sortedWith(comparator).take(2)
    }

    suspend fun getMusicUrlFromScripts(
        allScripts: List<LxScriptItem>,
        activeScriptId: String?,
        song: SongItem,
        preferQuality: String,
        urlValidator: (suspend (String) -> Boolean)? = null
    ): LxMatchedUrl? {
        val candidates = selectWaveCandidates(allScripts, activeScriptId)
        if (candidates.isEmpty()) return null

        val wantsLossless = preferQuality.startsWith("flac", ignoreCase = true) ||
            preferQuality.equals("hires", ignoreCase = true) ||
            preferQuality.equals("master", ignoreCase = true)
        val wantsHigh = preferQuality.equals("320k", ignoreCase = true)
        var bestFallback: LxMatchedUrl? = null
        var bestFallbackRank = -1
        // Top-3 并发分波竞速：第 1 波前 3 个最快健康脚本，未命中再第 2 波 4~6 号，避免一次风暴压垮限流
        val waveConcurrency = 3
        val matchStartMs = System.currentTimeMillis()

        for (wave in candidates.take(6).chunked(waveConcurrency)) {
            val waveJob = SupervisorJob()
            val waveScope = CoroutineScope(waveJob + Dispatchers.IO)
            val result = try {
                val pending = wave.map { s ->
                    waveScope.async {
                        val r = evaluateSingleScript(s, song, preferQuality, urlValidator)
                        recordScriptOutcome(s.id, !r?.url.isNullOrBlank())
                        r
                    }
                }.toMutableList()

                var graceDeadlineMs = Long.MAX_VALUE
                var hit: LxMatchedUrl? = null

                while (pending.isNotEmpty()) {
                    val remaining = graceDeadlineMs - System.currentTimeMillis()
                    if (remaining <= 0L) break

                    val selected: Pair<Deferred<LxMatchedUrl?>, LxMatchedUrl?>? =
                        if (graceDeadlineMs == Long.MAX_VALUE) {
                            select {
                                pending.forEach { d -> d.onAwait { res -> d to res } }
                            }
                        } else {
                            withTimeoutOrNull(remaining) {
                                select {
                                    pending.forEach { d -> d.onAwait { res -> d to res } }
                                }
                            }
                        }

                    if (selected == null) break
                    val (finished, res) = selected
                    pending.remove(finished)

                    val url = res?.url.orEmpty()
                    if (url.isBlank()) continue

                    val rank = lxQualityRank(res!!.quality, url)
                    val isLossless = rank >= 4
                    val isHighOrBetter = rank >= 3
                    val meets = when {
                        wantsLossless -> isLossless
                        wantsHigh -> isHighOrBetter
                        else -> true
                    }
                    if (meets) {
                        hit = res
                        android.util.Log.i("UnblockTrace", "lx win script=${res.scriptName} q=${res.quality} cost=${System.currentTimeMillis() - matchStartMs}ms")
                        break
                    }
                    if (rank > bestFallbackRank) {
                        bestFallback = res
                        bestFallbackRank = rank
                    }
                    if (graceDeadlineMs == Long.MAX_VALUE && pending.isNotEmpty()) {
                        graceDeadlineMs = System.currentTimeMillis() + 1_200L
                    }
                }
                hit
            } finally {
                waveJob.cancel()
            }
            if (result != null) return result
        }
        return bestFallback
    }

    suspend fun getMusicUrlFromSingleScript(
        script: LxScriptItem,
        song: SongItem,
        preferQuality: String,
        urlValidator: (suspend (String) -> Boolean)? = null
    ): LxMatchedUrl? {
        if (script.scriptContent.isBlank()) return null
        clearCircuitBreaker(script.id)
        return evaluateSingleScript(
            script = script,
            song = song,
            preferQuality = preferQuality,
            urlValidator = urlValidator,
            forceCrossPlatform = true
        )
    }

    private suspend fun evaluateSingleScript(
        script: LxScriptItem,
        song: SongItem,
        preferQuality: String,
        urlValidator: (suspend (String) -> Boolean)?,
        forceCrossPlatform: Boolean = false
    ): LxMatchedUrl? {
        val (url, quality) = getMusicUrlForScript(script, song, preferQuality, forceCrossPlatform)
        if (url.isNullOrBlank()) {
            // 单首 404 不把整份已通过探活的脚本标为 Failed，只记录精确失败原因
            _lastFailureReasonByScript.update {
                it + (script.id to "《${song.name}》在该脚本内暂无可用版权直链")
            }
            return null
        }
        val sizeReject = validateAudioStreamSize(url, song.durationMs)
        if (sizeReject != null) {
            _lastFailureReasonByScript.update { it + (script.id to sizeReject) }
            if (sizeReject.contains("广告") || sizeReject.contains("试听")) {
                _scriptProbeStatus.update { it + (script.id to LxScriptProbeStatus.Failed(sizeReject)) }
            }
            return null
        }
        if (urlValidator != null && !urlValidator(url)) return null
        _lastFailureReasonByScript.update { it - script.id }
        return LxMatchedUrl(url = url, quality = quality, scriptName = script.name)
    }

    private suspend fun getMusicUrlForScript(
        script: LxScriptItem,
        song: SongItem,
        preferQuality: String,
        forceCrossPlatform: Boolean = false
    ): Pair<String?, String> {
        val state = ensureScriptInitialized(script) ?: return null to ""
        val sources = state.sources ?: return null to ""
        val nativeLxSource = mapNativeLxKeyOrNull(song.source)?.takeIf {
            it != "wy" || song.numericId > 0L
        }
        val wantsLossless = preferQuality.startsWith("flac", ignoreCase = true)

        val preferredPlat = scriptPreferredPlatform[script.id]
        val verifiedPlats = _verifiedPlatformsByScript.value[script.id].orEmpty().toSet()
        data class Candidate(val key: String, val cfg: JsonObject, val score: Int)
        val candidates = mutableListOf<Candidate>()
        for (key in KNOWN_PLATFORMS) {
            val cfg = sources.obj(key) ?: continue
            if (!hasArrayValue(cfg, "actions", "musicUrl")) continue
            var score = 0
            if (verifiedPlats.isNotEmpty() && key in verifiedPlats) score += 160
            if (preferredPlat != null && key == preferredPlat) score += 120
            if (nativeLxSource != null && key == nativeLxSource) score += 100
            if (hasArrayValue(cfg, "qualitys", "flac24bit")) score += 30
            else if (hasArrayValue(cfg, "qualitys", "flac")) score += 20
            else if (hasArrayValue(cfg, "qualitys", "320k")) score += 10
            // 非原生平台（如汽水/本地曲目）优先偏向无损命中率最高的 wy 与 tx
            if (nativeLxSource == null && (key == "tx" || key == "wy")) score += 15
            if (nativeLxSource == "wy" && key == "wy" &&
                (hasArrayValue(cfg, "qualitys", "flac") || hasArrayValue(cfg, "qualitys", "flac24bit"))
            ) {
                score += 15
            }
            candidates.add(Candidate(key, cfg, score))
        }
        if (candidates.isEmpty()) return null to ""

        val topCandidates = if (forceCrossPlatform) {
            candidates.sortedByDescending { it.score }
        } else {
            candidates.sortedByDescending { it.score }.take(3)
        }

        suspend fun queryOnePlatform(source: String, srcCfg: JsonObject): Pair<String, String>? {
            val enrichedSong = ensurePlatformMeta(song, source) ?: return null
            val qualityOrder = buildQualityFallbackChain(srcCfg, enrichedSong, source, preferQuality).take(3)
            if (qualityOrder.isEmpty()) return null

            // 当目标为 flac24bit 且同时支持 flac 时并发竞速：flac 秒出后最多等 600ms 给 flac24bit，绝不干等 5.5s
            if (qualityOrder.size == 2 && qualityOrder[0] == "flac24bit" && qualityOrder[1] == "flac") {
                val qJob = SupervisorJob()
                val qScope = CoroutineScope(qJob + Dispatchers.IO)
                try {
                    val hiDef = qScope.async { invokeMusicUrlOnce(script.id, state, enrichedSong, source, "flac24bit") }
                    val flacDef = qScope.async { invokeMusicUrlOnce(script.id, state, enrichedSong, source, "flac") }
                    val (firstQ, firstUrl, otherDef) = select {
                        hiDef.onAwait { u -> Triple("flac24bit", u, flacDef) }
                        flacDef.onAwait { u -> Triple("flac", u, hiDef) }
                    }
                    if (!firstUrl.isNullOrBlank()) {
                        if (firstQ == "flac24bit") return firstUrl to "flac24bit"
                        val hiUrl = withTimeoutOrNull(600L) { otherDef.await() }
                        return if (!hiUrl.isNullOrBlank()) hiUrl to "flac24bit" else firstUrl to "flac"
                    }
                    val secondUrl = otherDef.await()
                    val secondQ = if (firstQ == "flac24bit") "flac" else "flac24bit"
                    return if (!secondUrl.isNullOrBlank()) secondUrl to secondQ else null
                } finally {
                    qJob.cancel()
                }
            }

            for (quality in qualityOrder) {
                val url = invokeMusicUrlOnce(script.id, state, enrichedSong, source, quality)
                if (!url.isNullOrBlank()) return url to quality
            }
            return null
        }

        // Top 2 平台并发竞速（例如 wy 与 tx 同时起跑），避免主平台失败拖慢 5~11 秒才尝试 QQ/酷我
        if (topCandidates.size == 1) {
            val only = topCandidates[0]
            val res = queryOnePlatform(only.key, only.cfg)
            if (res != null) {
                scriptPreferredPlatform[script.id] = only.key
                return res
            }
            return null to ""
        }

        val platJob = SupervisorJob()
        val platScope = CoroutineScope(platJob + Dispatchers.IO)
        return try {
            val pending = topCandidates.map { cand ->
                platScope.async {
                    val res = queryOnePlatform(cand.key, cand.cfg)
                    if (res != null) Triple(cand.key, res.first, res.second) else null
                }
            }.toMutableList()
            var fallback: Pair<String, String>? = null
            while (pending.isNotEmpty()) {
                val (finished, hit) = select {
                    pending.forEach { d -> d.onAwait { r -> d to r } }
                }
                pending.remove(finished)
                if (hit == null) continue
                val (srcKey, url, quality) = hit
                scriptPreferredPlatform[script.id] = srcKey
                val gotLossless = quality.startsWith("flac", ignoreCase = true) ||
                    url.contains(".flac", ignoreCase = true)
                val wantsHigh = preferQuality.equals("320k", ignoreCase = true)
                val gotHighOrBetter = gotLossless || quality.equals("320k", ignoreCase = true) ||
                    url.contains("M800", ignoreCase = true)
                val meets = when {
                    wantsLossless -> gotLossless
                    wantsHigh -> gotHighOrBetter
                    else -> true
                }
                if (meets) return url to quality
                if (fallback == null) fallback = url to quality
            }
            fallback ?: (null to "")
        } finally {
            platJob.cancel()
        }
    }

    private suspend fun invokeMusicUrlOnce(
        scriptId: String,
        state: RunnerState,
        song: SongItem,
        source: String,
        quality: String
    ): String? {
        val payload = buildJsonObject {
            put("source", source)
            put("action", "musicUrl")
            put("info", buildJsonObject {
                put("type", quality)
                put("musicInfo", buildMusicInfo(song, source, quality))
            })
        }

        val callId = "call_${callSeq.incrementAndGet()}"
        val deferred = CompletableDeferred<JsonElement>()
        pendingCalls[callId] = deferred
        val invokeStartMs = System.currentTimeMillis()
        val result: JsonElement = try {
            postToHost(buildJsonObject {
                put("cmd", "invoke")
                put("scriptId", scriptId)
                put("callId", callId)
                put("payload", payload)
            })
            withTimeout(10_000L) { deferred.await() }
        } catch (_: Throwable) {
            return null
        } finally {
            pendingCalls.remove(callId)
        }
        recordScriptLatency(scriptId, (System.currentTimeMillis() - invokeStartMs).coerceAtLeast(1L))

        var url: String? = when (result) {
            is JsonPrimitive -> result.primitiveStrOrEmpty()
            is JsonObject -> result.str("url").ifBlank { result.str("data") }
            else -> null
        }
        if (url.isNullOrBlank()) {
            url = state.lastMusicUrl
        }
        state.lastMusicUrl = null
        if (url.isNullOrBlank() || !url.startsWith("http", ignoreCase = true)) {
            return null
        }
        return resolveAudioUrl(url)
    }

    private fun handleHttpRequest(scriptId: String, msg: JsonObject) {
        val requestId = msg.str("requestId")
        val url = msg.str("url")
        val options = msg.obj("options")

        var responseObj: JsonObject? = null
        var bodyElement: JsonElement = JsonNull
        var errorMsg: String? = null

        try {
            val method = options?.str("method")?.uppercase()?.ifBlank { "GET" } ?: "GET"
            val rawTimeout = options?.int("timeout", 10_000) ?: 10_000
            val timeoutMs = (if (rawTimeout in 1..60) rawTimeout * 1000 else rawTimeout).coerceIn(3_000, 30_000)
            val followMax = options?.int("follow_max", -1) ?: -1

            val reqBuilder = Request.Builder().url(url.trim())
            var contentType: String? = null
            var hasUa = false

            options?.obj("headers")?.forEach { (k, v) ->
                val cleanKey = k.trim()
                val valStr = v.primitiveStrOrEmpty().replace("\r", "").replace("\n", "").trim()
                if (cleanKey.isBlank()) return@forEach
                if (cleanKey.equals("Content-Type", ignoreCase = true)) {
                    contentType = valStr
                    if (method == "GET" || method == "HEAD") {
                        runCatching { reqBuilder.header(cleanKey, valStr) }
                    }
                } else {
                    if (cleanKey.equals("User-Agent", ignoreCase = true)) hasUa = true
                    runCatching { reqBuilder.header(cleanKey, valStr) }
                }
            }
            if (!hasUa) {
                reqBuilder.header("User-Agent", LX_USER_AGENT)
            }

            var requestBody: RequestBody? = null
            if (options != null) {
                val rawBody = options["body"]
                val formObj = options.obj("form")
                val formDataObj = options.obj("formData")
                when {
                    rawBody != null && rawBody !is JsonNull -> {
                        val isJson = rawBody !is JsonPrimitive || !rawBody.isString
                        val text = if (rawBody is JsonPrimitive && rawBody.isString) rawBody.content else rawBody.toString()
                        val mediaType = (contentType ?: if (isJson) "application/json" else "text/plain").toMediaTypeOrNull()
                        requestBody = text.toRequestBody(mediaType)
                    }
                    formObj != null -> {
                        val fb = FormBody.Builder()
                        formObj.forEach { (k, v) -> fb.add(k, v.primitiveStrOrEmpty()) }
                        requestBody = fb.build()
                    }
                    formDataObj != null -> {
                        val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
                        formDataObj.forEach { (k, v) -> mp.addFormDataPart(k, v.primitiveStrOrEmpty()) }
                        requestBody = mp.build()
                    }
                }
            }

            if (method == "GET" || method == "HEAD") {
                reqBuilder.method(method, null)
            } else {
                reqBuilder.method(method, requestBody ?: ByteArray(0).toRequestBody(null))
            }

            val perCallClient = httpClient.newBuilder()
                .connectTimeout(minOf(timeoutMs.toLong(), 8_000L), TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .apply {
                    if (followMax == 0) {
                        followRedirects(false)
                        followSslRedirects(false)
                    }
                }
                .build()

            val httpStartMs = System.currentTimeMillis()
            perCallClient.newCall(reqBuilder.build()).execute().use { resp ->
                recordScriptLatency(scriptId, (System.currentTimeMillis() - httpStartMs).coerceAtLeast(1L))
                val raw = resp.body?.string().orEmpty()
                val trimmed = raw.trimStart()
                bodyElement = if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
                    JsonHelper.parseElementOrNull(raw) ?: JsonPrimitive(raw)
                } else {
                    JsonPrimitive(raw)
                }

                (bodyElement as? JsonObject)?.str("url")?.takeIf(String::isNotBlank)?.let { bu ->
                    runners[scriptId]?.lastMusicUrl = bu
                }

                val headerObj = buildJsonObject {
                    for (name in resp.headers.names()) {
                        put(name.lowercase(), resp.headers(name).joinToString(", "))
                    }
                }

                responseObj = buildJsonObject {
                    put("statusCode", resp.code)
                    put("statusMessage", resp.message)
                    put("headers", headerObj)
                    put("body", bodyElement)
                    put("raw", raw)
                }
            }
        } catch (ex: Throwable) {
            errorMsg = ex.message ?: "HTTP request failed"
        }

        val reply = buildJsonObject {
            put("cmd", "http-response")
            put("scriptId", scriptId)
            put("requestId", requestId)
            if (responseObj != null) put("response", responseObj!!)
            put("body", bodyElement)
            if (!errorMsg.isNullOrBlank()) put("error", errorMsg!!)
        }
        postToHost(reply)
    }

    private suspend fun resolveAudioUrl(url: String): String? = withContext(Dispatchers.IO) {
        if (com.algermusic.player.model.AudioFormatSupport.isSupportedAudioFilename(url)) {
            return@withContext url
        }
        val lower = url.lowercase()
        if (KNOWN_AUDIO_CDN_HOSTS.any { lower.contains(it) }) {
            return@withContext url
        }
        runCatching {
            val probeClient = httpClient.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", BROWSER_PROBE_UA)
                .header("Range", "bytes=0-2047")
                .get()
                .build()
            probeClient.newCall(req).execute().use { resp ->
                // 403/405/416 可能是防盗链或一次性签名流，不误杀，直接交由播放器尝试
                if (resp.code == 403 || resp.code == 405 || resp.code == 416) return@withContext url
                if (!resp.isSuccessful) return@withContext null
                val ctype = resp.header("Content-Type").orEmpty().lowercase()
                if (ctype.startsWith("audio") || ctype.contains("octet-stream")) {
                    return@withContext url
                }
                if (ctype.contains("json") || ctype.startsWith("text")) {
                    val text = resp.body?.string().orEmpty()
                    val obj = JsonHelper.parseObjectOrNull(text) ?: return@withContext url
                    val direct = obj.str("url").ifBlank {
                        (obj["data"] as? JsonPrimitive)?.content.orEmpty()
                    }.ifBlank {
                        obj.obj("data")?.str("url").orEmpty()
                    }
                    return@withContext direct.takeIf { it.startsWith("http", ignoreCase = true) } ?: url
                }
                url
            }
        }.getOrElse { url }
    }

    // ==================== 跨源歌曲元数据补齐 ====================

    private data class CachedPlatformMeta(val song: SongItem?, val cachedAtMs: Long)
    private val platformMetaCache = ConcurrentHashMap<String, CachedPlatformMeta>()
    private val platformMetaInFlight = ConcurrentHashMap<String, CompletableDeferred<SongItem?>>()

    private suspend fun ensurePlatformMeta(song: SongItem, lxSourceKey: String): SongItem? {
        when (lxSourceKey) {
            "wy" -> if (song.numericId > 0L) return song
            "tx" -> if (!song.qqSongMid.isNullOrBlank()) return song
            "kg" -> if (!song.kugouHash.isNullOrBlank() ||
                !song.kugou320Hash.isNullOrBlank() ||
                !song.kugouSqHash.isNullOrBlank() ||
                !song.kugouResHash.isNullOrBlank()
            ) return song
            "kw" -> if (!song.kuwoRid.isNullOrBlank()) return song
            "mg" -> if (!song.miguCopyrightId.isNullOrBlank()) return song
            else -> return null
        }

        val cacheKey = "${song.id}|$lxSourceKey"
        val now = System.currentTimeMillis()
        platformMetaCache[cacheKey]?.let { cached ->
            if (now - cached.cachedAtMs < 10 * 60_000L) return cached.song
        }

        val keyword = "${song.name} ${song.artistText}".replace("未知歌手", "").trim()
        if (keyword.isBlank()) return null

        // 并发合并（Single-Flight）：12 个脚本同时为汽水/外部歌曲搜索同一目标平台时只发 1 次 HTTP 请求，彻底消除 OkHttp 队列拥塞
        val myDeferred = CompletableDeferred<SongItem?>()
        val existingDeferred = platformMetaInFlight.putIfAbsent(cacheKey, myDeferred)
        if (existingDeferred != null) {
            return runCatching { withTimeoutOrNull(4_500L) { existingDeferred.await() } }.getOrNull()
        }

        return try {
            val candidates: List<SongItem> = withTimeoutOrNull(4_000L) {
                when (lxSourceKey) {
                    "wy" -> searchNeteaseForMeta(keyword)
                    "tx" -> qqMusicService.searchSongs(keyword, page = 1, pageSize = 6)
                    "kg" -> searchKugouForMeta(keyword)
                    "kw" -> searchKuwoForMeta(keyword)
                    "mg" -> searchMiguForMeta(keyword)
                    else -> emptyList()
                }
            }.orEmpty()
            val matched = pickBestMatch(candidates, song)
            val enriched = if (matched == null) {
                null
            } else {
                when (lxSourceKey) {
                    "wy" -> if (matched.numericId > 0L) song.copy(id = matched.id) else null
                    "tx" -> if (!matched.qqSongMid.isNullOrBlank()) {
                        song.copy(qqSongMid = matched.qqSongMid, qqSongId = matched.qqSongId)
                    } else null
                    "kg" -> {
                        val hasAnyHash = !matched.kugouHash.isNullOrBlank() ||
                            !matched.kugou320Hash.isNullOrBlank() ||
                            !matched.kugouSqHash.isNullOrBlank() ||
                            !matched.kugouResHash.isNullOrBlank()
                        if (hasAnyHash) {
                            song.copy(
                                kugouHash = matched.kugouHash,
                                kugou320Hash = matched.kugou320Hash,
                                kugouSqHash = matched.kugouSqHash,
                                kugouResHash = matched.kugouResHash,
                                kugouAlbumId = matched.kugouAlbumId
                            )
                        } else null
                    }
                    "kw" -> if (!matched.kuwoRid.isNullOrBlank()) song.copy(kuwoRid = matched.kuwoRid) else null
                    "mg" -> if (!matched.miguCopyrightId.isNullOrBlank()) {
                        song.copy(
                            miguCopyrightId = matched.miguCopyrightId,
                            miguContentId = matched.miguContentId,
                            miguLrcUrl = song.miguLrcUrl ?: matched.miguLrcUrl
                        )
                    } else null
                    else -> null
                }
            }
            platformMetaCache[cacheKey] = CachedPlatformMeta(enriched, System.currentTimeMillis())
            myDeferred.complete(enriched)
            enriched
        } catch (t: Throwable) {
            myDeferred.complete(null)
            null
        } finally {
            platformMetaInFlight.remove(cacheKey, myDeferred)
        }
    }

    private suspend fun searchNeteaseForMeta(keyword: String): List<SongItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<SongItem>()
        runCatching {
            val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name())
            val url = "https://music.163.com/api/cloudsearch/pc?s=$encoded&type=1&limit=6&offset=0"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", LX_USER_AGENT)
                .header("Referer", "https://music.163.com/")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val doc = JsonHelper.parseObjectOrNull(resp.body?.string()) ?: return@use
                doc.obj("result")?.arr("songs")?.forEach { el ->
                    val item = el.asObjOrNull() ?: return@forEach
                    val id = item.long("id", 0L)
                    val name = item.str("name")
                    if (id <= 0L || name.isBlank()) return@forEach
                    val artists = item.arr("ar")?.mapNotNull { a ->
                        a.asObjOrNull()?.str("name")?.takeIf(String::isNotBlank)?.let { ArtistItem(name = it) }
                    }.orEmpty()
                    val durMs = item.long("dt", 0L)
                    list.add(
                        SongItem(
                            id = id.toString(),
                            name = name,
                            artists = artists,
                            durationMs = durMs,
                            source = "netease"
                        )
                    )
                }
            }
        }
        list
    }

    private fun normalizeMatchStr(raw: String?): String =
        raw.orEmpty()
            .lowercase()
            .replace(Regex("""[\s\-_()（）\[\]【】·.,，、/\\:：'"!?！？]+"""), "")

    private fun coreTitleStr(raw: String?): String =
        raw.orEmpty()
            .replace(Regex("""[\(（\[【].*?[\)）\]】]"""), "")
            .let { normalizeMatchStr(it) }

    private fun isUnwantedVariant(candName: String, targetName: String): Boolean {
        val cLow = candName.lowercase()
        val tLow = targetName.lowercase()
        val badWords = listOf("伴奏", "纯音乐", "铃声", "instrumental", "karaoke", "ktv")
        return badWords.any { w -> cLow.contains(w) && !tLow.contains(w) }
    }

    private fun pickBestMatch(candidates: List<SongItem>, target: SongItem): SongItem? {
        if (candidates.isEmpty()) return null
        val targetFull = normalizeMatchStr(target.name)
        val targetCore = coreTitleStr(target.name).ifBlank { targetFull }
        if (targetFull.isBlank()) return null

        val targetArtists = target.artists
            .map { normalizeMatchStr(it.name) }
            .filter { it.isNotBlank() && it != "未知歌手" && it != "unknown" }

        var best: SongItem? = null
        var bestScore = 0

        for (c in candidates) {
            if (isUnwantedVariant(c.name, target.name)) continue
            val cFull = normalizeMatchStr(c.name)
            val cCore = coreTitleStr(c.name).ifBlank { cFull }
            if (cFull.isBlank()) continue

            // 1. 歌名匹配校验（无实质歌名匹配直接拒绝，杜绝错歌）
            val nameScore = when {
                cFull == targetFull -> 100
                targetCore.length >= 2 && cCore == targetCore -> 85
                targetCore.length >= 3 && (cFull.contains(targetCore) || targetCore.contains(cCore)) -> 60
                targetFull.length >= 2 && (cFull.contains(targetFull) || targetFull.contains(cFull)) -> 55
                else -> 0
            }
            if (nameScore <= 0) continue

            // 2. 时长偏差强校验（防止 3 分钟歌曲与 60 分钟串烧/片段错配）
            var durationScore = 0
            if (c.durationMs > 20_000L && target.durationMs > 20_000L) {
                val diff = kotlin.math.abs(c.durationMs - target.durationMs)
                val maxAllowedDiff = maxOf(25_000L, target.durationMs / 4L)
                if (diff > maxAllowedDiff) continue
                durationScore = when {
                    diff <= 3_000L -> 25
                    diff <= 8_000L -> 15
                    diff <= 15_000L -> 5
                    else -> -10
                }
            }

            // 3. 歌手匹配校验
            val cArtist = normalizeMatchStr(c.artistText)
            val artistMatched = targetArtists.isEmpty() || targetArtists.any { ta ->
                cArtist.contains(ta) || ta.contains(cArtist)
            }
            val artistScore = when {
                targetArtists.isEmpty() -> 10
                artistMatched -> 45
                nameScore >= 100 && durationScore >= 15 -> 0 // 歌名完全一致且时长吻合，允许合作歌手写法差异
                else -> -50
            }

            val total = nameScore + artistScore + durationScore
            if (total >= 70 && total > bestScore) {
                bestScore = total
                best = c
            }
        }
        return best
    }

    private suspend fun searchKugouForMeta(keyword: String): List<SongItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<SongItem>()
        runCatching {
            val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name()).replace("+", "%20")
            val url =
                "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=$encoded&page=1&pagesize=6&showtype=1"
            val req = Request.Builder().url(url).header("User-Agent", LX_USER_AGENT).get().build()
            httpClient.newCall(req).execute().use { resp ->
                val doc = JsonHelper.parseObjectOrNull(resp.body?.string()) ?: return@use
                doc.obj("data")?.arr("info")?.forEach { el ->
                    val item = el.asObjOrNull() ?: return@forEach
                    val stdHash = item.str("hash").takeIf(String::isNotBlank)
                    val hqHash = item.str("320hash").takeIf(String::isNotBlank)
                    val sqHash = item.str("sqhash", "SQFileHash").takeIf(String::isNotBlank)
                    val resHash = item.str("ResFileHash", "reshash").ifBlank { item.str("hash_super") }
                        .takeIf(String::isNotBlank)
                    val primary = sqHash ?: hqHash ?: stdHash ?: return@forEach
                    val name = item.str("songname").ifBlank { item.str("filename").substringAfter(" - ") }
                    val singer = item.str("singername").ifBlank { item.str("filename").substringBefore(" - ", "") }
                    list.add(
                        SongItem(
                            id = "kg_${primary.lowercase()}",
                            name = name,
                            artists = singer.split('、', '/', ',').filter(String::isNotBlank)
                                .map { ArtistItem(name = it.trim()) },
                            durationMs = item.long("duration") * 1000L,
                            source = "kugou",
                            kugouHash = stdHash,
                            kugou320Hash = hqHash,
                            kugouSqHash = sqHash,
                            kugouResHash = resHash,
                            kugouAlbumId = item.str("album_id").takeIf(String::isNotBlank)
                        )
                    )
                }
            }
        }
        list
    }

    private suspend fun searchKuwoForMeta(keyword: String): List<SongItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<SongItem>()
        runCatching {
            val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name()).replace("+", "%20")
            val url =
                "http://search.kuwo.cn/r.s?client=kt&all=$encoded&pn=0&rn=6&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1"
            val req = Request.Builder().url(url).header("User-Agent", LX_USER_AGENT).get().build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string()?.replace('\'', '"') ?: return@use
                val doc = JsonHelper.parseObjectOrNull(raw) ?: return@use
                doc.arr("abslist")?.forEach { el ->
                    val item = el.asObjOrNull() ?: return@forEach
                    val rid = item.str("DC_TARGETID").ifBlank {
                        item.str("MUSICRID").replace("MUSIC_", "", ignoreCase = true)
                    }
                    val name = QqMusicService.htmlUnescape(item.str("SONGNAME").ifBlank { item.str("NAME") })
                    if (rid.isBlank() || name.isBlank()) return@forEach
                    val artist = QqMusicService.htmlUnescape(item.str("ARTIST"))
                    list.add(
                        SongItem(
                            id = "kw_$rid",
                            name = name,
                            artists = artist.split('&', '/', ',').filter(String::isNotBlank)
                                .map { ArtistItem(name = it.trim()) },
                            durationMs = item.long("DURATION") * 1000L,
                            source = "kuwo",
                            kuwoRid = rid
                        )
                    )
                }
            }
        }
        list
    }

    private suspend fun searchMiguForMeta(keyword: String): List<SongItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<SongItem>()
        runCatching {
            val encoded = URLEncoder.encode(keyword, StandardCharsets.UTF_8.name()).replace("+", "%20")
            val url =
                "https://c.musicapp.migu.cn/v1.0/content/search_all.do?text=$encoded&pageNo=1&pageSize=6&searchSwitch=%7B%22song%22%3A1%7D"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", LX_USER_AGENT)
                .header("channel", "0146951")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val doc = JsonHelper.parseObjectOrNull(resp.body?.string()) ?: return@use
                doc.obj("songResultData")?.arr("result")?.forEach { el ->
                    val item = el.asObjOrNull() ?: return@forEach
                    val cid = item.str("copyrightId")
                    val name = HTML_TAG_CLEAN.replace(item.str("name").ifBlank { item.str("songName") }, "")
                    if (cid.isBlank() || name.isBlank()) return@forEach
                    val singers = item.arr("singers")?.mapNotNull { s ->
                        s.asObjOrNull()?.str("name")?.takeIf(String::isNotBlank)?.let { ArtistItem(name = it) }
                    }.orEmpty()
                    list.add(
                        SongItem(
                            id = "mg_$cid",
                            name = name,
                            artists = singers,
                            source = "migu",
                            miguCopyrightId = cid,
                            miguContentId = item.str("contentId").takeIf(String::isNotBlank),
                            miguLrcUrl = item.str("lyricUrl", "lrcUrl").takeIf(String::isNotBlank)
                        )
                    )
                }
            }
        }
        list
    }

    private fun buildQualityFallbackChain(
        srcCfg: JsonObject,
        song: SongItem,
        source: String,
        preferQuality: String
    ): List<String> {
        val order = when (preferQuality.lowercase()) {
            "master" -> listOf("master", "atmos_plus", "atmos", "hires", "flac24bit", "flac", "320k", "128k")
            "atmos_plus" -> listOf("atmos_plus", "atmos", "hires", "flac24bit", "flac", "320k", "128k")
            "atmos" -> listOf("atmos", "hires", "flac24bit", "flac", "320k", "128k")
            "hires", "flac24bit" -> listOf("hires", "flac24bit", "flac", "320k", "128k")
            "flac" -> listOf("flac", "320k", "128k")
            "320k" -> listOf("320k", "128k")
            else -> listOf("128k")
        }
        val result = mutableListOf<String>()
        for (q in order) {
            if (!hasArrayValue(srcCfg, "qualitys", q)) continue
            if (source == "kg" && getKugouHashForQuality(song, q, strict = true).isBlank()) continue
            result.add(q)
        }
        if (result.isEmpty()) {
            val anySupported = ALL_LX_QUALITIES.firstOrNull { hasArrayValue(srcCfg, "qualitys", it) }
            if (anySupported != null) result.add(anySupported)
        }
        return result
    }

    private fun buildMusicInfo(song: SongItem, source: String, quality: String): JsonObject {
        val dur = song.durationMs.coerceAtLeast(0L)
        val interval = String.format("%02d:%02d", dur / 60000L, (dur % 60000L) / 1000L)
        val albumName = song.album.name
        val albumId = if (song.album.id > 0L) song.album.id.toString() else ""
        val songMidStr = when (source) {
            "tx" -> song.qqSongMid.orEmpty()
            "kg" -> getKugouHashForQuality(song, quality, strict = false)
            "kw" -> song.kuwoRid.orEmpty()
            "mg" -> song.miguCopyrightId.orEmpty()
            else -> if (song.numericId > 0L) song.numericId.toString() else song.id
        }

        return buildJsonObject {
            put("id", songMidStr)
            put("name", song.name)
            put("singer", song.artists.mapNotNull { it.name.takeIf(String::isNotBlank) }.joinToString("、"))
            put("album", albumName)
            put("albumName", albumName)
            put("albumId", if (source == "kg") (song.kugouAlbumId ?: albumId) else albumId)
            put("source", source)
            put("interval", interval)
            put("img", song.picUrl)
            put("songmid", songMidStr)
            put("meta", buildJsonObject {
                put("songId", songMidStr)
                put("albumName", albumName)
                if (source == "tx") put("strMediaMid", song.qqSongMid.orEmpty())
                if (source == "kg") put("hash", songMidStr)
                if (source == "mg") put("copyrightId", song.miguCopyrightId.orEmpty())
            })

            when (source) {
                "tx" -> {
                    put("strMediaMid", song.qqSongMid.orEmpty())
                    if (song.qqSongId > 0L) put("songId", song.qqSongId)
                }
                "kg" -> {
                    put("hash", songMidStr)
                    put("_types", buildJsonObject {
                        song.kugouHash?.takeIf(String::isNotBlank)?.let { h ->
                            put("128k", buildJsonObject { put("size", ""); put("hash", h) })
                        }
                        song.kugou320Hash?.takeIf(String::isNotBlank)?.let { h ->
                            put("320k", buildJsonObject { put("size", ""); put("hash", h) })
                        }
                        song.kugouSqHash?.takeIf(String::isNotBlank)?.let { h ->
                            put("flac", buildJsonObject { put("size", ""); put("hash", h) })
                        }
                        song.kugouResHash?.takeIf(String::isNotBlank)?.let { h ->
                            put("flac24bit", buildJsonObject { put("size", ""); put("hash", h) })
                            put("hires", buildJsonObject { put("size", ""); put("hash", h) })
                        }
                    })
                }
                "mg" -> {
                    val cid = song.miguCopyrightId.orEmpty()
                    put("copyrightId", cid)
                    put("id", song.miguContentId?.takeIf(String::isNotBlank) ?: cid)
                    put("lrcUrl", song.miguLrcUrl.orEmpty())
                }
            }

            if (source != "kg") {
                put("_types", buildJsonObject {
                    ALL_LX_QUALITIES.forEach { q ->
                        put(q, buildJsonObject { put("size", "") })
                    }
                })
            }
        }
    }

    private fun getKugouHashForQuality(song: SongItem, quality: String, strict: Boolean): String {
        if (strict) {
            return when (quality) {
                "flac24bit" -> song.kugouResHash.orEmpty()
                "flac" -> song.kugouSqHash.orEmpty()
                "320k" -> song.kugou320Hash.orEmpty()
                "128k" -> song.kugouHash.orEmpty()
                else -> ""
            }
        }
        return when (quality) {
            "flac24bit" -> firstNonEmpty(song.kugouResHash, song.kugouSqHash, song.kugou320Hash, song.kugouHash)
            "flac" -> firstNonEmpty(song.kugouSqHash, song.kugouResHash, song.kugou320Hash, song.kugouHash)
            "320k" -> firstNonEmpty(song.kugou320Hash, song.kugouHash, song.kugouSqHash)
            else -> firstNonEmpty(song.kugouHash, song.kugou320Hash, song.kugouSqHash)
        }
    }

    private fun firstNonEmpty(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }.orEmpty()

    private fun hasArrayValue(obj: JsonObject, prop: String, value: String): Boolean {
        val arr = obj.arr(prop) ?: return false
        return arr.any { it.primitiveStrOrEmpty() == value }
    }
}
