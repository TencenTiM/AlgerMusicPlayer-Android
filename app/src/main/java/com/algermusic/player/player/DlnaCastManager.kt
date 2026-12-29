package com.algermusic.player.player

import androidx.compose.runtime.Immutable
import com.algermusic.player.model.SongItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

@Immutable
data class DlnaRendererDevice(
    val udn: String,
    val friendlyName: String,
    val manufacturer: String,
    val hostIp: String,
    val locationUrl: String,
    val avTransportControlUrl: String,
    val renderingControlUrl: String? = null
)

@Immutable
data class DlnaCastUiState(
    val isScanning: Boolean = false,
    val devices: List<DlnaRendererDevice> = emptyList(),
    val activeDevice: DlnaRendererDevice? = null,
    val isCasting: Boolean = false,
    val isRemotePlaying: Boolean = false,
    val castingSongTitle: String = "",
    val remotePositionMs: Long = 0L,
    val remoteDurationMs: Long = 0L,
    val remoteVolume: Int = 60,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

/**
 * 纯 Kotlin 局域网原生 UPnP / DLNA 音频投屏控制器：
 * - SSDP M-SEARCH 发现局域网 MediaRenderer（音箱 / 电视 / 功放 / 数播）
 * - 解析设备 XML 获取 AVTransport 与 RenderingControl 控制端点
 * - 联动 DlnaLocalHttpProxy 转发带 Referer/Cookie/NAS 鉴权与本地音频流，支持播放/暂停/停止/进度/音量同步
 */
class DlnaCastManager(
    private val httpProxy: DlnaLocalHttpProxy,
    baseClient: OkHttpClient
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val soapClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    private val _uiState = MutableStateFlow(DlnaCastUiState())
    val uiState: StateFlow<DlnaCastUiState> = _uiState.asStateFlow()

    private var pollJob: Job? = null

    fun scanDevices() {
        if (_uiState.value.isScanning) return
        _uiState.update { it.copy(isScanning = true, errorMessage = null, statusMessage = "正在扫描局域网 DLNA 音频设备...") }
        scope.launch {
            val found = discoverRenderers()
            _uiState.update { cur ->
                cur.copy(
                    isScanning = false,
                    devices = found,
                    statusMessage = if (found.isNotEmpty()) "已发现 ${found.size} 台局域网设备" else null,
                    errorMessage = if (found.isEmpty()) "未发现支持 DLNA/UPnP 的音箱或电视，请确认与手机在同一 Wi-Fi" else null
                )
            }
            PlaybackFlightRecorder.record("DLNA", "SSDP 扫描完成，发现 ${found.size} 台设备")
        }
    }

    suspend fun castSong(
        device: DlnaRendererDevice,
        song: SongItem,
        resolvedUrl: String
    ): Result<String> = withContext(Dispatchers.IO) {
        if (resolvedUrl.isBlank()) {
            return@withContext Result.failure(IllegalStateException("当前歌曲尚无可用播放流，请先起播后再投屏"))
        }
        _uiState.update { it.copy(statusMessage = "正在投送到 ${device.friendlyName}...", errorMessage = null) }
        val res = runCatching {
            val ext = inferAudioExt(resolvedUrl, song.localFilePath)
            val playUri = httpProxy.registerStream(
                sourceUrl = resolvedUrl,
                ext = ext,
                localFilePath = song.localFilePath,
                localContentUri = song.localContentUri
            ) ?: throw IllegalStateException("无法获取本机 Wi-Fi 局域网 IP，请检查无线网络连接")

            val didl = buildDidlLiteMetadata(song, playUri, DlnaLocalHttpProxy.mimeTypeForExt(ext))
            // 1. SetAVTransportURI
            val setUriBody = """
                <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                  <InstanceID>0</InstanceID>
                  <CurrentURI>${xmlEscape(playUri)}</CurrentURI>
                  <CurrentURIMetaData>${xmlEscape(didl)}</CurrentURIMetaData>
                </u:SetAVTransportURI>
            """.trimIndent()
            sendSoapAction(
                controlUrl = device.avTransportControlUrl,
                serviceType = "urn:schemas-upnp-org:service:AVTransport:1",
                action = "SetAVTransportURI",
                innerBodyXml = setUriBody
            )

            // 2. Play
            val playBody = """
                <u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                  <InstanceID>0</InstanceID>
                  <Speed>1</Speed>
                </u:Play>
            """.trimIndent()
            sendSoapAction(
                controlUrl = device.avTransportControlUrl,
                serviceType = "urn:schemas-upnp-org:service:AVTransport:1",
                action = "Play",
                innerBodyXml = playBody
            )

            _uiState.update {
                it.copy(
                    activeDevice = device,
                    isCasting = true,
                    isRemotePlaying = true,
                    castingSongTitle = song.name,
                    remotePositionMs = 0L,
                    remoteDurationMs = song.durationMs,
                    statusMessage = "正在投屏至「${device.friendlyName}」",
                    errorMessage = null
                )
            }
            startTransportPolling(device)
            PlaybackFlightRecorder.record("DLNA", "投屏成功 device=${device.friendlyName} song=${song.name}")
            "已投屏到「${device.friendlyName}」"
        }
        res.onFailure { ex ->
            val err = ex.message ?: "DLNA 投屏失败"
            _uiState.update { it.copy(errorMessage = err, statusMessage = null) }
            PlaybackFlightRecorder.error("DLNA", "投屏失败 device=${device.friendlyName} err=$err")
        }
        res
    }

    fun toggleRemotePlayPause() {
        val dev = _uiState.value.activeDevice ?: return
        val currentlyPlaying = _uiState.value.isRemotePlaying
        scope.launch {
            runCatching {
                if (currentlyPlaying) {
                    sendSoapAction(
                        dev.avTransportControlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1",
                        "Pause",
                        """<u:Pause xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID></u:Pause>"""
                    )
                    _uiState.update { it.copy(isRemotePlaying = false) }
                } else {
                    sendSoapAction(
                        dev.avTransportControlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1",
                        "Play",
                        """<u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play>"""
                    )
                    _uiState.update { it.copy(isRemotePlaying = true) }
                }
            }.onFailure { ex ->
                _uiState.update { it.copy(errorMessage = "控制失败: ${ex.message}") }
            }
        }
    }

    fun stopCasting() {
        val dev = _uiState.value.activeDevice
        pollJob?.cancel()
        pollJob = null
        _uiState.update {
            it.copy(
                activeDevice = null,
                isCasting = false,
                isRemotePlaying = false,
                castingSongTitle = "",
                remotePositionMs = 0L,
                statusMessage = "已停止 DLNA 投屏"
            )
        }
        if (dev != null) {
            scope.launch {
                runCatching {
                    sendSoapAction(
                        dev.avTransportControlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1",
                        "Stop",
                        """<u:Stop xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID></u:Stop>"""
                    )
                }
            }
        }
    }

    fun setRemoteVolume(volume: Int) {
        val dev = _uiState.value.activeDevice ?: return
        val rcUrl = dev.renderingControlUrl ?: return
        val clamped = volume.coerceIn(0, 100)
        _uiState.update { it.copy(remoteVolume = clamped) }
        scope.launch {
            runCatching {
                sendSoapAction(
                    rcUrl,
                    "urn:schemas-upnp-org:service:RenderingControl:1",
                    "SetVolume",
                    """
                        <u:SetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">
                          <InstanceID>0</InstanceID>
                          <Channel>Master</Channel>
                          <DesiredVolume>$clamped</DesiredVolume>
                        </u:SetVolume>
                    """.trimIndent()
                )
            }
        }
    }

    private fun startTransportPolling(device: DlnaRendererDevice) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && _uiState.value.activeDevice?.udn == device.udn) {
                delay(1800L)
                runCatching {
                    val posXml = sendSoapAction(
                        device.avTransportControlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1",
                        "GetPositionInfo",
                        """<u:GetPositionInfo xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID></u:GetPositionInfo>"""
                    )
                    val relTime = extractXmlTagValue(posXml, "RelTime")
                    val durTime = extractXmlTagValue(posXml, "TrackDuration")
                    val posMs = parseUpnpTimeToMs(relTime)
                    val durMs = parseUpnpTimeToMs(durTime)
                    _uiState.update { cur ->
                        cur.copy(
                            remotePositionMs = if (posMs >= 0L) posMs else cur.remotePositionMs,
                            remoteDurationMs = if (durMs > 0L) durMs else cur.remoteDurationMs
                        )
                    }
                }
            }
        }
    }

    private fun discoverRenderers(): List<DlnaRendererDevice> {
        val locations = linkedSetOf<String>()
        val queries = listOf(
            "urn:schemas-upnp-org:device:MediaRenderer:1",
            "urn:schemas-upnp-org:service:AVTransport:1"
        )
        runCatching {
            val group = InetAddress.getByName("239.255.255.250")
            DatagramSocket().use { sock ->
                sock.soTimeout = 700
                for (st in queries) {
                    val msg = buildString {
                        append("M-SEARCH * HTTP/1.1\r\n")
                        append("HOST: 239.255.255.250:1900\r\n")
                        append("MAN: \"ssdp:discover\"\r\n")
                        append("MX: 2\r\n")
                        append("ST: $st\r\n\r\n")
                    }.toByteArray(StandardCharsets.US_ASCII)
                    sock.send(DatagramPacket(msg, msg.size, group, 1900))
                }
                val deadline = System.currentTimeMillis() + 2400L
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8)
                        parseSsdpLocation(text)?.let { locations.add(it) }
                    } catch (_: SocketTimeoutException) {
                        // continue until deadline
                    }
                }
            }
        }
        return locations.mapNotNull { loc -> fetchDeviceDescription(loc) }
            .distinctBy { it.udn.ifBlank { it.avTransportControlUrl } }
            .sortedBy { it.friendlyName.lowercase() }
    }

    private fun fetchDeviceDescription(locationUrl: String): DlnaRendererDevice? {
        return runCatching {
            val req = Request.Builder().url(locationUrl).get().build()
            val xml = soapClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            } ?: return@runCatching null
            parseDeviceDescriptionXml(locationUrl, xml)
        }.getOrNull()
    }

    private fun sendSoapAction(
        controlUrl: String,
        serviceType: String,
        action: String,
        innerBodyXml: String
    ): String {
        val envelope = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>$innerBodyXml</s:Body>
            </s:Envelope>
        """.trimIndent()
        val req = Request.Builder()
            .url(controlUrl)
            .header("SOAPACTION", "\"$serviceType#$action\"")
            .header("Connection", "close")
            .post(envelope.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .build()
        return soapClient.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("UPnP $action 失败 (HTTP ${resp.code})")
            }
            text
        }
    }

    companion object {
        fun parseSsdpLocation(rawResponse: String): String? {
            for (line in rawResponse.lineSequence()) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                if (line.substring(0, idx).trim().equals("LOCATION", ignoreCase = true)) {
                    val loc = line.substring(idx + 1).trim()
                    if (loc.startsWith("http://", true) || loc.startsWith("https://", true)) {
                        return loc
                    }
                }
            }
            return null
        }

        fun parseDeviceDescriptionXml(locationUrl: String, xml: String): DlnaRendererDevice? {
            val friendlyName = extractXmlTagValue(xml, "friendlyName")?.takeIf { it.isNotBlank() } ?: return null
            val manufacturer = extractXmlTagValue(xml, "manufacturer").orEmpty()
            val udn = extractXmlTagValue(xml, "UDN").orEmpty()
            val baseUri = runCatching { URI(locationUrl) }.getOrNull() ?: return null
            val hostIp = baseUri.host.orEmpty()

            var avControl: String? = null
            var rcControl: String? = null
            val serviceRegex = Regex("""<service\b[^>]*>(.*?)</service>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            for (m in serviceRegex.findAll(xml)) {
                val block = m.groupValues[1]
                val sType = extractXmlTagValue(block, "serviceType").orEmpty()
                val ctrl = extractXmlTagValue(block, "controlURL").orEmpty()
                if (ctrl.isBlank()) continue
                val absCtrl = runCatching { baseUri.resolve(ctrl).toString() }.getOrDefault(ctrl)
                when {
                    sType.contains("AVTransport", ignoreCase = true) -> avControl = absCtrl
                    sType.contains("RenderingControl", ignoreCase = true) -> rcControl = absCtrl
                }
            }
            if (avControl.isNullOrBlank()) return null
            return DlnaRendererDevice(
                udn = udn.ifBlank { avControl },
                friendlyName = friendlyName,
                manufacturer = manufacturer,
                hostIp = hostIp,
                locationUrl = locationUrl,
                avTransportControlUrl = avControl,
                renderingControlUrl = rcControl
            )
        }

        fun extractXmlTagValue(xml: String, tagName: String): String? {
            val regex = Regex("""<(?:[a-zA-Z0-9_-]+:)?${Regex.escape(tagName)}\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?${Regex.escape(tagName)}>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            return regex.find(xml)?.groupValues?.getOrNull(1)?.trim()
        }

        fun parseUpnpTimeToMs(raw: String?): Long {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty() || clean.equals("NOT_IMPLEMENTED", true)) return -1L
            val parts = clean.substringBefore('.').split(':').mapNotNull { it.toLongOrNull() }
            return when (parts.size) {
                3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
                2 -> (parts[0] * 60L + parts[1]) * 1000L
                else -> -1L
            }
        }

        fun buildDidlLiteMetadata(song: SongItem, playUri: String, mimeType: String): String {
            val title = xmlEscape(song.name.ifBlank { "未知曲目" })
            val artist = xmlEscape(song.artistText.ifBlank { "未知歌手" })
            val album = xmlEscape(song.albumText)
            val artTag = song.highResCoverUrl.takeIf { it.startsWith("http", true) }?.let {
                "<upnp:albumArtURI>${xmlEscape(it)}</upnp:albumArtURI>"
            }.orEmpty()
            return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>$title</dc:title><upnp:artist>$artist</upnp:artist><upnp:album>$album</upnp:album>$artTag<upnp:class>object.item.audioItem.musicTrack</upnp:class><res protocolInfo="http-get:*:$mimeType:*">${xmlEscape(playUri)}</res></item></DIDL-Lite>"""
        }

        fun xmlEscape(raw: String): String = raw
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

        private fun inferAudioExt(url: String, localPath: String?): String {
            val probe = (localPath ?: url).substringBefore('?').lowercase()
            return when {
                probe.endsWith(".flac") -> "flac"
                probe.endsWith(".m4a") || probe.endsWith(".m4s") -> "m4a"
                probe.endsWith(".wav") -> "wav"
                probe.endsWith(".ogg") || probe.endsWith(".opus") -> "ogg"
                probe.endsWith(".aiff") || probe.endsWith(".aif") -> "aiff"
                else -> "mp3"
            }
        }
    }
}
