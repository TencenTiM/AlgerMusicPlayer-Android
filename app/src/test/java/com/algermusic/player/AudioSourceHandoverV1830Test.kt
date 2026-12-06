package com.algermusic.player

import com.algermusic.player.data.api.ThirdPartyMusicService
import com.algermusic.player.data.unblock.LxScriptHostService
import com.algermusic.player.model.ImageUriHelper
import com.algermusic.player.model.LxScriptItem
import com.algermusic.player.player.PlayerController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class AudioSourceHandoverV1830Test {

    @Test
    fun `ImageUriHelper fixes kwcdn domain and upgrades kuwo albumcover to 500`() {
        val url1 = "http://img2.kwcdn.kuwo.cn/star/albumcover/120/s4s54/48/34857384.jpg"
        assertEquals(
            "https://img2.kuwo.cn/star/albumcover/500/s4s54/48/34857384.jpg",
            ImageUriHelper.normalize(url1)
        )
        val url2 = "https://img1.kwcdn.kuwo.cn/star/albumcover/240/12/34/56.jpg"
        assertEquals(
            "https://img1.kuwo.cn/star/albumcover/500/12/34/56.jpg",
            ImageUriHelper.normalize(url2)
        )
    }

    @Test
    fun `computeMinAudioBytes rejects 6s voice ads and 30s previews`() {
        assertEquals(320_000L, LxScriptHostService.computeMinAudioBytes(0L))
        assertEquals(400_000L, LxScriptHostService.computeMinAudioBytes(100_000L))
        assertEquals(600_000L, LxScriptHostService.computeMinAudioBytes(240_000L))
        // 6s voice ad (~171KB) must always be below threshold
        assertTrue(171_000L < LxScriptHostService.computeMinAudioBytes(0L))
    }

    @Test
    fun `scriptSupportsOrNeedsApiKey only shows key button for key-gated or failed scripts`() {
        val freeScript = LxScriptItem(
            id = "free",
            name = "FreeSource",
            scriptContent = "lx.on(lx.EVENT_NAMES.request, async () => 'https://example.com/a.mp3')"
        )
        assertFalse(LxScriptHostService.scriptSupportsOrNeedsApiKey(freeScript, null))
        assertTrue(LxScriptHostService.scriptSupportsOrNeedsApiKey(freeScript, "鉴权失败，请检查卡密"))

        val keyScript = LxScriptItem(
            id = "paid",
            name = "PaidSource",
            scriptContent = "const API_KEY = ''; lx.on(lx.EVENT_NAMES.request, async () => {})"
        )
        assertTrue(LxScriptHostService.scriptSupportsOrNeedsApiKey(keyScript, null))

        val urlKeyScript = LxScriptItem(
            id = "urlkey",
            name = "UrlKeySource",
            sourceUrl = "https://api.example.com/script.js?key=abc",
            scriptContent = "console.log('hi')"
        )
        assertTrue(LxScriptHostService.scriptSupportsOrNeedsApiKey(urlKeyScript, null))
    }

    @Test
    fun `decodeScriptBytes handles UTF-8 BOM and GB18030`() {
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "// 落雪音源".toByteArray(Charsets.UTF_8)
        assertEquals("// 落雪音源", LxScriptHostService.decodeScriptBytes(utf8Bom))

        val gbBytes = "// 落雪中文注释".toByteArray(Charset.forName("GB18030"))
        assertEquals("// 落雪中文注释", LxScriptHostService.decodeScriptBytes(gbBytes))
    }

    @Test
    fun `catalogsForSource isolates catalogs per built-in and LX source`() {
        assertEquals(listOf("kw"), ThirdPartyMusicService.catalogsForSource("kuwo"))
        assertEquals(listOf("qishui"), ThirdPartyMusicService.catalogsForSource("qishui"))
        assertEquals(listOf("bili"), ThirdPartyMusicService.catalogsForSource("bilibili"))
        assertEquals(
            listOf("tx", "kw"),
            ThirdPartyMusicService.catalogsForSource("lx:1", lxSupportedPlatforms = listOf("tx", "kw"))
        )
        assertEquals(listOf("bili", "qishui", "kw"), ThirdPartyMusicService.catalogsForSource("builtin_all"))
    }

    @Test
    fun `isExplicitSingleSource locks single sources and allows auto pools`() {
        assertFalse(PlayerController.isExplicitSingleSource(null))
        assertFalse(PlayerController.isExplicitSingleSource(""))
        assertFalse(PlayerController.isExplicitSingleSource("auto"))
        assertFalse(PlayerController.isExplicitSingleSource("builtin_all"))
        assertFalse(PlayerController.isExplicitSingleSource("lx_all"))
        assertFalse(PlayerController.isExplicitSingleSource("lxmusic"))

        assertTrue(PlayerController.isExplicitSingleSource("kuwo"))
        assertTrue(PlayerController.isExplicitSingleSource("bilibili"))
        assertTrue(PlayerController.isExplicitSingleSource("qishui"))
        assertTrue(PlayerController.isExplicitSingleSource("lx:abc123"))
        assertTrue(PlayerController.isExplicitSingleSource("netease"))
    }
}
