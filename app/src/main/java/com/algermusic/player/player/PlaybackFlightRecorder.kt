package com.algermusic.player.player

import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class FlightLogEntry(
    val timestampMs: Long,
    val category: String,
    val level: String,
    val message: String
)

/**
 * 播放与音源诊断「飞行黑匣子」环形日志记录器：
 * - 纯内存环形缓冲（默认保留最近 300 条），播放与切歌期间零磁盘 I/O 开销
 * - 自动脱敏所有 URL 查询参数、Cookie、Token 与密码，安全导出用于群内排障定位
 */
object PlaybackFlightRecorder {
    private const val MAX_ENTRIES = 300
    private val lock = Any()
    private val ring = ArrayDeque<FlightLogEntry>(MAX_ENTRIES + 1)

    private val SENSITIVE_QUERY_REGEX = Regex(
        """([?&](?:key|apikey|api_key|token|cookie|password|pwd|auth|sign|sig|vkey|music_u|uin)=)[^&\s]+""",
        RegexOption.IGNORE_CASE
    )
    private val SENSITIVE_KV_REGEX = Regex(
        """((?:MUSIC_U|MUSIC_A|Cookie|Authorization|password|apiKey|API_KEY)\s*[=:]\s*)[^\s;,\"']+""",
        RegexOption.IGNORE_CASE
    )

    fun sanitizeMessage(raw: String): String {
        return raw
            .replace(SENSITIVE_QUERY_REGEX, "$1***")
            .replace(SENSITIVE_KV_REGEX, "$1***")
            .take(400)
    }

    fun record(category: String, message: String, level: String = "INFO") {
        val entry = FlightLogEntry(
            timestampMs = System.currentTimeMillis(),
            category = category.uppercase(Locale.ROOT),
            level = level.uppercase(Locale.ROOT),
            message = sanitizeMessage(message)
        )
        synchronized(lock) {
            if (ring.size >= MAX_ENTRIES) {
                ring.removeFirst()
            }
            ring.addLast(entry)
        }
    }

    fun error(category: String, message: String) = record(category, message, "ERROR")
    fun warn(category: String, message: String) = record(category, message, "WARN")

    fun snapshot(): List<FlightLogEntry> = synchronized(lock) { ring.toList() }

    fun clear() = synchronized(lock) { ring.clear() }

    fun exportDiagnosticReport(
        appVersion: String,
        versionCode: Int,
        romInfo: String,
        extraSummary: Map<String, String> = emptyMap()
    ): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        val entries = snapshot()
        return buildString {
            appendLine("========== AlgerMusicPlayer 飞行黑匣子诊断报告 ==========")
            appendLine("生成时间: ${fmt.format(Date())}")
            appendLine("应用版本: v$appVersion (code=$versionCode)")
            appendLine("设备型号: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("系统版本: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · $romInfo")
            for ((k, v) in extraSummary) {
                appendLine("$k: ${sanitizeMessage(v)}")
            }
            appendLine("日志条数: ${entries.size} / $MAX_ENTRIES")
            appendLine("--------------------------------------------------------")
            if (entries.isEmpty()) {
                appendLine("(当前会话暂无记录事件)")
            } else {
                for (e in entries) {
                    appendLine("${fmt.format(Date(e.timestampMs))} [${e.level}][${e.category}] ${e.message}")
                }
            }
            appendLine("========================================================")
        }
    }
}
