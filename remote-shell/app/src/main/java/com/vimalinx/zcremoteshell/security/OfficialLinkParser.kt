package com.vimalinx.zcremoteshell.security

import android.net.Uri
import com.vimalinx.zcremoteshell.model.OfficialRemoteLink
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Strict validator for official ZCode Remote QR/pairing URLs and in-WebView OAuth allowlist.
 *
 * Security rule: never log raw pairing URLs or hash parameters.
 */
object OfficialLinkParser {
    const val OFFICIAL_HOST = "zcode.z.ai"
    const val OFFICIAL_ORIGIN = "https://zcode.z.ai"
    const val DEFAULT_ACCOUNT_ENTRY_URL = "https://zcode.z.ai/remote/v4?app_version=4.1.2"

    private const val MAX_URL_LENGTH = 4096
    private const val MAX_PARAM_LENGTH = 1024
    private val REMOTE_PATH_REGEX = Regex("^/remote/(v\\d+)/?$")
    private val CONTROL_CHAR_REGEX = Regex("[\\u0000-\\u001f\\u007f]")

    // Exact allowlisted hosts for official ZCode/BigModel OAuth sign-in redirects (no wildcards)
    private val OAUTH_EXACT_HOSTS = setOf(
        "zchat.z.ai",
        "chat.z.ai",
        "auth.z.ai",
        "accounts.z.ai",
        "z.ai",
        "bigmodel.cn",
        "open.bigmodel.cn",
        "passport.bigmodel.cn",
        "passport.zhipuai.cn",
        "zhipuai.cn",
        "chatglm.cn",
    )

    fun parseOrNull(raw: String?): OfficialRemoteLink? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.length > MAX_URL_LENGTH) return null
        if (CONTROL_CHAR_REGEX.containsMatchIn(trimmed)) return null

        val uri = try {
            URI(trimmed)
        } catch (_: Throwable) {
            return null
        }

        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        if (!OFFICIAL_HOST.equals(uri.host, ignoreCase = true)) return null
        if (uri.port != -1 && uri.port != 443) return null
        if (!uri.rawUserInfo.isNullOrEmpty()) return null

        val path = uri.rawPath.orEmpty()
        if (containsDotTraversal(path)) return null
        val pathMatch = REMOTE_PATH_REGEX.matchEntire(path) ?: return null
        val versionSegment = pathMatch.groupValues[1]
        val versionNum = versionSegment.removePrefix("v").toIntOrNull() ?: return null

        val params = if (uri.rawQuery.isNullOrBlank()) {
            emptyMap()
        } else {
            parseUniqueQueryParams(uri.rawQuery) ?: return null
        }

        val sid = params["sid"]
        val passHash = params["hash"]
        val timeRaw = params["t"]
        val timestamp = if (timeRaw != null) {
            timeRaw.toLongOrNull()?.takeIf { it > 0L } ?: return null
        } else {
            null
        }

        // Reject half-specified legacy auth parameters; /remote/v3 requires sid+hash+t
        if ((passHash != null) != (timestamp != null)) return null
        if (versionNum < 4 && (sid.isNullOrBlank() || passHash.isNullOrBlank() || timestamp == null)) {
            return null
        }
        if (passHash != null && sid.isNullOrBlank()) return null

        return OfficialRemoteLink(
            rawUrl = trimmed,
            origin = OFFICIAL_ORIGIN,
            path = "/remote/$versionSegment",
            versionSegment = versionSegment,
            sid = sid,
            passHash = passHash,
            timestamp = timestamp,
            mid = params["mid"],
            name = params["name"],
            appVersion = params["app_version"],
            theme = params["theme"],
        )
    }

    /**
     * Allows only official /remote/vN routes and exact ZCode/BigModel OAuth endpoints
     * inside the persistent WebView; third-party/docs links open in Custom Tabs.
     */
    fun isInAppAllowedNavigation(uri: Uri?): Boolean {
        if (uri == null) return false
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        if (uri.port != -1 && uri.port != 443) return false

        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (!UrlSafetyGuard.isPublicHostName(host)) return false

        val path = uri.path.orEmpty()
        if (containsDotTraversal(path)) return false

        if (host == OFFICIAL_HOST) {
            return path.startsWith("/remote/v") ||
                path.startsWith("/api/") ||
                path.startsWith("/auth") ||
                path.startsWith("/oauth") ||
                path.startsWith("/login")
        }

        return isAllowedOAuthHost(host)
    }

    fun isAllowedOAuthHost(host: String): Boolean {
        return host.trim().lowercase(Locale.ROOT).trimEnd('.') in OAUTH_EXACT_HOSTS
    }

    private fun containsDotTraversal(rawPath: String): Boolean {
        val pathOnly = rawPath.substringBefore('#').substringBefore('?')
        val lower = pathOnly.lowercase(Locale.ROOT)
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("\\")) {
            return true
        }
        return pathOnly.split('/').any { it == "." || it == ".." }
    }

    private fun parseUniqueQueryParams(rawQuery: String): Map<String, String>? {
        val map = LinkedHashMap<String, String>()
        val seenKeys = HashSet<String>()
        for (segment in rawQuery.split('&')) {
            if (segment.isEmpty()) continue
            val eqIdx = segment.indexOf('=')
            val rawKey = if (eqIdx >= 0) segment.substring(0, eqIdx) else segment
            val rawVal = if (eqIdx >= 0) segment.substring(eqIdx + 1) else ""
            val key = decodeComponent(rawKey) ?: return null
            if (key.isEmpty()) continue
            if (!seenKeys.add(key)) return null // reject all duplicate keys even when empty
            val decoded = decodeComponent(rawVal)?.trim() ?: return null
            if (decoded.length > MAX_PARAM_LENGTH || CONTROL_CHAR_REGEX.containsMatchIn(decoded)) {
                return null
            }
            if (decoded.isNotEmpty()) {
                map[key] = decoded
            }
        }
        return map
    }

    private fun decodeComponent(value: String): String? {
        return try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: Throwable) {
            null
        }
    }
}
