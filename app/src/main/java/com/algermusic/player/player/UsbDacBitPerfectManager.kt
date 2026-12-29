package com.algermusic.player.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Immutable
import com.algermusic.player.data.local.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Immutable
data class UsbDacStatus(
    val apiSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
    val connected: Boolean = false,
    val deviceName: String = "",
    val bitPerfectActive: Boolean = false,
    val activeSampleRateHz: Int = 0,
    val activeEncodingLabel: String = "",
    val detailMessage: String = "未检测到 USB DAC / 解码耳放"
) {
    val signalBadge: String
        get() = when {
            bitPerfectActive && activeSampleRateHz > 0 ->
                "USB DAC 位精确 · ${activeEncodingLabel} · ${activeSampleRateHz / 1000.0}kHz"
            bitPerfectActive -> "USB DAC 位精确直通已激活"
            connected && !apiSupported -> "已连接 $deviceName（需 Android 14+ 位精确直通）"
            connected -> "已连接 $deviceName（标准混音）"
            else -> "未连接 USB DAC"
        }
}

/**
 * Android 14+ (API 34+) USB DAC 位精确直通管理器（MIXER_BEHAVIOR_BIT_PERFECT）：
 * - 自动监听 USB Audio 输出设备插拔（小尾巴 / 台式解码耳放）
 * - 在 Android 14+ 且用户开启开关时调用 AudioManager.setPreferredMixerAttributes 请求位精确输出
 * - 激活成功时自动旁路软件 EQ/DSP 管线，拔出或关闭时自动还原
 */
class UsbDacBitPerfectManager(
    context: Context,
    private val settingsRepo: SettingsRepository,
    private val eqProcessor: TenBandEqualizerAudioProcessor
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mediaAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val _status = MutableStateFlow(UsbDacStatus())
    val status: StateFlow<UsbDacStatus> = _status.asStateFlow()

    @Volatile
    private var activeUsbDevice: AudioDeviceInfo? = null
    private var deviceCallback: AudioDeviceCallback? = null

    fun startMonitoring() {
        val am = audioManager ?: return
        if (deviceCallback != null) {
            refreshState()
            return
        }
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                refreshState()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                refreshState()
            }
        }
        runCatching {
            am.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
            deviceCallback = cb
        }
        refreshState()
    }

    fun stopMonitoring() {
        val am = audioManager ?: return
        deviceCallback?.let { cb ->
            runCatching { am.unregisterAudioDeviceCallback(cb) }
        }
        deviceCallback = null
        clearBitPerfectIfActive()
    }

    fun setEnabled(enabled: Boolean) {
        settingsRepo.updateSettings { it.copy(enableUsbDacBitPerfect = enabled) }
        refreshState()
    }

    fun refreshState(preferredSampleRateHz: Int = 0) {
        val am = audioManager ?: return
        val enabled = settingsRepo.currentSettings.enableUsbDacBitPerfect
        val usbOut = findConnectedUsbOutputDevice(am)

        if (usbOut == null) {
            clearBitPerfectIfActive()
            _status.value = UsbDacStatus(
                apiSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                connected = false,
                detailMessage = "未检测到 USB DAC / 解码耳放"
            )
            return
        }

        val devName = usbOut.productName?.toString()?.trim()?.ifBlank { "USB Audio DAC" } ?: "USB Audio DAC"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            eqProcessor.setBitPerfectBypass(false)
            _status.value = UsbDacStatus(
                apiSupported = false,
                connected = true,
                deviceName = devName,
                bitPerfectActive = false,
                detailMessage = "已识别 $devName，位精确混音需要 Android 14 及以上系统"
            )
            return
        }

        if (!enabled) {
            clearBitPerfectForDevice(am, usbOut)
            eqProcessor.setBitPerfectBypass(false)
            _status.value = UsbDacStatus(
                apiSupported = true,
                connected = true,
                deviceName = devName,
                bitPerfectActive = false,
                detailMessage = "已连接 $devName（位精确直通开关已关闭）"
            )
            return
        }

        // Android 14+ 查询设备支持的 MIXER_BEHAVIOR_BIT_PERFECT 混音属性
        val supportedList = runCatching { am.getSupportedMixerAttributes(usbOut) }.getOrDefault(emptyList())
        val bitPerfectCandidates = supportedList.filter {
            it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
        }
        if (bitPerfectCandidates.isEmpty()) {
            eqProcessor.setBitPerfectBypass(false)
            _status.value = UsbDacStatus(
                apiSupported = true,
                connected = true,
                deviceName = devName,
                bitPerfectActive = false,
                detailMessage = "已连接 $devName，系统 HAL 未暴露位精确直通档位，回退系统高解析混音"
            )
            PlaybackFlightRecorder.record("USB_DAC", "$devName 未暴露 BIT_PERFECT 档位，回退默认混音")
            return
        }

        val chosen = chooseBestMixerAttributes(bitPerfectCandidates, preferredSampleRateHz)
        val ok = runCatching {
            am.setPreferredMixerAttributes(mediaAttrs, usbOut, chosen)
        }.getOrDefault(false)

        if (ok) {
            activeUsbDevice = usbOut
            eqProcessor.setBitPerfectBypass(true)
            val fmt = chosen.format
            val encLabel = encodingDisplayName(fmt.encoding)
            val msg = "位精确直通已激活：$devName ($encLabel · ${fmt.sampleRate}Hz，软件 DSP 已旁路)"
            _status.value = UsbDacStatus(
                apiSupported = true,
                connected = true,
                deviceName = devName,
                bitPerfectActive = true,
                activeSampleRateHz = fmt.sampleRate,
                activeEncodingLabel = encLabel,
                detailMessage = msg
            )
            PlaybackFlightRecorder.record("USB_DAC", msg)
        } else {
            eqProcessor.setBitPerfectBypass(false)
            _status.value = UsbDacStatus(
                apiSupported = true,
                connected = true,
                deviceName = devName,
                bitPerfectActive = false,
                detailMessage = "请求 $devName 位精确输出被系统拒绝，已回退标准输出"
            )
            PlaybackFlightRecorder.warn("USB_DAC", "setPreferredMixerAttributes($devName) 返回 false")
        }
    }

    private fun clearBitPerfectIfActive() {
        val am = audioManager
        val dev = activeUsbDevice
        activeUsbDevice = null
        eqProcessor.setBitPerfectBypass(false)
        if (am != null && dev != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            clearBitPerfectForDevice(am, dev)
        }
    }

    private fun clearBitPerfectForDevice(am: AudioManager, dev: AudioDeviceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { am.clearPreferredMixerAttributes(mediaAttrs, dev) }
        }
    }

    private fun findConnectedUsbOutputDevice(am: AudioManager): AudioDeviceInfo? {
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outs.firstOrNull { dev ->
            dev.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun chooseBestMixerAttributes(
        candidates: List<AudioMixerAttributes>,
        preferredSampleRateHz: Int
    ): AudioMixerAttributes {
        return candidates.maxBy { attr ->
            val fmt = attr.format
            val bitRank = when (fmt.encoding) {
                AudioFormat.ENCODING_PCM_32BIT -> 40
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 35
                AudioFormat.ENCODING_PCM_FLOAT -> 30
                AudioFormat.ENCODING_PCM_16BIT -> 20
                else -> 10
            }
            val rateMatch = if (preferredSampleRateHz > 0 && fmt.sampleRate == preferredSampleRateHz) 100 else 0
            rateMatch + bitRank * 10 + (fmt.sampleRate / 1000)
        }
    }

    companion object {
        fun encodingDisplayName(encoding: Int): String = when (encoding) {
            AudioFormat.ENCODING_PCM_32BIT -> "32-bit PCM"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit PCM"
            AudioFormat.ENCODING_PCM_FLOAT -> "32-bit Float"
            AudioFormat.ENCODING_PCM_16BIT -> "16-bit PCM"
            else -> "PCM"
        }
    }
}
