package cl.faith.thecat.eye

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashParserTest {
    /** Líneas como las del tablero de la foto (alto aproximado en píxeles). */
    private val photo = listOf(
        TextLine("P", 40), TextLine("0", 130), TextLine("km/h", 35),
        TextLine("Power", 25), TextLine("0", 18), TextLine("100%", 18), TextLine("Charge", 25),
        TextLine("It will take 575 minutes to fill it up", 25),
        TextLine("ODO 45078km", 25), TextLine("19:13", 25), TextLine("51%", 25), TextLine("151km", 25),
    )

    @Test fun readsDashboardPhoto() {
        val r = DashParser.parse(photo)
        assertEquals(51, r.soc)
        assertEquals(0, r.speed)
        assertEquals(45078, r.odometer)
        assertEquals(151, r.range)
        assertTrue(r.charging)
    }

    @Test fun ignoresFixed100Label() {
        val r = DashParser.parse(photo.filter { it.text != "51%" })
        assertNull(r.soc)
        assertEquals(100, DashParser.parse(photo.map { if (it.text == "51%") TextLine("100%", 25) else it }).soc)
    }

    @Test fun ocrQuirks() {
        val r = DashParser.parse(listOf(TextLine("0D0 45078 km", 25), TextLine("51 %", 25), TextLine("82", 120), TextLine("km/h", 30)))
        assertEquals(45078, r.odometer)
        assertEquals(51, r.soc)
        assertEquals(82, r.speed)
        assertNull(r.range)
    }

    @Test fun stabilizerNeedsRepeats() {
        val s = Stabilizer()
        assertNull(s.push("soc", 51, 2))
        assertNull(s.push("soc", 51, 2))
        assertEquals(51, s.push("soc", 51, 2))
        // Una lectura errónea suelta no cambia el valor
        assertEquals(51, s.push("soc", 81, 2))
        assertEquals(51, s.push("soc", 50, 2))
        // Un salto grande necesita las 5 lecturas iguales
        repeat(4) { assertEquals(51, s.push("soc", 31, 2)) }
        assertEquals(31, s.push("soc", 31, 2))
    }
}
