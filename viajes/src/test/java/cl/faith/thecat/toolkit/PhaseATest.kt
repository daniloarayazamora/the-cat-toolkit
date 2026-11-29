package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Test

class PhaseATest {
    @Test fun decodesPhaseA() {
        // 228,5 V · 9,870 A · 2255 W
        val b = byteArrayOf(0x08, 0xED.toByte(), 0x00, 0x26, 0x8E.toByte(), 0x00, 0x08, 0xCF.toByte())
        val p = PhaseA.decode(java.util.Base64.getEncoder().encodeToString(b))!!
        assertEquals(228.5, p.volts, 0.01)
        assertEquals(9.87, p.amps, 0.001)
        assertEquals(2255, p.watts)
        assertEquals(0.0, PhaseA.decode("AAAAAAAAAAA=")!!.volts, 0.0)
    }
}
