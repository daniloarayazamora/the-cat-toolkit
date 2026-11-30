package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Test

class DashParserTest {
    private fun soc(vararg t: String) = DashParser.parse(t.map { TextLine(it, 20) }).soc

    @Test fun jac() = assertEquals(51, soc("ODO 45078km", "51%", "100%"))

    /** Tablero de una amiga: números de segmentos, el lector separa "6 1%"; "2 18km" y "VIAJE A 2342.0 km" no confunden. */
    @Test fun segmentDigits() {
        assertEquals(61, soc("12:10", "VIAJE A 2342.0 km", "6 1%", "2 18km"))
        assertEquals(61, soc("6 1 %"))
        assertEquals(7, soc("7%"))
        assertEquals(100, soc("10 0%", "100%"))
    }
}
