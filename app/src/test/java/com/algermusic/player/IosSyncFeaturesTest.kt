package com.algermusic.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.algermusic.player.data.api.ThirdPartyMusicService
import com.algermusic.player.model.MusicQualityLevel
import com.algermusic.player.model.SongQualityTier
import com.algermusic.player.model.VocalStemConfig
import com.algermusic.player.model.VocalStemPreset
import com.algermusic.player.player.PlayerController
import com.algermusic.player.player.TenBandEqualizerAudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 覆盖 iOS v1.6.56 同步规范要求的全部 4 组核心单元测试：
 * 1. LoginAwareRoutingTest（登录态智能路由）
 * 2. QishuiPreviewDetectorTest（汽水音乐三层试听检测）
 * 3. VocalStemDspTest（人声 / 伴奏实时分轨 DSP 滤波器）
 * 4. DownloadQualitySortingTest（下载音质降序排序与可点击状态）
 */
class IosSyncFeaturesTest {

    // ==================== 1. LoginAwareRoutingTest ====================

    @Test
    fun loginAwareRouting_neteaseUnloggedWithUnblockPrefersThirdParty() {
        assertTrue(
            PlayerController.shouldPreferThirdPartyBeforeOfficial(
                isNeteaseSong = true,
                isNeteaseLoggedIn = false,
                isQqSong = false,
                isQqLoggedIn = false,
                enableAutoUnblock = true,
                forcePlatform = null
            )
        )
    }

    @Test
    fun loginAwareRouting_neteaseLoggedInPrefersOfficial() {
        assertFalse(
            PlayerController.shouldPreferThirdPartyBeforeOfficial(
                isNeteaseSong = true,
                isNeteaseLoggedIn = true,
                isQqSong = false,
                isQqLoggedIn = false,
                enableAutoUnblock = true,
                forcePlatform = null
            )
        )
    }

    @Test
    fun loginAwareRouting_qqUnloggedWithUnblockPrefersThirdParty() {
        assertTrue(
            PlayerController.shouldPreferThirdPartyBeforeOfficial(
                isNeteaseSong = false,
                isNeteaseLoggedIn = true,
                isQqSong = true,
                isQqLoggedIn = false,
                enableAutoUnblock = true,
                forcePlatform = null
            )
        )
    }

    @Test
    fun loginAwareRouting_qqLoggedInPrefersOfficial() {
        assertFalse(
            PlayerController.shouldPreferThirdPartyBeforeOfficial(
                isNeteaseSong = false,
                isNeteaseLoggedIn = false,
                isQqSong = true,
                isQqLoggedIn = true,
                enableAutoUnblock = true,
                forcePlatform = null
            )
        )
    }

    @Test
    fun loginAwareRouting_respectsDisabledAutoUnblockAndForceNetease() {
        assertFalse(
            PlayerController.shouldPreferThirdPartyBeforeOfficial(
                isNeteaseSong = true,
                isNeteaseLoggedIn = false,
                isQqSong = false,
                isQqLoggedIn = false,
                enableAutoUnblock = false,
                forcePlatform = null
            )
        )
        assertFalse(
            PlayerController.shouldPreferThirdPartyBeforeOfficial(
                isNeteaseSong = true,
                isNeteaseLoggedIn = false,
                isQqSong = false,
                isQqLoggedIn = false,
                enableAutoUnblock = true,
                forcePlatform = "netease"
            )
        )
    }

    // ==================== 2. QishuiPreviewDetectorTest ====================

    @Test
    fun qishuiPreviewDetector_detectsShortPreviewAndExplicitFlag() {
        assertTrue(
            ThirdPartyMusicService.isLikelyPreview(
                streamDurationSec = 30.0,
                expectedDurationMs = 240_000L,
                explicitPreviewFlag = false,
                fromSharePage = false
            )
        )
        assertTrue(
            ThirdPartyMusicService.isLikelyPreview(
                streamDurationSec = 60.0,
                expectedDurationMs = 210_000L,
                explicitPreviewFlag = false,
                fromSharePage = false
            )
        )
        assertTrue(
            ThirdPartyMusicService.isLikelyPreview(
                streamDurationSec = 210.0,
                expectedDurationMs = 210_000L,
                explicitPreviewFlag = true,
                fromSharePage = false
            )
        )
        assertTrue(
            ThirdPartyMusicService.isLikelyPreview(
                streamDurationSec = 0.0,
                expectedDurationMs = 200_000L,
                explicitPreviewFlag = false,
                fromSharePage = true
            )
        )
    }

    @Test
    fun qishuiPreviewDetector_acceptsFullTrackDuration() {
        assertFalse(
            ThirdPartyMusicService.isLikelyPreview(
                streamDurationSec = 238.0,
                expectedDurationMs = 240_000L,
                explicitPreviewFlag = false,
                fromSharePage = false
            )
        )
        assertFalse(
            ThirdPartyMusicService.isLikelyPreview(
                streamDurationSec = 180.0,
                expectedDurationMs = 220_000L,
                explicitPreviewFlag = false,
                fromSharePage = false
            )
        )
    }

    // ==================== 3. VocalStemDspTest ====================

    private fun processStereoFloatThroughProcessor(
        processor: TenBandEqualizerAudioProcessor,
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int = 44_100
    ): Pair<FloatArray, FloatArray> {
        val frames = left.size
        processor.configure(AudioProcessor.AudioFormat(sampleRate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()
        val input = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            input.putFloat(left[i])
            input.putFloat(right[i])
        }
        input.flip()
        processor.queueInput(input)
        val out = processor.output.order(ByteOrder.nativeOrder())
        val outL = FloatArray(frames)
        val outR = FloatArray(frames)
        for (i in 0 until frames) {
            outL[i] = out.getFloat()
            outR[i] = out.getFloat()
        }
        return outL to outR
    }

    private fun rmsSteadyState(samples: FloatArray, skip: Int = 2048): Double {
        var sumSq = 0.0
        var count = 0
        for (i in skip until samples.size) {
            val v = samples[i].toDouble()
            sumSq += v * v
            count++
        }
        return sqrt(sumSq / maxOf(1, count))
    }

    @Test
    fun vocalStemDsp_karaokeAttenuatesCenter1kHzOver20dBWhilePreservingBassAndSide() {
        val sampleRate = 44_100
        val frames = 16_384

        // 1) 中置 1 kHz 正弦波（典型人声基频/泛音能量区）：声道 L == R
        val mid1k = FloatArray(frames) { i ->
            (0.6 * sin(2.0 * PI * 1000.0 * i / sampleRate)).toFloat()
        }
        val procKaraoke = TenBandEqualizerAudioProcessor()
        procKaraoke.applyStemConfig(VocalStemConfig.fromPreset(VocalStemPreset.ACCOMPANIMENT))
        val (out1kL, _) = processStereoFloatThroughProcessor(procKaraoke, mid1k, mid1k, sampleRate)
        val inRms1k = rmsSteadyState(mid1k)
        val outRms1k = rmsSteadyState(out1kL)
        val attenDb = 20.0 * log10((inRms1k + 1e-9) / (outRms1k + 1e-9))
        assertTrue("Expected > 20 dB attenuation on 1 kHz center vocal, got $attenDb dB", attenDb > 20.0)

        // 2) 中置 80 Hz 低频贝斯（应保留在 lowFreq 伴奏分量中，几乎不衰减）
        val mid80 = FloatArray(frames) { i ->
            (0.6 * sin(2.0 * PI * 80.0 * i / sampleRate)).toFloat()
        }
        val procBass = TenBandEqualizerAudioProcessor()
        procBass.applyStemConfig(VocalStemConfig.fromPreset(VocalStemPreset.ACCOMPANIMENT))
        val (out80L, _) = processStereoFloatThroughProcessor(procBass, mid80, mid80, sampleRate)
        val bassRatio = rmsSteadyState(out80L) / rmsSteadyState(mid80)
        assertTrue("Expected 80 Hz center bass preserved (>0.80), got $bassRatio", bassRatio > 0.80)

        // 3) 立体声 Side 分量（L = -R，如宽声场吉他/混响，应完整保留）
        val sideL = FloatArray(frames) { i ->
            (0.5 * sin(2.0 * PI * 1200.0 * i / sampleRate)).toFloat()
        }
        val sideR = FloatArray(frames) { i -> -sideL[i] }
        val procSide = TenBandEqualizerAudioProcessor()
        procSide.applyStemConfig(VocalStemConfig.fromPreset(VocalStemPreset.ACCOMPANIMENT))
        val (outSideL, outSideR) = processStereoFloatThroughProcessor(procSide, sideL, sideR, sampleRate)
        val sideRatio = rmsSteadyState(outSideL) / rmsSteadyState(sideL)
        assertTrue("Expected stereo Side component intact (>0.95), got $sideRatio", sideRatio > 0.95)
        assertEquals(-outSideL[4096], outSideR[4096], 1e-3f)
    }

    @Test
    fun vocalStemDsp_unityGainsIsIdentity() {
        val sampleRate = 44_100
        val frames = 8_192
        val left = FloatArray(frames) { i ->
            (0.4 * sin(2.0 * PI * 440.0 * i / sampleRate) + 0.3 * sin(2.0 * PI * 1800.0 * i / sampleRate)).toFloat()
        }
        val right = FloatArray(frames) { i ->
            (0.4 * sin(2.0 * PI * 440.0 * i / sampleRate) - 0.25 * sin(2.0 * PI * 2400.0 * i / sampleRate)).toFloat()
        }
        val processor = TenBandEqualizerAudioProcessor()
        processor.applyStemConfig(VocalStemConfig(isEnabled = true, vocalGain = 1.0f, accompanimentGain = 1.0f))
        val (outL, outR) = processStereoFloatThroughProcessor(processor, left, right, sampleRate)
        for (i in 2048 until frames) {
            assertEquals("Left identity mismatch at $i", left[i], outL[i], 1e-4f)
            assertEquals("Right identity mismatch at $i", right[i], outR[i], 1e-4f)
        }
    }

    // ==================== 4. DownloadQualitySortingTest ====================

    @Test
    fun downloadQualitySorting_strictlyDescendingDeduplicatesAndUnlocksWhenAutoUnblockEnabled() {
        val unsorted = listOf(
            SongQualityTier(MusicQualityLevel.STANDARD, 128_000, 3_000_000L, 44100, playableNow = true),
            SongQualityTier(MusicQualityLevel.LOSSLESS, 999_000, 30_000_000L, 44100, playableNow = false),
            SongQualityTier(MusicQualityLevel.JYMASTER, 2_400_000, 95_000_000L, 192000, playableNow = false),
            SongQualityTier(MusicQualityLevel.EXHIGH, 320_000, 8_000_000L, 44100, playableNow = false),
            SongQualityTier(MusicQualityLevel.LOSSLESS, 900_000, 28_000_000L, 44100, playableNow = false),
            SongQualityTier(MusicQualityLevel.HIRES, 1_800_000, 62_000_000L, 96000, playableNow = false)
        )

        val sorted = PlayerController.sortAndNormalizeDownloadTiers(
            tiers = unsorted,
            enableAutoUnblock = true
        )

        assertEquals(
            listOf(
                MusicQualityLevel.JYMASTER,
                MusicQualityLevel.HIRES,
                MusicQualityLevel.LOSSLESS,
                MusicQualityLevel.EXHIGH,
                MusicQualityLevel.STANDARD
            ),
            sorted.map { it.level }
        )
        // 去重保留较大字节数的 FLAC 档位
        assertEquals(30_000_000L, sorted.first { it.level == MusicQualityLevel.LOSSLESS }.sizeBytes)
        // 自动解灰开启时，所有音质全部可点击
        assertTrue(sorted.all { it.playableNow })
    }

    @Test
    fun downloadQualitySorting_emptyInputFallsBackToFourTiers() {
        val fallback = PlayerController.sortAndNormalizeDownloadTiers(
            tiers = emptyList(),
            enableAutoUnblock = true
        )
        assertEquals(
            listOf(
                MusicQualityLevel.HIRES,
                MusicQualityLevel.LOSSLESS,
                MusicQualityLevel.EXHIGH,
                MusicQualityLevel.STANDARD
            ),
            fallback.map { it.level }
        )
        assertTrue(fallback.all { it.playableNow })
    }
}
