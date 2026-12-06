package com.algermusic.player

import com.algermusic.player.data.api.ImportedPlaylistPlatform
import com.algermusic.player.data.api.JsonHelper
import com.algermusic.player.data.api.PlaylistLinkImportService
import com.algermusic.player.data.api.QqMusicService
import com.algermusic.player.data.api.ThirdPartyMusicService
import com.algermusic.player.data.unblock.LxScriptHostService
import com.algermusic.player.data.unblock.LxScriptUpdateAlert
import com.algermusic.player.model.LxScriptItem
import com.algermusic.player.ui.components.TrimWhiteBorderTransformation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoverV1836Test {

    @Test
    fun `effectiveUpdateURL follows sourceUrl then header tags then updateAlert without prefilter`() {
        val alert = LxScriptUpdateAlert(log = "v2", updateUrl = "https://pan.example.com/share/abc123")
        val scriptWithHomepageOnly = """
            // @name Demo
            // @homepage https://github.com/user/repo
        """.trimIndent()
        // @homepage is a repo page (not direct .js), so it falls through to updateAlert.updateUrl
        assertEquals(
            "https://pan.example.com/share/abc123",
            LxScriptHostService.effectiveUpdateURL("", scriptWithHomepageOnly, alert)
        )

        val scriptWithUpdateUrl = """
            // @name Demo
            // @updateUrl https://cdn.example.com/lx/source.js
            // @homepage https://github.com/user/repo
        """.trimIndent()
        assertEquals(
            "https://cdn.example.com/lx/source.js",
            LxScriptHostService.effectiveUpdateURL("", scriptWithUpdateUrl, alert)
        )

        // sourceUrl takes top priority
        assertEquals(
            "https://my.site/script.js?key=123",
            LxScriptHostService.effectiveUpdateURL("https://my.site/script.js?key=123", scriptWithUpdateUrl, alert)
        )
    }

    @Test
    fun `preserveApiKeyInUpdatedScript keeps query key and inline API_KEY`() {
        val oldScript = LxScriptItem(
            id = "s1",
            name = "Paid",
            sourceUrl = "https://api.example.com/v1.js?key=SECRET999",
            scriptContent = "const API_KEY = \"INLINE_KEY_777\";\n// v1"
        )
        val newContent = "const API_KEY = \"\";\n// v2"
        val (mergedContent, mergedUrl) = LxScriptHostService.preserveApiKeyInUpdatedScript(
            oldScript = oldScript,
            newContent = newContent,
            newSourceUrl = "https://api.example.com/v2.js"
        )
        assertTrue(mergedUrl.contains("key=SECRET999"))
        assertTrue(mergedContent.contains("INLINE_KEY_777"))
        assertTrue(LxScriptHostService.isHtmlWebPage("  <!DOCTYPE html><html><body>Download</body></html>"))
        assertFalse(LxScriptHostService.isHtmlWebPage("// @name MyScript\nconsole.log(1);"))
    }

    @Test
    fun `PlaylistLinkImportService extracts ASCII URLs without Chinese glue and avoids userid or appid collisions`() {
        val neShare = "分享歌单《华语经典》https://music.163.com/#/playlist?userid=999999&id=3778678快来听吧！"
        val urls = PlaylistLinkImportService.extractAllUrls(neShare)
        assertEquals(listOf("https://music.163.com/#/playlist?userid=999999&id=3778678"), urls)
        val neRef = PlaylistLinkImportService.identifyPlaylistRef(urls.first())
        assertEquals(ImportedPlaylistPlatform.NETEASE, neRef?.platform)
        assertEquals("3778678", neRef?.playlistId)

        val qqShare = "QQ音乐歌单 https://i.y.qq.com/n2/m/share/details/taoge.html?appid=100497308&id=7382629476精彩推荐"
        val qqUrls = PlaylistLinkImportService.extractAllUrls(qqShare)
        val qqRef = PlaylistLinkImportService.identifyPlaylistRef(qqUrls.first())
        assertEquals(ImportedPlaylistPlatform.QQ, qqRef?.platform)
        assertEquals("7382629476", qqRef?.playlistId)

        val qishuiRef = PlaylistLinkImportService.identifyPlaylistRef(
            "https://music.douyin.com/qishui/share/playlist?playlist_id=7256789012345678"
        )
        assertEquals(ImportedPlaylistPlatform.QISHUI, qishuiRef?.platform)
        assertEquals("7256789012345678", qishuiRef?.playlistId)

        val kuwoRef = PlaylistLinkImportService.identifyPlaylistRef("https://www.kuwo.cn/playlist_detail/3456789012")
        assertEquals(ImportedPlaylistPlatform.KUWO, kuwoRef?.platform)
        assertEquals("3456789012", kuwoRef?.playlistId)

        // Custom scheme interception
        assertEquals(
            "3778678",
            PlaylistLinkImportService.identifyPlaylistRef("orpheus://playlist/3778678")?.playlistId
        )
        assertEquals(
            "7256789012345678",
            PlaylistLinkImportService.identifyPlaylistRef("luna://playlist?playlist_id=7256789012345678")?.playlistId
        )
    }

    @Test
    fun `extractBalancedJsonObject extracts Qishui _ROUTER_DATA JSON accurately`() {
        val html = """
            <html><script>
            window._ROUTER_DATA = {"loaderData":{"playlist_page":{"playlistInfo":{"title":"测试{括号}歌单"},"medias":[]}}};
            window._OTHER = {};
            </script></html>
        """.trimIndent()
        val extracted = PlaylistLinkImportService.extractBalancedJsonObject(html, "_ROUTER_DATA")
        assertNotNull(extracted)
        val obj = JsonHelper.parseObjectOrNull(extracted!!)
        assertNotNull(obj)
        assertTrue(extracted.contains("测试{括号}歌单"))
    }

    @Test
    fun `VIP and takedown filtering works for Kuwo, Qishui, Kugou and QQ`() {
        val kuwoOffline = JsonHelper.parseObjectOrNull("""{"MUSICRID":"MUSIC_101","SONGNAME":"下架","online":"0"}""")!!
        assertNull(ThirdPartyMusicService.parseKuwoSongJson(kuwoOffline))

        val kuwoVip = JsonHelper.parseObjectOrNull("""{"MUSICRID":"MUSIC_102","SONGNAME":"VIP曲","isListenFee":true}""")!!
        assertNull(ThirdPartyMusicService.parseKuwoSongJson(kuwoVip, freeOnly = true))
        assertEquals(1, ThirdPartyMusicService.parseKuwoSongJson(kuwoVip, freeOnly = false)?.fee)

        val qishuiVip = JsonHelper.parseObjectOrNull(
            """{"id":"7001","name":"汽水VIP","commerce_info":{"payment_type":1}}"""
        )!!
        assertEquals(1, ThirdPartyMusicService.parseQishuiTrackJson(qishuiVip)?.fee)

        val kgBlocked = JsonHelper.parseObjectOrNull("""{"hash":"H1","songname":"禁止","privilege":10}""")!!
        assertNull(ThirdPartyMusicService.parseKugouSongJson(kgBlocked))

        val qqBlocked = JsonHelper.parseObjectOrNull("""{"mid":"M1","title":"下架","action":{"switch":0}}""")!!
        assertNull(QqMusicService.normalizeQqSong(qqBlocked))
    }

    @Test
    fun `TrimWhiteBorderTransformation trims white scan borders and protects pure white covers`() {
        val size = 100
        val white = 0xFFFFFFFF.toInt()
        val darkBlue = 0xFF1A2B4C.toInt()

        // 1. Colored cover with 4px white border on all sides
        val bordered = IntArray(size * size) { idx ->
            val x = idx % size
            val y = idx / size
            if (x < 4 || x >= size - 4 || y < 4 || y >= size - 4) white else darkBlue
        }
        val bounds = TrimWhiteBorderTransformation.computeTrimBounds(size, size, bordered)
        assertNotNull(bounds)
        assertArrayEquals(intArrayOf(4, 4, 96, 96), bounds)

        // 2. Pure white minimalist cover should NOT be trimmed
        val pureWhite = IntArray(size * size) { white }
        assertNull(TrimWhiteBorderTransformation.computeTrimBounds(size, size, pureWhite))
    }
}
