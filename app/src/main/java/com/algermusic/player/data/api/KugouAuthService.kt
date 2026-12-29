package com.algermusic.player.data.api

import com.algermusic.player.data.local.SettingsRepository
import com.algermusic.player.model.AlbumItem
import com.algermusic.player.model.ArtistItem
import com.algermusic.player.model.ImageUriHelper
import com.algermusic.player.model.PlaylistItem
import com.algermusic.player.model.SongItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigInteger
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class KugouUserProfile(
    val userId: String = "",
    val token: String = "",
    val nickname: String = "",
    val avatarUrl: String = "",
    val vipType: Int = 0,
    val isVip: Boolean = false,
    val dfid: String = ""
)

data class KugouQrCreateResult(
    val qrKey: String,
    val qrImageBase64: String,
    val qrUrl: String = ""
)

data class KugouQrPollResult(
    val status: Int, // 0=过期, 1=待扫码, 2=已扫码待确认, 4=成功
    val message: String,
    val profile: KugouUserProfile? = null,
    val pendingNickname: String = "",
    val pendingAvatarUrl: String = ""
)

data class KugouMultiAccountCandidate(
    val userId: String,
    val nickname: String,
    val avatarUrl: String
)

sealed class KugouSmsLoginResult {
    data class Success(val profile: KugouUserProfile) : KugouSmsLoginResult()
    data class NeedsAccountSelection(val accounts: List<KugouMultiAccountCandidate>) : KugouSmsLoginResult()
    data class Failure(val message: String) : KugouSmsLoginResult()
}

data class KugouUserPlaylistsResult(
    val createdPlaylists: List<PlaylistItem>,
    val collectedPlaylists: List<PlaylistItem>
)

data class KugouParsedManualCredential(
    val token: String,
    val userId: String,
    val dfid: String = "",
    val nickname: String = "",
    val avatarUrl: String = ""
)

/**
 * 酷狗音乐官方账号与云歌单协议服务（严格对齐 iOS v1.8.52 实测协议）：
 * - 设备指纹注册 (/risk/v1/r_register_dev) 获取真实 dfid
 * - 官方 App 扫码登录 (/v2/qrcode + /v2/get_userinfo_qrcode，缓存 status=2 昵称/头像兜底)
 * - 原生短信验证码登录 (/v7/send_mobile_code + /v7/login_by_verifycode，含 Raw RSA / AES-256-CBC / 多账号选择)
 * - 个人资料 (/v3/get_my_info)、全部云歌单 (/v7/get_all_list) 与歌单曲目 (/v4/get_list_all_file_v3 + /pubsongs/v2/get_other_list_file_nofilt)
 * - 手动 Token / Cookie 四格式兼容解析
 */
class KugouAuthService(
    private val settingsRepo: SettingsRepository,
    baseClient: OkHttpClient
) {
    private val http: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val dfidMutex = Mutex()

    @Volatile
    private var cachedPendingQrNickname: String = ""

    @Volatile
    private var cachedPendingQrAvatar: String = ""

    companion object {
        const val APP_ID = "1005"
        const val QR_CREATE_APP_ID = "1001"
        const val SRC_APP_ID = "2919"
        const val CLIENT_VER = "20489"
        const val WEB_SIGNATURE_SALT = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
        const val ANDROID_SIGNATURE_SALT = "OIlwieks28dk2k092lksi2UIkp"
        private const val DEFAULT_UA = "Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"
        private const val SMS_LOGIN_UA = "Android16-1070-11440-130-0-LOGIN-wifi"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val TEXT_MEDIA_TYPE = "text/plain; charset=utf-8".toMediaType()
        private val SECURE_RANDOM = SecureRandom()

        private val RSA_MODULUS = BigInteger(
            "c8006ed03842d2628209bd314984ca5ed6cfe06e30c95f9d4704d9c49791d7a9" +
                "35ba950ecb0bc8ebf5f5994f0bac927a7eb151b3c1de343303fa539c83136ecc" +
                "fd7d7e511e2dbce18eaa9f784c9b50d443e75865979e0a5e216e46c684066a8d" +
                "6b998580bbaa22d73f5790286bb14742e83244e44db6d707ffe162c5c7002d45",
            16
        )
        private val RSA_EXPONENT = BigInteger.valueOf(65537L)

        fun md5LowerHex(input: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format("%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }

        /**
         * 将 128-bit MD5(deviceGuid) 转为十进制无符号大整数字符串。
         * 校验用例：calculateMid("550e8400-e29b-41d4-a716-446655440000") == "308741372901437977228425563242293240765"
         */
        fun calculateMid(deviceGuid: String): String {
            val md5Hex = md5LowerHex(deviceGuid)
            return BigInteger(md5Hex, 16).toString(10)
        }

        fun generateDeviceDev(): String {
            val chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
            return buildString(10) {
                repeat(10) { append(chars[SECURE_RANDOM.nextInt(chars.length)]) }
            }
        }

        fun generateAesKeySeed(): String {
            val chars = "0123456789abcdefghijklmnopqrstuvwxyz"
            return buildString(16) {
                repeat(16) { append(chars[SECURE_RANDOM.nextInt(chars.length)]) }
            }
        }

        fun signatureWebParams(params: Map<String, String>, body: String = ""): String {
            val sortedPairs = params.entries
                .map { "${it.key}=${it.value}" }
                .sorted()
                .joinToString("")
            return md5LowerHex(WEB_SIGNATURE_SALT + sortedPairs + body + WEB_SIGNATURE_SALT)
        }

        fun signatureAndroidParams(params: Map<String, String>, body: String = ""): String {
            val sortedPairs = params.keys
                .sorted()
                .joinToString("") { k -> "$k=${params[k].orEmpty()}" }
            return md5LowerHex(ANDROID_SIGNATURE_SALT + sortedPairs + body + ANDROID_SIGNATURE_SALT)
        }

        fun signatureRegisterParams(params: Map<String, String>): String {
            val sortedValues = params.values.sorted().joinToString("")
            return md5LowerHex("1014" + sortedValues + "1014")
        }

        fun signParamsKey(clientTimeMs: Long): String {
            return md5LowerHex(APP_ID + ANDROID_SIGNATURE_SALT + CLIENT_VER + clientTimeMs.toString())
        }

        /**
         * 酷狗 1024-bit Raw RSA（无填充右侧补 0x00 至 128 字节），返回 256 位大写十六进制串。
         */
        fun rsaEncryptUppercaseHex(plainText: String): String {
            val plainBytes = plainText.toByteArray(StandardCharsets.UTF_8)
            val block = ByteArray(128)
            val copyLen = minOf(plainBytes.size, 128)
            System.arraycopy(plainBytes, 0, block, 0, copyLen)
            val m = BigInteger(1, block)
            val c = m.modPow(RSA_EXPONENT, RSA_MODULUS)
            return c.toString(16).uppercase().padStart(256, '0')
        }

        /**
         * AES-256-CBC 加密（key = MD5_LOWER(keySeed) 的 32 字节 UTF-8 ASCII，iv = key 后 16 字节），输出小写 Hex。
         */
        fun aes256CbcEncryptHex(plainText: String, keySeed: String): String {
            val keyHex = md5LowerHex(keySeed)
            val keyBytes = keyHex.toByteArray(StandardCharsets.UTF_8)
            val ivBytes = keyHex.substring(16, 32).toByteArray(StandardCharsets.UTF_8)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
            val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
            return bytesToLowerHex(encrypted)
        }

        fun aes256CbcDecryptHex(cipherHex: String, keySeed: String): String {
            val clean = cipherHex.trim()
            if (clean.isEmpty()) return ""
            val keyHex = md5LowerHex(keySeed)
            val keyBytes = keyHex.toByteArray(StandardCharsets.UTF_8)
            val ivBytes = keyHex.substring(16, 32).toByteArray(StandardCharsets.UTF_8)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
            val decrypted = cipher.doFinal(hexToBytes(clean))
            return String(decrypted, StandardCharsets.UTF_8)
        }

        private fun bytesToLowerHex(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                sb.append(String.format("%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }

        private fun hexToBytes(hex: String): ByteArray {
            val len = hex.length / 2
            val out = ByteArray(len)
            for (i in 0 until len) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }

        fun maskMobileForLogin(digits: String): String {
            if (digits.length < 4) return digits
            val prefix = digits.take(2)
            val suffix = digits.takeLast(1)
            return "$prefix*****$suffix"
        }

        fun normalizeKugouCover(raw: String?, size: Int = 240): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isBlank()) return ""
            val replaced = trimmed.replace("{size}", size.toString(), ignoreCase = true)
            return ImageUriHelper.normalize(replaced)
        }

        /**
         * 统一兼容 4 种手动粘贴格式：
         * 1. 标准键值：token=xxx; userid=123456; dfid=yyy
         * 2. 酷狗网页嵌套 Cookie：Kugoo=KugooID=123456&t=xxx&NickName=...&Pic=...
         * 3. JSON 字符串：{"data":{"token":"xxx","userid":123456}} 或 {"token":"xxx","userid":123456}
         * 4. 快捷格式：userid:token 或 userid|token
         */
        fun parseManualTokenOrCookie(rawInput: String): KugouParsedManualCredential? {
            val input = rawInput.trim()
            if (input.isBlank()) return null

            var token = ""
            var userId = ""
            var dfid = ""
            var nickname = ""
            var avatarUrl = ""

            // 格式 3：JSON
            if (input.startsWith("{") && input.endsWith("}")) {
                runCatching {
                    val root = JsonHelper.parseObjectOrNull(input)
                    val target = root?.obj("data") ?: root
                    if (target != null) {
                        token = target.str("token").ifBlank { target.str("t") }
                        userId = target.str("userid").ifBlank { target.str("userId") }.ifBlank { target.str("KugooID") }
                        dfid = target.str("dfid")
                        nickname = target.str("nickname").ifBlank { target.str("NickName") }
                        avatarUrl = target.str("pic").ifBlank { target.str("avatarUrl") }
                    }
                }
                if (token.isNotBlank() && userId.isNotBlank()) {
                    return KugouParsedManualCredential(token, userId, dfid, nickname, normalizeKugouCover(avatarUrl, 240))
                }
            }

            // 格式 4：userid:token 或 userid|token（不包含 '=' 且只有两段）
            if (!input.contains("=") && (input.contains(":") || input.contains("|"))) {
                val sep = if (input.contains("|")) "|" else ":"
                val parts = input.split(sep, limit = 2).map { it.trim() }
                if (parts.size == 2 && parts[0].all { it.isDigit() } && parts[1].length >= 8) {
                    return KugouParsedManualCredential(token = parts[1], userId = parts[0])
                }
            }

            // 格式 2：嵌套 Kugoo=... Cookie 段
            val kugooMatch = Regex("""(?:^|[;\s])Kugoo=([^;]+)""", RegexOption.IGNORE_CASE).find(input)
            if (kugooMatch != null) {
                val rawNested = kugooMatch.groupValues[1]
                val decoded = runCatching { URLDecoder.decode(rawNested, "UTF-8") }.getOrDefault(rawNested)
                decoded.split("&").forEach { pair ->
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val k = pair.substring(0, idx).trim().lowercase()
                        val v = runCatching { URLDecoder.decode(pair.substring(idx + 1).trim(), "UTF-8") }
                            .getOrDefault(pair.substring(idx + 1).trim())
                        when (k) {
                            "kugooid", "userid" -> if (v.isNotBlank()) userId = v
                            "t", "token" -> if (v.isNotBlank()) token = v
                            "nickname" -> if (v.isNotBlank()) nickname = v
                            "pic" -> if (v.isNotBlank()) avatarUrl = v
                        }
                    }
                }
            }

            // 格式 1：标准键值（分号、换行或 & 分隔）
            input.split(';', '\n', '\r', '&').forEach { segment ->
                val idx = segment.indexOf('=')
                if (idx > 0) {
                    val k = segment.substring(0, idx).trim().lowercase()
                    val v = segment.substring(idx + 1).trim()
                    if (k == "kugoo") return@forEach
                    when (k) {
                        "token", "t" -> if (token.isBlank() && v.isNotBlank()) token = v
                        "userid", "kugooid", "uid" -> if (userId.isBlank() && v.isNotBlank()) userId = v
                        "dfid", "kg_dfid" -> if (dfid.isBlank() && v.isNotBlank()) dfid = v
                        "nickname" -> if (nickname.isBlank() && v.isNotBlank()) nickname = v
                        "pic", "avatar" -> if (avatarUrl.isBlank() && v.isNotBlank()) avatarUrl = v
                    }
                }
            }

            if (token.isBlank() || userId.isBlank()) return null
            return KugouParsedManualCredential(
                token = token,
                userId = userId,
                dfid = dfid,
                nickname = nickname,
                avatarUrl = normalizeKugouCover(avatarUrl, 240)
            )
        }
    }

    private data class DeviceIdentity(
        val guid: String,
        val mid: String,
        val dev: String,
        val dfid: String
    )

    private fun ensureLocalDeviceIdentity(): DeviceIdentity {
        val s = settingsRepo.currentSettings
        val guid = s.kugouDeviceGuid.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().lowercase()
        val mid = s.kugouDeviceMid.takeIf { it.isNotBlank() } ?: calculateMid(guid)
        val dev = s.kugouDeviceDev.takeIf { it.isNotBlank() } ?: generateDeviceDev()
        if (guid != s.kugouDeviceGuid || mid != s.kugouDeviceMid || dev != s.kugouDeviceDev) {
            settingsRepo.updateSettings {
                it.copy(
                    kugouDeviceGuid = guid,
                    kugouDeviceMid = mid,
                    kugouDeviceDev = dev
                )
            }
        }
        return DeviceIdentity(guid = guid, mid = mid, dev = dev, dfid = s.kugouDfid)
    }

    /**
     * #1 注册设备真实 dfid（必须优先于 get_my_info / get_all_list 执行，否则云歌单会返回 0 个）。
     */
    suspend fun ensureRegisteredDfid(forceRefresh: Boolean = false): String = withContext(Dispatchers.IO) {
        val current = ensureLocalDeviceIdentity()
        if (!forceRefresh && current.dfid.isNotBlank() && current.dfid != "-") {
            return@withContext current.dfid
        }
        dfidMutex.withLock {
            val latest = ensureLocalDeviceIdentity()
            if (!forceRefresh && latest.dfid.isNotBlank() && latest.dfid != "-") {
                return@withLock latest.dfid
            }
            val queryParams = linkedMapOf(
                "mid" to latest.mid,
                "uuid" to latest.guid,
                "appid" to "1014",
                "userid" to "0",
                "platid" to "4"
            )
            val sig = signatureRegisterParams(queryParams)
            val urlBuilder = "https://userservice.kugou.com/risk/v1/r_register_dev".toHttpUrl().newBuilder()
            queryParams.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
            urlBuilder.addQueryParameter("signature", sig)

            val payloadJson = "{\"uuid\":\"${latest.guid}\"}"
            val encodedBody = Base64.getEncoder().encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))

            val req = Request.Builder()
                .url(urlBuilder.build())
                .post(encodedBody.toRequestBody(TEXT_MEDIA_TYPE))
                .header("User-Agent", DEFAULT_UA)
                .build()

            val registered = runCatching {
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val obj = JsonHelper.parseObjectOrNull(text)
                    obj?.obj("data")?.str("dfid")?.takeIf { it.isNotBlank() && it != "-" }
                }
            }.getOrNull()

            if (!registered.isNullOrBlank()) {
                settingsRepo.updateSettings { it.copy(kugouDfid = registered) }
                registered
            } else {
                latest.dfid.ifBlank { "-" }
            }
        }
    }

    private fun buildCommonHeaders(
        reqBuilder: Request.Builder,
        identity: DeviceIdentity,
        dfid: String,
        clientTimeSec: Long,
        router: String? = null,
        userAgent: String = DEFAULT_UA
    ): Request.Builder {
        reqBuilder
            .header("User-Agent", userAgent)
            .header("dfid", dfid)
            .header("mid", identity.mid)
            .header("clienttime", clientTimeSec.toString())
            .header("kg-rc", "1")
            .header("kg-thash", "5d816a0")
            .header("kg-rec", "1")
            .header("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F")
        if (!router.isNullOrBlank()) {
            reqBuilder.header("x-router", router)
        }
        return reqBuilder
    }

    /**
     * #2 创建酷狗 App 扫码登录二维码。
     */
    suspend fun createQrCode(): Result<KugouQrCreateResult> = withContext(Dispatchers.IO) {
        runCatching {
            val identity = ensureLocalDeviceIdentity()
            val dfid = ensureRegisteredDfid()
            val sec = System.currentTimeMillis() / 1000L
            cachedPendingQrNickname = ""
            cachedPendingQrAvatar = ""

            val params = linkedMapOf(
                "appid" to QR_CREATE_APP_ID,
                "type" to "1",
                "plat" to "4",
                "srcappid" to SRC_APP_ID,
                "qrcode_txt" to "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=$APP_ID&",
                "clientver" to CLIENT_VER,
                "clienttime" to sec.toString(),
                "mid" to identity.mid,
                "uuid" to identity.guid,
                "dfid" to dfid
            )
            val sig = signatureWebParams(params)
            val urlBuilder = "https://login-user.kugou.com/v2/qrcode".toHttpUrl().newBuilder()
            params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
            urlBuilder.addQueryParameter("signature", sig)

            val req = buildCommonHeaders(
                Request.Builder().url(urlBuilder.build()).get(),
                identity,
                dfid,
                sec
            ).build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val root = JsonHelper.parseObjectOrNull(text) ?: error("酷狗二维码响应为空")
                val data = root.obj("data") ?: error(root.str("error_msg").ifBlank { "创建酷狗二维码失败" })
                val key = data.str("qrcode")
                val img = data.str("qrcode_img")
                if (key.isBlank()) error("未获取到酷狗二维码标识")
                KugouQrCreateResult(
                    qrKey = key,
                    qrImageBase64 = img,
                    qrUrl = "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=$APP_ID&qrcode=$key"
                )
            }
        }
    }

    /**
     * #3 轮询酷狗扫码状态（status=2 时缓存 nickname & pic，防止 status=4 丢失）。
     */
    suspend fun pollQrCodeStatus(qrKey: String): KugouQrPollResult = withContext(Dispatchers.IO) {
        val identity = ensureLocalDeviceIdentity()
        val dfid = ensureRegisteredDfid()
        val sec = System.currentTimeMillis() / 1000L

        val params = linkedMapOf(
            "appid" to APP_ID,
            "plat" to "4",
            "srcappid" to SRC_APP_ID,
            "qrcode" to qrKey,
            "dev" to identity.dev,
            "clientver" to CLIENT_VER,
            "clienttime" to sec.toString(),
            "mid" to identity.mid,
            "uuid" to identity.guid,
            "dfid" to dfid
        )
        val sig = signatureWebParams(params)
        val urlBuilder = "https://login-user.kugou.com/v2/get_userinfo_qrcode".toHttpUrl().newBuilder()
        params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        urlBuilder.addQueryParameter("signature", sig)

        val req = buildCommonHeaders(
            Request.Builder().url(urlBuilder.build()).get(),
            identity,
            dfid,
            sec
        ).build()

        runCatching {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val root = JsonHelper.parseObjectOrNull(text)
                val data = root?.obj("data") ?: return@use KugouQrPollResult(1, "等待酷狗 App 扫码...")
                val status = data.int("status", 1)
                val nick = data.str("nickname")
                val pic = normalizeKugouCover(data.str("pic"), 240)
                if (nick.isNotBlank()) cachedPendingQrNickname = nick
                if (pic.isNotBlank()) cachedPendingQrAvatar = pic

                when (status) {
                    0 -> KugouQrPollResult(0, "二维码已过期，请刷新重试")
                    1 -> KugouQrPollResult(1, "请使用酷狗音乐 App 扫码登录")
                    2 -> KugouQrPollResult(
                        status = 2,
                        message = "已扫码，请在酷狗 App 中确认登录",
                        pendingNickname = cachedPendingQrNickname,
                        pendingAvatarUrl = cachedPendingQrAvatar
                    )
                    4 -> {
                        val token = data.str("token")
                        val uid = data.str("userid")
                        if (token.isBlank() || uid.isBlank()) {
                            KugouQrPollResult(0, "酷狗未返回有效登录凭证")
                        } else {
                            val fetched = fetchMyProfile(token, uid).getOrNull()
                            val finalProfile = KugouUserProfile(
                                userId = uid,
                                token = token,
                                nickname = fetched?.nickname?.takeIf { it.isNotBlank() }
                                    ?: nick.ifBlank { cachedPendingQrNickname }.ifBlank { "酷狗用户 $uid" },
                                avatarUrl = fetched?.avatarUrl?.takeIf { it.isNotBlank() }
                                    ?: pic.ifBlank { cachedPendingQrAvatar },
                                vipType = fetched?.vipType ?: 0,
                                isVip = fetched?.isVip ?: false,
                                dfid = dfid
                            )
                            persistProfile(finalProfile)
                            KugouQrPollResult(4, "酷狗登录成功", profile = finalProfile)
                        }
                    }
                    else -> KugouQrPollResult(1, "等待扫码确认...")
                }
            }
        }.getOrElse {
            KugouQrPollResult(1, "轮询中...")
        }
    }

    /**
     * #4 发送酷狗原生短信验证码（走 HTTPS 网关 + x-router: login.user.kugou.com）。
     */
    suspend fun sendMobileCode(mobile: String): Result<String> = withContext(Dispatchers.IO) {
        val digits = mobile.filter { it.isDigit() }
        if (digits.length != 11) {
            return@withContext Result.failure(IllegalArgumentException("请输入 11 位中国大陆手机号"))
        }
        runCatching {
            val identity = ensureLocalDeviceIdentity()
            val dfid = ensureRegisteredDfid()
            val sec = System.currentTimeMillis() / 1000L

            val bodyJson = buildJsonObject {
                put("businessid", 5)
                put("mobile", digits)
                put("plat", 3)
            }.toString()

            val params = linkedMapOf(
                "appid" to APP_ID,
                "clientver" to CLIENT_VER,
                "clienttime" to sec.toString(),
                "mid" to identity.mid,
                "uuid" to identity.guid,
                "dfid" to dfid
            )
            val sig = signatureAndroidParams(params, bodyJson)
            val urlBuilder = "https://gateway.kugou.com/v7/send_mobile_code".toHttpUrl().newBuilder()
            params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
            urlBuilder.addQueryParameter("signature", sig)

            val req = buildCommonHeaders(
                Request.Builder()
                    .url(urlBuilder.build())
                    .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE)),
                identity,
                dfid,
                sec,
                router = "login.user.kugou.com"
            ).build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val root = JsonHelper.parseObjectOrNull(text) ?: error("发送验证码无响应")
                val status = root.int("status", 0)
                val errCode = root.int("error_code", -1)
                if (status == 1 && errCode == 0) {
                    "验证码已发送，请注意查收短信"
                } else {
                    val reason = root.str("data").ifBlank { root.str("error_msg") }.ifBlank { "发送失败 (code=$errCode)" }
                    error(reason)
                }
            }
        }
    }

    /**
     * #5 酷狗原生短信验证码登录（含 Raw RSA + AES-256-CBC + 多账号 info_list 处理）。
     */
    suspend fun loginByVerifyCode(
        mobile: String,
        code: String,
        selectedUserId: String? = null
    ): KugouSmsLoginResult = withContext(Dispatchers.IO) {
        val digits = mobile.filter { it.isDigit() }
        val cleanCode = code.trim()
        if (digits.length != 11 || cleanCode.isBlank()) {
            return@withContext KugouSmsLoginResult.Failure("请输入完整的手机号与短信验证码")
        }

        val identity = ensureLocalDeviceIdentity()
        val dfid = ensureRegisteredDfid()
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val keySeed = generateAesKeySeed()

        val pkPlain = buildJsonObject {
            put("clienttime_ms", nowMs)
            put("key", keySeed)
        }.toString()
        val paramsPlain = buildJsonObject {
            put("mobile", digits)
            put("code", cleanCode)
        }.toString()

        val bodyJson = buildJsonObject {
            put("plat", 1)
            put("support_multi", 1)
            put("t1", 0)
            put("t2", 0)
            put("t3", "MCwwLDAsMCwwLDAsMCwwLDA=")
            put("clienttime_ms", nowMs)
            put("mobile", maskMobileForLogin(digits))
            put("key", signParamsKey(nowMs))
            put("pk", rsaEncryptUppercaseHex(pkPlain))
            put("params", aes256CbcEncryptHex(paramsPlain, keySeed))
            if (!selectedUserId.isNullOrBlank()) {
                selectedUserId.toLongOrNull()?.let { put("userid", it) } ?: put("userid", selectedUserId)
            }
        }.toString()

        val queryParams = linkedMapOf(
            "appid" to APP_ID,
            "clientver" to CLIENT_VER,
            "clienttime" to nowSec.toString(),
            "mid" to identity.mid,
            "uuid" to identity.guid,
            "dfid" to dfid
        )
        val sig = signatureAndroidParams(queryParams, bodyJson)
        val urlBuilder = "https://loginserviceretry.kugou.com/v7/login_by_verifycode".toHttpUrl().newBuilder()
        queryParams.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        urlBuilder.addQueryParameter("signature", sig)

        val req = buildCommonHeaders(
            Request.Builder()
                .url(urlBuilder.build())
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .header("support-calm", "1"),
            identity,
            dfid,
            nowSec,
            userAgent = SMS_LOGIN_UA
        ).build()

        runCatching {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val root = JsonHelper.parseObjectOrNull(text)
                    ?: return@use KugouSmsLoginResult.Failure("酷狗登录服务器无响应")
                val data = root.obj("data")

                // 检查多账号列表（未指定 userid 时提示用户选择）
                val infoList = data?.arr("info_list")
                if (selectedUserId.isNullOrBlank() && infoList != null && infoList.size > 1) {
                    val candidates = infoList.mapNotNull { el ->
                        val item = el.asObjOrNull() ?: return@mapNotNull null
                        val uid = item.str("userid")
                        if (uid.isBlank()) return@mapNotNull null
                        KugouMultiAccountCandidate(
                            userId = uid,
                            nickname = item.str("nickname").ifBlank { "酷狗账号 $uid" },
                            avatarUrl = normalizeKugouCover(item.str("pic"), 240)
                        )
                    }
                    if (candidates.size > 1) {
                        return@use KugouSmsLoginResult.NeedsAccountSelection(candidates)
                    }
                }

                if (root.int("status", 0) != 1 || data == null) {
                    val msg = root.str("data").ifBlank { root.str("error_msg") }
                        .ifBlank { "验证码登录失败 (code=${root.int("error_code", -1)})" }
                    return@use KugouSmsLoginResult.Failure(msg)
                }

                var token = data.str("token")
                var uid = data.str("userid")
                var nickname = data.str("nickname")
                var avatar = normalizeKugouCover(data.str("pic"), 240)

                val secuParams = data.str("secu_params")
                if (secuParams.isNotBlank()) {
                    runCatching {
                        val decrypted = aes256CbcDecryptHex(secuParams, keySeed)
                        val secObj = JsonHelper.parseObjectOrNull(decrypted)
                        if (secObj != null) {
                            if (token.isBlank()) token = secObj.str("token")
                            if (uid.isBlank()) uid = secObj.str("userid")
                            if (nickname.isBlank()) nickname = secObj.str("nickname")
                            if (avatar.isBlank()) avatar = normalizeKugouCover(secObj.str("pic"), 240)
                        }
                    }
                }

                if (token.isBlank() || uid.isBlank()) {
                    return@use KugouSmsLoginResult.Failure("登录成功但未解析到有效凭证，请重试")
                }

                val fetched = fetchMyProfile(token, uid).getOrNull()
                val profile = KugouUserProfile(
                    userId = uid,
                    token = token,
                    nickname = fetched?.nickname?.takeIf { it.isNotBlank() } ?: nickname.ifBlank { "酷狗用户 $uid" },
                    avatarUrl = fetched?.avatarUrl?.takeIf { it.isNotBlank() } ?: avatar,
                    vipType = fetched?.vipType ?: 0,
                    isVip = fetched?.isVip ?: false,
                    dfid = dfid
                )
                persistProfile(profile)
                KugouSmsLoginResult.Success(profile)
            }
        }.getOrElse { ex ->
            KugouSmsLoginResult.Failure("酷狗验证码登录异常：${ex.message}")
        }
    }

    /**
     * 手动 Token / Cookie 登录入口。
     */
    suspend fun loginWithManualTokenOrCookie(rawInput: String): Result<KugouUserProfile> = withContext(Dispatchers.IO) {
        val parsed = parseManualTokenOrCookie(rawInput)
            ?: return@withContext Result.failure(
                IllegalArgumentException("未能识别酷狗 Token/UserID，请粘贴 token=...; userid=...、Kugoo Cookie、JSON 或 userid:token")
            )
        if (parsed.dfid.isNotBlank() && parsed.dfid != "-") {
            settingsRepo.updateSettings { it.copy(kugouDfid = parsed.dfid) }
        }
        val dfid = ensureRegisteredDfid()
        val fetched = fetchMyProfile(parsed.token, parsed.userId).getOrNull()
        val profile = KugouUserProfile(
            userId = parsed.userId,
            token = parsed.token,
            nickname = fetched?.nickname?.takeIf { it.isNotBlank() }
                ?: parsed.nickname.ifBlank { "酷狗用户 ${parsed.userId}" },
            avatarUrl = fetched?.avatarUrl?.takeIf { it.isNotBlank() } ?: parsed.avatarUrl,
            vipType = fetched?.vipType ?: 0,
            isVip = fetched?.isVip ?: false,
            dfid = dfid
        )
        persistProfile(profile, rawCookie = rawInput.trim())
        Result.success(profile)
    }

    /**
     * #6 获取酷狗个人资料（/v3/get_my_info）。
     */
    suspend fun fetchMyProfile(
        tokenOverride: String? = null,
        userIdOverride: String? = null
    ): Result<KugouUserProfile> = withContext(Dispatchers.IO) {
        val s = settingsRepo.currentSettings
        val token = tokenOverride ?: s.kugouToken
        val uid = userIdOverride ?: s.kugouUserId
        if (token.isBlank() || uid.isBlank()) {
            return@withContext Result.failure(IllegalStateException("未登录酷狗账号"))
        }
        runCatching {
            val identity = ensureLocalDeviceIdentity()
            val dfid = ensureRegisteredDfid()
            val sec = System.currentTimeMillis() / 1000L
            val uidLong = uid.toLongOrNull() ?: 0L

            val pPlain = buildJsonObject {
                put("token", token)
                put("clienttime", sec)
            }.toString()

            val bodyJson = buildJsonObject {
                put("visit_time", sec)
                put("usertype", 1)
                put("p", rsaEncryptUppercaseHex(pPlain))
                put("userid", uidLong)
            }.toString()

            val params = linkedMapOf(
                "appid" to APP_ID,
                "clientver" to CLIENT_VER,
                "clienttime" to sec.toString(),
                "mid" to identity.mid,
                "uuid" to identity.guid,
                "dfid" to dfid,
                "userid" to uid,
                "token" to token,
                "plat" to "1"
            )
            val sig = signatureAndroidParams(params, bodyJson)
            val urlBuilder = "https://gateway.kugou.com/v3/get_my_info".toHttpUrl().newBuilder()
            params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
            urlBuilder.addQueryParameter("signature", sig)

            val req = buildCommonHeaders(
                Request.Builder()
                    .url(urlBuilder.build())
                    .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE)),
                identity,
                dfid,
                sec,
                router = "usercenter.kugou.com"
            ).build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val root = JsonHelper.parseObjectOrNull(text) ?: error("个人资料响应为空")
                val data = root.obj("data") ?: error(root.str("error_msg").ifBlank { "获取酷狗个人资料失败" })
                val vipType = data.int("vip_type", 0)
                val isVip = data.int("is_vip", 0) > 0 || vipType > 0 || data.int("m_type", 0) > 0
                val profile = KugouUserProfile(
                    userId = uid,
                    token = token,
                    nickname = data.str("nickname").ifBlank { s.kugouNickname.ifBlank { "酷狗用户 $uid" } },
                    avatarUrl = normalizeKugouCover(data.str("pic"), 240).ifBlank { s.kugouAvatarUrl },
                    vipType = vipType,
                    isVip = isVip,
                    dfid = dfid
                )
                persistProfile(profile)
                profile
            }
        }
    }

    /**
     * #7 获取用户全部酷狗云歌单（区分自建歌单置顶「我喜欢」与收藏歌单）。
     */
    suspend fun fetchUserPlaylists(
        tokenOverride: String? = null,
        userIdOverride: String? = null
    ): Result<KugouUserPlaylistsResult> = withContext(Dispatchers.IO) {
        val s = settingsRepo.currentSettings
        val token = tokenOverride ?: s.kugouToken
        val uid = userIdOverride ?: s.kugouUserId
        if (token.isBlank() || uid.isBlank()) {
            return@withContext Result.failure(IllegalStateException("未登录酷狗账号"))
        }
        runCatching {
            val identity = ensureLocalDeviceIdentity()
            val dfid = ensureRegisteredDfid()
            val sec = System.currentTimeMillis() / 1000L
            val uidLong = uid.toLongOrNull() ?: 0L

            val bodyJson = buildJsonObject {
                put("userid", uidLong)
                put("token", token)
                put("total_ver", 979)
                put("type", 2)
                put("page", 1)
                put("pagesize", 100)
            }.toString()

            val params = linkedMapOf(
                "appid" to APP_ID,
                "clientver" to CLIENT_VER,
                "clienttime" to sec.toString(),
                "mid" to identity.mid,
                "uuid" to identity.guid,
                "dfid" to dfid,
                "userid" to uid,
                "token" to token,
                "plat" to "1"
            )
            val sig = signatureAndroidParams(params, bodyJson)
            val urlBuilder = "https://gateway.kugou.com/v7/get_all_list".toHttpUrl().newBuilder()
            params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
            urlBuilder.addQueryParameter("signature", sig)

            val req = buildCommonHeaders(
                Request.Builder()
                    .url(urlBuilder.build())
                    .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE)),
                identity,
                dfid,
                sec,
                router = "cloudlist.service.kugou.com"
            ).build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val root = JsonHelper.parseObjectOrNull(text) ?: error("云歌单响应为空")
                val data = root.obj("data") ?: error(root.str("error_msg").ifBlank { "拉取酷狗云歌单失败" })
                val infoArr = data.arr("info") ?: JsonArray(emptyList())

                val created = mutableListOf<PlaylistItem>()
                val collected = mutableListOf<PlaylistItem>()

                for (el in infoArr) {
                    val item = el.asObjOrNull() ?: continue
                    if (item.int("is_del", 0) == 1) continue
                    if (item.int("source", 0) == 3) continue // 跳过专辑
                    val authors = item.arr("authors")
                    if (authors != null && authors.isNotEmpty()) continue

                    val listId = item.long("listid", 0L)
                    val name = item.str("name").trim()
                    val count = item.int("count", 0)
                    if (name.isBlank()) continue
                    if (listId == 1L && count <= 0) continue // 跳过空默认文件夹

                    val gcid = item.str("list_create_gid").ifBlank { item.str("global_collection_id") }
                    val createUid = item.str("list_create_userid")
                    val cover = normalizeKugouCover(item.str("pic"), 400)
                    val creatorName = item.str("list_create_username").ifBlank {
                        if (listId == 2L || createUid == uid) s.kugouNickname.ifBlank { "我" } else "酷狗用户"
                    }

                    // 将 listId 与 gcid 编码进 thirdPartyId 供详情页优先走 v4 私有接口、失败走 pubsongs 兜底
                    val encodedId = "kgcloud:${listId}|${gcid}"
                    val playlist = PlaylistItem(
                        id = listId.takeIf { it > 0L } ?: gcid.hashCode().toLong(),
                        source = "kugou",
                        name = if (listId == 2L && name.isBlank()) "我喜欢" else name,
                        coverImgUrl = cover,
                        description = item.str("intro"),
                        trackCount = count,
                        creatorName = creatorName,
                        thirdPartyId = encodedId
                    )

                    if (listId == 2L || createUid == uid || createUid.isBlank()) {
                        created.add(playlist)
                    } else {
                        collected.add(playlist)
                    }
                }

                // 置顶「我喜欢」(listid == 2)
                val sortedCreated = created.sortedWith(
                    compareByDescending<PlaylistItem> { it.id == 2L || it.name == "我喜欢" }
                )
                KugouUserPlaylistsResult(
                    createdPlaylists = sortedCreated,
                    collectedPlaylists = collected
                )
            }
        }
    }

    /**
     * #8 + #9 拉取酷狗歌单曲目：
     * - 优先走 POST /v4/get_list_all_file_v3（支持私有歌单与「我喜欢」）
     * - 失败或公开收藏歌单走 GET /pubsongs/v2/get_other_list_file_nofilt（提取 relate_goods 多档 Hash 与 union_cover）
     */
    suspend fun fetchPlaylistTracks(encodedPlaylistId: String): Result<List<SongItem>> = withContext(Dispatchers.IO) {
        val clean = encodedPlaylistId.removePrefix("kgcloud:")
        val parts = clean.split("|", limit = 2)
        val listId = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val gcid = parts.getOrNull(1).orEmpty().ifBlank {
            if (listId == 0L) clean else ""
        }

        val s = settingsRepo.currentSettings
        val token = s.kugouToken
        val uid = s.kugouUserId
        val identity = ensureLocalDeviceIdentity()
        val dfid = ensureRegisteredDfid()

        // 1. 优先尝试私有/登录态云歌单接口 v4/get_list_all_file_v3
        if (listId > 0L && token.isNotBlank() && uid.isNotBlank()) {
            val v4Result = runCatching {
                val sec = System.currentTimeMillis() / 1000L
                val uidLong = uid.toLongOrNull() ?: 0L
                val bodyJson = buildJsonObject {
                    put("listid", listId)
                    put("userid", uidLong)
                    put("type", 0)
                    put("page", 1)
                    put("pagesize", 300)
                    put("area_code", 1)
                    put("allplatform", 1)
                    put("show_cover", 1)
                    put("token", token)
                }.toString()

                val params = linkedMapOf(
                    "appid" to APP_ID,
                    "clientver" to CLIENT_VER,
                    "clienttime" to sec.toString(),
                    "mid" to identity.mid,
                    "uuid" to identity.guid,
                    "dfid" to dfid,
                    "userid" to uid,
                    "token" to token,
                    "plat" to "1"
                )
                val sig = signatureAndroidParams(params, bodyJson)
                val urlBuilder = "https://gateway.kugou.com/v4/get_list_all_file_v3".toHttpUrl().newBuilder()
                params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
                urlBuilder.addQueryParameter("signature", sig)

                val req = buildCommonHeaders(
                    Request.Builder()
                        .url(urlBuilder.build())
                        .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE)),
                    identity,
                    dfid,
                    sec,
                    router = "cloudlist.service.kugou.com"
                ).build()

                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val root = JsonHelper.parseObjectOrNull(text)
                    val data = root?.obj("data")
                    val arr = data?.arr("songs") ?: data?.arr("info")
                    parseKugouTrackArray(arr)
                }
            }.getOrNull()

            if (!v4Result.isNullOrEmpty()) {
                return@withContext Result.success(v4Result)
            }
        }

        // 2. 兜底/公开收藏歌单接口 pubsongs/v2/get_other_list_file_nofilt
        if (gcid.isBlank()) {
            return@withContext Result.success(emptyList())
        }
        runCatching {
            val allTracks = mutableListOf<SongItem>()
            for (page in 1..3) {
                val sec = System.currentTimeMillis() / 1000L
                val params = linkedMapOf(
                    "appid" to APP_ID,
                    "clientver" to CLIENT_VER,
                    "clienttime" to sec.toString(),
                    "mid" to identity.mid,
                    "uuid" to identity.guid,
                    "dfid" to dfid,
                    "area_code" to "1",
                    "begin_idx" to ((page - 1) * 100).toString(),
                    "plat" to "1",
                    "type" to "1",
                    "mode" to "1",
                    "personal_switch" to "1",
                    "extend_fields" to "abtags,hot_cmt,popularization",
                    "pagesize" to "100",
                    "global_collection_id" to gcid
                )
                if (uid.isNotBlank()) params["userid"] = uid
                if (token.isNotBlank()) params["token"] = token
                val sig = signatureAndroidParams(params)
                val urlBuilder = "https://gateway.kugou.com/pubsongs/v2/get_other_list_file_nofilt".toHttpUrl().newBuilder()
                params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
                urlBuilder.addQueryParameter("signature", sig)

                val req = buildCommonHeaders(
                    Request.Builder().url(urlBuilder.build()).get(),
                    identity,
                    dfid,
                    sec
                ).build()

                val pageSongs = http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val root = JsonHelper.parseObjectOrNull(text)
                    val data = root?.obj("data")
                    val arr = data?.arr("songs") ?: data?.arr("info")
                    parseKugouTrackArray(arr)
                }
                allTracks.addAll(pageSongs)
                if (pageSongs.size < 100) break
            }
            allTracks
        }
    }

    private fun parseKugouTrackArray(arr: JsonArray?): List<SongItem> {
        if (arr == null || arr.isEmpty()) return emptyList()
        val out = mutableListOf<SongItem>()
        for (el in arr) {
            val obj = el.asObjOrNull() ?: continue
            val rawName = obj.str("name").ifBlank { obj.str("filename") }
            if (rawName.isBlank()) continue

            var title = rawName
            var artistStr = obj.str("singername")
            if (artistStr.isBlank()) {
                val singerInfo = obj.arr("singerinfo")
                if (singerInfo != null && singerInfo.isNotEmpty()) {
                    artistStr = singerInfo.mapNotNull { it.asObjOrNull()?.str("name")?.takeIf(String::isNotBlank) }
                        .joinToString(" / ")
                }
            }
            if (rawName.contains(" - ")) {
                val split = rawName.split(" - ", limit = 2)
                if (artistStr.isBlank()) artistStr = split[0].trim()
                title = split[1].trim().ifBlank { rawName }
            }

            var hash128 = obj.str("hash")
            var hash320 = obj.str("hash_320")
            var hashFlac = obj.str("hash_flac").ifBlank { obj.str("sqhash") }
            var hashHires = obj.str("hash_high").ifBlank { obj.str("res_hash") }

            val relateGoods = obj.arr("relate_goods")
            if (relateGoods != null) {
                for (gEl in relateGoods) {
                    val g = gEl.asObjOrNull() ?: continue
                    val gHash = g.str("hash")
                    if (gHash.isBlank()) continue
                    val level = g.int("level", 0)
                    val bitrate = g.obj("info")?.int("bitrate", 0) ?: g.int("bitrate", 0)
                    when {
                        level >= 6 || bitrate >= 1500 -> if (hashHires.isBlank()) hashHires = gHash
                        level == 5 || bitrate >= 500 -> if (hashFlac.isBlank()) hashFlac = gHash
                        level == 4 || bitrate >= 300 -> if (hash320.isBlank()) hash320 = gHash
                        else -> if (hash128.isBlank()) hash128 = gHash
                    }
                }
            }

            val primaryHash = hash128.ifBlank { hash320 }.ifBlank { hashFlac }.ifBlank { hashHires }
            if (primaryHash.isBlank()) continue

            val cover = normalizeKugouCover(
                obj.obj("trans_param")?.str("union_cover")
                    ?.ifBlank { obj.str("cover") }
                    ?.ifBlank { obj.str("album_sizable_cover") },
                400
            )
            val albumName = obj.obj("albuminfo")?.str("name")
                ?.ifBlank { obj.str("album_name") }
                ?.ifBlank { obj.str("remark") }
                .orEmpty()
            val albumId = obj.str("album_id").toLongOrNull() ?: 0L
            val durRaw = obj.long("timelen", 0L).takeIf { it > 0L } ?: (obj.long("duration", 0L) * 1000L)
            val artists = artistStr.split("/", "、", ",").map { it.trim() }.filter { it.isNotBlank() }
                .ifEmpty { listOf("未知歌手") }
                .map { ArtistItem(name = it) }

            val qualityHint = when {
                hashHires.isNotBlank() -> "Hi-Res"
                hashFlac.isNotBlank() -> "FLAC"
                hash320.isNotBlank() -> "320k"
                else -> "128k"
            }

            out.add(
                SongItem(
                    id = "kg_$primaryHash",
                    name = title,
                    artists = artists,
                    album = AlbumItem(id = albumId, name = albumName, picUrl = cover),
                    durationMs = durRaw,
                    picUrl = cover,
                    source = "kugou",
                    kugouHash = primaryHash,
                    kugou320Hash = hash320.ifBlank { null },
                    kugouSqHash = hashFlac.ifBlank { null },
                    kugouResHash = hashHires.ifBlank { null },
                    nativeQualityHint = qualityHint
                )
            )
        }
        return out
    }

    private fun persistProfile(profile: KugouUserProfile, rawCookie: String? = null) {
        settingsRepo.updateSettings { s ->
            s.copy(
                kugouToken = profile.token,
                kugouUserId = profile.userId,
                kugouNickname = profile.nickname,
                kugouAvatarUrl = profile.avatarUrl,
                kugouVipType = profile.vipType,
                kugouIsVip = profile.isVip,
                kugouDfid = profile.dfid.ifBlank { s.kugouDfid },
                kugouCookie = rawCookie ?: s.kugouCookie
            )
        }
    }

    fun getSavedProfile(): KugouUserProfile? {
        val s = settingsRepo.currentSettings
        if (s.kugouToken.isBlank() || s.kugouUserId.isBlank()) return null
        return KugouUserProfile(
            userId = s.kugouUserId,
            token = s.kugouToken,
            nickname = s.kugouNickname.ifBlank { "酷狗用户 ${s.kugouUserId}" },
            avatarUrl = s.kugouAvatarUrl,
            vipType = s.kugouVipType,
            isVip = s.kugouIsVip,
            dfid = s.kugouDfid
        )
    }

    fun logout() {
        cachedPendingQrNickname = ""
        cachedPendingQrAvatar = ""
        settingsRepo.updateSettings {
            it.copy(
                kugouToken = "",
                kugouUserId = "",
                kugouNickname = "",
                kugouAvatarUrl = "",
                kugouVipType = 0,
                kugouIsVip = false,
                kugouCookie = ""
            )
        }
    }
}
