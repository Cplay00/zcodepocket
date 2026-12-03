package com.vimalinx.zcremoteshell.security

import android.net.InetAddresses
import android.os.Build
import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale

/**
 * Outbound URL & DNS safety guard (SSRF defense).
 *
 * Enforces http/https only and rejects localhost, loopback, private, link-local,
 * multicast, and special-use IPv4/IPv6 ranges — strictly offline on host literals
 * (preventing octal/hex/short IPv4 parser differentials and main-thread DNS lookups)
 * and post-DNS resolution via [safeDns].
 */
object UrlSafetyGuard {
    fun isSafeUrl(
        rawUrl: String?,
        requireHttps: Boolean = false,
        allowedHosts: Set<String>? = null,
    ): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val uri = try {
            URI(rawUrl.trim())
        } catch (_: Throwable) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (requireHttps) {
            if (scheme != "https") return false
        } else {
            if (scheme != "http" && scheme != "https") return false
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) return false

        val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (host.isEmpty()) return false
        if (!isPublicHostName(host)) return false

        if (allowedHosts != null && host !in allowedHosts) {
            return false
        }
        return true
    }

    fun isPublicHostName(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase(Locale.ROOT).trimEnd('.').removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return false
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host.endsWith(".home.arpa") ||
            host.endsWith(".lan")
        ) {
            return false
        }

        // Pure IPv6 literal (contains colon)
        if (host.contains(':')) {
            val bytes = parseIpv6BytesOffline(host) ?: return false
            return isPublicIpv6(bytes)
        }

        // Check if host looks like any numeric/octal/hex/short IPv4 form
        if (isPotentialIpv4Form(host)) {
            // Require strictly canonical dotted-quad decimal with no leading zeros
            val ipv4Bytes = parseStrictCanonicalIpv4(host) ?: return false
            return isPublicIpv4(ipv4Bytes)
        }

        return true
    }

    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }
        return when (address) {
            is Inet4Address -> isPublicIpv4(address.address)
            is Inet6Address -> isPublicIpv6(address.address)
            else -> false
        }
    }

    /**
     * OkHttp DNS wrapper that rejects resolved loopback/private/reserved IP addresses
     * to prevent DNS rebinding and SSRF.
     */
    val safeDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (!isPublicHostName(hostname)) {
                throw UnknownHostException("Blocked non-public host: $hostname")
            }
            val resolved = Dns.SYSTEM.lookup(hostname)
            val safe = resolved.filter { isPublicAddress(it) }
            if (safe.isEmpty()) {
                throw UnknownHostException("Blocked non-public resolved address for host: $hostname")
            }
            return safe
        }
    }

    /**
     * Detects canonical dotted-quad, short IPv4 (127.1), decimal integer (2130706433),
     * octal (0177.0.0.1), or hex (0x7f.0.0.1 / 0x7f000001) IPv4 forms without DNS.
     */
    private fun isPotentialIpv4Form(host: String): Boolean {
        val labels = host.split('.')
        if (labels.isEmpty()) return false
        val last = labels.last()
        if (last.isEmpty()) return true
        // RFC 1123 / WHATWG rule: a host whose final label is numeric/hex/octal is parsed as IPv4
        if (last.all { it in '0'..'9' }) return true
        if (last.startsWith("0x") && last.substring(2).all { it in '0'..'9' || it in 'a'..'f' }) {
            return true
        }
        return false
    }

    /**
     * Parses strictly canonical dotted-quad IPv4 (4 decimal octets, 0..255, no leading zeros).
     * Rejects octal (0177.0.0.1), hex (0x7f000001), short (127.1), and integer forms.
     */
    private fun parseStrictCanonicalIpv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null // reject octal ambiguity!
            if (!part.all { it in '0'..'9' }) return null
            val num = part.toIntOrNull() ?: return null
            if (num !in 0..255) return null
            out[i] = num.toByte()
        }
        return out
    }

    /**
     * Offline IPv6 parser that never triggers DNS lookups.
     */
    private fun parseIpv6BytesOffline(raw: String): ByteArray? {
        val cleaned = raw.substringBefore('%') // strip zone ID if present
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val addr = try {
                if (InetAddresses.isNumericAddress(cleaned)) {
                    InetAddresses.parseNumericAddress(cleaned)
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            if (addr is Inet6Address) return addr.address
            if (addr != null) return null
        }
        return parseIpv6PureKotlin(cleaned)
    }

    private fun parseIpv6PureKotlin(ip: String): ByteArray? {
        if (ip.isEmpty()) return null
        val doubleColonIndex = ip.indexOf("::")
        if (doubleColonIndex != -1 && ip.indexOf("::", doubleColonIndex + 2) != -1) return null

        val groups = mutableListOf<Int>()
        val sides = if (doubleColonIndex >= 0) {
            listOf(ip.substring(0, doubleColonIndex), ip.substring(doubleColonIndex + 2))
        } else {
            listOf(ip)
        }

        fun parsePart(part: String, out: MutableList<Int>, allowTrailingIpv4: Boolean): Boolean {
            if (part.isEmpty()) return true
            val tokens = part.split(':')
            for (i in tokens.indices) {
                val tok = tokens[i]
                if (tok.isEmpty()) return false
                if (tok.contains('.')) {
                    if (!allowTrailingIpv4 || i != tokens.lastIndex) return false
                    val v4 = parseStrictCanonicalIpv4(tok) ?: return false
                    out.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                    out.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
                } else {
                    if (tok.length > 4) return false
                    val value = tok.toIntOrNull(16) ?: return false
                    if (value !in 0..0xFFFF) return false
                    out.add(value)
                }
            }
            return true
        }

        if (sides.size == 1) {
            if (!parsePart(sides[0], groups, allowTrailingIpv4 = true)) return null
            if (groups.size != 8) return null
        } else {
            val left = mutableListOf<Int>()
            val right = mutableListOf<Int>()
            if (!parsePart(sides[0], left, allowTrailingIpv4 = false)) return null
            if (!parsePart(sides[1], right, allowTrailingIpv4 = true)) return null
            val missing = 8 - (left.size + right.size)
            if (missing < 1) return null
            groups.addAll(left)
            repeat(missing) { groups.add(0) }
            groups.addAll(right)
        }

        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
        return bytes
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF

        if (b0 == 0) return false // 0.0.0.0/8
        if (b0 == 10) return false // 10.0.0.0/8 RFC1918
        if (b0 == 100 && b1 in 64..127) return false // 100.64.0.0/10 CGNAT
        if (b0 == 127) return false // 127.0.0.0/8 loopback
        if (b0 == 169 && b1 == 254) return false // 169.254.0.0/16 link-local / cloud metadata
        if (b0 == 172 && b1 in 16..31) return false // 172.16.0.0/12 RFC1918
        if (b0 == 192 && b1 == 0 && b2 == 0) return false // 192.0.0.0/24 IETF protocol
        if (b0 == 192 && b1 == 0 && b2 == 2) return false // TEST-NET-1
        if (b0 == 192 && b1 == 168) return false // 192.168.0.0/16 RFC1918
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false // 198.18.0.0/15 benchmarking
        if (b0 == 198 && b1 == 51 && b2 == 100) return false // TEST-NET-2
        if (b0 == 203 && b1 == 0 && b2 == 113) return false // TEST-NET-3
        if (b0 >= 224) return false // multicast & reserved
        return true
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF

        // Unique local addresses fc00::/7
        if ((b0 and 0xFE) == 0xFC) return false
        // Link-local fe80::/10 and deprecated site-local fec0::/10
        if (b0 == 0xFE && ((b1 and 0xC0) == 0x80 || (b1 and 0xC0) == 0xC0)) return false
        // Multicast ff00::/8
        if (b0 == 0xFF) return false
        // Discard-only 100::/64
        if (b0 == 0x01 && b1 == 0x00 && (2..7).all { bytes[it] == 0.toByte() }) return false
        // NAT64 well-known 64:ff9b::/96 & local-use 64:ff9b:1::/48
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) return false
        // 6to4 2002::/16 (embeds arbitrary IPv4!)
        if (b0 == 0x20 && b1 == 0x02) return false
        // Teredo 2001::/32, Benchmarking 2001:2::/48, ORCHID 2001:10::/28, Documentation 2001:db8::/32
        if (b0 == 0x20 && b1 == 0x01) {
            if (b2 == 0x00 && b3 == 0x00) return false // 2001::/32 Teredo
            if (b2 == 0x00 && b3 == 0x02 && bytes[4] == 0.toByte() && bytes[5] == 0.toByte()) return false // 2001:2::/48
            if (b2 == 0x00 && (b3 and 0xF0) == 0x10) return false // 2001:10::/28
            if (b2 == 0x0D && b3 == 0xB8) return false // 2001:db8::/32
        }
        // IPv4-mapped ::ffff:0:0/96
        val zero0to9 = (0..9).all { bytes[it] == 0.toByte() }
        if (zero0to9 && bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }
        // SIIT IPv4-translated ::ffff:0:0:0/96
        if ((0..7).all { bytes[it] == 0.toByte() } &&
            bytes[8] == 0xFF.toByte() &&
            bytes[9] == 0xFF.toByte() &&
            bytes[10] == 0.toByte() &&
            bytes[11] == 0.toByte()
        ) {
            return false
        }
        // Unspecified ::, Loopback ::1, and deprecated IPv4-compatible ::/96
        if ((0..11).all { bytes[it] == 0.toByte() }) {
            return false
        }
        return true
    }
}
