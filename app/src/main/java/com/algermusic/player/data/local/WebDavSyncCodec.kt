package com.algermusic.player.data.local

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater
import java.util.zip.Inflater

sealed interface WebDavDecodeResult {
    data class Parsed(val document: WebDavSyncDocument, val wasCompressed: Boolean) : WebDavDecodeResult
    data object EmptyOrCorruptedSelfHeal : WebDavDecodeResult
    data class HtmlAuthError(val hint: String) : WebDavDecodeResult
}

/**
 * 透明 `AGZ1` raw-DEFLATE 编解码器（对标 iOS NSData.CompressionAlgorithm.zlib）：
 * - 编码：UTF-8 JSON > 64 KB 时使用 RFC 1951 raw DEFLATE (`Deflater(DEFAULT_COMPRESSION, nowrap = true)`)
 *   并前置 4 字节 ASCII 魔数 `AGZ1` (`0x41 0x47 0x5A 0x31`)，规避 Nginx/反代 1 MB 默认上传限制。
 * - 解码：自动识别 `AGZ1` 帧头与明文 JSON；识别登录 HTML 页报错；对断流写残的损坏 JSON 自动返回自愈状态。
 */
object WebDavSyncCodec {
    val AGZ1_MAGIC: ByteArray = byteArrayOf(0x41, 0x47, 0x5A, 0x31) // "AGZ1"
    const val COMPRESSION_THRESHOLD_BYTES = 64 * 1024

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
        isLenient = true
    }

    fun hasAgz1Magic(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == AGZ1_MAGIC[0] &&
            bytes[1] == AGZ1_MAGIC[1] &&
            bytes[2] == AGZ1_MAGIC[2] &&
            bytes[3] == AGZ1_MAGIC[3]
    }

    fun encodeDocument(
        doc: WebDavSyncDocument,
        compressionThresholdBytes: Int = COMPRESSION_THRESHOLD_BYTES
    ): Pair<ByteArray, Boolean> {
        val rawJson = json.encodeToString(doc).toByteArray(StandardCharsets.UTF_8)
        return encodePayload(rawJson, compressionThresholdBytes)
    }

    fun encodePayload(
        utf8JsonBytes: ByteArray,
        compressionThresholdBytes: Int = COMPRESSION_THRESHOLD_BYTES
    ): Pair<ByteArray, Boolean> {
        if (utf8JsonBytes.size <= compressionThresholdBytes) {
            return utf8JsonBytes to false
        }
        val compressed = rawDeflate(utf8JsonBytes)
        if (compressed.size + 4 >= utf8JsonBytes.size) {
            return utf8JsonBytes to false
        }
        val framed = ByteArray(4 + compressed.size)
        System.arraycopy(AGZ1_MAGIC, 0, framed, 0, 4)
        System.arraycopy(compressed, 0, framed, 4, compressed.size)
        return framed to true
    }

    fun decodeDocument(rawBytes: ByteArray): WebDavDecodeResult {
        if (rawBytes.isEmpty()) return WebDavDecodeResult.EmptyOrCorruptedSelfHeal

        val wasCompressed = hasAgz1Magic(rawBytes)
        val jsonBytes = if (wasCompressed) {
            val body = rawBytes.copyOfRange(4, rawBytes.size)
            runCatching { rawInflate(body, nowrap = true) }
                .recoverCatching { rawInflate(body, nowrap = false) }
                .getOrNull()
                ?: return WebDavDecodeResult.EmptyOrCorruptedSelfHeal
        } else {
            rawBytes
        }

        val text = String(jsonBytes, StandardCharsets.UTF_8).trim()
        if (text.isEmpty()) return WebDavDecodeResult.EmptyOrCorruptedSelfHeal

        val headLower = text.take(512).lowercase()
        if (headLower.contains("<!doctype html") || headLower.contains("<html") || headLower.contains("<head")) {
            val looks404 = headLower.contains("404") ||
                headLower.contains("not found") ||
                headLower.contains("cannot get")
            return if (looks404) {
                WebDavDecodeResult.EmptyOrCorruptedSelfHeal
            } else {
                WebDavDecodeResult.HtmlAuthError("WebDAV 返回了网页/登录页而非同步文件，请检查服务器地址是否为正确的 WebDAV 端点")
            }
        }

        val parsed = runCatching {
            json.decodeFromString<WebDavSyncDocument>(text)
        }.getOrNull()
        return if (parsed != null) {
            WebDavDecodeResult.Parsed(parsed, wasCompressed)
        } else {
            // 断流残缺的损坏 JSON 自动按空远端自愈，本次同步将用本地完整数据覆盖写回
            WebDavDecodeResult.EmptyOrCorruptedSelfHeal
        }
    }

    internal fun rawDeflate(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap = */ true)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size / 2)
            val buf = ByteArray(8192)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    internal fun rawInflate(input: ByteArray, nowrap: Boolean = true): ByteArray {
        val inflater = Inflater(nowrap)
        return try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(input.size * 2)
            val buf = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
