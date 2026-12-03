package com.vimalinx.zcremoteshell.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class UrlSafetyGuardTest {
    @Test
    fun allowsPublicHttpsOfficialHost() {
        assertTrue(
            UrlSafetyGuard.isSafeUrl(
                "https://zcode.z.ai/remote/v4?app_version=4.1.2",
                requireHttps = true,
                allowedHosts = setOf("zcode.z.ai"),
            ),
        )
        assertTrue(UrlSafetyGuard.isSafeUrl("https://1.1.1.1/test", requireHttps = true))
    }

    @Test
    fun blocksSchemesLocalhostPrivateOctalHexAndReservedRanges() {
        assertFalse(UrlSafetyGuard.isSafeUrl("file:///etc/passwd"))
        assertFalse(UrlSafetyGuard.isSafeUrl("javascript:alert(1)"))
        assertFalse(UrlSafetyGuard.isSafeUrl("http://zcode.z.ai/remote/v4", requireHttps = true))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://localhost/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://sub.localhost/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://127.0.0.1/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://10.0.0.1/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://172.16.5.2/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://192.168.1.1/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://169.254.169.254/latest/meta-data"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://100.64.0.1/internal"))

        // Regression tests for octal / hex / short / integer IPv4 parser differentials
        assertFalse(UrlSafetyGuard.isSafeUrl("https://0177.0.0.1/"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://012.0.0.1/"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://0144.0100.0.1/"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://0x7f000001/"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://0x/"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://127.0.0.0x/"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://127.1/"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://2130706433/"))

        // Regression tests for special-use & IPv4-embedding IPv6 ranges
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[::1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[fc00::1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[fe80::1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[fec0::1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[::127.0.0.1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[::ffff:127.0.0.1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[64:ff9b::7f00:1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[2002:7f00:0001::1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[2001:db8::1]/remote/v4"))
        assertFalse(UrlSafetyGuard.isSafeUrl("https://[100::1]/remote/v4"))
    }

    @Test
    fun validatesResolvedInetAddresses() {
        assertTrue(UrlSafetyGuard.isPublicAddress(InetAddress.getByName("1.1.1.1")))
        assertTrue(UrlSafetyGuard.isPublicAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(UrlSafetyGuard.isPublicAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(UrlSafetyGuard.isPublicAddress(InetAddress.getByName("192.168.31.10")))
        assertFalse(UrlSafetyGuard.isPublicAddress(InetAddress.getByName("10.10.0.5")))
        assertFalse(UrlSafetyGuard.isPublicAddress(InetAddress.getByName("169.254.169.254")))
        assertFalse(UrlSafetyGuard.isPublicAddress(InetAddress.getByName("::1")))
    }
}
