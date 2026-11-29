package cl.faith.thecat.obd

import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Test

class ParseTest {
    private val fake = object : Transport {
        override val incoming = Channel<ByteArray>()
        override suspend fun write(bytes: ByteArray) {}
        override fun close() {}
    }
    private val elm = Elm(fake) {}

    @Test fun singleFrame11bit() {
        val r = elm.parse("7E8 06 41 00 BE 3F A8 13 00\n7EA 03 41 0D 37 AA AA")
        assertEquals(2, r.size)
        assertEquals("7E8", r[0].header)
        assertEquals("41 00 BE 3F A8 13", r[0].hex)
        assertEquals("41 0D 37", r[1].hex)
    }

    @Test fun multiFrameVin() {
        val resp = """
            7E8 10 14 49 02 01 4C 4A 31
            7E8 21 32 33 34 35 36 37 38
            7E8 22 39 30 31 32 33 34 35
        """.trimIndent()
        val r = elm.parse(resp)
        assertEquals(1, r.size)
        assertEquals(20, r[0].data.size)
        assertEquals("I..LJ1234567890123", r[0].ascii.take(18))
    }

    @Test fun header29bitAndNoise() {
        val r = elm.parse("SEARCHING...\n18 DA F1 10 03 7F 22 31\nNO DATA")
        assertEquals(1, r.size)
        assertEquals("18DAF110", r[0].header)
        assertEquals("7F 22 31", r[0].hex)
    }

    @Test fun decoders() {
        assertEquals("55 km/h", Explorer.decode01(0x0D, intArrayOf(55)))
        assertEquals("1234.5 km", Explorer.decode01(0xA6, intArrayOf(0, 0, 0x30, 0x39))!!.replace(",", "."))
        assertEquals("80.0 %", Explorer.decode01(0x2F, intArrayOf(204))!!.replace(",", "."))
    }
}
