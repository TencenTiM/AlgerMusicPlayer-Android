package com.algermusic.player.player

import android.os.Build

enum class OemRomFamily(val displayName: String, val islandChannelLabel: String) {
    XIAOMI_HYPEROS("HyperOS / MIUI", "超级岛 · 锁屏媒体卡 + SuperLyric"),
    OPPO_COLOROS("ColorOS / OxygenOS", "流体云 · 状态栏滚动 + SuperLyric"),
    VIVO_ORIGINOS("OriginOS / FuntouchOS", "原子岛 / 原子随身听 + SuperLyric"),
    MEIZU_FLYME("Flyme", "状态栏原生滚动 + SuperLyric"),
    SAMSUNG_ONEUI("One UI", "Now Bar 实况胶囊 / AOD + SuperLyric"),
    HONOR_MAGIC("MagicOS", "灵动胶囊 · 锁屏媒体卡 + SuperLyric"),
    HUAWEI_HARMONY("HarmonyOS / EMUI", "实况窗 · 锁屏媒体卡 + SuperLyric"),
    GENERIC_ANDROID("原生 Android", "系统媒体通知 + SuperLyric 开放协议")
}

data class DeviceRomInfo(
    val family: OemRomFamily,
    val versionTag: String
) {
    val label: String
        get() = if (versionTag.isNotBlank()) "${family.displayName} $versionTag" else family.displayName
}

/**
 * 零 Root 全厂商 ROM 自动识别器，用于为不同国产/国际系统分级下发灵动岛与状态栏歌词协议。
 */
object DeviceRomDetector {

    private fun readSystemProperty(key: String): String {
        return runCatching {
            val cls = Class.forName("android.os.SystemProperties")
            val method = cls.getMethod("get", String::class.java, String::class.java)
            (method.invoke(null, key, "") as? String)?.trim().orEmpty()
        }.getOrDefault("")
    }

    fun detectFromStrings(
        manufacturer: String,
        brand: String,
        display: String,
        props: (String) -> String
    ): DeviceRomInfo {
        val m = manufacturer.trim().lowercase()
        val b = brand.trim().lowercase()
        val d = display.trim().lowercase()

        val hyperOsVer = props("ro.mi.os.version.name")
        val miuiVer = props("ro.miui.ui.version.name")
        if (hyperOsVer.isNotBlank() || miuiVer.isNotBlank() || m.contains("xiaomi") || b.contains("redmi") || b.contains("poco")) {
            val tag = hyperOsVer.ifBlank { miuiVer }
            return DeviceRomInfo(OemRomFamily.XIAOMI_HYPEROS, tag)
        }

        val oplusVer = props("ro.build.version.oplusrom").ifBlank { props("ro.build.version.opporom") }
        if (oplusVer.isNotBlank() || m.contains("oppo") || m.contains("oneplus") || m.contains("realme") ||
            b.contains("oppo") || b.contains("oneplus") || b.contains("realme")
        ) {
            return DeviceRomInfo(OemRomFamily.OPPO_COLOROS, oplusVer)
        }

        val vivoVer = props("ro.vivo.os.version").ifBlank { props("ro.vivo.product.version") }
        if (vivoVer.isNotBlank() || m.contains("vivo") || b.contains("vivo") || b.contains("iqoo")) {
            return DeviceRomInfo(OemRomFamily.VIVO_ORIGINOS, vivoVer)
        }

        if (d.contains("flyme") || m.contains("meizu") || b.contains("meizu")) {
            return DeviceRomInfo(OemRomFamily.MEIZU_FLYME, props("ro.build.display.id").take(20))
        }

        if (m.contains("samsung") || b.contains("samsung")) {
            return DeviceRomInfo(OemRomFamily.SAMSUNG_ONEUI, props("ro.build.version.oneui"))
        }

        if (m.contains("honor") || b.contains("honor")) {
            return DeviceRomInfo(OemRomFamily.HONOR_MAGIC, props("ro.build.version.magic"))
        }

        if (m.contains("huawei") || b.contains("huawei")) {
            val hm = props("hw_sc.build.platform.version").ifBlank { props("ro.build.version.emui") }
            return DeviceRomInfo(OemRomFamily.HUAWEI_HARMONY, hm)
        }

        return DeviceRomInfo(OemRomFamily.GENERIC_ANDROID, "")
    }

    val current: DeviceRomInfo by lazy {
        detectFromStrings(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            display = Build.DISPLAY.orEmpty(),
            props = ::readSystemProperty
        )
    }
}
