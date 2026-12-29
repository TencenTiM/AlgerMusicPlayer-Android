package com.algermusic.player.data.local

import com.algermusic.player.data.nas.NasAuthRegistry
import com.algermusic.player.model.AppSettings
import com.algermusic.player.model.CustomPlaylist
import com.algermusic.player.model.NasProtocol
import com.algermusic.player.model.NasServerConfig
import com.algermusic.player.model.PlaylistItem
import com.algermusic.player.model.SongItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

@Serializable
data class AlgerBackupPayload(
    val version: Int = 1,
    val exportedAtMs: Long = System.currentTimeMillis(),
    val settings: AppSettings = AppSettings(),
    val favorites: List<SongItem> = emptyList(),
    val favoritePlaylists: List<PlaylistItem> = emptyList(),
    val customPlaylists: List<CustomPlaylist> = emptyList(),
    val customLyricOverrides: Map<String, String> = emptyMap()
)

data class BackupRestoreSummary(
    val favoritesCount: Int,
    val customPlaylistsCount: Int,
    val nasServersCount: Int,
    val lxScriptsCount: Int,
    val customLyricsCount: Int
)

/**
 * 配置与歌单完整备份 / 恢复服务：
 * - 支持本地 JSON 导出导入（SAF 文件读写）
 * - 支持一键同步至已配置的 NAS WebDAV 服务器（PUT / GET）
 */
class BackupRestoreService(
    private val settingsRepo: SettingsRepository,
    private val baseClient: OkHttpClient
) {
    companion object {
        const val WEBDAV_BACKUP_FILENAME = "AlgerMusicPlayer_Backup.json"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
        prettyPrint = true
        isLenient = true
    }

    fun exportToJson(): String {
        val payload = AlgerBackupPayload(
            version = 1,
            exportedAtMs = System.currentTimeMillis(),
            settings = settingsRepo.currentSettings,
            favorites = settingsRepo.favoritesFlow.value,
            favoritePlaylists = settingsRepo.favoritePlaylistsFlow.value,
            customPlaylists = settingsRepo.customPlaylistsFlow.value,
            customLyricOverrides = settingsRepo.customLyricOverridesFlow.value
        )
        return json.encodeToString(payload)
    }

    suspend fun importFromJson(rawJson: String): Result<BackupRestoreSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = json.decodeFromString<AlgerBackupPayload>(rawJson.trim())
            settingsRepo.replaceAllBackupData(
                settings = payload.settings,
                favorites = payload.favorites,
                favoritePlaylists = payload.favoritePlaylists,
                customPlaylists = payload.customPlaylists,
                customLyricOverrides = payload.customLyricOverrides
            )
            BackupRestoreSummary(
                favoritesCount = payload.favorites.size,
                customPlaylistsCount = payload.customPlaylists.size,
                nasServersCount = payload.settings.nasServers.size,
                lxScriptsCount = payload.settings.lxMusicScripts.size,
                customLyricsCount = payload.customLyricOverrides.size
            )
        }
    }

    fun findWebDavBackupServer(): NasServerConfig? {
        return settingsRepo.currentSettings.nasServers.firstOrNull {
            it.protocol == NasProtocol.FNOS_WEBDAV && it.host.isNotBlank()
        }
    }

    /**
     * 优先使用独立的 WebDAV 云同步配置，未配置时回退至已配置的 NAS WebDAV 服务器。
     */
    fun resolveEffectiveWebDavConfig(): WebDavSyncConfig? {
        val syncCfg = settingsRepo.currentSettings.webDavSyncConfig
        if (syncCfg.isConfigured) return syncCfg
        val nas = findWebDavBackupServer() ?: return null
        return WebDavSyncConfig(
            enabled = false,
            serverUrl = nas.serverRootUrl,
            username = nas.username,
            password = nas.password,
            remoteDirPath = nas.rootPath.ifBlank { WebDavSyncConfig.DEFAULT_REMOTE_DIR },
            allowSelfSignedSsl = nas.allowSelfSignedSsl
        )
    }

    private fun webDavClient(allowSelfSigned: Boolean, freshPool: Boolean = false): OkHttpClient {
        val b = baseClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
        if (freshPool) {
            b.connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        }
        return if (allowSelfSigned) NasAuthRegistry.configureSelfSignedSsl(b).build() else b.build()
    }

    suspend fun uploadBackupToWebDav(config: NasServerConfig): Result<String> {
        val davCfg = WebDavSyncConfig(
            serverUrl = config.serverRootUrl,
            username = config.username,
            password = config.password,
            remoteDirPath = config.rootPath.ifBlank { "/" },
            allowSelfSignedSsl = config.allowSelfSignedSsl
        )
        return uploadBackupToWebDav(davCfg)
    }

    suspend fun uploadBackupToWebDav(config: WebDavSyncConfig): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val payloadBytes = exportToJson().toByteArray(Charsets.UTF_8)
            val filePath = WebDavAutoSyncManager.joinRemotePath(config.normalizedDirPath, WEBDAV_BACKUP_FILENAME)
            val url = WebDavAutoSyncManager.buildRemoteUrl(config.serverUrl, filePath, trailingSlash = false)

            fun putOnce(freshPool: Boolean): Int {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Connection", "close")
                    .put(payloadBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
                if (config.username.isNotBlank() || config.password.isNotBlank()) {
                    reqBuilder.header("Authorization", Credentials.basic(config.username, config.password, Charsets.UTF_8))
                }
                return webDavClient(config.allowSelfSignedSsl, freshPool).newCall(reqBuilder.build()).execute().use { it.code }
            }

            var code = try {
                putOnce(freshPool = false)
            } catch (_: java.io.IOException) {
                putOnce(freshPool = true)
            }
            if (code == 404 || code == 409) {
                // 自动逐级 MKCOL 后重试
                val segments = config.normalizedDirPath.split('/').filter { it.isNotEmpty() }
                var cur = ""
                for (seg in segments) {
                    cur = "$cur/$seg"
                    runCatching {
                        val mkUrl = WebDavAutoSyncManager.buildRemoteUrl(config.serverUrl, cur, trailingSlash = true)
                        val rb = Request.Builder()
                            .url(mkUrl)
                            .header("Connection", "close")
                            .method("MKCOL", ByteArray(0).toRequestBody("application/octet-stream".toMediaType()))
                        if (config.username.isNotBlank() || config.password.isNotBlank()) {
                            rb.header("Authorization", Credentials.basic(config.username, config.password, Charsets.UTF_8))
                        }
                        webDavClient(config.allowSelfSignedSsl, freshPool = true).newCall(rb.build()).execute().close()
                    }
                }
                code = putOnce(freshPool = true)
            }
            if (code !in 200..299) {
                throw IllegalStateException("WebDAV 上传失败 (HTTP $code)")
            }
            url
        }
    }

    suspend fun restoreBackupFromWebDav(config: NasServerConfig): Result<BackupRestoreSummary> {
        val davCfg = WebDavSyncConfig(
            serverUrl = config.serverRootUrl,
            username = config.username,
            password = config.password,
            remoteDirPath = config.rootPath.ifBlank { "/" },
            allowSelfSignedSsl = config.allowSelfSignedSsl
        )
        return restoreBackupFromWebDav(davCfg)
    }

    suspend fun restoreBackupFromWebDav(config: WebDavSyncConfig): Result<BackupRestoreSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val filePath = WebDavAutoSyncManager.joinRemotePath(config.normalizedDirPath, WEBDAV_BACKUP_FILENAME)
            val url = WebDavAutoSyncManager.buildRemoteUrl(config.serverUrl, filePath, trailingSlash = false)
            fun getOnce(freshPool: Boolean): String {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Connection", "close")
                    .get()
                if (config.username.isNotBlank() || config.password.isNotBlank()) {
                    reqBuilder.header("Authorization", Credentials.basic(config.username, config.password, Charsets.UTF_8))
                }
                return webDavClient(config.allowSelfSignedSsl, freshPool).newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 404) throw IllegalStateException("WebDAV 上尚未找到备份文件 ($WEBDAV_BACKUP_FILENAME)")
                    if (resp.code == 401) throw IllegalStateException("WebDAV 认证失败 (HTTP 401)")
                    if (!resp.isSuccessful) throw IllegalStateException("WebDAV 下载失败 (HTTP ${resp.code})")
                    resp.body?.string().orEmpty()
                }
            }
            val raw = try {
                getOnce(freshPool = false)
            } catch (_: java.io.IOException) {
                getOnce(freshPool = true)
            }
            importFromJson(raw).getOrThrow()
        }
    }
}
