package com.vimalinx.zcremoteshell.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialLinkParserTest {
    @Test
    fun acceptsV4RelayV2LinkWithoutHashAndTimestamp() {
        val link = OfficialLinkParser.parseOrNull(
            "https://zcode.z.ai/remote/v4?sid=d_TESTSID123456789&mid=00000000-1111-2222-3333-444444444444&name=DEMO-PC&app_version=4.1.2",
        )
        assertNotNull(link)
        assertEquals("v4", link!!.versionSegment)
        assertEquals("d_TESTSID123456789", link.sid)
        assertNull(link.passHash)
        assertNull(link.timestamp)
        assertEquals("DEMO-PC", link.name)
        assertEquals("4.1.2", link.appVersion)
        assertFalse(link.isLegacyRelayV1)
    }

    @Test
    fun acceptsAccountDevicePickerEntryUrl() {
        val link = OfficialLinkParser.parseOrNull(OfficialLinkParser.DEFAULT_ACCOUNT_ENTRY_URL)
        assertNotNull(link)
        assertEquals("v4", link!!.versionSegment)
        assertNull(link.sid)
        assertEquals("4.1.2", link.appVersion)
        assertTrue(link.profileKey.startsWith("account_v4_"))
    }

    @Test
    fun acceptsLegacyV1AndFutureV5Urls() {
        val sampleLegacyToken = "placeholder_value"
        val legacy = OfficialLinkParser.parseOrNull(
            "https://zcode.z.ai/remote/v4?sid=sample_sid_123456&hash=$sampleLegacyToken&t=1796270000&mid=m001&name=WorkPC&app_version=2.4.0",
        )
        assertNotNull(legacy)
        assertTrue(legacy!!.isLegacyRelayV1)
        assertEquals(sampleLegacyToken, legacy.passHash)
        assertEquals(1796270000L, legacy.timestamp)

        val future = OfficialLinkParser.parseOrNull(
            "https://zcode.z.ai/remote/v5/?sid=xyz987654321&app_version=5.0.0",
        )
        assertNotNull(future)
        assertEquals("v5", future!!.versionSegment)
    }

    @Test
    fun rejectsMalformedOrNonOfficialOrHalfAuthLinks() {
        assertNull(OfficialLinkParser.parseOrNull("http://zcode.z.ai/remote/v4?sid=a"))
        assertNull(OfficialLinkParser.parseOrNull("https://evil.example/remote/v4?sid=a"))
        assertNull(OfficialLinkParser.parseOrNull("https://zcode.z.ai/remote/v4?sid=a&t=1796270000")) // t without hash
        assertNull(OfficialLinkParser.parseOrNull("https://zcode.z.ai/remote/v4?sid=a&hash=deadbeef")) // hash without t
        assertNull(OfficialLinkParser.parseOrNull("https://zcode.z.ai/remote/v4?sid=a&hash=b&t=notanumber"))
        assertNull(OfficialLinkParser.parseOrNull("https://user:pass@zcode.z.ai/remote/v4?sid=a"))
        assertNull(OfficialLinkParser.parseOrNull("https://zcode.z.ai/remote/v4?sid=a&sid=b"))
        assertNull(OfficialLinkParser.parseOrNull("https://zcode.z.ai/remote/v4?sid=&sid=b"))
        assertNull(OfficialLinkParser.parseOrNull("https://zcode.z.ai/remote/v4?sid=a&hash=b&t=-1"))
        assertNull(OfficialLinkParser.parseOrNull("https://zcode.z.ai/remote/v3?sid=onlysid"))
    }

    @Test
    fun allowlistsBothChinaAndGlobalOAuthHostsStrictly() {
        assertTrue(OfficialLinkParser.isAllowedOAuthHost("zchat.z.ai"))
        assertTrue(OfficialLinkParser.isAllowedOAuthHost("chat.z.ai"))
        assertTrue(OfficialLinkParser.isAllowedOAuthHost("ZCHAT.Z.AI."))
        assertFalse(OfficialLinkParser.isAllowedOAuthHost("evil-zchat.z.ai"))
        assertFalse(OfficialLinkParser.isAllowedOAuthHost("zchat.z.ai.attacker.test"))
    }
}
