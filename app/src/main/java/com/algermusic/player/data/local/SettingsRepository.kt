package com.algermusic.player.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.algermusic.player.model.AppSettings
import com.algermusic.player.model.CompletedDownloadItem
import com.algermusic.player.model.CustomPlaylist
import com.algermusic.player.model.PlaylistItem
import com.algermusic.player.model.SongItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

private val Context.algerDataStore: DataStore<Preferences> by preferencesDataStore(name = "alger_music_store")

class SettingsRepository(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
        isLenient = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val keySettings = stringPreferencesKey("app_settings_json")
    private val keyQueue = stringPreferencesKey("play_queue_json")
    private val keyFavorites = stringPreferencesKey("favorites_json")
    private val keyFavoritePlaylists = stringPreferencesKey("favorite_playlists_json")
    private val keyRecentHistory = stringPreferencesKey("recent_history_json")
    private val keyCompletedDownloads = stringPreferencesKey("completed_downloads_json")

    private val _settings = MutableStateFlow(AppSettings())
    val settingsFlow: StateFlow<AppSettings> = _settings.asStateFlow()

    val currentSettings: AppSettings get() = _settings.value

    private val _favorites = MutableStateFlow<List<SongItem>>(emptyList())
    val favoritesFlow: StateFlow<List<SongItem>> = _favorites.asStateFlow()

    private val _favoritePlaylists = MutableStateFlow<List<PlaylistItem>>(emptyList())
    val favoritePlaylistsFlow: StateFlow<List<PlaylistItem>> = _favoritePlaylists.asStateFlow()

    private val _recentHistory = MutableStateFlow<List<SongItem>>(emptyList())
    val recentHistoryFlow: StateFlow<List<SongItem>> = _recentHistory.asStateFlow()

    private val _customPlaylists = MutableStateFlow<List<CustomPlaylist>>(emptyList())
    val customPlaylistsFlow: StateFlow<List<CustomPlaylist>> = _customPlaylists.asStateFlow()

    private val _customLyricOverrides = MutableStateFlow<Map<String, String>>(emptyMap())
    val customLyricOverridesFlow: StateFlow<Map<String, String>> = _customLyricOverrides.asStateFlow()

    // WebDAV 增量云同步本地变更钩子（记录时间戳、30 天软删除墓碑与 30s 防抖推送）
    @Volatile
    var onFavoriteMutated: ((songId: String, isAdded: Boolean) -> Unit)? = null
    @Volatile
    var onCustomPlaylistMutated: ((playlistId: String, isDeleted: Boolean) -> Unit)? = null
    @Volatile
    var onLxScriptsMutated: ((oldScripts: List<com.algermusic.player.model.LxScriptItem>, newScripts: List<com.algermusic.player.model.LxScriptItem>) -> Unit)? = null

    val lyricCacheDir: File by lazy {
        File(context.cacheDir, "lyrics").apply { mkdirs() }
    }

    val coverCacheDir: File by lazy {
        File(context.cacheDir, "audio_covers").apply { mkdirs() }
    }

    val downloadTempDir: File by lazy {
        File(context.cacheDir, "downloads_tmp").apply { mkdirs() }
    }

    private val localSongsCacheFile: File by lazy {
        File(context.filesDir, "local_songs_cache.json")
    }

    private val customPlaylistsFile: File by lazy {
        File(context.filesDir, "custom_playlists.json")
    }

    private val customLyricsFile: File by lazy {
        File(context.filesDir, "custom_lyrics.json")
    }

    suspend fun loadCachedLocalSongs(): List<SongItem> {
        return runCatching {
            if (!localSongsCacheFile.exists()) return emptyList()
            val raw = localSongsCacheFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<SongItem>>(raw)
        }.getOrDefault(emptyList())
    }

    suspend fun saveCachedLocalSongs(songs: List<SongItem>) {
        runCatching {
            val encoded = json.encodeToString(songs)
            val tmp = File(context.filesDir, "local_songs_cache.json.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(localSongsCacheFile)) {
                localSongsCacheFile.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    suspend fun clearCachedLocalSongs() {
        runCatching {
            if (localSongsCacheFile.exists()) localSongsCacheFile.delete()
        }
    }

    suspend fun loadInitialData() {
        val prefs = context.algerDataStore.data.first()
        prefs[keySettings]?.let { raw ->
            runCatching { json.decodeFromString<AppSettings>(raw) }
                .onSuccess { _settings.value = it }
        }
        prefs[keyFavorites]?.let { raw ->
            runCatching { json.decodeFromString<List<SongItem>>(raw) }
                .onSuccess { _favorites.value = it }
        }
        prefs[keyFavoritePlaylists]?.let { raw ->
            runCatching { json.decodeFromString<List<PlaylistItem>>(raw) }
                .onSuccess { _favoritePlaylists.value = it }
        }
        prefs[keyRecentHistory]?.let { raw ->
            runCatching { json.decodeFromString<List<SongItem>>(raw) }
                .onSuccess { _recentHistory.value = it }
        }
        runCatching {
            if (customPlaylistsFile.exists()) {
                val raw = customPlaylistsFile.readText(Charsets.UTF_8)
                if (raw.isNotBlank()) {
                    _customPlaylists.value = json.decodeFromString<List<CustomPlaylist>>(raw)
                }
            }
        }
        runCatching {
            if (customLyricsFile.exists()) {
                val raw = customLyricsFile.readText(Charsets.UTF_8)
                if (raw.isNotBlank()) {
                    _customLyricOverrides.value = json.decodeFromString<Map<String, String>>(raw)
                }
            }
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val old = _settings.value
        val updated = transform(old)
        _settings.value = updated
        if (old.lxMusicScripts != updated.lxMusicScripts) {
            onLxScriptsMutated?.invoke(old.lxMusicScripts, updated.lxMusicScripts)
        }
        scope.launch {
            saveSettings(updated)
        }
    }

    suspend fun saveSettings(settings: AppSettings) {
        _settings.value = settings
        val encoded = json.encodeToString(settings)
        context.algerDataStore.edit { prefs ->
            prefs[keySettings] = encoded
        }
    }

    suspend fun loadSavedQueue(): List<SongItem> {
        val prefs = context.algerDataStore.data.first()
        val raw = prefs[keyQueue] ?: return emptyList()
        return runCatching { json.decodeFromString<List<SongItem>>(raw) }.getOrDefault(emptyList())
    }

    fun saveQueueAsync(queue: List<SongItem>) {
        val snapshot = queue.take(500)
        scope.launch {
            runCatching {
                val encoded = json.encodeToString(snapshot)
                context.algerDataStore.edit { prefs ->
                    prefs[keyQueue] = encoded
                }
            }
        }
    }

    fun isFavorite(songId: String): Boolean {
        return _favorites.value.any { it.id == songId }
    }

    fun toggleFavorite(song: SongItem): Boolean {
        val list = _favorites.value.toMutableList()
        val existingIdx = list.indexOfFirst { it.id == song.id }
        val nowLiked: Boolean
        if (existingIdx >= 0) {
            list.removeAt(existingIdx)
            nowLiked = false
        } else {
            list.add(0, song)
            nowLiked = true
        }
        _favorites.value = list
        onFavoriteMutated?.invoke(song.id, nowLiked)
        scope.launch {
            runCatching {
                context.algerDataStore.edit { prefs ->
                    prefs[keyFavorites] = json.encodeToString(list)
                }
            }
        }
        return nowLiked
    }

    fun isFavoritePlaylist(collectionKey: String): Boolean {
        return _favoritePlaylists.value.any { it.collectionKey == collectionKey }
    }

    fun toggleFavoritePlaylist(playlist: PlaylistItem): Boolean {
        val targetKey = playlist.collectionKey
        val list = _favoritePlaylists.value.toMutableList()
        val existingIdx = list.indexOfFirst { it.collectionKey == targetKey }
        val nowCollected: Boolean
        if (existingIdx >= 0) {
            list.removeAt(existingIdx)
            nowCollected = false
        } else {
            val lightweight = playlist.copy(
                trackCount = if (playlist.tracks.isNotEmpty()) playlist.tracks.size else playlist.trackCount,
                tracks = emptyList()
            )
            list.add(0, lightweight)
            nowCollected = true
        }
        _favoritePlaylists.value = list
        scope.launch {
            runCatching {
                context.algerDataStore.edit { prefs ->
                    prefs[keyFavoritePlaylists] = json.encodeToString(list)
                }
            }
        }
        return nowCollected
    }

    fun addRecentSong(song: SongItem) {
        val list = _recentHistory.value.toMutableList()
        list.removeAll { it.id == song.id }
        list.add(0, song)
        val trimmed = list.take(200)
        _recentHistory.value = trimmed
        scope.launch {
            runCatching {
                context.algerDataStore.edit { prefs ->
                    prefs[keyRecentHistory] = json.encodeToString(trimmed)
                }
            }
        }
    }

    fun clearRecentHistory() {
        _recentHistory.value = emptyList()
        scope.launch {
            runCatching {
                context.algerDataStore.edit { prefs ->
                    prefs[keyRecentHistory] = "[]"
                }
            }
        }
    }

    suspend fun loadCompletedDownloads(): List<CompletedDownloadItem> {
        val prefs = context.algerDataStore.data.first()
        val raw = prefs[keyCompletedDownloads] ?: return emptyList()
        return runCatching { json.decodeFromString<List<CompletedDownloadItem>>(raw) }.getOrDefault(emptyList())
    }

    suspend fun saveCompletedDownloads(items: List<CompletedDownloadItem>) {
        runCatching {
            val encoded = json.encodeToString(items)
            context.algerDataStore.edit { prefs ->
                prefs[keyCompletedDownloads] = encoded
            }
        }
    }

    // ==================== 本地自建跨源混合歌单 ====================

    private fun persistCustomPlaylistsAsync(list: List<CustomPlaylist>) {
        scope.launch {
            runCatching {
                val encoded = json.encodeToString(list)
                val tmp = File(context.filesDir, "custom_playlists.json.tmp")
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(customPlaylistsFile)) {
                    customPlaylistsFile.writeText(encoded, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    fun createCustomPlaylist(
        name: String,
        description: String = "",
        initialSongs: List<SongItem> = emptyList()
    ): CustomPlaylist {
        val now = System.currentTimeMillis()
        val created = CustomPlaylist(
            name = name.trim().ifBlank { "未命名歌单" },
            description = description.trim(),
            songs = initialSongs.distinctBy { it.id },
            createdAtMs = now,
            updatedAtMs = now
        )
        val updated = listOf(created) + _customPlaylists.value
        _customPlaylists.value = updated
        persistCustomPlaylistsAsync(updated)
        onCustomPlaylistMutated?.invoke(created.id, false)
        return created
    }

    fun renameCustomPlaylist(playlistId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return
        val updated = _customPlaylists.value.map {
            if (it.id == playlistId) it.copy(name = trimmed, updatedAtMs = System.currentTimeMillis()) else it
        }
        _customPlaylists.value = updated
        persistCustomPlaylistsAsync(updated)
        onCustomPlaylistMutated?.invoke(playlistId, false)
    }

    fun deleteCustomPlaylist(playlistId: String) {
        val updated = _customPlaylists.value.filterNot { it.id == playlistId }
        _customPlaylists.value = updated
        persistCustomPlaylistsAsync(updated)
        onCustomPlaylistMutated?.invoke(playlistId, true)
    }

    fun addSongToCustomPlaylist(playlistId: String, song: SongItem): Boolean {
        var added = false
        val updated = _customPlaylists.value.map { pl ->
            if (pl.id == playlistId) {
                if (pl.songs.any { it.id == song.id }) {
                    pl
                } else {
                    added = true
                    pl.copy(songs = listOf(song) + pl.songs, updatedAtMs = System.currentTimeMillis())
                }
            } else pl
        }
        if (added) {
            _customPlaylists.value = updated
            persistCustomPlaylistsAsync(updated)
            onCustomPlaylistMutated?.invoke(playlistId, false)
        }
        return added
    }

    fun addSongsToCustomPlaylist(playlistId: String, songs: List<SongItem>): Int {
        var addedCount = 0
        val updated = _customPlaylists.value.map { pl ->
            if (pl.id == playlistId) {
                val existing = pl.songs.map { it.id }.toHashSet()
                val toAdd = songs.filter { existing.add(it.id) }
                addedCount = toAdd.size
                if (toAdd.isNotEmpty()) {
                    pl.copy(songs = pl.songs + toAdd, updatedAtMs = System.currentTimeMillis())
                } else pl
            } else pl
        }
        if (addedCount > 0) {
            _customPlaylists.value = updated
            persistCustomPlaylistsAsync(updated)
            onCustomPlaylistMutated?.invoke(playlistId, false)
        }
        return addedCount
    }

    fun removeSongFromCustomPlaylist(playlistId: String, songId: String) {
        val updated = _customPlaylists.value.map { pl ->
            if (pl.id == playlistId) {
                pl.copy(
                    songs = pl.songs.filterNot { it.id == songId },
                    updatedAtMs = System.currentTimeMillis()
                )
            } else pl
        }
        _customPlaylists.value = updated
        persistCustomPlaylistsAsync(updated)
        onCustomPlaylistMutated?.invoke(playlistId, false)
    }

    // ==================== 手动绑定/切换歌词覆盖 ====================

    private fun persistCustomLyricsAsync(map: Map<String, String>) {
        scope.launch {
            runCatching {
                val encoded = json.encodeToString(map)
                val tmp = File(context.filesDir, "custom_lyrics.json.tmp")
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(customLyricsFile)) {
                    customLyricsFile.writeText(encoded, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    fun getCustomLyricOverride(songId: String): String? =
        _customLyricOverrides.value[songId]?.takeIf { it.isNotBlank() }

    fun setCustomLyricOverride(songId: String, rawLrc: String) {
        if (songId.isBlank() || rawLrc.isBlank()) return
        val updated = _customLyricOverrides.value + (songId to rawLrc)
        _customLyricOverrides.value = updated
        persistCustomLyricsAsync(updated)
    }

    fun clearCustomLyricOverride(songId: String) {
        if (!_customLyricOverrides.value.containsKey(songId)) return
        val updated = _customLyricOverrides.value - songId
        _customLyricOverrides.value = updated
        persistCustomLyricsAsync(updated)
    }

    /**
     * WebDAV 增量同步合并结果写回本地（仅更新受同步字段，保留本机设备设置与 WebDAV 配置）。
     */
    suspend fun applyWebDavMergedData(
        favorites: List<SongItem>,
        customPlaylists: List<CustomPlaylist>,
        lxScripts: List<com.algermusic.player.model.LxScriptItem>
    ) {
        _favorites.value = favorites
        _customPlaylists.value = customPlaylists
        val curSettings = _settings.value
        val activeStillExists = lxScripts.any { it.id == curSettings.activeLxMusicApiId }
        val updatedSettings = curSettings.copy(
            lxMusicScripts = lxScripts,
            activeLxMusicApiId = if (activeStillExists) curSettings.activeLxMusicApiId else lxScripts.firstOrNull()?.id.orEmpty()
        )
        saveSettings(updatedSettings)
        context.algerDataStore.edit { prefs ->
            prefs[keyFavorites] = json.encodeToString(favorites)
        }
        persistCustomPlaylistsAsync(customPlaylists)
    }

    // ==================== 备份恢复整表替换 ====================

    suspend fun replaceAllBackupData(
        settings: AppSettings,
        favorites: List<SongItem>,
        favoritePlaylists: List<PlaylistItem>,
        customPlaylists: List<CustomPlaylist>,
        customLyricOverrides: Map<String, String>
    ) {
        saveSettings(settings)
        _favorites.value = favorites
        _favoritePlaylists.value = favoritePlaylists
        _customPlaylists.value = customPlaylists
        _customLyricOverrides.value = customLyricOverrides
        context.algerDataStore.edit { prefs ->
            prefs[keyFavorites] = json.encodeToString(favorites)
            prefs[keyFavoritePlaylists] = json.encodeToString(favoritePlaylists)
        }
        persistCustomPlaylistsAsync(customPlaylists)
        persistCustomLyricsAsync(customLyricOverrides)
    }
}
