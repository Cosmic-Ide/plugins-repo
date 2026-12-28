package org.cosmicide.plugins.vnc.rfb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RfbClientTest {

    @Test
    fun `encodeUnicodeKeysym encodes control ascii and unicode correctly`() {
        assertEquals(0xFF0D, RfbClient.encodeUnicodeKeysym('\n'))
        assertEquals(0xFF0D, RfbClient.encodeUnicodeKeysym('\r'))
        assertEquals(0xFF08, RfbClient.encodeUnicodeKeysym('\b'))
        assertEquals(0xFF09, RfbClient.encodeUnicodeKeysym('\t'))
        assertEquals('A'.code, RfbClient.encodeUnicodeKeysym('A'))
        assertEquals('é'.code, RfbClient.encodeUnicodeKeysym('é'))
        assertEquals(0x01000000 or '€'.code, RfbClient.encodeUnicodeKeysym('€'))
    }

    @Test
    fun `isValidRect rejects out of bounds negative and overflowing rectangles`() {
        assertTrue(RfbClient.isValidRect(0, 0, 800, 600, 800, 600))
        assertTrue(RfbClient.isValidRect(100, 100, 200, 200, 800, 600))
        assertFalse(RfbClient.isValidRect(-1, 0, 10, 10, 800, 600))
        assertFalse(RfbClient.isValidRect(0, 0, 0, 10, 800, 600))
        assertFalse(RfbClient.isValidRect(700, 0, 200, 10, 800, 600))
        assertFalse(RfbClient.isValidRect(0, 500, 10, 200, 800, 600))
        assertFalse(RfbClient.isValidRect(Int.MAX_VALUE, 0, 10, 10, 800, 600))
        assertFalse(RfbClient.isValidRect(0, 0, 10, 10, 0, 0))
    }
}
