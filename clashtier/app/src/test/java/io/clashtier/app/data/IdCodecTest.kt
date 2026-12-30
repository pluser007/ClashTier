package io.clashtier.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IdCodecTest {
    @Test
    fun hexRoundTripForHighBitId() {
        val id = 0x9a3f12bc84e5d701UL.toLong()
        assertEquals("9a3f12bc84e5d701", IdCodec.toHex(id))
        assertEquals(id, IdCodec.parse("9a3f12bc84e5d701"))
        assertEquals(id, IdCodec.parse("9A3F12BC84E5D701"))
        assertEquals(id, IdCodec.parse("0x9a3f12bc84e5d701"))
    }

    @Test
    fun parsesLegacySignedDecimal() {
        val id = 0x9a3f12bc84e5d701UL.toLong()
        assertEquals(id, IdCodec.parse("-7332121067443071231"))
        assertEquals(id, IdCodec.parse(" -7332121067443071231 "))
    }

    @Test
    fun parsesLegacyPositiveDecimalAndSmallHex() {
        assertEquals(0x1234L, IdCodec.parse("4660"))
        assertEquals(0x1aL, IdCodec.parse("1a"))
        assertEquals(0x1aL, IdCodec.parse("0x1a"))
    }

    @Test
    fun rejectsGarbage() {
        assertNull(IdCodec.parse(""))
        assertNull(IdCodec.parse("   "))
        assertNull(IdCodec.parse("-"))
        assertNull(IdCodec.parse("zzzz"))
    }
}
