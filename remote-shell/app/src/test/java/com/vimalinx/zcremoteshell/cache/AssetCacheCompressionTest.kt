package com.vimalinx.zcremoteshell.cache

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

class AssetCacheCompressionTest {
    @Test
    fun compressesTextAndJsPayloadsWithLosslessRoundTrip() {
        val sampleJs = buildString {
            repeat(400) { idx ->
                append("export function renderModule$idx(state){return state.items.map(x=>x.title+$idx);}\n")
            }
        }.toByteArray(StandardCharsets.UTF_8)

        val (stored, gzipped) = AssetCacheEngine.compressForDiskIfWorthwhile(sampleJs, "text/javascript")
        assertTrue(gzipped)
        assertTrue("Expected >60% size reduction", stored.size < sampleJs.size * 0.4)

        val restored = GZIPInputStream(ByteArrayInputStream(stored)).use { it.readBytes() }
        assertArrayEquals(sampleJs, restored)
    }

    @Test
    fun skipsCompressionForAlreadyCompressedBinaryFormatsAndTinyFiles() {
        val fakeWoff2 = ByteArray(8192) { (it * 31).toByte() }
        val (storedFont, gzippedFont) = AssetCacheEngine.compressForDiskIfWorthwhile(fakeWoff2, "font/woff2")
        assertFalse(gzippedFont)
        assertArrayEquals(fakeWoff2, storedFont)

        val tinyJs = "console.log(1);".toByteArray(StandardCharsets.UTF_8)
        val (storedTiny, gzippedTiny) = AssetCacheEngine.compressForDiskIfWorthwhile(tinyJs, "application/javascript")
        assertFalse(gzippedTiny)
        assertArrayEquals(tinyJs, storedTiny)
    }
}
