package com.algermusic.player.data.local

import androidx.compose.runtime.Immutable
import com.algermusic.player.model.CustomPlaylist
import com.algermusic.player.model.LxScriptItem
import com.algermusic.player.model.SongItem
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.util.UUID

/**
 * WebDAV 增量云同步配置（存储于 AppSettings）。
 */
@Immutable
@Serializable
data class WebDavSyncConfig(
    val enabled: Boolean = false,
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val remoteDirPath: String = DEFAULT_REMOTE_DIR,
    val allowSelfSignedSsl: Boolean = true,
    val deviceId: String = "",
    val lastSyncAtMs: Long = 0L,
    val lastSyncSummary: String = ""
) {
    val isConfigured: Boolean
        get() = serverUrl.trim().isNotBlank()

    val normalizedDirPath: String
        get() {
            val cleaned = remoteDirPath.trim().replace('\\', '/')
            if (cleaned.isBlank() || cleaned == "/") return "/"
            val trimmed = cleaned.trim('/')
            return "/$trimmed"
        }

    fun ensureDeviceId(): WebDavSyncConfig =
        if (deviceId.isNotBlank()) this else copy(deviceId = UUID.randomUUID().toString())

    companion object {
        const val DEFAULT_REMOTE_DIR = "/AlgerMusicBackup"
        const val INCREMENTAL_SYNC_FILENAME = "AlgerMusicPlayer_IncrementalSync_v1.json"
        const val FULL_BACKUP_FILENAME = "AlgerMusicPlayer_Backup.json"
    }
}

@Serializable
data class SyncedSongEntry(
    val song: SongItem,
    val updatedAtMs: Long = 0L
)

@Serializable
data class SyncedLxScriptEntry(
    val script: LxScriptItem,
    val updatedAtMs: Long = 0L
)

@Serializable
data class WebDavListeningStatRecord(
    val song: SongItem? = null,
    val playCount: Int = 0,
    val totalSeconds: Double = 0.0,
    val lastPlayedAtMs: Long = 0L
)

/**
 * 兼容 iOS Swift JSONEncoder 对 `[Int: Double]` 的交替数组编码 `[hour, seconds, ...]`
 * 与标准 JSON Object `{"22": 600.0}` 的双格式序列化器，保证 iOS ↔ Android 100% 互通。
 */
object HourlySecondsCrossPlatformSerializer : KSerializer<Map<Int, Double>> {
    private val delegate = MapSerializer(Int.serializer(), Double.serializer())
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: Map<Int, Double>) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): Map<Int, Double> {
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val el = jsonDecoder.decodeJsonElement()
        val out = linkedMapOf<Int, Double>()
        when (el) {
            is JsonObject -> {
                for ((k, v) in el) {
                    val hour = k.toIntOrNull() ?: continue
                    val sec = (v as? JsonPrimitive)?.doubleOrNull ?: continue
                    if (hour in 0..23 && sec >= 0.0) out[hour] = sec
                }
            }
            is JsonArray -> {
                var i = 0
                while (i + 1 < el.size) {
                    val hour = (el[i] as? JsonPrimitive)?.intOrNull
                    val sec = (el[i + 1] as? JsonPrimitive)?.doubleOrNull
                    if (hour != null && sec != null && hour in 0..23 && sec >= 0.0) {
                        out[hour] = sec
                    }
                    i += 2
                }
            }
            else -> Unit
        }
        return out
    }
}

@Serializable
data class WebDavListeningStats(
    val records: Map<String, WebDavListeningStatRecord> = emptyMap(),
    @Serializable(with = HourlySecondsCrossPlatformSerializer::class)
    val hourlySeconds: Map<Int, Double> = emptyMap(),
    val sourceSeconds: Map<String, Double> = emptyMap(),
    val totalSessions: Int = 0
)

/**
 * 跨端 WebDAV 自动增量云同步文档 Schema（v1，对齐 iOS v1.8.50）：
 * - favorites / localPlaylists / lxScripts 与 Android 本地数据双向合并；
 * - customSmartPlaylists / deviceEQProfiles / customAutoEQProfiles / trackBookmarks
 *   以 JsonElement 无损保留并按 updatedAtMs + 30 天墓碑合并，确保与 iOS 端共享目录时不丢失任何字段。
 */
@Serializable
data class WebDavSyncDocument(
    val schemaVersion: Int = 1,
    val deviceId: String = "",
    val updatedAtMs: Long = 0L,

    val favorites: Map<String, SyncedSongEntry> = emptyMap(),
    val favoriteTombstones: Map<String, Long> = emptyMap(),

    val localPlaylists: Map<String, CustomPlaylist> = emptyMap(),
    val localPlaylistTombstones: Map<String, Long> = emptyMap(),

    val customSmartPlaylists: Map<String, JsonElement> = emptyMap(),
    val smartPlaylistTombstones: Map<String, Long> = emptyMap(),

    val deviceEQProfiles: Map<String, JsonElement> = emptyMap(),
    val deviceEQTombstones: Map<String, Long> = emptyMap(),

    val customAutoEQProfiles: Map<String, JsonElement> = emptyMap(),
    val autoEQTombstones: Map<String, Long> = emptyMap(),

    val lxScripts: Map<String, SyncedLxScriptEntry> = emptyMap(),
    val lxScriptTombstones: Map<String, Long> = emptyMap(),

    val trackBookmarks: Map<String, JsonElement> = emptyMap(),
    val bookmarkTombstones: Map<String, Long> = emptyMap(),

    val listeningStats: WebDavListeningStats = WebDavListeningStats()
)

/**
 * 本地持久化的增量同步元数据（记录每条收藏/脚本的 updatedAtMs、30 天删除墓碑及跨端透传集合）。
 */
@Serializable
data class LocalWebDavSyncMetadata(
    val favoriteTimestamps: Map<String, Long> = emptyMap(),
    val favoriteTombstones: Map<String, Long> = emptyMap(),
    val localPlaylistTombstones: Map<String, Long> = emptyMap(),
    val lxScriptTimestamps: Map<String, Long> = emptyMap(),
    val lxScriptTombstones: Map<String, Long> = emptyMap(),

    // 跨端透传集合（保证 iOS 端创建的智能歌单/AutoEQ/设备 EQ/曲目书签在 Android 同步时完整保留与合并）
    val customSmartPlaylists: Map<String, JsonElement> = emptyMap(),
    val smartPlaylistTombstones: Map<String, Long> = emptyMap(),
    val deviceEQProfiles: Map<String, JsonElement> = emptyMap(),
    val deviceEQTombstones: Map<String, Long> = emptyMap(),
    val customAutoEQProfiles: Map<String, JsonElement> = emptyMap(),
    val autoEQTombstones: Map<String, Long> = emptyMap(),
    val trackBookmarks: Map<String, JsonElement> = emptyMap(),
    val bookmarkTombstones: Map<String, Long> = emptyMap(),
    val listeningStats: WebDavListeningStats = WebDavListeningStats()
)

@Immutable
data class WebDavDirEntry(
    val name: String,
    val path: String
)

@Immutable
data class WebDavSyncUiState(
    val isSyncing: Boolean = false,
    val isTesting: Boolean = false,
    val isBrowsingDirs: Boolean = false,
    val isCreatingDir: Boolean = false,
    val browsingPath: String = "/",
    val browsingDirs: List<WebDavDirEntry> = emptyList(),
    val browseError: String? = null,
    val probeMessage: String? = null,
    val probeSuccess: Boolean? = null,
    val statusMessage: String? = null,
    val lastError: String? = null,
    val lastSyncAtMs: Long = 0L,
    val lastSyncSummary: String = "",
    val hasPendingLocalChanges: Boolean = false
)
