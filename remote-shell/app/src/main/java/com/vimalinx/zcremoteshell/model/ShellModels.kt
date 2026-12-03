package com.vimalinx.zcremoteshell.model

data class OfficialRemoteLink(
    val rawUrl: String,
    val origin: String,
    val path: String,
    val versionSegment: String,
    val sid: String?,
    val passHash: String?,
    val timestamp: Long?,
    val mid: String?,
    val name: String?,
    val appVersion: String?,
    val theme: String?,
) {
    val isLegacyRelayV1: Boolean
        get() = !passHash.isNullOrBlank() && timestamp != null

    val profileKey: String
        get() = sid?.takeIf { it.isNotBlank() }
            ?: mid?.takeIf { it.isNotBlank() }
            ?: "account_${versionSegment}_${appVersion ?: "latest"}"

    fun redactedSid(): String {
        val value = sid.orEmpty()
        if (value.isEmpty()) return "账号直连"
        if (value.length <= 8) return "****"
        return "${value.take(4)}…${value.takeLast(4)}"
    }

    fun defaultDisplayName(): String {
        val cleaned = name?.trim().orEmpty()
        if (cleaned.isNotEmpty()) return cleaned
        if (sid.isNullOrBlank()) return "ZCode 账号设备中心"
        return "ZCode Desktop (${redactedSid()})"
    }

    fun redactedSummary(): String {
        val parts = mutableListOf("sid=${redactedSid()}")
        if (!mid.isNullOrBlank()) parts.add("mid=${mid.take(6)}…")
        if (!name.isNullOrBlank()) parts.add("name=$name")
        if (!appVersion.isNullOrBlank()) parts.add("v=$appVersion")
        return parts.joinToString(" · ")
    }
}

data class DeviceProfile(
    val id: String,
    val label: String,
    val rawUrl: String,
    val sid: String,
    val mid: String?,
    val appVersion: String?,
    val createdAt: Long,
    val lastUsedAt: Long,
) {
    fun redactedSid(): String {
        if (sid.startsWith("account_")) return "账号直连"
        if (sid.length <= 8) return "****"
        return "${sid.take(4)}…${sid.takeLast(4)}"
    }
}

enum class KeepAliveMode(val prefValue: String) {
    POWER_SAVER("power_saver"),
    SMART_15M("smart_15m"),
    LONG_RUNNING("long_running");

    companion object {
        fun fromPref(value: String?): KeepAliveMode =
            entries.firstOrNull { it.prefValue == value } ?: SMART_15M
    }
}

data class CacheStats(
    val assetHitCount: Long,
    val assetMissCount: Long,
    val htmlCacheHits: Long,
    val diskBytes: Long,
    val totalAppCacheBytes: Long,
    val assetEntryCount: Int,
    val compressedEntryCount: Int,
    val hasCachedHtml: Boolean,
    val lastHtmlModified: String?,
    val lastRevalidateStatus: String,
    val pendingUpdateAvailable: Boolean,
) {
    val hitRatePercent: Int
        get() {
            val total = assetHitCount + assetMissCount
            return if (total <= 0L) 0 else ((assetHitCount * 100L) / total).toInt()
        }
}

data class PageRuntimeState(
    val themeSurface: String = "dark",
    val themeColor: String = "#161616",
    val pageTitle: String = "ZCode",
    val isDocumentReady: Boolean = false,
)

sealed class RevalidateOutcome {
    data object UpToDate : RevalidateOutcome()
    data class UpdateStaged(val prefetchedAssets: Int) : RevalidateOutcome()
    data class Failed(val reason: String) : RevalidateOutcome()
}
