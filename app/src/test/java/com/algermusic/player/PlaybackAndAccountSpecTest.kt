package com.algermusic.player

import com.algermusic.player.data.api.KugouAuthService
import com.algermusic.player.data.unblock.LxScriptHostService
import com.algermusic.player.ui.components.GlobalToastMessage
import com.algermusic.player.ui.components.GlobalToastType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAndAccountSpecTest {

    @Test
    fun `KugouAuthService calculateMid matches iOS spec reference vector`() {
        val mid = KugouAuthService.calculateMid("550e8400-e29b-41d4-a716-446655440000")
        assertEquals("308741372901437977228425563242293240765", mid)
    }

    @Test
    fun `KugouAuthService signatures, Raw RSA and AES-256-CBC roundtrip match spec`() {
        val webSig = KugouAuthService.signatureWebParams(mapOf("b" to "2", "a" to "1"), "")
        assertEquals(
            KugouAuthService.md5LowerHex("${KugouAuthService.WEB_SIGNATURE_SALT}a=1b=2${KugouAuthService.WEB_SIGNATURE_SALT}"),
            webSig
        )

        val androidSig = KugouAuthService.signatureAndroidParams(mapOf("z" to "9", "a" to "1"), "{\"k\":1}")
        assertEquals(
            KugouAuthService.md5LowerHex("${KugouAuthService.ANDROID_SIGNATURE_SALT}a=1z=9{\"k\":1}${KugouAuthService.ANDROID_SIGNATURE_SALT}"),
            androidSig
        )

        val regSig = KugouAuthService.signatureRegisterParams(mapOf("p1" to "bbb", "p2" to "aaa"))
        assertEquals(KugouAuthService.md5LowerHex("1014aaabbb1014"), regSig)

        val paramsKey = KugouAuthService.signParamsKey(1700000000000L)
        assertEquals(
            KugouAuthService.md5LowerHex("1005${KugouAuthService.ANDROID_SIGNATURE_SALT}204891700000000000"),
            paramsKey
        )

        val rsaHex = KugouAuthService.rsaEncryptUppercaseHex("{\"token\":\"abc\",\"clienttime\":1700000000}")
        assertEquals(256, rsaHex.length)
        assertTrue(rsaHex.all { it in '0'..'9' || it in 'A'..'F' })
        assertEquals(rsaHex, KugouAuthService.rsaEncryptUppercaseHex("{\"token\":\"abc\",\"clienttime\":1700000000}"))

        val seed = "ab12cd34ef56gh78"
        val plain = "{\"mobile\":\"13800138000\",\"code\":\"123456\"}"
        val cipherHex = KugouAuthService.aes256CbcEncryptHex(plain, seed)
        assertTrue(cipherHex.isNotBlank() && cipherHex.length % 2 == 0)
        assertEquals(plain, KugouAuthService.aes256CbcDecryptHex(cipherHex, seed))
    }

    @Test
    fun `KugouAuthService parseManualTokenOrCookie supports all 4 credential formats`() {
        // 1. Key-value
        val kv = KugouAuthService.parseManualTokenOrCookie("token=tok_1234567890; userid=987654321; dfid=df_abc")
        assertNotNull(kv)
        assertEquals("tok_1234567890", kv!!.token)
        assertEquals("987654321", kv.userId)
        assertEquals("df_abc", kv.dfid)

        // 2. Nested Kugoo Cookie
        val nested = KugouAuthService.parseManualTokenOrCookie(
            "kg_dfid=myDfid; Kugoo=KugooID%3D123456%26t%3DsecretToken999%26NickName%3D%E9%85%B7%E7%8B%97%E5%90%AC%E5%8F%8B%26Pic%3Dhttp%3A%2F%2Fimg.kugou.com%2F%7Bsize%7D%2Fa.jpg"
        )
        assertNotNull(nested)
        assertEquals("123456", nested!!.userId)
        assertEquals("secretToken999", nested.token)
        assertEquals("myDfid", nested.dfid)
        assertEquals("酷狗听友", nested.nickname)
        assertTrue(nested.avatarUrl.contains("/240/"))

        // 3. JSON
        val json = KugouAuthService.parseManualTokenOrCookie("""{"data":{"token":"jsonTok888","userid":555666,"nickname":"JSON用户"}}""")
        assertNotNull(json)
        assertEquals("jsonTok888", json!!.token)
        assertEquals("555666", json.userId)
        assertEquals("JSON用户", json.nickname)

        // 4. Shorthand userid:token / userid|token
        val colon = KugouAuthService.parseManualTokenOrCookie("22334455:abcdef1234567890")
        assertNotNull(colon)
        assertEquals("22334455", colon!!.userId)
        assertEquals("abcdef1234567890", colon.token)

        val pipe = KugouAuthService.parseManualTokenOrCookie("99887766|zyxwvu9876543210")
        assertNotNull(pipe)
        assertEquals("99887766", pipe!!.userId)
        assertEquals("zyxwvu9876543210", pipe.token)

        assertNull(KugouAuthService.parseManualTokenOrCookie("invalid garbage"))
    }

    @Test
    fun `LxScriptHostService static declared platform extraction is cached and accurate`() {
        val sample = """
            const sources = {
              tx: { actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac'] },
              kg: { actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac'] }
            };
        """.trimIndent()
        val p1 = LxScriptHostService.extractStaticDeclaredPlatforms(sample)
        val p2 = LxScriptHostService.extractStaticDeclaredPlatforms(sample)
        assertEquals(listOf("tx", "kg"), p1)
        assertEquals(p1, p2)
    }

    @Test
    fun `GlobalToastMessage durations follow cross-platform readability spec`() {
        assertEquals(3_500L, GlobalToastMessage.defaultDurationFor("已收藏", GlobalToastType.SUCCESS))
        assertEquals(4_200L, GlobalToastMessage.defaultDurationFor("酷狗账号登录成功：用户A", GlobalToastType.SUCCESS))
        assertEquals(4_200L, GlobalToastMessage.defaultDurationFor("加载失败", GlobalToastType.ERROR))
        assertEquals(6_000L, GlobalToastMessage.defaultDurationFor("请检查网络设置", GlobalToastType.NETWORK_GUIDE))
    }
}
