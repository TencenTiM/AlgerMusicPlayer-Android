package com.algermusic.player

import com.algermusic.player.data.lyric.LyricCreditFilter
import com.algermusic.player.model.LyricLine
import com.algermusic.player.model.ParsedLyric
import com.algermusic.player.model.SongItem
import com.algermusic.player.player.DeviceRomDetector
import com.algermusic.player.player.DlnaCastManager
import com.algermusic.player.player.DlnaLocalHttpProxy
import com.algermusic.player.player.OemRomFamily
import com.algermusic.player.player.PlaybackFlightRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PureToneInspiredFeaturesTest {

    @Test
    fun `LyricCreditFilter strips credit and watermark lines while preserving real song lyrics`() {
        val raw = ParsedLyric(
            songId = "1001",
            lines = listOf(
                LyricLine(index = 0, startTimeMs = 0.0, text = "晴天 - 周杰伦"),
                LyricLine(index = 1, startTimeMs = 1000.0, text = "作词：周杰伦"),
                LyricLine(index = 2, startTimeMs = 2000.0, text = "作曲：周杰伦"),
                LyricLine(index = 3, startTimeMs = 3000.0, text = "编曲：周杰伦"),
                LyricLine(index = 4, startTimeMs = 4000.0, text = "混音师：杨大纬"),
                LyricLine(index = 5, startTimeMs = 15000.0, text = "故事的小黄花"),
                LyricLine(index = 6, startTimeMs = 19000.0, text = "从出生那年就飘着"),
                LyricLine(index = 7, startTimeMs = 24000.0, text = "童年的荡秋千"),
                LyricLine(index = 8, startTimeMs = 200000.0, text = "未经许可,不得翻唱或使用")
            )
        )
        val cleaned = LyricCreditFilter.applyIfEnabled(raw, enabled = true)
        assertEquals(
            listOf("故事的小黄花", "从出生那年就飘着", "童年的荡秋千"),
            cleaned.lines.map { it.text }
        )
        assertEquals(listOf(0, 1, 2), cleaned.lines.map { it.index })

        // Disabled returns original untouched
        assertEquals(raw.lines.size, LyricCreditFilter.applyIfEnabled(raw, enabled = false).lines.size)
    }

    @Test
    fun `DeviceRomDetector accurately classifies HyperOS, ColorOS, OriginOS, OneUI and Flyme`() {
        val mi = DeviceRomDetector.detectFromStrings("Xiaomi", "Xiaomi", "UKQ1") { k ->
            if (k == "ro.mi.os.version.name") "OS2.0" else ""
        }
        assertEquals(OemRomFamily.XIAOMI_HYPEROS, mi.family)
        assertTrue(mi.label.contains("OS2.0"))

        val op = DeviceRomDetector.detectFromStrings("OnePlus", "OnePlus", "CPH") { k ->
            if (k == "ro.build.version.oplusrom") "V15.0" else ""
        }
        assertEquals(OemRomFamily.OPPO_COLOROS, op.family)

        val vv = DeviceRomDetector.detectFromStrings("vivo", "vivo", "PD2309") { k ->
            if (k == "ro.vivo.os.version") "OriginOS 5" else ""
        }
        assertEquals(OemRomFamily.VIVO_ORIGINOS, vv.family)

        val sam = DeviceRomDetector.detectFromStrings("samsung", "samsung", "UP1A") { "" }
        assertEquals(OemRomFamily.SAMSUNG_ONEUI, sam.family)

        val mz = DeviceRomDetector.detectFromStrings("Meizu", "Meizu", "Flyme 11") { "" }
        assertEquals(OemRomFamily.MEIZU_FLYME, mz.family)
    }

    @Test
    fun `PlaybackFlightRecorder sanitizes cookies, tokens and API keys in diagnostic report`() {
        PlaybackFlightRecorder.clear()
        PlaybackFlightRecorder.record(
            "UNBLOCK",
            "GET https://api.example.com/lx.js?key=TOPSECRET123&MUSIC_U=COOKIE_VAL_999"
        )
        val report = PlaybackFlightRecorder.exportDiagnosticReport(
            appVersion = "1.0.20",
            versionCode = 12,
            romInfo = "HyperOS 2",
            extraSummary = mapOf("Auth" to "password=MySecretPassword")
        )
        assertFalse(report.contains("TOPSECRET123"))
        assertFalse(report.contains("COOKIE_VAL_999"))
        assertFalse(report.contains("MySecretPassword"))
        assertTrue(report.contains("***"))
        assertTrue(report.contains("[UNBLOCK]"))
    }

    @Test
    fun `DlnaCastManager parses SSDP location, device description XML, DIDL metadata and UPnP time`() {
        val ssdp = """
            HTTP/1.1 200 OK
            CACHE-CONTROL: max-age=1800
            LOCATION: http://192.168.10.88:49152/description.xml
            ST: urn:schemas-upnp-org:device:MediaRenderer:1
        """.trimIndent()
        assertEquals("http://192.168.10.88:49152/description.xml", DlnaCastManager.parseSsdpLocation(ssdp))

        val descXml = """
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <friendlyName>客厅 Sonos 音箱</friendlyName>
                <manufacturer>Sonos</manufacturer>
                <UDN>uuid:RINCON_123456</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>/MediaRenderer/AVTransport/Control</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/MediaRenderer/RenderingControl/Control</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
        val dev = DlnaCastManager.parseDeviceDescriptionXml("http://192.168.10.88:49152/description.xml", descXml)
        assertNotNull(dev)
        assertEquals("客厅 Sonos 音箱", dev!!.friendlyName)
        assertEquals("http://192.168.10.88:49152/MediaRenderer/AVTransport/Control", dev.avTransportControlUrl)
        assertEquals("http://192.168.10.88:49152/MediaRenderer/RenderingControl/Control", dev.renderingControlUrl)

        assertEquals(269_000L, DlnaCastManager.parseUpnpTimeToMs("00:04:29"))
        assertEquals(3_661_000L, DlnaCastManager.parseUpnpTimeToMs("01:01:01.250"))

        val didl = DlnaCastManager.buildDidlLiteMetadata(
            SongItem(id = "1", name = "晴天 & 稻香"),
            "http://192.168.10.20:8899/stream/test.flac",
            "audio/flac"
        )
        assertTrue(didl.contains("晴天 &amp; 稻香"))
        assertTrue(didl.contains("http-get:*:audio/flac:*"))

        val (start, end, partial) = DlnaLocalHttpProxy.parseByteRange("bytes=1024-4095", 10_000L)
        assertEquals(1024L, start)
        assertEquals(4095L, end)
        assertTrue(partial)
    }
}
