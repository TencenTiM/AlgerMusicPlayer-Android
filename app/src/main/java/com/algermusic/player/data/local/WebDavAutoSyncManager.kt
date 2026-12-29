package com.algermusic.player.data.local

import android.content.Context
import android.util.Xml
import com.algermusic.player.data.nas.NasAuthRegistry
import com.algermusic.player.model.LxScriptItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 跨端 WebDAV 自动增量云同步管理器（1:1 对齐 iOS v1.8.50 WebDavAutoSyncManager）：
 * - 与 iOS 共享 `AlgerMusicPlayer_IncrementalSync_v1.json` + `AGZ1` raw-DEFLATE 透明压缩协议
 * - 30 天软删除墓碑 + updatedAtMs 无损合并
 * - `PROPFIND (Depth: 1)` 可视化目录浏览 + `MKCOL` 建目录 + 真实 `PUT/DELETE` 写权限探针
 * - 局域网自签证书信任、中文路径逐段编码、`Connection: close` + 显式 Content-Length + 断流短连接重试
 * - 前台 45s 防抖自动拉取、本地变更 30s 防抖推送、退后台立即补推
 */
class WebDavAutoSyncManager(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val baseClient: OkHttpClient
) {
    companion object {
        const val FOREGROUND_COOLDOWN_MS = 45_000L
        const val LOCAL_CHANGE_DEBOUNCE_MS = 30_000L
        private const val PROBE_FILENAME = ".alger_write_probe.tmp"

        private val OCTET_STREAM = "application/octet-stream".toMediaType()
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()

        /**
         * 安全逐段 Percent-Encoding 构建 WebDAV URL（支持中文目录名，保留服务器已有子路径前缀）。
         */
        fun buildRemoteUrl(serverUrl: String, relativePath: String, trailingSlash: Boolean = false): String {
            val cleanBase = serverUrl.trim().trimEnd('/')
            val normalizedBase = if (cleanBase.startsWith("http://", true) || cleanBase.startsWith("https://", true)) {
                cleanBase
            } else {
                "https://$cleanBase"
            }
            val parsedBase = normalizedBase.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("WebDAV 服务器地址无效：$serverUrl")

            val origin = buildString {
                append(parsedBase.scheme).append("://").append(parsedBase.host)
                val defaultPort = if (parsedBase.isHttps) 443 else 80
                if (parsedBase.port != defaultPort) {
                    append(':').append(parsedBase.port)
                }
            }

            val baseSegments = parsedBase.pathSegments.filter { it.isNotEmpty() }
            val relClean = relativePath.trim().replace('\\', '/')
            val relSegments = relClean.split('/').filter { it.isNotEmpty() }

            // 若 relSegments 已包含 baseSegments 前缀（例如来自 PROPFIND href），去重避免拼出 /dav/dav/...
            val combinedSegments = if (baseSegments.isNotEmpty() &&
                relSegments.size >= baseSegments.size &&
                relSegments.subList(0, baseSegments.size).map { it.lowercase() } == baseSegments.map { it.lowercase() }
            ) {
                relSegments
            } else {
                baseSegments + relSegments
            }

            val encodedPath = if (combinedSegments.isEmpty()) {
                "/"
            } else {
                "/" + combinedSegments.joinToString("/") { seg ->
                    URLEncoder.encode(seg, StandardCharsets.UTF_8.name()).replace("+", "%20")
                }
            }
            return if (trailingSlash && !encodedPath.endsWith("/")) {
                "$origin$encodedPath/"
            } else {
                "$origin$encodedPath"
            }
        }

        fun joinRemotePath(dirPath: String, childName: String): String {
            val cleanDir = dirPath.trim().replace('\\', '/').trim('/')
            val cleanChild = childName.trim().replace('\\', '/').trim('/')
            return when {
                cleanDir.isEmpty() && cleanChild.isEmpty() -> "/"
                cleanDir.isEmpty() -> "/$cleanChild"
                cleanChild.isEmpty() -> "/$cleanDir"
                else -> "/$cleanDir/$cleanChild"
            }
        }

        fun parentRemotePath(dirPath: String): String {
            val clean = dirPath.trim().replace('\\', '/').trim('/')
            if (clean.isEmpty() || !clean.contains('/')) return "/"
            return "/" + clean.substringBeforeLast('/')
        }

        fun formatByteSize(bytes: Long): String = when {
            bytes < 1024L -> "${bytes} B"
            bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
            else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val metaMutex = Mutex()
    private val suppressLocalChangeHooks = AtomicBoolean(false)
    private val metaFile = File(context.filesDir, "webdav_sync_meta.json")

    @Volatile
    private var metadata: LocalWebDavSyncMetadata = loadMetadataFromDisk()

    @Volatile
    private var lastAutoSyncAttemptMs: Long = 0L

    @Volatile
    private var hasPendingLocalChanges: Boolean = false

    private var debouncedPushJob: Job? = null

    private val _uiState = MutableStateFlow(
        WebDavSyncUiState(
            lastSyncAtMs = settingsRepo.currentSettings.webDavSyncConfig.lastSyncAtMs,
            lastSyncSummary = settingsRepo.currentSettings.webDavSyncConfig.lastSyncSummary,
            browsingPath = settingsRepo.currentSettings.webDavSyncConfig.normalizedDirPath
        )
    )
    val uiState: StateFlow<WebDavSyncUiState> = _uiState.asStateFlow()

    init {
        val curCfg = settingsRepo.currentSettings.webDavSyncConfig
        if (curCfg.deviceId.isBlank()) {
            settingsRepo.updateSettings { s ->
                s.copy(webDavSyncConfig = s.webDavSyncConfig.ensureDeviceId())
            }
        }
        // 注册数据变更钩子以维护时间戳、30 天墓碑与 30s 防抖推送
        settingsRepo.onFavoriteMutated = { songId, isAdded ->
            if (!suppressLocalChangeHooks.get()) {
                onFavoriteChanged(songId, isAdded)
            }
        }
        settingsRepo.onCustomPlaylistMutated = { playlistId, isDeleted ->
            if (!suppressLocalChangeHooks.get()) {
                onCustomPlaylistChanged(playlistId, isDeleted)
            }
        }
        settingsRepo.onLxScriptsMutated = { oldScripts, newScripts ->
            if (!suppressLocalChangeHooks.get()) {
                onLxScriptsChanged(oldScripts, newScripts)
            }
        }
    }

    private fun loadMetadataFromDisk(): LocalWebDavSyncMetadata {
        return runCatching {
            if (metaFile.exists()) {
                val raw = metaFile.readText(Charsets.UTF_8)
                if (raw.isNotBlank()) {
                    return@runCatching WebDavSyncCodec.json.decodeFromString<LocalWebDavSyncMetadata>(raw)
                }
            }
            LocalWebDavSyncMetadata()
        }.getOrDefault(LocalWebDavSyncMetadata())
    }

    private fun saveMetadataToDisk(updated: LocalWebDavSyncMetadata) {
        metadata = updated
        runCatching {
            val encoded = WebDavSyncCodec.json.encodeToString(updated)
            val tmp = File(context.filesDir, "webdav_sync_meta.json.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(metaFile)) {
                metaFile.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    // ==================== 本地变更跟踪与自动触发 ====================

    private fun onFavoriteChanged(songId: String, isAdded: Boolean) {
        val now = System.currentTimeMillis()
        scope.launch {
            metaMutex.withLock {
                val cur = metadata
                val next = if (isAdded) {
                    cur.copy(
                        favoriteTimestamps = cur.favoriteTimestamps + (songId to now),
                        favoriteTombstones = cur.favoriteTombstones - songId
                    )
                } else {
                    cur.copy(
                        favoriteTimestamps = cur.favoriteTimestamps - songId,
                        favoriteTombstones = cur.favoriteTombstones + (songId to now)
                    )
                }
                saveMetadataToDisk(next)
            }
            markLocalChangeAndSchedulePush()
        }
    }

    private fun onCustomPlaylistChanged(playlistId: String, isDeleted: Boolean) {
        val now = System.currentTimeMillis()
        scope.launch {
            metaMutex.withLock {
                val cur = metadata
                val next = if (isDeleted) {
                    cur.copy(localPlaylistTombstones = cur.localPlaylistTombstones + (playlistId to now))
                } else {
                    cur.copy(localPlaylistTombstones = cur.localPlaylistTombstones - playlistId)
                }
                saveMetadataToDisk(next)
            }
            markLocalChangeAndSchedulePush()
        }
    }

    private fun onLxScriptsChanged(oldScripts: List<LxScriptItem>, newScripts: List<LxScriptItem>) {
        val now = System.currentTimeMillis()
        val oldMap = oldScripts.associateBy { it.id }
        val newMap = newScripts.associateBy { it.id }
        val deletedIds = oldMap.keys - newMap.keys
        val addedOrUpdatedIds = newMap.filter { (id, item) -> oldMap[id] != item }.keys
        if (deletedIds.isEmpty() && addedOrUpdatedIds.isEmpty()) return

        scope.launch {
            metaMutex.withLock {
                val cur = metadata
                val nextTs = cur.lxScriptTimestamps.toMutableMap()
                val nextTombs = cur.lxScriptTombstones.toMutableMap()
                for (id in addedOrUpdatedIds) {
                    nextTs[id] = now
                    nextTombs.remove(id)
                }
                for (id in deletedIds) {
                    nextTs.remove(id)
                    nextTombs[id] = now
                }
                saveMetadataToDisk(cur.copy(lxScriptTimestamps = nextTs, lxScriptTombstones = nextTombs))
            }
            markLocalChangeAndSchedulePush()
        }
    }

    private fun markLocalChangeAndSchedulePush() {
        hasPendingLocalChanges = true
        _uiState.update { it.copy(hasPendingLocalChanges = true) }
        val cfg = settingsRepo.currentSettings.webDavSyncConfig
        if (!cfg.enabled || !cfg.isConfigured) return

        debouncedPushJob?.cancel()
        debouncedPushJob = scope.launch {
            delay(LOCAL_CHANGE_DEBOUNCE_MS)
            if (hasPendingLocalChanges) {
                syncNow(isAuto = true)
            }
        }
    }

    fun onAppForeground() {
        val cfg = settingsRepo.currentSettings.webDavSyncConfig
        if (!cfg.enabled || !cfg.isConfigured) return
        val now = System.currentTimeMillis()
        val lastEffective = maxOf(lastAutoSyncAttemptMs, cfg.lastSyncAtMs)
        if (now - lastEffective < FOREGROUND_COOLDOWN_MS && !hasPendingLocalChanges) return
        lastAutoSyncAttemptMs = now
        scope.launch {
            syncNow(isAuto = true)
        }
    }

    fun onAppBackground() {
        val cfg = settingsRepo.currentSettings.webDavSyncConfig
        if (!cfg.enabled || !cfg.isConfigured || !hasPendingLocalChanges) return
        debouncedPushJob?.cancel()
        scope.launch {
            syncNow(isAuto = true)
        }
    }

    // ==================== HTTP 短连接与重试基础设施 ====================

    private fun createClient(allowSelfSignedSsl: Boolean, freshPool: Boolean = false): OkHttpClient {
        val builder = baseClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
        if (freshPool) {
            builder.connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        }
        return if (allowSelfSignedSsl) {
            NasAuthRegistry.configureSelfSignedSsl(builder).build()
        } else {
            builder.build()
        }
    }

    private fun Request.Builder.withWebDavHeaders(config: WebDavSyncConfig): Request.Builder {
        header("Connection", "close")
        header("User-Agent", "AlgerMusicPlayer-Android/WebDAVSync")
        if (config.username.isNotBlank() || config.password.isNotBlank()) {
            header("Authorization", Credentials.basic(config.username, config.password, StandardCharsets.UTF_8))
        }
        return this
    }

    private fun exactLengthBody(bytes: ByteArray, mediaType: okhttp3.MediaType): RequestBody =
        object : RequestBody() {
            override fun contentType(): okhttp3.MediaType = mediaType
            override fun contentLength(): Long = bytes.size.toLong()
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes)
            }
        }

    private fun <T> executeWithFreshSocketRetry(
        config: WebDavSyncConfig,
        requestFactory: () -> Request,
        handler: (okhttp3.Response) -> T
    ): T {
        return try {
            createClient(config.allowSelfSignedSsl, freshPool = false)
                .newCall(requestFactory())
                .execute()
                .use(handler)
        } catch (ioe: IOException) {
            // 规避 GET 404 后复用半关闭 Keep-Alive Socket 导致的连接中断/EOF：使用独立短连接重试一次
            createClient(config.allowSelfSignedSsl, freshPool = true)
                .newCall(requestFactory())
                .execute()
                .use(handler)
        }
    }

    // ==================== 目录浏览、MKCOL 与写权限探针 ====================

    suspend fun listRemoteDirectories(
        config: WebDavSyncConfig,
        targetDirPath: String
    ): Result<List<WebDavDirEntry>> = withContext(Dispatchers.IO) {
        val cleanPath = targetDirPath.trim().replace('\\', '/').let {
            if (it.isBlank() || it == "/") "/" else "/" + it.trim('/')
        }
        _uiState.update { it.copy(isBrowsingDirs = true, browsingPath = cleanPath, browseError = null) }
        val result = runCatching {
            val url = buildRemoteUrl(config.serverUrl, cleanPath, trailingSlash = true)
            val propfindXml = """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:displayname/><D:resourcetype/></D:prop></D:propfind>"""
            val xmlBytes = propfindXml.toByteArray(StandardCharsets.UTF_8)

            val xmlBody = executeWithFreshSocketRetry(
                config = config,
                requestFactory = {
                    Request.Builder()
                        .url(url)
                        .withWebDavHeaders(config)
                        .header("Depth", "1")
                        .method("PROPFIND", exactLengthBody(xmlBytes, XML_MEDIA_TYPE))
                        .build()
                }
            ) { resp ->
                if (resp.code == 401) throw IllegalStateException("账号或密码错误 (HTTP 401)")
                if (resp.code == 403) throw IllegalStateException("无权访问该目录 (HTTP 403)")
                if (resp.code == 404) throw IllegalStateException("目录不存在 (HTTP 404)")
                if (resp.code !in 200..299 && resp.code != 207) {
                    throw IllegalStateException("目录浏览失败 (HTTP ${resp.code})")
                }
                resp.body?.string().orEmpty()
            }

            val lowerHead = xmlBody.trimStart().take(300).lowercase()
            if (lowerHead.contains("<!doctype html") || lowerHead.contains("<html")) {
                throw IllegalStateException("服务端返回网页而非 WebDAV XML，请检查 WebDAV 路径")
            }

            val basePrefixSegments = config.serverUrl.trim().let { raw ->
                val withScheme = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) raw else "https://$raw"
                withScheme.toHttpUrlOrNull()?.pathSegments?.filter { it.isNotEmpty() }.orEmpty()
            }
            val currentNormPath = cleanPath.trimEnd('/').ifEmpty { "/" }

            val entries = mutableListOf<WebDavDirEntry>()
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xmlBody))
            var event = parser.eventType
            var inResponse = false
            var href = ""
            var displayName = ""
            var isCollection = false

            while (event != XmlPullParser.END_DOCUMENT) {
                val tag = parser.name?.substringAfterLast(':')?.lowercase().orEmpty()
                when (event) {
                    XmlPullParser.START_TAG -> when (tag) {
                        "response" -> {
                            inResponse = true
                            href = ""
                            displayName = ""
                            isCollection = false
                        }
                        "href" -> if (inResponse) href = parser.nextText().trim()
                        "displayname" -> if (inResponse) displayName = parser.nextText().trim()
                        "collection" -> if (inResponse) isCollection = true
                    }
                    XmlPullParser.END_TAG -> if (tag == "response" && inResponse) {
                        inResponse = false
                        if (isCollection && href.isNotBlank()) {
                            val rawPath = if (href.startsWith("http://", true) || href.startsWith("https://", true)) {
                                href.toHttpUrlOrNull()?.encodedPath.orEmpty()
                            } else {
                                href
                            }
                            val decodedPath = runCatching {
                                URLDecoder.decode(rawPath, StandardCharsets.UTF_8.name())
                            }.getOrDefault(rawPath).trimEnd('/')

                            // 剥离服务器 URL 自带路径前缀（如 /dav），得到相对根目录路径
                            val segs = decodedPath.split('/').filter { it.isNotEmpty() }
                            val relSegs = if (basePrefixSegments.isNotEmpty() &&
                                segs.size >= basePrefixSegments.size &&
                                segs.subList(0, basePrefixSegments.size).map { it.lowercase() } ==
                                basePrefixSegments.map { it.lowercase() }
                            ) {
                                segs.drop(basePrefixSegments.size)
                            } else {
                                segs
                            }
                            val relPath = if (relSegs.isEmpty()) "/" else "/" + relSegs.joinToString("/")
                            if (!relPath.equals(currentNormPath, ignoreCase = true) && relSegs.isNotEmpty()) {
                                val name = displayName.takeIf { it.isNotBlank() && !it.contains('/') }
                                    ?: relSegs.last()
                                entries.add(WebDavDirEntry(name = name, path = relPath))
                            }
                        }
                    }
                }
                event = parser.next()
            }
            entries.distinctBy { it.path }.sortedBy { it.name.lowercase() }
        }

        result.onSuccess { list ->
            _uiState.update { it.copy(isBrowsingDirs = false, browsingDirs = list, browseError = null) }
        }.onFailure { ex ->
            _uiState.update { it.copy(isBrowsingDirs = false, browseError = ex.message ?: "浏览失败") }
        }
        result
    }

    suspend fun createRemoteDirectory(
        config: WebDavSyncConfig,
        parentPath: String,
        folderName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanName = folderName.trim().replace('/', '_').replace('\\', '_')
        if (cleanName.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("目录名不能为空"))
        }
        _uiState.update { it.copy(isCreatingDir = true, browseError = null) }
        val newPath = joinRemotePath(parentPath, cleanName)
        val res = runCatching {
            mkcolSingle(config, newPath)
            newPath
        }
        _uiState.update {
            it.copy(
                isCreatingDir = false,
                browseError = res.exceptionOrNull()?.message
            )
        }
        if (res.isSuccess) {
            listRemoteDirectories(config, parentPath)
        }
        res
    }

    private fun mkcolSingle(config: WebDavSyncConfig, dirPath: String) {
        val url = buildRemoteUrl(config.serverUrl, dirPath, trailingSlash = true)
        executeWithFreshSocketRetry(
            config = config,
            requestFactory = {
                Request.Builder()
                    .url(url)
                    .withWebDavHeaders(config)
                    .method("MKCOL", exactLengthBody(ByteArray(0), OCTET_STREAM))
                    .build()
            }
        ) { resp ->
            when (resp.code) {
                in 200..299, 301, 302, 405 -> Unit // 405 通常表示目录已存在
                401 -> throw IllegalStateException("账号或密码错误 (HTTP 401)")
                403 -> throw IllegalStateException("无权在此位置新建目录 (HTTP 403)")
                else -> throw IllegalStateException("新建目录失败 (HTTP ${resp.code})")
            }
        }
    }

    fun ensureRemoteDirectoryExists(config: WebDavSyncConfig, dirPath: String) {
        val segments = dirPath.trim().replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return
        var current = ""
        for (seg in segments) {
            current = "$current/$seg"
            runCatching { mkcolSingle(config, current) }
        }
    }

    /**
     * 真实读写权限探针（PUT + DELETE `.alger_write_probe.tmp`），精准区分只读目录/鉴权错误/可正常读写。
     */
    suspend fun testConnectionAndWriteAccess(config: WebDavSyncConfig): Result<String> = withContext(Dispatchers.IO) {
        if (!config.isConfigured) {
            val err = "请先填写 WebDAV 服务器地址"
            _uiState.update { it.copy(isTesting = false, probeSuccess = false, probeMessage = err) }
            return@withContext Result.failure(IllegalArgumentException(err))
        }
        _uiState.update { it.copy(isTesting = true, probeSuccess = null, probeMessage = "正在验证连接与读写权限...") }
        val res = runCatching {
            val dir = config.normalizedDirPath
            if (dir != "/") {
                ensureRemoteDirectoryExists(config, dir)
            }
            val probePath = joinRemotePath(dir, PROBE_FILENAME)
            val probeUrl = buildRemoteUrl(config.serverUrl, probePath, trailingSlash = false)
            val probeBytes = "alger-webdav-probe-${System.currentTimeMillis()}".toByteArray(StandardCharsets.UTF_8)

            // 1. PUT 探针文件
            executeWithFreshSocketRetry(
                config = config,
                requestFactory = {
                    Request.Builder()
                        .url(probeUrl)
                        .withWebDavHeaders(config)
                        .put(exactLengthBody(probeBytes, OCTET_STREAM))
                        .build()
                }
            ) { resp ->
                val bodyPreview = resp.body?.string()?.take(300).orEmpty().lowercase()
                when {
                    resp.code == 401 -> throw IllegalStateException("账号或密码错误 (HTTP 401)")
                    resp.code == 403 || resp.code == 405 -> throw IllegalStateException(
                        "当前目录「$dir」只读或禁止写入 (HTTP ${resp.code})，请点击「浏览并选择目录」进入可写子目录"
                    )
                    resp.code == 404 || resp.code == 409 -> throw IllegalStateException(
                        "目标目录「$dir」不存在且无法自动创建 (HTTP ${resp.code})，请先在目录浏览器中选定有效目录"
                    )
                    resp.code !in 200..299 -> throw IllegalStateException("写入测试失败 (HTTP ${resp.code})")
                    bodyPreview.contains("<!doctype html") || bodyPreview.contains("<html") ->
                        throw IllegalStateException("服务器返回了网页登录页，请检查 WebDAV 地址路径")
                }
            }

            // 2. DELETE 清理探针文件
            runCatching {
                executeWithFreshSocketRetry(
                    config = config,
                    requestFactory = {
                        Request.Builder()
                            .url(probeUrl)
                            .withWebDavHeaders(config)
                            .delete()
                            .build()
                    }
                ) { Unit }
            }
            "连接成功，目录「$dir」读写权限正常"
        }

        res.onSuccess { msg ->
            _uiState.update { it.copy(isTesting = false, probeSuccess = true, probeMessage = msg, lastError = null) }
        }.onFailure { ex ->
            val err = ex.message ?: "连接测试失败"
            _uiState.update { it.copy(isTesting = false, probeSuccess = false, probeMessage = err) }
        }
        res
    }

    // ==================== 双向增量云同步核心 ====================

    suspend fun syncNow(
        overrideConfig: WebDavSyncConfig? = null,
        isAuto: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        val rawCfg = overrideConfig ?: settingsRepo.currentSettings.webDavSyncConfig
        val config = rawCfg.ensureDeviceId()
        if (!config.isConfigured) {
            return@withContext Result.failure(IllegalStateException("请先配置 WebDAV 服务器地址"))
        }

        if (!syncMutex.tryLock()) {
            return@withContext Result.failure(IllegalStateException("正在同步中，请稍候"))
        }
        try {
            _uiState.update {
                it.copy(
                    isSyncing = true,
                    lastError = null,
                    statusMessage = if (isAuto) "正在后台增量同步..." else "正在与 WebDAV 双向合并..."
                )
            }

            val nowMs = System.currentTimeMillis()
            val syncFilePath = joinRemotePath(config.normalizedDirPath, WebDavSyncConfig.INCREMENTAL_SYNC_FILENAME)
            val syncFileUrl = buildRemoteUrl(config.serverUrl, syncFilePath, trailingSlash = false)

            // 1. 构建本地增量文档快照
            val localDoc = buildLocalSyncDocument(config.deviceId, nowMs)

            // 2. GET 拉取远端增量文档（404 / 断流损坏自愈 / AGZ1 解压 / 登录页报错）
            var selfHealed = false
            val remoteDoc: WebDavSyncDocument? = executeWithFreshSocketRetry(
                config = config,
                requestFactory = {
                    Request.Builder()
                        .url(syncFileUrl)
                        .withWebDavHeaders(config)
                        .get()
                        .build()
                }
            ) { resp ->
                when (resp.code) {
                    404 -> null
                    401 -> throw IllegalStateException("WebDAV 认证失败 (HTTP 401)，请检查账号密码")
                    403 -> throw IllegalStateException("WebDAV 无权读取目标目录 (HTTP 403)")
                    in 200..299 -> {
                        val rawBytes = resp.body?.bytes() ?: ByteArray(0)
                        when (val decoded = WebDavSyncCodec.decodeDocument(rawBytes)) {
                            is WebDavDecodeResult.Parsed -> decoded.document
                            is WebDavDecodeResult.EmptyOrCorruptedSelfHeal -> {
                                selfHealed = rawBytes.isNotEmpty()
                                null
                            }
                            is WebDavDecodeResult.HtmlAuthError -> throw IllegalStateException(decoded.hint)
                        }
                    }
                    else -> throw IllegalStateException("拉取云端同步文件失败 (HTTP ${resp.code})")
                }
            }

            // 3. 无损双向合并（含 30 天软删除墓碑清理 & 跨端字段透传保留）
            val merged = WebDavSyncMerger.merge(
                local = localDoc,
                remote = remoteDoc,
                deviceId = config.deviceId,
                nowMs = nowMs
            )

            // 4. 将合并结果原子落盘至本地 SettingsRepository 与 sync metadata（抑制钩子避免循环触发）
            applyMergedDocumentLocally(merged)

            // 5. 编码上传（> 64 KB 自动使用 AGZ1 raw-DEFLATE 压缩，遇 404/409 自动 MKCOL 并重试）
            val (encodedBytes, compressed) = WebDavSyncCodec.encodeDocument(merged)
            val mediaType = if (compressed) OCTET_STREAM else JSON_MEDIA_TYPE
            putBytesWithAutoMkcol(config, syncFileUrl, config.normalizedDirPath, encodedBytes, mediaType)

            val compressTag = if (compressed) "AGZ1 压缩 ${formatByteSize(encodedBytes.size.toLong())}" else formatByteSize(encodedBytes.size.toLong())
            val healTag = if (selfHealed) "（已自愈云端残缺文件）" else ""
            val summary = "同步完成：${merged.favorites.size} 收藏 · ${merged.localPlaylists.size} 歌单 · ${merged.lxScripts.size} 脚本 · $compressTag$healTag"

            hasPendingLocalChanges = false
            settingsRepo.updateSettings { s ->
                s.copy(
                    webDavSyncConfig = s.webDavSyncConfig.ensureDeviceId().copy(
                        lastSyncAtMs = nowMs,
                        lastSyncSummary = summary
                    )
                )
            }
            _uiState.update {
                it.copy(
                    isSyncing = false,
                    statusMessage = summary,
                    lastError = null,
                    lastSyncAtMs = nowMs,
                    lastSyncSummary = summary,
                    hasPendingLocalChanges = false
                )
            }
            Result.success(summary)
        } catch (ex: Throwable) {
            val err = ex.message ?: "WebDAV 增量同步失败"
            _uiState.update {
                it.copy(
                    isSyncing = false,
                    lastError = err,
                    statusMessage = null
                )
            }
            Result.failure(ex)
        } finally {
            syncMutex.unlock()
        }
    }

    private fun putBytesWithAutoMkcol(
        config: WebDavSyncConfig,
        fileUrl: String,
        dirPath: String,
        bytes: ByteArray,
        mediaType: okhttp3.MediaType
    ) {
        fun doPut(): Int = executeWithFreshSocketRetry(
            config = config,
            requestFactory = {
                Request.Builder()
                    .url(fileUrl)
                    .withWebDavHeaders(config)
                    .put(exactLengthBody(bytes, mediaType))
                    .build()
            }
        ) { resp -> resp.code }

        var code = doPut()
        if (code == 404 || code == 409) {
            ensureRemoteDirectoryExists(config, dirPath)
            code = doPut()
        }
        when (code) {
            in 200..299 -> Unit
            401 -> throw IllegalStateException("WebDAV 认证失败 (HTTP 401)")
            403, 405 -> throw IllegalStateException("目标目录只读无写入权限 (HTTP $code)，请选择可写子目录")
            413 -> throw IllegalStateException("同步文件超出服务器单文件上传上限 (HTTP 413)")
            else -> throw IllegalStateException("上传同步文件失败 (HTTP $code)")
        }
    }

    private suspend fun buildLocalSyncDocument(deviceId: String, nowMs: Long): WebDavSyncDocument {
        val meta = metaMutex.withLock { metadata }
        val favList = settingsRepo.favoritesFlow.value
        val favMap = linkedMapOf<String, SyncedSongEntry>()
        for (song in favList) {
            val ts = meta.favoriteTimestamps[song.id] ?: nowMs
            favMap[song.id] = SyncedSongEntry(song = song, updatedAtMs = ts)
        }

        val playlists = settingsRepo.customPlaylistsFlow.value
        val playlistMap = playlists.associateBy { it.id }

        val lxList = settingsRepo.currentSettings.lxMusicScripts
        val lxMap = linkedMapOf<String, SyncedLxScriptEntry>()
        for (script in lxList) {
            val ts = meta.lxScriptTimestamps[script.id] ?: nowMs
            lxMap[script.id] = SyncedLxScriptEntry(script = script, updatedAtMs = ts)
        }

        return WebDavSyncDocument(
            schemaVersion = 1,
            deviceId = deviceId,
            updatedAtMs = nowMs,
            favorites = favMap,
            favoriteTombstones = meta.favoriteTombstones,
            localPlaylists = playlistMap,
            localPlaylistTombstones = meta.localPlaylistTombstones,
            customSmartPlaylists = meta.customSmartPlaylists,
            smartPlaylistTombstones = meta.smartPlaylistTombstones,
            deviceEQProfiles = meta.deviceEQProfiles,
            deviceEQTombstones = meta.deviceEQTombstones,
            customAutoEQProfiles = meta.customAutoEQProfiles,
            autoEQTombstones = meta.autoEQTombstones,
            lxScripts = lxMap,
            lxScriptTombstones = meta.lxScriptTombstones,
            trackBookmarks = meta.trackBookmarks,
            bookmarkTombstones = meta.bookmarkTombstones,
            listeningStats = meta.listeningStats
        )
    }

    private suspend fun applyMergedDocumentLocally(merged: WebDavSyncDocument) {
        val mergedFavs = merged.favorites.values
            .sortedByDescending { it.updatedAtMs }
            .map { it.song }
        val mergedPlaylists = merged.localPlaylists.values
            .sortedByDescending { it.updatedAtMs }
        val mergedScripts = merged.lxScripts.values
            .sortedByDescending { it.updatedAtMs }
            .map { it.script }

        suppressLocalChangeHooks.set(true)
        try {
            settingsRepo.applyWebDavMergedData(
                favorites = mergedFavs,
                customPlaylists = mergedPlaylists,
                lxScripts = mergedScripts
            )
        } finally {
            suppressLocalChangeHooks.set(false)
        }

        metaMutex.withLock {
            saveMetadataToDisk(
                LocalWebDavSyncMetadata(
                    favoriteTimestamps = merged.favorites.mapValues { it.value.updatedAtMs },
                    favoriteTombstones = merged.favoriteTombstones,
                    localPlaylistTombstones = merged.localPlaylistTombstones,
                    lxScriptTimestamps = merged.lxScripts.mapValues { it.value.updatedAtMs },
                    lxScriptTombstones = merged.lxScriptTombstones,
                    customSmartPlaylists = merged.customSmartPlaylists,
                    smartPlaylistTombstones = merged.smartPlaylistTombstones,
                    deviceEQProfiles = merged.deviceEQProfiles,
                    deviceEQTombstones = merged.deviceEQTombstones,
                    customAutoEQProfiles = merged.customAutoEQProfiles,
                    autoEQTombstones = merged.autoEQTombstones,
                    trackBookmarks = merged.trackBookmarks,
                    bookmarkTombstones = merged.bookmarkTombstones,
                    listeningStats = merged.listeningStats
                )
            )
        }
    }
}
