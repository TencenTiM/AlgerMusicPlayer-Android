package com.algermusic.player.player

import android.util.Log
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.algermusic.player.data.api.BilibiliService
import com.algermusic.player.data.api.NeteaseApiClient
import com.algermusic.player.data.api.QqMusicService
import com.algermusic.player.data.api.ThirdPartyMusicService
import com.algermusic.player.data.local.SettingsRepository
import com.algermusic.player.data.lyric.LyricService
import com.algermusic.player.data.unblock.UnblockMusicService
import com.algermusic.player.model.AudioFormatSupport
import com.algermusic.player.model.EqualizerConfig
import com.algermusic.player.model.VocalStemConfig
import com.algermusic.player.model.MusicQualityLevel
import com.algermusic.player.model.ParsedLyric
import com.algermusic.player.model.PlayMode
import com.algermusic.player.model.SongItem
import com.algermusic.player.model.SongQualityTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.random.Random

@Immutable
data class PlaybackProgress(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val activeLineIndex: Int = -1
)

@Immutable
data class PlayerUiState(
    val queue: List<SongItem> = emptyList(),
    val currentSong: SongItem? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val durationMs: Long = 0L,
    val playMode: PlayMode = PlayMode.LOOP_ALL,
    val playbackRate: Float = 1.0f,
    val qualityBadge: String = "",
    val sourceBadge: String = "",
    val parsedLyric: ParsedLyric = ParsedLyric(),
    val lyricOffsetMs: Int = 0,
    val showTranslation: Boolean = false,
    val showRomaji: Boolean = false,
    val statusMessage: String? = null,
    val equalizerConfig: EqualizerConfig = EqualizerConfig(),
    val vocalStemConfig: VocalStemConfig = VocalStemConfig(),
    val activeForcePlatform: String? = null,
    val availableQualityTiers: List<SongQualityTier> = emptyList(),
    val isProbingQualities: Boolean = false
)

class PlayerController(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val apiClient: NeteaseApiClient,
    private val unblockService: UnblockMusicService,
    private val lyricService: LyricService,
    private val eqProcessor: TenBandEqualizerAudioProcessor,
    private val qqMusicService: QqMusicService? = null,
    private val bilibiliService: BilibiliService? = null,
    private val thirdPartyMusicService: ThirdPartyMusicService? = null,
    private val nasMusicService: com.algermusic.player.data.nas.NasMusicService? = null,
    private val downloadManager: com.algermusic.player.data.download.DownloadManagerService? = null
) {
    companion object {
        private const val ONLINE_PREFETCH_TTL_MS = 180_000L
        private const val LOCAL_NAS_PREFETCH_TTL_MS = 300_000L
        private const val PREFETCH_DELAY_MS = 800L
        private const val DELAYED_CACHE_WARM_MS = 2_500L
        private const val FIRST_FRAME_STALL_WATCHDOG_MS = 2_500L
        const val SLEEP_TIMER_AFTER_CURRENT_SONG = -1

        /**
         * 判断用户是否指定了「单一外部音源」（如 kuwo / bilibili / qishui / lx:<id> 等）。
         * 严格单源锁定：若该音源不可用，直接报错提示，严禁静默回退到网易云官方 VIP 试听流。
         */
        fun isExplicitSingleSource(sourceKey: String?): Boolean {
            val k = sourceKey?.trim()?.lowercase().orEmpty()
            return k.isNotEmpty() && k !in setOf("auto", "unblock_all", "builtin_all", "lx_all", "lxmusic")
        }

        private fun formatExplicitSourceLabel(sourceKey: String): String = when (sourceKey.lowercase()) {
            "netease" -> "网易云官方"
            "bilibili" -> "B 站音频"
            "qishui" -> "汽水音乐"
            "kuwo" -> "酷我"
            "kugou" -> "酷狗"
            "qq" -> "QQ 音乐"
            "migu" -> "咪咕"
            "gdmusic" -> "GD 音乐台"
            "pyncmd" -> "PYNCMD"
            "custom" -> "自定义音源"
            else -> if (sourceKey.startsWith("lx:", ignoreCase = true)) "落雪自定义音源" else sourceKey
        }
        const val SLEEP_TIMER_AFTER_SONG_SENTINEL_MS = -1L

        /**
         * 登录态智能路由纯决策函数（网易云 / QQ 音乐独立判断）：
         * - 未登录某平台且开启自动解灰 → 优先走第三方多源（跳过游客 128k / 30s 试听）
         * - 已登录某平台 → 优先走该平台官方会员路线（不让第三方盲竞速覆盖）
         */
        internal fun shouldPreferThirdPartyBeforeOfficial(
            isNeteaseSong: Boolean,
            isNeteaseLoggedIn: Boolean,
            isQqSong: Boolean,
            isQqLoggedIn: Boolean,
            enableAutoUnblock: Boolean,
            forcePlatform: String?
        ): Boolean {
            if (!enableAutoUnblock) return false
            if (forcePlatform.equals("netease", ignoreCase = true)) return false
            if (isNeteaseSong && !isNeteaseLoggedIn) return true
            if (isQqSong && !isQqLoggedIn) return true
            return false
        }

        /**
         * 下载音质档位严格降序去重，并按自动解灰状态统一可点击标记（最高音质永远排在第 1 位）
         */
        internal fun sortAndNormalizeDownloadTiers(
            tiers: List<SongQualityTier>,
            enableAutoUnblock: Boolean,
            effectiveMaxRank: Int = MusicQualityLevel.getQualityRank(MusicQualityLevel.STANDARD)
        ): List<SongQualityTier> {
            val base = if (tiers.isEmpty()) {
                listOf(
                    SongQualityTier(MusicQualityLevel.HIRES, 1_800_000, 0L, 96000, playableNow = enableAutoUnblock),
                    SongQualityTier(MusicQualityLevel.LOSSLESS, 999_000, 0L, 44100, playableNow = enableAutoUnblock),
                    SongQualityTier(MusicQualityLevel.EXHIGH, 320_000, 0L, 44100, playableNow = true),
                    SongQualityTier(MusicQualityLevel.STANDARD, 128_000, 0L, 44100, playableNow = true)
                )
            } else {
                tiers
            }
            val dedup = linkedMapOf<String, SongQualityTier>()
            for (tier in base) {
                val key = tier.level.trim().lowercase()
                if (key.isBlank()) continue
                val existing = dedup[key]
                val rank = MusicQualityLevel.getQualityRank(key)
                val playable = if (enableAutoUnblock) true else (tier.playableNow || rank <= effectiveMaxRank)
                val normalized = tier.copy(level = key, playableNow = playable)
                if (existing == null ||
                    normalized.sizeBytes > existing.sizeBytes ||
                    normalized.bitrateBps > existing.bitrateBps ||
                    (normalized.playableNow && !existing.playableNow)
                ) {
                    dedup[key] = normalized
                }
            }
            return dedup.values.sortedByDescending { MusicQualityLevel.getQualityRank(it.level) }
        }
    }

    private data class CachedStream(
        val stream: ResolvedPlayableStream,
        val cachedAtMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()
    private val _playbackProgress = MutableStateFlow(PlaybackProgress())
    val playbackProgressFlow: StateFlow<PlaybackProgress> = _playbackProgress.asStateFlow()
    private val _sleepTimerRemainingMs = MutableStateFlow<Long?>(null)
    val sleepTimerRemainingFlow: StateFlow<Long?> = _sleepTimerRemainingMs.asStateFlow()
    private val _sleepTimerFinishCurrentSong = MutableStateFlow(settingsRepo.currentSettings.sleepTimerFinishCurrentSong)
    val sleepTimerFinishCurrentSongFlow: StateFlow<Boolean> = _sleepTimerFinishCurrentSong.asStateFlow()
    val peakLevelFlow: StateFlow<Float> = eqProcessor.peakLevel

    private var mediaController: MediaController? = null
    private val controllerMutex = Mutex()
    private var loadJob: Job? = null
    private var losslessUpgradeJob: Job? = null
    private var prefetchJob: Job? = null
    private var prefetchRenewJob: Job? = null
    private var delayedStreamCacheJob: Job? = null
    private var firstFrameWatchdogJob: Job? = null
    private var qualityProbeJob: Job? = null
    private var lastProbedSongId: String? = null
    private val failedPlatformsForCurrentSong = mutableSetOf<String>()
    private var currentFallbackAttempts = 0
    private var positionTickerJob: Job? = null
    private var crossfadeJob: Job? = null
    private var crossfadeTriggeredForSongId: String? = null
    private var qishuiPreviewGuardJob: Job? = null
    private var qishuiUpgradedSongId: String? = null
    private var sleepTimerJob: Job? = null
    private var lastSleepEndTimeMs: Long? = null
    private var suppressAutoAdvance = false
    private val prefetchedStreams = ConcurrentHashMap<String, CachedStream>()
    private val preloadedLyrics = ConcurrentHashMap<String, Pair<Long, ParsedLyric>>()
    private val renewingSongIds = ConcurrentHashMap.newKeySet<String>()
    private val verifiedNasCoverCache = ConcurrentHashMap<String, String>()
    private val _verifiedNasCoverFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    val verifiedNasCoverFlow: StateFlow<Map<String, String>> = _verifiedNasCoverFlow.asStateFlow()
    private var nasPlayBehaviorJob: Job? = null
    private var autoPlayTriggeredOnColdStart = false

    /** 由 MainViewModel 注入精选/NAS 曲库候选池，供「无限续播 -> 精选歌曲」使用 */
    @Volatile
    var featuredSongsProvider: ((SongItem?) -> List<SongItem>)? = null

    suspend fun initialize() {
        val settings = settingsRepo.currentSettings
        eqProcessor.applyConfig(settings.equalizer)
        eqProcessor.applyStemConfig(settings.stemSeparation)
        val savedQueue = settingsRepo.loadSavedQueue()
        val restoredSong = settings.lastPlayedSong ?: savedQueue.firstOrNull()
        applyCurrentAudioEnhancements(restoredSong)
        val restoredPos = if (restoredSong != null) settings.lastPlayedPositionMs else 0L
        val restoredDuration = restoredSong?.durationMs ?: 0L

        _playbackProgress.value = PlaybackProgress(
            positionMs = restoredPos,
            durationMs = restoredDuration,
            activeLineIndex = -1
        )
        _uiState.update {
            it.copy(
                queue = savedQueue,
                currentSong = restoredSong,
                durationMs = restoredDuration,
                playMode = settings.playMode,
                playbackRate = settings.playbackRate,
                lyricOffsetMs = settings.lyricOffsetMs,
                showTranslation = if (settings.showTranslationExplicitlySet) settings.showTranslation else false,
                showRomaji = settings.showRomaji,
                equalizerConfig = settings.equalizer,
                vocalStemConfig = settings.stemSeparation,
                activeForcePlatform = settings.preferredMusicSource?.takeIf {
                    it.isNotBlank() && !it.equals("auto", ignoreCase = true)
                },
                qualityBadge = restoredSong?.playingQualityBadge.orEmpty(),
                sourceBadge = formatPlatformBadge(restoredSong?.resolvedPlatform ?: restoredSong?.source)
            )
        }

        if (restoredSong != null) {
            scope.launch {
                val lyric = lyricService.getParsedLyric(restoredSong)
                _uiState.update { it.copy(parsedLyric = lyric) }
                _playbackProgress.update { prog ->
                    prog.copy(
                        activeLineIndex = LyricService.findActiveLineIndex(
                            lyric,
                            prog.positionMs,
                            _uiState.value.lyricOffsetMs
                        )
                    )
                }
                maybeVerifyAndApplyNasCover(restoredSong)
            }
        }

        ensureMediaController()
        if (!autoPlayTriggeredOnColdStart && settings.autoPlayOnLaunch && restoredSong != null) {
            autoPlayTriggeredOnColdStart = true
            playSong(restoredSong, initialSeekMs = restoredPos)
        }
    }

    private suspend fun ensureMediaController(): MediaController? {
        mediaController?.let { return it }
        return controllerMutex.withLock {
            mediaController?.let { return@withLock it }
            val sessionToken = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            val controller = suspendCancellableCoroutine<MediaController?> { cont ->
                val future = MediaController.Builder(context, sessionToken).buildAsync()
                future.addListener(
                    {
                        val mc = runCatching { future.get() }.getOrNull()
                        if (cont.isActive) cont.resume(mc)
                    },
                    ContextCompat.getMainExecutor(context)
                )
            }
            if (controller != null) {
                mediaController = controller
                attachPlayerListener(controller)
                controller.playbackParameters = PlaybackParameters(_uiState.value.playbackRate)
            }
            controller
        }
    }

    private fun attachPlayerListener(controller: MediaController) {
        controller.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _uiState.update { it.copy(isPlaying = isPlaying) }
                if (isPlaying) {
                    startPositionTicker()
                    scheduleDelayedBackgroundStreamCache(controller)
                } else {
                    stopPositionTicker()
                    delayedStreamCacheJob?.cancel()
                    saveCurrentPlaybackSnapshot()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val buffering = playbackState == Player.STATE_BUFFERING
                _uiState.update { it.copy(isBuffering = buffering) }
                if (buffering) {
                    scheduleFirstFrameStallWatchdog(controller)
                } else {
                    firstFrameWatchdogJob?.cancel()
                }
                if (playbackState == Player.STATE_READY) {
                    checkQishuiRuntimePreviewGuard(controller)
                    if (controller.isPlaying) {
                        scheduleDelayedBackgroundStreamCache(controller)
                    }
                }
                if (playbackState == Player.STATE_ENDED && !suppressAutoAdvance) {
                    onSongEndedNaturally()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                PlaybackFlightRecorder.error(
                    "PLAY",
                    "ExoPlayer 播放异常 code=${error.errorCodeName}(${error.errorCode}) song=${_uiState.value.currentSong?.name} msg=${error.message}"
                )
                handlePlaybackErrorWithFallback(error)
            }
        })
    }

    private fun checkQishuiRuntimePreviewGuard(controller: MediaController) {
        val state = _uiState.value
        val song = state.currentSong ?: return
        if (!song.source.equals("qishui", ignoreCase = true)) return
        if (!song.resolvedPlatform.equals("qishui", ignoreCase = true)) return
        if (state.activeForcePlatform != null) return
        val settings = settingsRepo.currentSettings
        if (!settings.enableMusicUnblock) return
        if (qishuiUpgradedSongId == song.id) return

        val actualDurationMs = controller.duration
        if (actualDurationMs <= 0L) return
        val isPreview = ThirdPartyMusicService.isLikelyPreview(
            streamDurationSec = actualDurationMs / 1000.0,
            expectedDurationMs = song.durationMs,
            explicitPreviewFlag = false,
            fromSharePage = false
        )
        if (!isPreview) return

        qishuiUpgradedSongId = song.id
        qishuiPreviewGuardJob?.cancel()
        qishuiPreviewGuardJob = scope.launch {
            val targetQuality = settings.musicQuality
            val preferLossless = MusicQualityLevel.getQualityRank(targetQuality) >=
                MusicQualityLevel.getQualityRank(MusicQualityLevel.LOSSLESS)
            val fullStream = withContext(Dispatchers.IO) {
                unblockService.matchAudioUrl(
                    song = song,
                    preferLossless = preferLossless,
                    targetQualityLevel = targetQuality,
                    allowFastStart = false
                )
            } ?: return@launch
            if (_uiState.value.currentSong?.id != song.id) return@launch
            val kbps = fullStream.bitrateKbps
            val level = MusicQualityLevel.inferActualQualityLevel(null, fullStream.url, kbps, fullStream.sizeBytes)
            val badge = MusicQualityLevel.formatActualQualityBadge(level, null, kbps, targetQuality)
            applyUpgradedStream(song, fullStream.url, fullStream.platform, kbps, fullStream.sizeBytes, level, badge)
            _uiState.update { it.copy(statusMessage = "已自动切换第三方完整版") }
        }
    }

    private fun handlePlaybackErrorWithFallback(error: PlaybackException) {
        val song = _uiState.value.currentSong
        if (song == null || song.isLocalSong) {
            _uiState.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    statusMessage = "播放出错: ${error.localizedMessage ?: error.errorCodeName}"
                )
            }
            return
        }

        val failedPlat = (song.resolvedPlatform ?: _uiState.value.activeForcePlatform ?: song.source)
            .trim()
            .lowercase()
        if (failedPlat.isNotBlank()) {
            failedPlatformsForCurrentSong.add(failedPlat)
        }

        if (currentFallbackAttempts >= 3) {
            _uiState.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    statusMessage = "播放出错: 多个音源均不可播放 (${error.errorCodeName})"
                )
            }
            return
        }

        currentFallbackAttempts++
        val attempt = currentFallbackAttempts
        val failedSnapshot = failedPlatformsForCurrentSong.toSet()

        _uiState.update {
            it.copy(
                isPlaying = false,
                isBuffering = true,
                statusMessage = "当前音源不可播放，自动切换备用音源 ($attempt/3)..."
            )
        }

        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                val settings = settingsRepo.currentSettings
                val targetQuality = settings.musicQuality
                val preferLossless = MusicQualityLevel.getQualityRank(targetQuality) >=
                    MusicQualityLevel.getQualityRank(MusicQualityLevel.LOSSLESS)

                val candidatePlatforms = buildList {
                    addAll(settings.enabledMusicSources)
                    addAll(listOf("lxmusic", "gdmusic", "pyncmd", "kuwo", "kugou", "migu"))
                }.map { it.trim().lowercase() }
                    .distinct()
                    .filter { plat ->
                        plat.isNotBlank() &&
                            plat !in failedSnapshot &&
                            failedSnapshot.none { f -> f.startsWith("lx:") && plat == "lxmusic" && settings.lxMusicScripts.size <= 1 }
                    }

                val backup = withContext(Dispatchers.IO) {
                    if (candidatePlatforms.isEmpty()) return@withContext null
                    val firstTry = unblockService.matchAudioUrl(
                        song = song,
                        preferredPlatforms = candidatePlatforms,
                        preferLossless = preferLossless,
                        targetQualityLevel = targetQuality,
                        allowFastStart = true
                    )
                    if (firstTry != null && firstTry.url.isNotBlank() && firstTry.url != song.playMusicUrl) {
                        return@withContext firstTry
                    }
                    // 若首次命中的仍是同一条失效链接，排除该平台后再用剩余源重试一次
                    val retryPlatforms = candidatePlatforms.filterNot { p ->
                        firstTry != null && (p.equals(firstTry.platform, ignoreCase = true) ||
                            (firstTry.platform.startsWith("lx:", ignoreCase = true) && p == "lxmusic"))
                    }
                    if (retryPlatforms.isEmpty()) null
                    else unblockService.matchAudioUrl(
                        song = song,
                        preferredPlatforms = retryPlatforms,
                        preferLossless = false,
                        targetQualityLevel = MusicQualityLevel.EXHIGH,
                        allowFastStart = true
                    )
                }

                if (_uiState.value.currentSong?.id != song.id) return@launch

                if (backup == null || backup.url.isBlank() || backup.url == song.playMusicUrl) {
                    _uiState.update {
                        it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            statusMessage = "播放出错: 备用音源暂不可用 (${error.errorCodeName})"
                        )
                    }
                    return@launch
                }

                val resumePosMs = _playbackProgress.value.positionMs.takeIf { it > 1000L } ?: 0L
                val kbps = backup.bitrateKbps
                val level = MusicQualityLevel.inferActualQualityLevel(null, backup.url, kbps, backup.sizeBytes)
                val badge = MusicQualityLevel.formatActualQualityBadge(level, null, kbps, targetQuality)
                val enrichedSong = song.copy(
                    playMusicUrl = backup.url,
                    resolvedPlatform = backup.platform,
                    playingQualityBadge = badge,
                    playingQualityLevel = level,
                    playingBitrateKbps = kbps,
                    playingSizeBytes = backup.sizeBytes
                )

                val newQueueWithMeta = _uiState.value.queue.map {
                    if (it.id == enrichedSong.id) enrichedSong else it
                }
                settingsRepo.saveQueueAsync(newQueueWithMeta)

                _uiState.update {
                    it.copy(
                        queue = newQueueWithMeta,
                        currentSong = enrichedSong,
                        isBuffering = false,
                        qualityBadge = badge,
                        sourceBadge = formatPlatformBadge(backup.platform),
                        statusMessage = "已自动切换至 ${formatPlatformBadge(backup.platform)}"
                    )
                }

                val mc = ensureMediaController() ?: return@launch
                suppressAutoAdvance = true
                mc.setMediaItem(buildMediaItem(enrichedSong, backup.url))
                mc.playbackParameters = PlaybackParameters(_uiState.value.playbackRate)
                mc.prepare()
                if (resumePosMs > 0L) {
                    mc.seekTo(resumePosMs)
                }
                mc.play()
                suppressAutoAdvance = false
            } catch (_: CancellationException) {
            } catch (ex: Exception) {
                suppressAutoAdvance = false
                _uiState.update {
                    it.copy(
                        isPlaying = false,
                        isBuffering = false,
                        statusMessage = "备用音源切换失败: ${ex.message}"
                    )
                }
            }
        }
    }

    fun probeAvailableQualitiesForCurrentSong(forceRefresh: Boolean = false) {
        val song = _uiState.value.currentSong ?: return
        if (!forceRefresh && lastProbedSongId == song.id && _uiState.value.availableQualityTiers.isNotEmpty()) {
            return
        }
        qualityProbeJob?.cancel()
        lastProbedSongId = song.id
        _uiState.update { it.copy(isProbingQualities = true) }

        qualityProbeJob = scope.launch {
            val probed = withContext(Dispatchers.IO) {
                val map = linkedMapOf<String, SongQualityTier>()

                // 1. 网易云真实音质明细 API（含真实码率、体积与采样率）
                if (song.numericId > 0L) {
                    runCatching { apiClient.getSongQualityDetail(song.numericId) }
                        .getOrDefault(emptyList())
                        .forEach { t -> map[t.level.lowercase()] = t }
                }

                // 2. QQ 音乐真实音质明细 API（size_128mp3 / size_320mp3 / size_flac / size_hires / size_new）
                val qqMid = song.qqSongMid?.takeIf { it.isNotBlank() }
                    ?: if (song.source.equals("qq", ignoreCase = true)) song.id.removePrefix("qq_") else null
                if (!qqMid.isNullOrBlank() && qqMusicService != null) {
                    runCatching { qqMusicService.getSongAvailableQualities(qqMid) }
                        .getOrDefault(emptyList())
                        .forEach { t -> map.putIfAbsent(t.level.lowercase(), t) }
                }

                // 3. 酷狗多档 Hash 实测档位
                if (song.source.equals("kugou", ignoreCase = true) || !song.kugouHash.isNullOrBlank()) {
                    if (!song.kugouHash.isNullOrBlank()) {
                        map.putIfAbsent(MusicQualityLevel.STANDARD, SongQualityTier(MusicQualityLevel.STANDARD, 128_000, 0L, 44100))
                    }
                    if (!song.kugou320Hash.isNullOrBlank()) {
                        map.putIfAbsent(MusicQualityLevel.EXHIGH, SongQualityTier(MusicQualityLevel.EXHIGH, 320_000, 0L, 44100))
                    }
                    if (!song.kugouSqHash.isNullOrBlank()) {
                        map.putIfAbsent(MusicQualityLevel.LOSSLESS, SongQualityTier(MusicQualityLevel.LOSSLESS, 999_000, 0L, 44100))
                    }
                    if (!song.kugouResHash.isNullOrBlank()) {
                        map.putIfAbsent(MusicQualityLevel.HIRES, SongQualityTier(MusicQualityLevel.HIRES, 1_800_000, 0L, 96000))
                    }
                }

                // 4. 酷我 / 咪咕 / 汽水等原生最高音质提示
                val hint = song.nativeQualityHint?.trim()?.lowercase().orEmpty()
                if (map.isEmpty() && hint.isNotBlank()) {
                    val maxRank = when {
                        hint.contains("hi-res") || hint.contains("hires") -> MusicQualityLevel.getQualityRank(MusicQualityLevel.HIRES)
                        hint.contains("flac") || hint.contains("sq") -> MusicQualityLevel.getQualityRank(MusicQualityLevel.LOSSLESS)
                        hint.contains("320") -> MusicQualityLevel.getQualityRank(MusicQualityLevel.EXHIGH)
                        else -> MusicQualityLevel.getQualityRank(MusicQualityLevel.STANDARD)
                    }
                    listOf(
                        MusicQualityLevel.STANDARD to 128_000,
                        MusicQualityLevel.EXHIGH to 320_000,
                        MusicQualityLevel.LOSSLESS to 999_000,
                        MusicQualityLevel.HIRES to 1_800_000
                    ).forEach { (lvl, br) ->
                        if (MusicQualityLevel.getQualityRank(lvl) <= maxRank) {
                            map.putIfAbsent(lvl, SongQualityTier(lvl, br, 0L, if (lvl == MusicQualityLevel.HIRES) 96000 else 44100))
                        }
                    }
                }

                // 5. 计算当前账号/源真实可播最高音质上限，区分「实测可播」与「曲库有源(需VIP/解灰)」
                val settings = settingsRepo.currentSettings
                val forcePlat = _uiState.value.activeForcePlatform?.trim()?.lowercase()
                var effectiveMaxRank = MusicQualityLevel.getQualityRank(
                    _uiState.value.currentSong?.playingQualityLevel ?: MusicQualityLevel.STANDARD
                )
                if (song.numericId > 0L && (forcePlat == null || forcePlat == "netease")) {
                    val probeTop = runCatching {
                        apiClient.getSongUrlWithLevel(song.numericId, MusicQualityLevel.JYMASTER)
                    }.getOrNull()
                    if (probeTop != null && !probeTop.url.isNullOrBlank() && !probeTop.isFreeTrial) {
                        val kbps = if (probeTop.bitrate >= 1000) probeTop.bitrate / 1000 else probeTop.bitrate
                        val realLvl = MusicQualityLevel.inferActualQualityLevel(
                            probeTop.level, probeTop.url, kbps, probeTop.size
                        )
                        effectiveMaxRank = maxOf(effectiveMaxRank, MusicQualityLevel.getQualityRank(realLvl))
                    }
                }
                if (settings.enableMusicUnblock && forcePlat != "netease") {
                    val hasHiResUnblock = settings.lxMusicScripts.any { it.enabled } ||
                        settings.enabledMusicSources.any { it in listOf("gdmusic", "pyncmd", "kuwo", "kugou") }
                    if (hasHiResUnblock) {
                        effectiveMaxRank = maxOf(effectiveMaxRank, MusicQualityLevel.getQualityRank(MusicQualityLevel.JYMASTER))
                    } else {
                        effectiveMaxRank = maxOf(effectiveMaxRank, MusicQualityLevel.getQualityRank(MusicQualityLevel.EXHIGH))
                    }
                }

                // 6. 合并当前实际正在播放的真实音质档位（确保实测可播的这一档一定显示为可用）
                val actualLvl = _uiState.value.currentSong?.playingQualityLevel?.trim()?.lowercase().orEmpty()
                if (actualLvl.isNotBlank() && actualLvl in MusicQualityLevel.allOrderedLevels) {
                    val curSong = _uiState.value.currentSong
                    val kbps = curSong?.playingBitrateKbps ?: 0
                    val size = curSong?.playingSizeBytes ?: 0L
                    val existing = map[actualLvl]
                    if (existing == null || (existing.sizeBytes <= 0L && size > 0L)) {
                        map[actualLvl] = SongQualityTier(
                            level = actualLvl,
                            bitrateBps = if (kbps > 0) kbps * 1000 else (existing?.bitrateBps ?: 0),
                            sizeBytes = if (size > 0L) size else (existing?.sizeBytes ?: 0L),
                            sampleRate = existing?.sampleRate ?: 44100,
                            playableNow = true
                        )
                    }
                }

                map.values.map { tier ->
                    val r = MusicQualityLevel.getQualityRank(tier.level)
                    val playable = tier.level.equals(actualLvl, ignoreCase = true) || r <= effectiveMaxRank
                    tier.copy(playableNow = playable)
                }.sortedByDescending { MusicQualityLevel.getQualityRank(it.level) }
            }

            if (_uiState.value.currentSong?.id == song.id) {
                _uiState.update {
                    it.copy(
                        availableQualityTiers = probed,
                        isProbingQualities = false
                    )
                }
            }
        }
    }

    suspend fun probeQualitiesForSong(song: SongItem): List<SongQualityTier> {
        // 如果是当前正在播放的歌曲且已经实测完成，直接命中内存缓存（0ms）
        val cur = _uiState.value
        if (cur.currentSong?.id == song.id && cur.availableQualityTiers.isNotEmpty() && !cur.isProbingQualities) {
            return cur.availableQualityTiers
        }
        return withContext(Dispatchers.IO) {
            val map = linkedMapOf<String, SongQualityTier>()

            // 1. 网易云真实音质明细 API（含真实码率、体积与采样率）
            if (song.numericId > 0L) {
                runCatching { apiClient.getSongQualityDetail(song.numericId) }
                    .getOrDefault(emptyList())
                    .forEach { t -> map[t.level.lowercase()] = t }
            }

            // 2. QQ 音乐真实音质明细 API
            val qqMid = song.qqSongMid?.takeIf { it.isNotBlank() }
                ?: if (song.source.equals("qq", ignoreCase = true)) song.id.removePrefix("qq_") else null
            if (!qqMid.isNullOrBlank() && qqMusicService != null) {
                runCatching { qqMusicService.getSongAvailableQualities(qqMid) }
                    .getOrDefault(emptyList())
                    .forEach { t -> map.putIfAbsent(t.level.lowercase(), t) }
            }

            // 3. 酷狗多档 Hash 实测档位
            if (song.source.equals("kugou", ignoreCase = true) || !song.kugouHash.isNullOrBlank()) {
                if (!song.kugouHash.isNullOrBlank()) {
                    map.putIfAbsent(MusicQualityLevel.STANDARD, SongQualityTier(MusicQualityLevel.STANDARD, 128_000, 0L, 44100))
                }
                if (!song.kugou320Hash.isNullOrBlank()) {
                    map.putIfAbsent(MusicQualityLevel.EXHIGH, SongQualityTier(MusicQualityLevel.EXHIGH, 320_000, 0L, 44100))
                }
                if (!song.kugouSqHash.isNullOrBlank()) {
                    map.putIfAbsent(MusicQualityLevel.LOSSLESS, SongQualityTier(MusicQualityLevel.LOSSLESS, 999_000, 0L, 44100))
                }
                if (!song.kugouResHash.isNullOrBlank()) {
                    map.putIfAbsent(MusicQualityLevel.HIRES, SongQualityTier(MusicQualityLevel.HIRES, 1_800_000, 0L, 96000))
                }
            }

            // 4. 酷我 / 咪咕 / 汽水等原生最高音质提示
            val hint = song.nativeQualityHint?.trim()?.lowercase().orEmpty()
            if (map.isEmpty() && hint.isNotBlank()) {
                val maxRank = when {
                    hint.contains("hi-res") || hint.contains("hires") -> MusicQualityLevel.getQualityRank(MusicQualityLevel.HIRES)
                    hint.contains("flac") || hint.contains("sq") -> MusicQualityLevel.getQualityRank(MusicQualityLevel.LOSSLESS)
                    hint.contains("320") -> MusicQualityLevel.getQualityRank(MusicQualityLevel.EXHIGH)
                    else -> MusicQualityLevel.getQualityRank(MusicQualityLevel.STANDARD)
                }
                listOf(
                    MusicQualityLevel.STANDARD to 128_000,
                    MusicQualityLevel.EXHIGH to 320_000,
                    MusicQualityLevel.LOSSLESS to 999_000,
                    MusicQualityLevel.HIRES to 1_800_000
                ).forEach { (lvl, br) ->
                    if (MusicQualityLevel.getQualityRank(lvl) <= maxRank) {
                        map.putIfAbsent(lvl, SongQualityTier(lvl, br, 0L, if (lvl == MusicQualityLevel.HIRES) 96000 else 44100))
                    }
                }
            }

            // 5. 若是 B站音频或兜底无元数据，给出标准可用档位（最高音质排第一位）
            val settings = settingsRepo.currentSettings
            if (map.isEmpty()) {
                if (song.source.equals("bilibili", ignoreCase = true)) {
                    map[MusicQualityLevel.EXHIGH] = SongQualityTier(MusicQualityLevel.EXHIGH, 192_000, 0L, 44100, playableNow = true)
                } else {
                    map[MusicQualityLevel.HIRES] = SongQualityTier(MusicQualityLevel.HIRES, 1_800_000, 0L, 96000, playableNow = settings.enableMusicUnblock)
                    map[MusicQualityLevel.LOSSLESS] = SongQualityTier(MusicQualityLevel.LOSSLESS, 999_000, 0L, 44100, playableNow = settings.enableMusicUnblock)
                    map[MusicQualityLevel.EXHIGH] = SongQualityTier(MusicQualityLevel.EXHIGH, 320_000, 0L, 44100, playableNow = true)
                    map[MusicQualityLevel.STANDARD] = SongQualityTier(MusicQualityLevel.STANDARD, 128_000, 0L, 44100, playableNow = true)
                }
            }

            // 6. 结合当前账号与解灰能力计算实际可下载上限（开启自动解灰时不灰显锁定无损/高品）
            var effectiveMaxRank = MusicQualityLevel.getQualityRank(MusicQualityLevel.STANDARD)
            if (song.numericId > 0L) {
                val probeTop = runCatching {
                    apiClient.getSongUrlWithLevel(song.numericId, MusicQualityLevel.JYMASTER)
                }.getOrNull()
                if (probeTop != null && !probeTop.url.isNullOrBlank() && !probeTop.isFreeTrial) {
                    val kbps = if (probeTop.bitrate >= 1000) probeTop.bitrate / 1000 else probeTop.bitrate
                    val realLvl = MusicQualityLevel.inferActualQualityLevel(
                        probeTop.level, probeTop.url, kbps, probeTop.size
                    )
                    effectiveMaxRank = maxOf(effectiveMaxRank, MusicQualityLevel.getQualityRank(realLvl))
                }
            }
            if (settings.enableMusicUnblock) {
                effectiveMaxRank = MusicQualityLevel.getQualityRank(MusicQualityLevel.JYMASTER)
            }

            sortAndNormalizeDownloadTiers(
                tiers = map.values.toList(),
                enableAutoUnblock = settings.enableMusicUnblock,
                effectiveMaxRank = effectiveMaxRank
            )
        }
    }

    private fun startPositionTicker() {
        positionTickerJob?.cancel()
        positionTickerJob = scope.launch {
            while (isActive) {
                val mc = mediaController
                if (mc != null && mc.isPlaying) {
                    val pos = mc.currentPosition.coerceAtLeast(0L)
                    val curState = _uiState.value
                    val dur = mc.duration.takeIf { it > 0L } ?: curState.currentSong?.durationMs ?: 0L
                    if (dur != curState.durationMs) {
                        _uiState.update { it.copy(durationMs = dur) }
                    }
                    val activeIdx = LyricService.findActiveLineIndex(
                        curState.parsedLyric,
                        pos,
                        curState.lyricOffsetMs + LyricService.LYRIC_VISUAL_LEAD_MS
                    )
                    _playbackProgress.value = PlaybackProgress(
                        positionMs = pos,
                        durationMs = dur,
                        activeLineIndex = activeIdx
                    )
                    val fadeSec = settingsRepo.currentSettings.crossfadeDurationSec.coerceIn(0, 8)
                    val songId = curState.currentSong?.id
                    if (!songId.isNullOrBlank() && dur > 30_000L && pos > 10_000L) {
                        maybeRenewNextSongPrefetch(songId, pos, dur)
                    }
                    if (fadeSec > 0 && dur > 15_000L && !songId.isNullOrBlank()) {
                        val fadeMs = fadeSec * 1000L
                        val remaining = dur - pos
                        if (remaining in 1L..fadeMs) {
                            val ratio = (remaining.toFloat() / fadeMs.toFloat()).coerceIn(0.05f, 1.0f)
                            mc.volume = ratio
                            if (remaining <= 220L && crossfadeTriggeredForSongId != songId && !suppressAutoAdvance) {
                                crossfadeTriggeredForSongId = songId
                                onSongEndedNaturally()
                            }
                        } else if (crossfadeJob?.isActive != true && mc.volume < 0.99f) {
                            mc.volume = 1.0f
                        }
                    }
                }
                delay(50L)
            }
        }
    }

    private fun stopPositionTicker() {
        positionTickerJob?.cancel()
        positionTickerJob = null
    }

    fun playSong(
        song: SongItem,
        newQueue: List<SongItem>? = null,
        forcePlatform: String? = null,
        forceQuality: String? = null,
        initialSeekMs: Long = 0L,
        allowFastStart: Boolean = true
    ) {
        loadJob?.cancel()
        losslessUpgradeJob?.cancel()
        prefetchJob?.cancel()
        prefetchRenewJob?.cancel()
        delayedStreamCacheJob?.cancel()
        firstFrameWatchdogJob?.cancel()
        nasPlayBehaviorJob?.cancel()
        qualityProbeJob?.cancel()
        failedPlatformsForCurrentSong.clear()
        currentFallbackAttempts = 0
        lastProbedSongId = null
        val updatedQueue = if (newQueue != null) {
            newQueue.toList()
        } else {
            val cur = _uiState.value.queue
            if (cur.any { it.id == song.id }) cur else listOf(song) + cur
        }
        if (newQueue != null) {
            settingsRepo.saveQueueAsync(updatedQueue)
        } else if (updatedQueue != _uiState.value.queue) {
            settingsRepo.saveQueueAsync(updatedQueue)
        }

        val defaultPreferred = settingsRepo.currentSettings.preferredMusicSource
            ?.takeIf { it.isNotBlank() && !it.equals("auto", ignoreCase = true) }
        val activePlatform = when {
            forcePlatform == "auto" -> null
            forcePlatform != null -> forcePlatform
            else -> defaultPreferred
        }

        _playbackProgress.value = PlaybackProgress(
            positionMs = initialSeekMs,
            durationMs = song.durationMs,
            activeLineIndex = -1
        )
        _uiState.update {
            it.copy(
                queue = updatedQueue,
                currentSong = song,
                isBuffering = true,
                durationMs = song.durationMs,
                qualityBadge = "解析中...",
                sourceBadge = formatPlatformBadge(activePlatform ?: song.source),
                statusMessage = null,
                activeForcePlatform = activePlatform,
                availableQualityTiers = emptyList(),
                isProbingQualities = false
            )
        }

        // 懒加载音质探测：切歌时不再并发探测 6 档真实音质，避免与首帧缓冲争抢带宽（打开音质面板时再按需探测并缓存）
        settingsRepo.addRecentSong(song)

        // 优先命中预解析歌词（0ms 秒出），未命中时再后台拉取，同时执行 NAS 无标签严格封面校验
        scope.launch {
            launch { maybeVerifyAndApplyNasCover(song) }
            val preloaded = preloadedLyrics[song.id]?.takeIf {
                System.currentTimeMillis() - it.first < LOCAL_NAS_PREFETCH_TTL_MS
            }?.second
            val lyric = preloaded ?: lyricService.getParsedLyric(song)
            if (_uiState.value.currentSong?.id == song.id) {
                _uiState.update { it.copy(parsedLyric = lyric) }
                _playbackProgress.update { prog ->
                    prog.copy(
                        activeLineIndex = LyricService.findActiveLineIndex(
                            lyric,
                            prog.positionMs,
                            _uiState.value.lyricOffsetMs
                        )
                    )
                }
            }
        }

        loadJob = scope.launch {
            try {
                val settings = settingsRepo.currentSettings
                val cacheKey = "${song.id}|${activePlatform.orEmpty()}|${forceQuality ?: settings.musicQuality}"
                val ttlMs = if (song.isLocalSong || song.source.equals("nas", ignoreCase = true)) {
                    LOCAL_NAS_PREFETCH_TTL_MS
                } else {
                    ONLINE_PREFETCH_TTL_MS
                }
                val cached = prefetchedStreams[cacheKey]?.takeIf {
                    System.currentTimeMillis() - it.cachedAtMs < ttlMs
                }?.stream

                var startedStream: ResolvedPlayableStream? = null
                suspend fun startPlayback(resolved: ResolvedPlayableStream) {
                    startedStream = resolved
                    PlaybackFlightRecorder.record(
                        "PLAY",
                        "起播《${song.name}》source=${song.source} resolved=${resolved.platform} quality=${resolved.qualityLevel}(${resolved.bitrateKbps}k)"
                    )
                    if (!song.isLocalSong && resolved.url.startsWith("http", ignoreCase = true)) {
                        prefetchedStreams[cacheKey] = CachedStream(resolved, System.currentTimeMillis())
                    }
                    val baseSong = _uiState.value.currentSong?.takeIf { it.id == song.id } ?: song
                    val enrichedSong = baseSong.copy(
                        playMusicUrl = resolved.url,
                        resolvedPlatform = resolved.platform,
                        playingQualityBadge = resolved.qualityBadge,
                        playingQualityLevel = resolved.qualityLevel,
                        playingBitrateKbps = resolved.bitrateKbps,
                        playingSizeBytes = resolved.sizeBytes,
                        localFilePath = resolved.localFilePath ?: song.localFilePath,
                        localContentUri = resolved.localContentUri ?: song.localContentUri,
                        fileSize = if (resolved.sizeBytes > 0L) resolved.sizeBytes else song.fileSize
                    )
                    val newQueueWithMeta = _uiState.value.queue.map {
                        if (it.id == enrichedSong.id) enrichedSong else it
                    }
                    settingsRepo.saveQueueAsync(newQueueWithMeta)
                    _uiState.update {
                        it.copy(
                            queue = newQueueWithMeta,
                            currentSong = enrichedSong,
                            qualityBadge = resolved.qualityBadge,
                            sourceBadge = formatPlatformBadge(resolved.platform),
                            statusMessage = null
                        )
                    }
                    val mc = ensureMediaController() ?: return
                    applyCurrentAudioEnhancements(enrichedSong)
                    crossfadeJob?.cancel()
                    crossfadeTriggeredForSongId = null
                    suppressAutoAdvance = true
                    val item = buildMediaItem(enrichedSong, resolved.url)
                    if (initialSeekMs > 0L) {
                        mc.setMediaItem(item, initialSeekMs)
                    } else {
                        mc.setMediaItem(item)
                    }
                    mc.playbackParameters = PlaybackParameters(_uiState.value.playbackRate)
                    val fadeSec = settingsRepo.currentSettings.crossfadeDurationSec.coerceIn(0, 8)
                    if (fadeSec > 0) {
                        mc.volume = 0.05f
                    } else {
                        mc.volume = 1.0f
                    }
                    mc.prepare()
                    mc.play()
                    if (fadeSec > 0) {
                        val fadeInMs = (fadeSec * 500L).coerceIn(450L, 3500L)
                        crossfadeJob = scope.launch {
                            val steps = 18
                            val stepDelay = (fadeInMs / steps).coerceAtLeast(25L)
                            for (i in 1..steps) {
                                delay(stepDelay)
                                val vol = 0.05f + 0.95f * (i.toFloat() / steps.toFloat())
                                mc.volume = vol.coerceIn(0.05f, 1.0f)
                            }
                            mc.volume = 1.0f
                        }
                    }
                    suppressAutoAdvance = false
                    settingsRepo.updateSettings {
                        it.copy(lastPlayedSong = enrichedSong, lastPlayedPositionMs = initialSeekMs)
                    }
                    if (enrichedSong.source.equals("nas", ignoreCase = true) &&
                        resolved.url.startsWith("http", ignoreCase = true)
                    ) {
                        scheduleNasPlayBehavior(enrichedSong, resolved)
                    }
                    schedulePrefetchNextSong(enrichedSong.id)
                }
                val targetRankForSong = MusicQualityLevel.getQualityRank(forceQuality ?: settings.musicQuality)
                // 预解析结果低于目标音质：先用它秒播，同时继续本次解析寻找高音质并无缝切换
                val cachedNeedsUpgrade = cached != null && allowFastStart && settings.enableMusicUnblock &&
                    !song.isLocalSong &&
                    cached.platform != "local" && cached.platform != "downloaded" &&
                    MusicQualityLevel.getQualityRank(cached.qualityLevel) < targetRankForSong
                if (cached != null && cachedNeedsUpgrade) {
                    Log.i("UnblockTrace", "prefetched ${cached.qualityLevel} below target, start then keep searching")
                    startPlayback(cached)
                }
                val resolution = if (cached != null && !cachedNeedsUpgrade) {
                    StreamResolution(cached, shouldTryBackgroundLossless = false)
                } else {
                    withContext(Dispatchers.IO) {
                        resolvePlayableStream(
                            song, activePlatform, forceQuality, allowFastStart,
                            onEarly = if (allowFastStart) { early ->
                                withContext(Dispatchers.Main) {
                                    if (startedStream == null && _uiState.value.currentSong?.id == song.id) {
                                        Log.i("UnblockTrace", "progressive early start plat=${early.platform} lvl=${early.qualityLevel}")
                                        startPlayback(early)
                                    }
                                }
                            } else null
                        )
                    }
                }

                val resolved = resolution?.stream
                if (resolved == null || resolved.url.isBlank()) {
                    if (startedStream != null) return@launch
                    val failMsg = if (isExplicitSingleSource(activePlatform)) {
                        "指定音源「${formatExplicitSourceLabel(activePlatform!!)}」暂不可用，请切换其他音源或检查卡密"
                    } else {
                        "未能获取到《${song.name}》的可播放音源"
                    }
                    _uiState.update {
                        it.copy(
                            isBuffering = false,
                            isPlaying = false,
                            qualityBadge = "无可用音源",
                            statusMessage = failMsg
                        )
                    }
                    return@launch
                }

                val already = startedStream
                if (already == null) {
                    startPlayback(resolved)
                    if (resolution.shouldTryBackgroundLossless) {
                        startBackgroundLosslessUpgrade(song.copy(playMusicUrl = resolved.url), resolved.qualityLevel)
                    }
                } else if (resolved.url != already.url &&
                    (MusicQualityLevel.getQualityRank(resolved.qualityLevel) > MusicQualityLevel.getQualityRank(already.qualityLevel) ||
                        (MusicQualityLevel.getQualityRank(resolved.qualityLevel) == MusicQualityLevel.getQualityRank(already.qualityLevel) &&
                            resolved.bitrateKbps > already.bitrateKbps + 32))
                ) {
                    Log.i("UnblockTrace", "progressive upgrade ${already.qualityLevel} -> ${resolved.qualityLevel} plat=${resolved.platform}")
                    applyUpgradedStream(
                        song, resolved.url, resolved.platform, resolved.bitrateKbps,
                        resolved.sizeBytes, resolved.qualityLevel, resolved.qualityBadge
                    )
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                suppressAutoAdvance = false
                _uiState.update {
                    it.copy(
                        isBuffering = false,
                        isPlaying = false,
                        statusMessage = "播放失败: ${e.message}"
                    )
                }
            }
        }
    }

    private suspend fun maybeVerifyAndApplyNasCover(targetSong: SongItem) {
        if (!com.algermusic.player.data.nas.NasCoverMatcher.shouldCheckStrictOnlineCover(targetSong)) {
            return
        }
        val cachedPic = verifiedNasCoverCache[targetSong.id]
        val verifiedPic: String = if (cachedPic != null) {
            cachedPic
        } else {
            val parsed = com.algermusic.player.data.nas.NasCoverMatcher.parseSongQuery(targetSong) ?: run {
                verifiedNasCoverCache[targetSong.id] = ""
                return
            }
            val found = withContext(Dispatchers.IO) {
                runCatching {
                    val candidates = apiClient.searchSongs(parsed.searchKeyword, limit = 6)
                    com.algermusic.player.data.nas.NasCoverMatcher.pickStrictlyVerifiedCandidate(targetSong, candidates)
                }.getOrNull()
            }
            val pic = found?.picUrl?.ifBlank { found.album.picUrl }.orEmpty()
            verifiedNasCoverCache[targetSong.id] = pic
            pic
        }

        // 未通过严格验证则保持 NAS 原始状态，绝不乱改民间自制音乐封面
        if (verifiedPic.isBlank()) return
        _verifiedNasCoverFlow.update { curMap ->
            if (curMap[targetSong.id] == verifiedPic) curMap else curMap + (targetSong.id to verifiedPic)
        }
        if (_uiState.value.currentSong?.id != targetSong.id) return

        val cur = _uiState.value.currentSong ?: return
        if (cur.picUrl == verifiedPic) return
        val withPic = cur.copy(picUrl = verifiedPic, album = cur.album.copy(picUrl = verifiedPic))
        val qUpdated = _uiState.value.queue.map { if (it.id == withPic.id) withPic else it }
        _uiState.update { it.copy(currentSong = withPic, queue = qUpdated) }
        settingsRepo.updateSettings { s ->
            if (s.lastPlayedSong?.id == withPic.id) s.copy(lastPlayedSong = withPic) else s
        }
    }

    private data class ResolvedPlayableStream(
        val url: String,
        val platform: String,
        val qualityBadge: String,
        val qualityLevel: String,
        val bitrateKbps: Int,
        val sizeBytes: Long,
        val localFilePath: String? = null,
        val localContentUri: String? = null
    )

    private data class StreamResolution(
        val stream: ResolvedPlayableStream,
        val shouldTryBackgroundLossless: Boolean = false
    )

    private fun com.algermusic.player.data.unblock.UnblockResult.toResolved(targetQuality: String): ResolvedPlayableStream {
        val lvl = MusicQualityLevel.inferActualQualityLevel(null, url, bitrateKbps, sizeBytes)
        val badge = MusicQualityLevel.formatActualQualityBadge(lvl, null, bitrateKbps, targetQuality)
        return ResolvedPlayableStream(url, platform, badge, lvl, bitrateKbps, sizeBytes)
    }

    private suspend fun resolvePlayableStream(
        song: SongItem,
        forcePlatform: String?,
        forceQuality: String?,
        allowFastStart: Boolean,
        onEarly: (suspend (ResolvedPlayableStream) -> Unit)? = null
    ): StreamResolution? {
        // 1. 本地文件直连
        if (song.isLocalSong) {
            val localUri = when {
                !song.localContentUri.isNullOrBlank() -> song.localContentUri
                !song.localFilePath.isNullOrBlank() && File(song.localFilePath).exists() ->
                    Uri.fromFile(File(song.localFilePath)).toString()
                !song.playMusicUrl.isNullOrBlank() -> song.playMusicUrl
                else -> null
            }
            if (!localUri.isNullOrBlank()) {
                val badge = song.playingQualityBadge?.takeIf { it.isNotBlank() } ?: "本地音频"
                val ext = AudioFormatSupport.extractExtension(song.localFilePath ?: song.localContentUri)
                val level = song.playingQualityLevel?.takeIf { it.isNotBlank() } ?: when {
                    AudioFormatSupport.isHiResExtension(ext) -> MusicQualityLevel.HIRES
                    AudioFormatSupport.isLosslessExtension(ext) -> MusicQualityLevel.LOSSLESS
                    AudioFormatSupport.isHighQualityLossyExtension(ext) -> MusicQualityLevel.EXHIGH
                    else -> MusicQualityLevel.STANDARD
                }
                return StreamResolution(
                    ResolvedPlayableStream(
                        url = localUri,
                        platform = "local",
                        qualityBadge = badge,
                        qualityLevel = level,
                        bitrateKbps = song.playingBitrateKbps,
                        sizeBytes = song.fileSize,
                        localFilePath = song.localFilePath,
                        localContentUri = song.localContentUri
                    )
                )
            }
        }

        // 1.1 已下载到本地的歌曲（含 NAS「边听边存 -> 下载到本地」已完成曲目），优先零流量播放本地文件
        if (forcePlatform == null && forceQuality == null) {
            findDownloadedLocalStream(song)?.let { localDownloaded ->
                Log.i("UnblockTrace", "hit local downloaded file for ${song.name}: ${localDownloaded.localFilePath ?: localDownloaded.url}")
                return StreamResolution(localDownloaded, shouldTryBackgroundLossless = false)
            }
        }

        // 1.2 NAS 私有云直连流（飞牛OS /music/ 原生、WebDAV 5005/5006、Subsonic）
        if (song.source.equals("nas", ignoreCase = true) && forcePlatform == null) {
            val resolvedPair = nasMusicService?.resolvePlayableStreamUrl(song)
            val nasUrl = resolvedPair?.first ?: song.playMusicUrl
            if (!nasUrl.isNullOrBlank()) {
                val srvName = resolvedPair?.second?.name?.takeIf { it.isNotBlank() } ?: "飞牛 NAS"
                val badge = song.playingQualityBadge?.takeIf { it.isNotBlank() } ?: "NAS 原盘"
                val lvl = song.playingQualityLevel?.takeIf { it.isNotBlank() } ?: MusicQualityLevel.LOSSLESS
                return StreamResolution(
                    ResolvedPlayableStream(
                        url = nasUrl,
                        platform = srvName,
                        qualityBadge = badge,
                        qualityLevel = lvl,
                        bitrateKbps = song.playingBitrateKbps.takeIf { it > 0 } ?: 999,
                        sizeBytes = song.fileSize
                    ),
                    shouldTryBackgroundLossless = false
                )
            }
            return null
        }

        val settings = settingsRepo.currentSettings
        val targetQuality = forceQuality ?: settings.musicQuality
        val preferLossless = MusicQualityLevel.getQualityRank(targetQuality) >=
            MusicQualityLevel.getQualityRank(MusicQualityLevel.LOSSLESS)

        // 2. 若用户强制指定外部平台（支持 lx_all / builtin_all / lx:<id> / gdmusic / pyncmd / kuwo / kugou / migu / custom）
        if (!forcePlatform.isNullOrBlank() && !forcePlatform.equals("netease", ignoreCase = true)) {
            val preferredList = ThirdPartyMusicService.expandForcePlatformList(forcePlatform)
            val res = unblockService.matchAudioUrl(
                song = song,
                preferredPlatforms = preferredList,
                preferLossless = preferLossless,
                targetQualityLevel = targetQuality,
                allowFastStart = allowFastStart,
                onEarlyCandidate = onEarly?.let { cb -> { ub -> cb(ub.toResolved(targetQuality)) } }
            )
            if (res != null && res.url.isNotBlank()) {
                val kbps = res.bitrateKbps
                val level = MusicQualityLevel.inferActualQualityLevel(null, res.url, kbps, res.sizeBytes)
                val badge = MusicQualityLevel.formatActualQualityBadge(level, null, kbps, targetQuality)
                return StreamResolution(
                    ResolvedPlayableStream(res.url, res.platform, badge, level, kbps, res.sizeBytes)
                )
            }
            // 严格单源锁定：用户显式指定单一音源时，解析失败直接中止，绝不静默回退到官方 VIP
            if (isExplicitSingleSource(forcePlatform)) {
                Log.w("UnblockTrace", "explicit single source '$forcePlatform' failed for ${song.name}, refusing silent fallback")
                return null
            }
        }

        // 2.4 汽水音乐三层试听识别 + 自动第三方完整版解灰
        if (song.source.equals("qishui", ignoreCase = true) && forcePlatform == null) {
            var qishuiTrialFallback: ResolvedPlayableStream? = null
            if (thirdPartyMusicService != null) {
                val qid = song.qishuiTrackId?.takeIf { it.isNotBlank() }
                    ?: song.nativeTrackId?.takeIf { it.isNotBlank() }
                    ?: song.id.removePrefix("qishui_")
                if (qid.isNotBlank()) {
                    val qRes = thirdPartyMusicService.getQishuiPlayUrl(
                        trackId = qid,
                        preferLossless = preferLossless,
                        targetQualityLevel = targetQuality,
                        expectedDurationMs = song.durationMs
                    )
                    if (qRes != null && qRes.url.isNotBlank()) {
                        val kbps = qRes.bitrateKbps
                        val level = MusicQualityLevel.inferActualQualityLevel(null, qRes.url, kbps, 0L)
                        val badge = MusicQualityLevel.formatActualQualityBadge(level, null, kbps, targetQuality)
                        val candidateStream = ResolvedPlayableStream(qRes.url, "qishui", badge, level, kbps, 0L)
                        if (!qRes.isPreview || !settings.enableMusicUnblock) {
                            return StreamResolution(candidateStream)
                        }
                        qishuiTrialFallback = candidateStream
                    }
                }
            }
            if (settings.enableMusicUnblock) {
                val unblocked = unblockService.matchAudioUrl(
                    song = song,
                    preferLossless = preferLossless,
                    targetQualityLevel = targetQuality,
                    allowFastStart = allowFastStart,
                    onEarlyCandidate = onEarly?.let { cb -> { ub -> cb(ub.toResolved(targetQuality)) } }
                )
                if (unblocked != null && unblocked.url.isNotBlank()) {
                    return StreamResolution(unblocked.toResolved(targetQuality))
                }
            }
            if (qishuiTrialFallback != null) {
                return StreamResolution(qishuiTrialFallback)
            }
            return null
        }

        // 2.5 Bilibili 音频直连
        if (song.source.equals("bilibili", ignoreCase = true) && forcePlatform == null && bilibiliService != null) {
            val bvid = song.bilibiliBvid?.takeIf { it.isNotBlank() } ?: BilibiliService.extractBvid(song.id)
            if (!bvid.isNullOrBlank()) {
                val biliUrl = bilibiliService.getAudioStreamUrl(bvid, song.bilibiliCid)
                if (!biliUrl.isNullOrBlank()) {
                    return StreamResolution(
                        ResolvedPlayableStream(
                            url = biliUrl,
                            platform = "bilibili",
                            qualityBadge = "B站音频",
                            qualityLevel = MusicQualityLevel.EXHIGH,
                            bitrateKbps = 320,
                            sizeBytes = 0L
                        )
                    )
                }
            }
        }

        // 2.6 登录态智能路由（网易云 / QQ 音乐独立判断）：
        // - 未登录平台且开启自动解灰 → 优先直接走第三方多源（跳过游客 128k / 30s 试听），仅无匹配时回落官方游客直连
        // - 已登录平台 → 优先走官方会员路线（母带 / Hi-Res / 无损直出），仅无版权或试听片段时再回落第三方解灰
        val isQqSong = song.source.equals("qq", ignoreCase = true)
        val isNeteaseSong = !isQqSong && (song.source.equals("netease", ignoreCase = true) || song.numericId > 0L)
        val isNeteaseLoggedIn = apiClient.hasLoggedInCookie()
        val isQqLoggedIn = qqMusicService?.hasLoggedInSession() == true
        val preferThirdPartyFirst = shouldPreferThirdPartyBeforeOfficial(
            isNeteaseSong = isNeteaseSong,
            isNeteaseLoggedIn = isNeteaseLoggedIn,
            isQqSong = isQqSong,
            isQqLoggedIn = isQqLoggedIn,
            enableAutoUnblock = settings.enableMusicUnblock,
            forcePlatform = forcePlatform
        )

        var unblockAlreadyTried = false
        if (preferThirdPartyFirst) {
            unblockAlreadyTried = true
            val unblocked = unblockService.matchAudioUrl(
                song = song,
                preferLossless = preferLossless,
                targetQualityLevel = targetQuality,
                allowFastStart = allowFastStart,
                onEarlyCandidate = onEarly?.let { cb -> { ub -> cb(ub.toResolved(targetQuality)) } }
            )
            if (unblocked != null && unblocked.url.isNotBlank()) {
                val resolved = unblocked.toResolved(targetQuality)
                val canUpgrade = onEarly == null && allowFastStart &&
                    MusicQualityLevel.getQualityRank(resolved.qualityLevel) < MusicQualityLevel.getQualityRank(targetQuality)
                return StreamResolution(resolved, shouldTryBackgroundLossless = canUpgrade)
            }
        }

        // 3. 官方会员直连（已登录优先走官方完整流，或未登录第三方无匹配时的官方游客兜底）
        var officialStream: ResolvedPlayableStream? = null
        if (isQqSong && forcePlatform == null && qqMusicService != null) {
            val mid = song.qqSongMid?.takeIf { it.isNotBlank() } ?: song.id.removePrefix("qq_")
            if (mid.isNotBlank()) {
                val qqUrl = qqMusicService.getSongPlayUrl(
                    songMid = mid,
                    preferLossless = preferLossless,
                    targetQualityLevel = targetQuality,
                    allowFastStart = allowFastStart
                )
                if (!qqUrl.isNullOrBlank()) {
                    val level = MusicQualityLevel.inferActualQualityLevel(null, qqUrl, 0, 0L)
                    val badge = MusicQualityLevel.getShortBadgeName(level)
                    val estKbps = when (level) {
                        MusicQualityLevel.JYMASTER, MusicQualityLevel.HIRES -> 1600
                        MusicQualityLevel.LOSSLESS -> 999
                        MusicQualityLevel.EXHIGH -> 320
                        else -> 128
                    }
                    return StreamResolution(ResolvedPlayableStream(qqUrl, "qq", badge, level, estKbps, 0L))
                }
            }
        }
        if (song.numericId > 0L) {
            val official = apiClient.getSongUrlWithLevel(song.numericId, targetQuality)
            if (!official.url.isNullOrBlank() && !official.isFreeTrial) {
                val kbps = if (official.bitrate >= 1000) official.bitrate / 1000 else official.bitrate
                val level = MusicQualityLevel.inferActualQualityLevel(
                    official.level, official.url, kbps, official.size
                )
                val badge = MusicQualityLevel.formatActualQualityBadge(
                    level, official.type, official.bitrate, targetQuality
                )
                officialStream = ResolvedPlayableStream(
                    url = official.url,
                    platform = "netease",
                    qualityBadge = badge,
                    qualityLevel = level,
                    bitrateKbps = kbps,
                    sizeBytes = official.size
                )
                // 已登录网易云拿到非试听完整流直接返回，不再让第三方覆盖官方会员流
                if (isNeteaseLoggedIn || forcePlatform.equals("netease", ignoreCase = true)) {
                    return StreamResolution(officialStream)
                }
                val isHighEnough = MusicQualityLevel.getQualityRank(level) >=
                    MusicQualityLevel.getQualityRank(targetQuality)
                if (isHighEnough) {
                    return StreamResolution(officialStream)
                }
                if (allowFastStart && settings.enableMusicUnblock) {
                    return StreamResolution(officialStream, shouldTryBackgroundLossless = true)
                }
            }
        }

        if (forcePlatform.equals("netease", ignoreCase = true)) {
            return officialStream?.let { StreamResolution(it) }
        }

        // 5. 官方返回无版权或试听片段时，回落第三方多源解灰
        if (!unblockAlreadyTried && (settings.enableMusicUnblock || song.numericId <= 0L)) {
            val unblocked = unblockService.matchAudioUrl(
                song = song,
                preferLossless = preferLossless,
                targetQualityLevel = targetQuality,
                allowFastStart = allowFastStart && officialStream == null,
                onEarlyCandidate = onEarly?.let { cb -> { ub -> cb(ub.toResolved(targetQuality)) } }
            )
            if (unblocked != null && unblocked.url.isNotBlank()) {
                val kbps = unblocked.bitrateKbps
                val level = MusicQualityLevel.inferActualQualityLevel(
                    null, unblocked.url, kbps, unblocked.sizeBytes
                )
                val badge = MusicQualityLevel.formatActualQualityBadge(level, null, kbps, targetQuality)
                if (officialStream == null ||
                    MusicQualityLevel.getQualityRank(level) >= MusicQualityLevel.getQualityRank(officialStream.qualityLevel)
                ) {
                    val canStillUpgrade = onEarly == null && allowFastStart &&
                        MusicQualityLevel.getQualityRank(level) < MusicQualityLevel.getQualityRank(targetQuality)
                    return StreamResolution(
                        ResolvedPlayableStream(
                            url = unblocked.url,
                            platform = unblocked.platform,
                            qualityBadge = badge,
                            qualityLevel = level,
                            bitrateKbps = kbps,
                            sizeBytes = unblocked.sizeBytes
                        ),
                        shouldTryBackgroundLossless = canStillUpgrade
                    )
                }
            }
        }

        return officialStream?.let { StreamResolution(it) }
    }

    private fun startBackgroundLosslessUpgrade(song: SongItem, currentLevel: String) {
        losslessUpgradeJob?.cancel()
        val settings = settingsRepo.currentSettings
        if (!settings.enableMusicUnblock) return
        val targetQuality = settings.musicQuality
        if (MusicQualityLevel.getQualityRank(targetQuality) < MusicQualityLevel.getQualityRank(MusicQualityLevel.LOSSLESS)) {
            return
        }

        losslessUpgradeJob = scope.launch {
            val upgraded = withContext(Dispatchers.IO) {
                unblockService.matchAudioUrl(
                    song = song,
                    preferLossless = true,
                    targetQualityLevel = targetQuality,
                    allowFastStart = false
                )
            } ?: return@launch

            if (_uiState.value.currentSong?.id != song.id) return@launch
            val newLevel = MusicQualityLevel.inferActualQualityLevel(
                null, upgraded.url, upgraded.bitrateKbps, upgraded.sizeBytes
            )
            if (MusicQualityLevel.getQualityRank(newLevel) <= MusicQualityLevel.getQualityRank(currentLevel)) {
                return@launch
            }
            val newBadge = MusicQualityLevel.formatActualQualityBadge(
                newLevel, null, upgraded.bitrateKbps, targetQuality
            )
            applyUpgradedStream(
                song, upgraded.url, upgraded.platform, upgraded.bitrateKbps,
                upgraded.sizeBytes, newLevel, newBadge
            )
        }
    }

    /**
     * 无缝切换到更高音质：先把新流「文件头 + 当前位置往后约 12 秒」预下载进磁盘缓存，
     * 下载期间低音质继续播放；就绪后用切换瞬间的最新位置 seek，避免断音与回跳。
     */
    private suspend fun applyUpgradedStream(
        song: SongItem,
        url: String,
        platform: String,
        kbps: Int,
        sizeBytes: Long,
        newLevel: String,
        newBadge: String
    ) {
        val mcProbe = mediaController ?: return
        val durationMs = song.durationMs.takeIf { it > 0 } ?: mcProbe.duration.takeIf { it > 0 } ?: 0L
        val effKbps = when {
            sizeBytes > 0 && durationMs > 0 -> (sizeBytes * 8 / durationMs).toInt()
            kbps > 0 -> kbps
            url.contains(".flac", true) -> 1000
            else -> 320
        }.coerceAtLeast(96)
        val bytesPerMs = effKbps / 8.0
        val leadMs = 2_500L
        val startPos = mcProbe.currentPosition.coerceAtLeast(0L) + leadMs
        val startByte = (startPos * bytesPerMs).toLong().let { if (it > 64 * 1024) it - 64 * 1024 else 0L }
        val length = (14_000 * bytesPerMs).toLong()
        val t0 = System.currentTimeMillis()
        val ready = AudioStreamCache.precache(context, url, startByte, length, timeoutMs = 8_000L)
        Log.i("UnblockTrace", "upgrade precache ready=$ready cost=${System.currentTimeMillis() - t0}ms kbps=$effKbps")

        if (_uiState.value.currentSong?.id != song.id) return
        val mc = mediaController ?: return
        val wasPlaying = mc.isPlaying || mc.playWhenReady
        val currentPos = mc.currentPosition.coerceAtLeast(0L)

        val upgradedSong = song.copy(
            playMusicUrl = url,
            resolvedPlatform = platform,
            playingQualityBadge = newBadge,
            playingQualityLevel = newLevel,
            playingBitrateKbps = kbps,
            playingSizeBytes = sizeBytes
        )
        val updatedQueue = _uiState.value.queue.map { if (it.id == upgradedSong.id) upgradedSong else it }
        settingsRepo.saveQueueAsync(updatedQueue)
        _uiState.update {
            it.copy(
                queue = updatedQueue,
                currentSong = upgradedSong,
                qualityBadge = newBadge,
                sourceBadge = formatPlatformBadge(platform)
            )
        }

        suppressAutoAdvance = true
        mc.setMediaItem(buildMediaItem(upgradedSong, url), currentPos)
        mc.playbackParameters = PlaybackParameters(_uiState.value.playbackRate)
        mc.prepare()
        if (wasPlaying) mc.play()
        suppressAutoAdvance = false
    }

    /**
     * 稳播 2.5s 后才启动后台流预缓存（首帧带宽完全隔离，切歌立即取消）
     */
    private fun scheduleDelayedBackgroundStreamCache(controller: MediaController) {
        delayedStreamCacheJob?.cancel()
        val song = _uiState.value.currentSong ?: return
        val url = song.playMusicUrl.orEmpty()
        if (song.isLocalSong || song.source.equals("nas", ignoreCase = true)) return
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return

        delayedStreamCacheJob = scope.launch {
            delay(DELAYED_CACHE_WARM_MS)
            val current = _uiState.value.currentSong ?: return@launch
            if (current.id != song.id || !controller.isPlaying) return@launch
            withContext(Dispatchers.IO) {
                AudioStreamCache.precache(context, url, 0L, 512L * 1024L, timeoutMs = 6_000L)
            }
        }
    }

    /**
     * 首帧卡死看门狗：开播 STATE_BUFFERING 超过 2.5s 无进度自动切换备用解灰源
     */
    private fun scheduleFirstFrameStallWatchdog(controller: MediaController) {
        firstFrameWatchdogJob?.cancel()
        val song = _uiState.value.currentSong ?: return
        if (song.isLocalSong || song.source.equals("nas", ignoreCase = true)) return
        if (controller.currentPosition > 1_200L) return
        if (isExplicitSingleSource(_uiState.value.activeForcePlatform)) return

        firstFrameWatchdogJob = scope.launch {
            delay(FIRST_FRAME_STALL_WATCHDOG_MS)
            val current = _uiState.value.currentSong ?: return@launch
            if (current.id != song.id) return@launch
            if (controller.playbackState == Player.STATE_BUFFERING && controller.currentPosition <= 500L && currentFallbackAttempts < 2) {
                PlaybackFlightRecorder.record("WATCHDOG", "首帧缓冲超 2.5s 卡死，自动切换备用音源：${song.name}")
                handlePlaybackErrorWithFallback(
                    PlaybackException(
                        "首帧缓冲超时 (2.5s)",
                        null,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                    )
                )
            }
        }
    }

    /**
     * 下一首零流量 URL+歌词 主动无感续签：
     * - 距离曲终 4s < remaining <= 25s 且缓存年龄 >= 60s
     * - 或缓存年龄 >= 120s
     * - 或尚无预解析结果且 remaining <= 28s
     */
    private fun maybeRenewNextSongPrefetch(currentSongId: String, positionMs: Long, durationMs: Long) {
        val state = _uiState.value
        val queue = state.queue
        if (queue.size <= 1) return
        val idx = queue.indexOfFirst { it.id == currentSongId }
        if (idx < 0) return
        val nextSong = queue[(idx + 1) % queue.size]
        if (nextSong.isLocalSong) return
        val activePlat = state.activeForcePlatform
        val quality = settingsRepo.currentSettings.musicQuality
        val cacheKey = "${nextSong.id}|${activePlat.orEmpty()}|$quality"
        val now = System.currentTimeMillis()
        val existing = prefetchedStreams[cacheKey]
        val remainingMs = (durationMs - positionMs).coerceAtLeast(0L)
        val ageMs = if (existing != null) now - existing.cachedAtMs else Long.MAX_VALUE

        val needsRenew = when {
            existing == null && remainingMs <= 28_000L -> true
            existing != null && ageMs >= 120_000L -> true
            existing != null && remainingMs in 4_001L..25_000L && ageMs >= 60_000L -> true
            else -> false
        }
        if (!needsRenew || !renewingSongIds.add(cacheKey)) return

        prefetchRenewJob = scope.launch {
            try {
                val resolved = withContext(Dispatchers.IO) {
                    resolvePlayableStream(
                        song = nextSong,
                        forcePlatform = activePlat,
                        forceQuality = null,
                        allowFastStart = false
                    )?.stream
                }
                if (resolved != null && resolved.url.isNotBlank()) {
                    prefetchedStreams[cacheKey] = CachedStream(resolved, System.currentTimeMillis())
                }
                if (!preloadedLyrics.containsKey(nextSong.id)) {
                    val lyric = withContext(Dispatchers.IO) { runCatching { lyricService.getParsedLyric(nextSong) }.getOrNull() }
                    if (lyric != null && lyric.lines.isNotEmpty()) {
                        preloadedLyrics[nextSong.id] = System.currentTimeMillis() to lyric
                    }
                }
            } finally {
                renewingSongIds.remove(cacheKey)
            }
        }
    }

    /**
     * 开播 800ms 后以低优先级静默预解析队列中接下来 1~2 首歌曲的 URL 与歌词（零额外音频流量）。
     */
    private fun schedulePrefetchNextSong(currentSongId: String) {
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            delay(PREFETCH_DELAY_MS)
            val state = _uiState.value
            val queue = state.queue
            if (queue.size <= 1) return@launch
            val idx = queue.indexOfFirst { it.id == currentSongId }
            if (idx < 0) return@launch
            val settings = settingsRepo.currentSettings
            val quality = settings.musicQuality
            val activePlat = state.activeForcePlatform

            val lookaheadCount = minOf(2, queue.size - 1)
            val now = System.currentTimeMillis()
            val targets = (1..lookaheadCount).mapNotNull { offset ->
                val nextSong = queue[(idx + offset) % queue.size]
                val ttlMs = if (nextSong.isLocalSong || nextSong.source.equals("nas", ignoreCase = true)) {
                    LOCAL_NAS_PREFETCH_TTL_MS
                } else {
                    ONLINE_PREFETCH_TTL_MS
                }
                val cacheKey = "${nextSong.id}|${activePlat.orEmpty()}|$quality"
                val existing = prefetchedStreams[cacheKey]
                val streamFresh = nextSong.isLocalSong ||
                    (activePlat == null && findDownloadedLocalStream(nextSong) != null) ||
                    (existing != null && now - existing.cachedAtMs < ttlMs)
                val lyricFresh = preloadedLyrics[nextSong.id]?.let { now - it.first < LOCAL_NAS_PREFETCH_TTL_MS } == true
                if (streamFresh && lyricFresh) return@mapNotNull null
                Triple(nextSong, cacheKey, streamFresh)
            }
            if (targets.isEmpty()) return@launch

            for ((nextSong, cacheKey, streamFresh) in targets) {
                if (!streamFresh) {
                    val resolved = withContext(Dispatchers.IO) {
                        resolvePlayableStream(
                            song = nextSong,
                            forcePlatform = activePlat,
                            forceQuality = null,
                            allowFastStart = false,
                            onEarly = { early ->
                                if (early.url.isNotBlank()) {
                                    val cur = prefetchedStreams[cacheKey]?.stream
                                    if (cur == null ||
                                        MusicQualityLevel.getQualityRank(early.qualityLevel) > MusicQualityLevel.getQualityRank(cur.qualityLevel)
                                    ) {
                                        prefetchedStreams[cacheKey] = CachedStream(early, System.currentTimeMillis())
                                    }
                                }
                            }
                        )?.stream
                    }
                    if (resolved != null && resolved.url.isNotBlank()) {
                        prefetchedStreams[cacheKey] = CachedStream(resolved, System.currentTimeMillis())
                    }
                }
                if (preloadedLyrics[nextSong.id] == null) {
                    val lyric = withContext(Dispatchers.IO) {
                        runCatching { lyricService.getParsedLyric(nextSong) }.getOrNull()
                    }
                    if (lyric != null && lyric.lines.isNotEmpty()) {
                        preloadedLyrics[nextSong.id] = System.currentTimeMillis() to lyric
                    }
                }
            }
        }
    }

    private fun buildMediaItem(song: SongItem, url: String): MediaItem {
        val artworkUri = song.highResCoverUrl.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
        val metadata = MediaMetadata.Builder()
            .setTitle(song.name)
            .setArtist(song.artistText)
            .setAlbumTitle(song.albumText)
            .setArtworkUri(artworkUri)
            .build()

        val uri = if (url.startsWith("/")) Uri.fromFile(File(url)) else Uri.parse(url)
        val builder = MediaItem.Builder()
            .setMediaId(song.id)
            .setUri(uri)
            .setMediaMetadata(metadata)
        if (song.clipStartMs > 0L || (song.clipEndMs != null && song.clipEndMs > song.clipStartMs)) {
            val clipBuilder = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(song.clipStartMs.coerceAtLeast(0L))
            if (song.clipEndMs != null && song.clipEndMs > song.clipStartMs) {
                clipBuilder.setEndPositionMs(song.clipEndMs)
            }
            builder.setClippingConfiguration(clipBuilder.build())
        }
        return builder.build()
    }

    fun pause() {
        scope.launch {
            val mc = mediaController
            val curPos = mc?.currentPosition?.takeIf { it > 0L } ?: _playbackProgress.value.positionMs
            val curSong = _uiState.value.currentSong
            if (curSong != null && curPos > 0L) {
                settingsRepo.updateSettings {
                    it.copy(lastPlayedSong = curSong, lastPlayedPositionMs = curPos)
                }
            }
            mc?.pause()
        }
    }

    fun togglePlayPause() {
        scope.launch {
            val mc = ensureMediaController() ?: return@launch
            val savedPos = settingsRepo.currentSettings.lastPlayedPositionMs.coerceAtLeast(0L)
            val resumePos = _playbackProgress.value.positionMs.takeIf { it > 0L } ?: savedPos
            if (mc.mediaItemCount == 0 || mc.playbackState == Player.STATE_IDLE) {
                val song = _uiState.value.currentSong
                    ?: settingsRepo.currentSettings.lastPlayedSong
                    ?: _uiState.value.queue.firstOrNull()
                if (song != null) {
                    val seekTarget = if (song.id == settingsRepo.currentSettings.lastPlayedSong?.id || _playbackProgress.value.positionMs > 0L) {
                        resumePos
                    } else {
                        0L
                    }
                    playSong(song, initialSeekMs = seekTarget)
                }
                return@launch
            }
            if (mc.isPlaying) {
                val curPos = mc.currentPosition.coerceAtLeast(_playbackProgress.value.positionMs)
                val curSong = _uiState.value.currentSong
                if (curSong != null && curPos > 0L) {
                    settingsRepo.updateSettings {
                        it.copy(lastPlayedSong = curSong, lastPlayedPositionMs = curPos)
                    }
                }
                mc.pause()
            } else {
                if (mc.currentPosition <= 500L && resumePos > 2000L &&
                    mc.currentMediaItem?.mediaId == _uiState.value.currentSong?.id
                ) {
                    mc.seekTo(resumePos)
                }
                mc.play()
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        val state = _uiState.value
        _playbackProgress.update { prog ->
            prog.copy(
                positionMs = target,
                activeLineIndex = LyricService.findActiveLineIndex(state.parsedLyric, target, state.lyricOffsetMs)
            )
        }
        scope.launch {
            mediaController?.seekTo(target)
        }
    }

    fun playNext(manual: Boolean = true) {
        val state = _uiState.value
        val queue = state.queue
        if (queue.isEmpty()) return

        if (!manual && state.playMode == PlayMode.LOOP_ONE) {
            state.currentSong?.let { playSong(it) }
            return
        }

        val currentIdx = queue.indexOfFirst { it.id == state.currentSong?.id }
        val nextIdx = when (state.playMode) {
            PlayMode.RANDOM -> if (queue.size > 1) {
                var r = Random.nextInt(queue.size)
                if (r == currentIdx) r = (r + 1) % queue.size
                r
            } else 0
            PlayMode.SEQUENCE -> {
                if (currentIdx < 0) 0
                else if (currentIdx + 1 < queue.size) currentIdx + 1
                else if (manual) 0 else return
            }
            PlayMode.LOOP_ALL, PlayMode.LOOP_ONE -> {
                if (currentIdx < 0) 0 else (currentIdx + 1) % queue.size
            }
        }
        playSong(queue[nextIdx])
    }

    fun playPrevious() {
        val state = _uiState.value
        val queue = state.queue
        if (queue.isEmpty()) return
        val currentIdx = queue.indexOfFirst { it.id == state.currentSong?.id }
        val prevIdx = when {
            state.playMode == PlayMode.RANDOM && queue.size > 1 -> Random.nextInt(queue.size)
            currentIdx <= 0 -> queue.lastIndex
            else -> currentIdx - 1
        }
        playSong(queue[prevIdx])
    }

    private fun scheduleNasPlayBehavior(song: SongItem, resolved: ResolvedPlayableStream) {
        nasPlayBehaviorJob?.cancel()
        val settings = settingsRepo.currentSettings
        val cacheMode = settings.nasCacheWhilePlaying
        val netMode = settings.nasNetworkPlayMode
        if (cacheMode == com.algermusic.player.model.NasCacheWhilePlayingMode.NO_CACHE &&
            netMode == com.algermusic.player.model.NasNetworkPlayMode.STREAMING
        ) {
            return
        }
        val extHint = AudioFormatSupport.extensionHintFromBadgeOrPath(
            badge = resolved.qualityBadge,
            path = song.nasVirtualPath ?: song.nasFilePath
        )
        nasPlayBehaviorJob = scope.launch(Dispatchers.IO) {
            if (netMode == com.algermusic.player.model.NasNetworkPlayMode.DOWNLOAD_PLAY) {
                if (cacheMode == com.algermusic.player.model.NasCacheWhilePlayingMode.NO_CACHE) {
                    AudioStreamCache.downloadToSingleStagingFile(context, resolved.url, extHint)
                } else {
                    AudioStreamCache.cacheFullStream(context, resolved.url)
                }
            }
            if (cacheMode == com.algermusic.player.model.NasCacheWhilePlayingMode.DOWNLOAD_LOCAL) {
                delay(3200L)
                if (_uiState.value.currentSong?.id == song.id && findDownloadedLocalStream(song) == null) {
                    downloadManager?.enqueueDownloadWithSource(
                        song = song,
                        directUrl = resolved.url,
                        extHint = extHint,
                        qualityBadge = resolved.qualityBadge
                    )
                }
            }
        }
    }

    private fun tryInfiniteContinuePlayback(): Boolean {
        val contMode = settingsRepo.currentSettings.infiniteContinueMode
        if (contMode == com.algermusic.player.model.InfiniteContinueMode.OFF) return false
        val state = _uiState.value
        val curSong = state.currentSong
        val rawPool: List<SongItem> = when (contMode) {
            com.algermusic.player.model.InfiniteContinueMode.FEATURED ->
                featuredSongsProvider?.invoke(curSong).orEmpty()
            com.algermusic.player.model.InfiniteContinueMode.FAVORITES ->
                settingsRepo.favoritesFlow.value
            com.algermusic.player.model.InfiniteContinueMode.RECENT ->
                settingsRepo.recentHistoryFlow.value
            com.algermusic.player.model.InfiniteContinueMode.DOWNLOADED ->
                downloadManager?.completedTasks?.value?.map { it.toSongItem() }.orEmpty()
            com.algermusic.player.model.InfiniteContinueMode.CURRENT_LIST ->
                state.queue
            com.algermusic.player.model.InfiniteContinueMode.OFF -> emptyList()
        }
        if (rawPool.isEmpty()) return false
        val candidates = if (rawPool.size > 1 && curSong != null) {
            rawPool.filterNot { it.id == curSong.id }.ifEmpty { rawPool }
        } else {
            rawPool
        }
        val nextBatch = if (contMode == com.algermusic.player.model.InfiniteContinueMode.CURRENT_LIST) {
            state.queue
        } else {
            candidates.shuffled().take(40)
        }
        if (nextBatch.isEmpty()) return false
        playSong(nextBatch.first(), newQueue = nextBatch)
        return true
    }

    private fun onSongEndedNaturally() {
        if (_sleepTimerRemainingMs.value == SLEEP_TIMER_AFTER_SONG_SENTINEL_MS) {
            _sleepTimerRemainingMs.value = null
            lastSleepEndTimeMs = null
            mediaController?.pause()
            _uiState.update {
                it.copy(
                    isPlaying = false,
                    statusMessage = "当前歌曲播放完毕，已定时停止"
                )
            }
            return
        }
        val state = _uiState.value
        if (state.playMode != PlayMode.LOOP_ONE) {
            val curIdx = state.queue.indexOfFirst { it.id == state.currentSong?.id }
            val atQueueTail = state.queue.size <= 1 || curIdx >= state.queue.lastIndex
            if (atQueueTail && settingsRepo.currentSettings.infiniteContinueMode != com.algermusic.player.model.InfiniteContinueMode.OFF) {
                if (tryInfiniteContinuePlayback()) return
            }
        }
        playNext(manual = false)
    }

    fun cyclePlayMode() {
        val next = when (_uiState.value.playMode) {
            PlayMode.LOOP_ALL -> PlayMode.LOOP_ONE
            PlayMode.LOOP_ONE -> PlayMode.RANDOM
            PlayMode.RANDOM -> PlayMode.SEQUENCE
            PlayMode.SEQUENCE -> PlayMode.LOOP_ALL
        }
        _uiState.update { it.copy(playMode = next) }
        settingsRepo.updateSettings { it.copy(playMode = next) }
    }

    fun setPlaybackRate(rate: Float) {
        val clamped = rate.coerceIn(0.5f, 2.0f)
        _uiState.update { it.copy(playbackRate = clamped) }
        mediaController?.playbackParameters = PlaybackParameters(clamped)
        settingsRepo.updateSettings { it.copy(playbackRate = clamped) }
    }

    fun adjustLyricOffset(deltaMs: Int) {
        val updated = (_uiState.value.lyricOffsetMs + deltaMs).coerceIn(-10_000, 10_000)
        _uiState.update { it.copy(lyricOffsetMs = updated) }
        _playbackProgress.update { prog ->
            prog.copy(
                activeLineIndex = LyricService.findActiveLineIndex(_uiState.value.parsedLyric, prog.positionMs, updated)
            )
        }
        settingsRepo.updateSettings { it.copy(lyricOffsetMs = updated) }
    }

    fun toggleTranslation() {
        setShowTranslation(!_uiState.value.showTranslation)
    }

    fun setShowTranslation(enabled: Boolean) {
        _uiState.update { it.copy(showTranslation = enabled) }
        settingsRepo.updateSettings {
            it.copy(showTranslation = enabled, showTranslationExplicitlySet = true)
        }
    }

    fun toggleRomaji() {
        setShowRomaji(!_uiState.value.showRomaji)
    }

    fun setShowRomaji(enabled: Boolean) {
        _uiState.update { it.copy(showRomaji = enabled) }
        settingsRepo.updateSettings { it.copy(showRomaji = enabled) }
    }

    fun setSleepTimerFinishCurrentSong(enabled: Boolean) {
        _sleepTimerFinishCurrentSong.value = enabled
        settingsRepo.updateSettings { it.copy(sleepTimerFinishCurrentSong = enabled) }
    }

    fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        if (minutes == SLEEP_TIMER_AFTER_CURRENT_SONG) {
            lastSleepEndTimeMs = null
            _sleepTimerRemainingMs.value = SLEEP_TIMER_AFTER_SONG_SENTINEL_MS
            return
        }
        if (minutes <= 0) {
            lastSleepEndTimeMs = null
            _sleepTimerRemainingMs.value = null
            return
        }
        val endMs = System.currentTimeMillis() + minutes * 60_000L
        lastSleepEndTimeMs = endMs
        sleepTimerJob = scope.launch {
            while (isActive) {
                val remain = (lastSleepEndTimeMs ?: 0L) - System.currentTimeMillis()
                if (remain <= 0L) {
                    lastSleepEndTimeMs = null
                    if (_sleepTimerFinishCurrentSong.value && _uiState.value.isPlaying) {
                        // 倒计时已到，等待当前歌曲自然播完后在 onSongEndedNaturally() 中自动停止
                        _sleepTimerRemainingMs.value = SLEEP_TIMER_AFTER_SONG_SENTINEL_MS
                        _uiState.update { it.copy(statusMessage = "定时已到，当前歌曲播完后自动停止") }
                    } else {
                        _sleepTimerRemainingMs.value = null
                        mediaController?.pause()
                    }
                    break
                }
                _sleepTimerRemainingMs.value = remain
                delay(1000L)
            }
        }
    }

    fun switchSource(platform: String?) {
        prefetchedStreams.clear()
        val normalized = platform?.takeIf { it.isNotBlank() && !it.equals("auto", ignoreCase = true) }
        settingsRepo.updateSettings { it.copy(preferredMusicSource = normalized) }
        _uiState.update { it.copy(activeForcePlatform = normalized) }
        val song = _uiState.value.currentSong ?: return
        playSong(
            song,
            forcePlatform = normalized ?: "auto",
            initialSeekMs = _playbackProgress.value.positionMs,
            allowFastStart = false
        )
    }

    fun switchQuality(qualityLevel: String) {
        prefetchedStreams.clear()
        val song = _uiState.value.currentSong
        if (song == null) {
            settingsRepo.updateSettings { it.copy(musicQuality = qualityLevel) }
            return
        }
        // 在播放页切换音质仅作用于当前歌曲，不覆盖全局默认优先音质；
        // 切到下一首时自动按全局默认音质（如超清母带）重新匹配该歌曲的最高可用音质。
        playSong(
            song,
            forceQuality = qualityLevel,
            initialSeekMs = _playbackProgress.value.positionMs,
            allowFastStart = false
        )
    }

    fun setDefaultMusicQuality(qualityLevel: String) {
        prefetchedStreams.clear()
        settingsRepo.updateSettings { it.copy(musicQuality = qualityLevel) }
        val song = _uiState.value.currentSong ?: return
        playSong(
            song,
            forceQuality = qualityLevel,
            initialSeekMs = _playbackProgress.value.positionMs,
            allowFastStart = false
        )
    }

    fun applyEqualizer(config: EqualizerConfig) {
        eqProcessor.applyConfig(config)
        _uiState.update { it.copy(equalizerConfig = config) }
        settingsRepo.updateSettings { it.copy(equalizer = config) }
    }

    fun applyVocalStemConfig(config: VocalStemConfig) {
        eqProcessor.applyStemConfig(config)
        _uiState.update { it.copy(vocalStemConfig = config) }
        settingsRepo.updateSettings { it.copy(stemSeparation = config) }
    }

    fun applyCurrentAudioEnhancements(song: SongItem? = _uiState.value.currentSong) {
        val s = settingsRepo.currentSettings
        eqProcessor.applyAudioEnhancements(
            replayGainEnabled = s.replayGainEnabled,
            replayGainPreampDb = s.replayGainPreampDb,
            trackReplayGainDb = song?.replayGainDb,
            monoAudio = s.monoAudioEnabled,
            channelBalance = s.channelBalance
        )
    }

    fun updateAudioEnhancements(
        replayGainEnabled: Boolean? = null,
        replayGainPreampDb: Float? = null,
        monoAudioEnabled: Boolean? = null,
        channelBalance: Float? = null
    ) {
        settingsRepo.updateSettings { cur ->
            cur.copy(
                replayGainEnabled = replayGainEnabled ?: cur.replayGainEnabled,
                replayGainPreampDb = (replayGainPreampDb ?: cur.replayGainPreampDb).coerceIn(-6f, 6f),
                monoAudioEnabled = monoAudioEnabled ?: cur.monoAudioEnabled,
                channelBalance = (channelBalance ?: cur.channelBalance).coerceIn(-1f, 1f)
            )
        }
        applyCurrentAudioEnhancements(_uiState.value.currentSong)
    }

    fun reloadCurrentLyric() {
        val song = _uiState.value.currentSong ?: return
        scope.launch {
            val lyric = lyricService.getParsedLyric(song)
            if (_uiState.value.currentSong?.id == song.id) {
                _uiState.update { it.copy(parsedLyric = lyric) }
                _playbackProgress.update { prog ->
                    prog.copy(
                        activeLineIndex = LyricService.findActiveLineIndex(
                            lyric,
                            prog.positionMs,
                            _uiState.value.lyricOffsetMs
                        )
                    )
                }
            }
        }
    }

    fun updateSongInQueueAndCurrent(updatedSong: SongItem) {
        val cur = _uiState.value
        val newQueue = cur.queue.map { if (it.id == updatedSong.id) updatedSong else it }
        val newCurrent = if (cur.currentSong?.id == updatedSong.id) updatedSong else cur.currentSong
        _uiState.update { it.copy(queue = newQueue, currentSong = newCurrent) }
        settingsRepo.saveQueueAsync(newQueue)
        if (newCurrent?.id == updatedSong.id) {
            reloadCurrentLyric()
        }
    }

    fun addToQueueNext(song: SongItem) {
        val cur = _uiState.value.queue.toMutableList()
        cur.removeAll { it.id == song.id }
        val activeIdx = cur.indexOfFirst { it.id == _uiState.value.currentSong?.id }
        val insertIdx = if (activeIdx >= 0) activeIdx + 1 else 0
        cur.add(insertIdx, song)
        _uiState.update { it.copy(queue = cur, statusMessage = "已添加到下一首播放") }
        settingsRepo.saveQueueAsync(cur)
        if (_uiState.value.currentSong == null) {
            playSong(song, cur)
        }
    }

    fun removeFromQueue(index: Int) {
        val cur = _uiState.value.queue.toMutableList()
        if (index !in cur.indices) return
        val removed = cur.removeAt(index)
        _uiState.update { it.copy(queue = cur) }
        settingsRepo.saveQueueAsync(cur)
        if (removed.id == _uiState.value.currentSong?.id && cur.isNotEmpty()) {
            playSong(cur[index.coerceAtMost(cur.lastIndex)], cur)
        }
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val cur = _uiState.value.queue.toMutableList()
        if (fromIndex !in cur.indices || toIndex !in cur.indices || fromIndex == toIndex) return
        val item = cur.removeAt(fromIndex)
        cur.add(toIndex, item)
        _uiState.update { it.copy(queue = cur) }
        settingsRepo.saveQueueAsync(cur)
    }

    fun clearQueue() {
        mediaController?.stop()
        mediaController?.clearMediaItems()
        _playbackProgress.value = PlaybackProgress()
        _uiState.update {
            it.copy(
                queue = emptyList(),
                currentSong = null,
                isPlaying = false,
                durationMs = 0L,
                qualityBadge = "",
                sourceBadge = ""
            )
        }
        settingsRepo.saveQueueAsync(emptyList())
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    private fun normalizeTrackKey(raw: String?): String =
        raw.orEmpty()
            .lowercase()
            .replace(Regex("""[\s\-_()（）\[\]【】·.,，、/\\]+"""), "")

    private fun isSameArtistLoose(a: String?, b: String?): Boolean {
        val na = normalizeTrackKey(a)
        val nb = normalizeTrackKey(b)
        if (na.isBlank() || nb.isBlank()) return false
        if (na == nb || na.contains(nb) || nb.contains(na)) return true
        val primaryA = a.orEmpty().split("/", "、", ",", "&").firstOrNull()?.let { normalizeTrackKey(it) }.orEmpty()
        val primaryB = b.orEmpty().split("/", "、", ",", "&").firstOrNull()?.let { normalizeTrackKey(it) }.orEmpty()
        return primaryA.isNotBlank() && primaryB.isNotBlank() &&
            (primaryA == primaryB || primaryA.contains(primaryB) || primaryB.contains(primaryA))
    }

    /**
     * 查找该在线歌曲是否已下载到本地且文件真实可读；命中后直接走本地文件秒播，跳过在线解析。
     */
    private suspend fun findDownloadedLocalStream(song: SongItem): ResolvedPlayableStream? {
        val downloads = runCatching { settingsRepo.loadCompletedDownloads() }.getOrNull().orEmpty()
        if (downloads.isEmpty()) return null

        val targetNameKey = normalizeTrackKey(song.name)
        val matched = downloads.firstOrNull { item ->
            item.songId.isNotBlank() && item.songId == song.id
        } ?: downloads.firstOrNull { item ->
            targetNameKey.isNotBlank() &&
                normalizeTrackKey(item.displayName.ifBlank { item.filename.substringBeforeLast('.') }) == targetNameKey &&
                isSameArtistLoose(item.artistText, song.artistText)
        } ?: return null

        val playableUri = when {
            matched.contentUri.startsWith("content://", ignoreCase = true) -> {
                val ok = runCatching {
                    context.contentResolver.openFileDescriptor(Uri.parse(matched.contentUri), "r")?.use { true } ?: false
                }.getOrDefault(false)
                if (ok) matched.contentUri else null
            }
            matched.filePath.isNotBlank() && File(matched.filePath).exists() ->
                Uri.fromFile(File(matched.filePath)).toString()
            else -> null
        } ?: return null

        val durMs = matched.durationMs.takeIf { it > 0L } ?: song.durationMs
        val estKbps = if (matched.fileSize > 0L && durMs > 0L) {
            ((matched.fileSize * 8L) / durMs).toInt().coerceIn(64, 4800)
        } else 0
        val extHint = AudioFormatSupport.extractExtension(matched.filename.ifBlank { matched.filePath })
        val level = when {
            AudioFormatSupport.isHiResExtension(extHint) -> MusicQualityLevel.HIRES
            AudioFormatSupport.isLosslessExtension(extHint) || estKbps >= 700 ->
                MusicQualityLevel.LOSSLESS
            estKbps >= 256 -> MusicQualityLevel.EXHIGH
            else -> MusicQualityLevel.STANDARD
        }
        val badge = matched.qualityBadge.takeIf { it.isNotBlank() }
            ?: when (level) {
                MusicQualityLevel.LOSSLESS -> "无损 FLAC"
                MusicQualityLevel.EXHIGH -> "极高 320k"
                else -> "本地已下载"
            }
        return ResolvedPlayableStream(
            url = playableUri,
            platform = "downloaded",
            qualityBadge = badge,
            qualityLevel = level,
            bitrateKbps = estKbps,
            sizeBytes = matched.fileSize,
            localFilePath = matched.filePath.takeIf { it.isNotBlank() },
            localContentUri = matched.contentUri.takeIf { it.isNotBlank() }
        )
    }

    private fun saveCurrentPlaybackSnapshot() {
        val state = _uiState.value
        val song = state.currentSong ?: return
        val posMs = _playbackProgress.value.positionMs
        settingsRepo.updateSettings {
            it.copy(lastPlayedSong = song, lastPlayedPositionMs = posMs)
        }
    }

    private fun formatPlatformBadge(source: String?): String {
        val raw = source?.trim().orEmpty()
        if (raw.startsWith("lx:", ignoreCase = true)) {
            val id = raw.substringAfter(":")
            return settingsRepo.currentSettings.lxMusicScripts
                .firstOrNull { it.id.equals(id, ignoreCase = true) }
                ?.name?.ifBlank { "落雪音源" } ?: "落雪音源"
        }
        return when (raw.lowercase()) {
            "netease" -> "网易云"
            "gdmusic" -> "GD 多源"
            "pyncmd" -> "PyNCMD"
            "kuwo" -> "酷我"
            "kugou" -> "酷狗"
            "migu" -> "咪咕"
            "qq", "tencent" -> "QQ 音乐"
            "bilibili" -> "B站音频"
            "qishui" -> "汽水音乐"
            "lxmusic", "lx_all" -> "落雪音源"
            "builtin_all" -> "自带并发"
            "joox" -> "JOOX"
            "downloaded" -> "本地已下载"
            "local" -> "本地"
            "nas" -> "飞牛 NAS"
            "custom" -> "自定义"
            "" -> "在线"
            else -> raw
        }
    }
}
