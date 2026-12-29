package com.algermusic.player.player

import android.app.Notification
import android.content.Context
import android.content.Intent

/**
 * 全厂商零 Root 灵动岛 / 超级岛 / 流体云 / 原子岛 + SuperLyric 开放协议歌词桥接器：
 * - 按 DeviceRomDetector 识别结果自动分级下发对应厂商通知标记与广播协议；
 * - 兼容 SuperLyric (com.hchen.superlyric) / Lyric_Data / StatusBarLyric 生态；
 * - 暂停/停止时立刻发送停播信号并清除通知 ticker，防止岛/锁屏卡片残留旧歌词行。
 */
object OemLiveIslandLyricBridge {
    const val FLAG_ALWAYS_SHOW_TICKER = 0x01000000
    const val FLAG_ONLY_UPDATE_TICKER = 0x02000000

    private const val ACTION_LYRIC_DATA = "Lyric_Data"
    private const val ACTION_SUPER_LYRIC = "com.hchen.superlyric.LYRIC"
    private const val ACTION_MEIZU_LYRIC_COMPAT = "me.suibian.lyric.UPDATE"

    /**
     * 为系统媒体通知按厂商 ROM 注入灵动岛 / 流体云 / Flyme 状态栏滚动歌词字段。
     */
    fun applyNotificationLyric(
        notification: Notification,
        lyricText: String?,
        romFamily: OemRomFamily = DeviceRomDetector.current.family
    ) {
        if (!lyricText.isNullOrBlank()) {
            notification.tickerText = lyricText
            notification.flags = notification.flags or FLAG_ALWAYS_SHOW_TICKER or FLAG_ONLY_UPDATE_TICKER
            notification.extras.putBoolean("ticker_icon_switch", false)
            notification.extras.putInt("ticker_icon", 0)
            when (romFamily) {
                OemRomFamily.OPPO_COLOROS -> {
                    // ColorOS 流体云 / 状态栏歌词扩展字段
                    notification.extras.putBoolean("is_lyric_notification", true)
                    notification.extras.putString("oplus_media_lyric", lyricText)
                }
                OemRomFamily.VIVO_ORIGINOS -> {
                    // vivo OriginOS 原子岛 / 原子随身听媒体歌词字段
                    notification.extras.putBoolean("vivo_media_lyric_enable", true)
                    notification.extras.putString("vivo_media_lyric", lyricText)
                }
                OemRomFamily.XIAOMI_HYPEROS -> {
                    // HyperOS 超级岛与状态栏歌词兼容字段
                    notification.extras.putBoolean("miui.isLyric", true)
                    notification.extras.putString("miui.lyric", lyricText)
                }
                OemRomFamily.MEIZU_FLYME -> {
                    notification.extras.putBoolean("meizu.is_lyric", true)
                }
                else -> Unit
            }
        } else {
            notification.tickerText = null
            notification.flags = notification.flags and (FLAG_ALWAYS_SHOW_TICKER or FLAG_ONLY_UPDATE_TICKER).inv()
            notification.extras.remove("is_lyric_notification")
            notification.extras.remove("oplus_media_lyric")
            notification.extras.remove("vivo_media_lyric_enable")
            notification.extras.remove("vivo_media_lyric")
            notification.extras.remove("miui.isLyric")
            notification.extras.remove("miui.lyric")
            notification.extras.remove("meizu.is_lyric")
        }
    }

    /**
     * 向 SuperLyric / 第三方状态栏歌词插件广播当前歌词行（含时长 delayMs，便于平滑滚动）。
     */
    fun broadcastLyricUpdate(
        context: Context,
        lyricText: String,
        delayMs: Int,
        enableSuperLyric: Boolean
    ) {
        val pkg = context.packageName
        // 1. 通用 Lyric_Data（兼容 LyricGetter / StatusBarLyric / 多数国产插件）
        runCatching {
            val intent = Intent(ACTION_LYRIC_DATA).apply {
                putExtra("Lyric_Type", "update")
                putExtra("Lyric_Data", lyricText)
                putExtra("Lyric_PackName", pkg)
                putExtra("Lyric_Delay", delayMs.coerceIn(500, 30_000))
                putExtra("Lyric_UseSystemMusicActive", true)
            }
            context.sendBroadcast(intent)
        }

        if (!enableSuperLyric) return

        // 2. SuperLyric v4 标准开放广播协议
        runCatching {
            val superIntent = Intent(ACTION_SUPER_LYRIC).apply {
                putExtra("type", "lyric")
                putExtra("lyric", lyricText)
                putExtra("packageName", pkg)
                putExtra("delay", delayMs.coerceIn(500, 30_000))
                putExtra("isPlaying", true)
            }
            context.sendBroadcast(superIntent)
        }

        // 3. 轻量兼容通道
        runCatching {
            val compatIntent = Intent(ACTION_MEIZU_LYRIC_COMPAT).apply {
                putExtra("lyric", lyricText)
                putExtra("package", pkg)
                putExtra("delay", delayMs.coerceIn(500, 30_000))
            }
            context.sendBroadcast(compatIntent)
        }
    }

    fun broadcastLyricStop(context: Context, enableSuperLyric: Boolean) {
        val pkg = context.packageName
        runCatching {
            val stopIntent = Intent(ACTION_LYRIC_DATA).apply {
                putExtra("Lyric_Type", "stop")
                putExtra("Lyric_PackName", pkg)
            }
            context.sendBroadcast(stopIntent)
        }
        if (!enableSuperLyric) return
        runCatching {
            val stopSuper = Intent(ACTION_SUPER_LYRIC).apply {
                putExtra("type", "stop")
                putExtra("lyric", "")
                putExtra("packageName", pkg)
                putExtra("isPlaying", false)
            }
            context.sendBroadcast(stopSuper)
        }
    }
}
