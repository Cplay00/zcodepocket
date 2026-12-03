package com.vimalinx.zcremoteshell.notify

import android.app.Notification
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import java.util.Locale

/**
 * Multi-ROM Live Activity / Capsule notification router.
 *
 * Strategy across major Android & Chinese custom ROM ecosystems:
 * - Android 16+ (SDK >= 36): Universal `POST_PROMOTED_NOTIFICATIONS` + `ProgressStyle` +
 *   `setShortCriticalText` — natively drives HyperOS 3.1/4 Super Island, ColorOS 16+ Fluid Cloud,
 *   OxygenOS 16+, OriginOS 6+ Atomic Island, Samsung One UI 8+ Now Bar, and Pixel Live Updates.
 * - Xiaomi HyperOS 1 / 2 / 3 / 4: Targeted `miui.focus.param` (`param_v2` two-zone card +
 *   `hintInfo` capsule action + `param_island` on v2+, `templateBaseScene` on v1).
 * - Meizu Flyme 10 / 11 / 12: Targeted `notification.live.*` capsule extras.
 * - OPPO ColorOS / vivo OriginOS / Honor MagicOS / AOSP (< SDK 36): Clean universal ongoing
 *   live progress + chronometer + concise two-line hierarchy (no cluttered right-side logo).
 */
object OemLiveAdapter {
    enum class RomFamily(val displayLabel: String) {
        HYPEROS("HyperOS 超级岛"),
        COLOROS("ColorOS 流体云"),
        ORIGINOS("OriginOS 原子岛"),
        FLYME("Flyme 实况通知"),
        MAGICOS("MagicOS 灵动胶囊"),
        ONEUI("One UI 实时通知"),
        AOSP("系统实时通知"),
    }

    fun detectRomFamily(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
        display: String = Build.DISPLAY.orEmpty(),
    ): RomFamily {
        val m = manufacturer.trim().lowercase(Locale.ROOT)
        val b = brand.trim().lowercase(Locale.ROOT)
        val d = display.trim().lowercase(Locale.ROOT)
        return when {
            XiaomiFocusProtocol.isXiaomiFamily(manufacturer, brand) -> RomFamily.HYPEROS
            m.contains("meizu") || b.contains("meizu") || d.contains("flyme") -> RomFamily.FLYME
            m.contains("oppo") || b.contains("oppo") ||
                m.contains("oneplus") || b.contains("oneplus") ||
                m.contains("realme") || b.contains("realme") -> RomFamily.COLOROS
            m.contains("vivo") || b.contains("vivo") ||
                m.contains("iqoo") || b.contains("iqoo") -> RomFamily.ORIGINOS
            m.contains("honor") || b.contains("honor") ||
                m.contains("huawei") || b.contains("huawei") -> RomFamily.MAGICOS
            m.contains("samsung") || b.contains("samsung") -> RomFamily.ONEUI
            else -> RomFamily.AOSP
        }
    }

    /**
     * Attaches Flyme 10/11/12 live capsule extras when running on Meizu Flyme devices.
     * No-op on other ROMs so notification bundles stay clean.
     */
    fun applyFlymeExtrasIfApplicable(
        builder: Notification.Builder,
        snapshot: LiveStatusSnapshot,
        accentColor: Int,
        romFamily: RomFamily = detectRomFamily(),
    ): Boolean {
        if (romFamily != RomFamily.FLYME) return false
        val extras = buildFlymeExtrasBundle(snapshot, accentColor)
        builder.addExtras(extras)
        return true
    }

    internal fun buildFlymeExtrasBundle(
        snapshot: LiveStatusSnapshot,
        accentColor: Int,
    ): Bundle {
        val capsule = Bundle().apply {
            putInt("notification.live.capsuleStatus", 1)
            putInt("notification.live.capsuleType", 1)
            putString("notification.live.capsuleContent", snapshot.islandWord)
            putInt("notification.live.capsuleBgColor", accentColor)
            putInt("notification.live.capsuleContentColor", Color.WHITE)
        }
        return Bundle().apply {
            putBoolean("is_live", true)
            putInt("notification.live.operation", 0)
            putInt("notification.live.type", 2)
            putBundle("notification.live.capsule", capsule)
        }
    }
}
