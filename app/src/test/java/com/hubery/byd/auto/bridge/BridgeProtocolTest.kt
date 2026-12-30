package com.hubery.byd.auto.bridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeProtocolTest {

    @Test
    fun `base64 round trip preserves unicode spaces and newlines`() {
        val samples = listOf(
            "",
            "java.lang.SecurityException: [getInt] permission deny!",
            "中文 message with spaces\tand tab",
            "line1\nline2",
            "UPPER/lower+plus=equal"
        )
        for (sample in samples) {
            val encoded = BridgeProtocol.b64(sample)
            assertEquals(false, encoded.contains(" ") || encoded.contains("\n"))
            assertEquals(sample, BridgeProtocol.unb64(encoded))
        }
    }

    @Test
    fun `invalid base64 decodes to empty string instead of throwing`() {
        assertEquals("", BridgeProtocol.unb64("!!!not-base64***"))
        assertEquals("", BridgeProtocol.unb64(null))
        
    }

    @Test
    fun `byte array helpers encode null as dash and round trip data`() {
        assertEquals("-", BridgeProtocol.b64Bytes(null))
        assertNull(BridgeProtocol.unb64Bytes("-"))
        assertNull(BridgeProtocol.unb64Bytes("bad***"))
        val data = byteArrayOf(0, 1, -1, 127, -128)
        assertArrayEquals(data, BridgeProtocol.unb64Bytes(BridgeProtocol.b64Bytes(data)))
    }

    @Test
    fun `number parsing falls back on malformed input`() {
        assertEquals(42, BridgeProtocol.parseInt(" 42 ", -1))
        assertEquals(-1, BridgeProtocol.parseInt("abc", -1))
        assertEquals(7L, BridgeProtocol.parseLong("7", 0L))
        assertEquals(0L, BridgeProtocol.parseLong(null, 0L))
    }
}
