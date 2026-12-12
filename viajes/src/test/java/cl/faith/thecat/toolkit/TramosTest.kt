package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TramosTest {
    /** Tipo Santos Ossa: 2 km al 6 % con máxima 60, 2 km al 3 % con máxima 100, luego 2 km plano. */
    private fun santosOssa(): Pair<List<Pair<Double, Double>>, List<Pair<Double, Int?>>> {
        val p = ArrayList<Pair<Double, Double>>(); var h = 0.0
        var x = 0.0
        while (x <= 6000) {
            p += x to h
            h += when { x < 2000 -> 0.06; x < 4000 -> 0.04; else -> 0.0 } * 25
            x += 25
        }
        val l = (0..60).map { it * 100.0 to (if (it * 100.0 < 2000) 60 else 100) }
        return p to l
    }

    @Test fun tramosSantosOssa() {
        val (p, l) = santosOssa()
        val segs = Tramos.segments(p, l, 0.0)
        println(segs.joinToString("\n") { "${it.start.toInt()}-${it.end.toInt()} m: ${it.kmh} (máx ${it.limit}, ${"%.1f".format(it.gradePct)} %)" })
        val h = Tramos.hints(segs)
        println(h)
        assertEquals(3, h.size)
        assertTrue(h[0].kmh <= 60); assertTrue(h[1].kmh in 70..95); assertEquals(102, h[2].kmh)
    }

    @Test fun bajadas() { for (g in listOf(-3.0, -4.0, -5.0, -6.0, -8.0, -10.0)) println("bajada $g %: " + SpeedHints.coastKmh(g)) }

    @Test fun numeros() { for (g in listOf(2.0, 3.0, 4.0, 5.0, 6.0, 8.0)) println("subida $g %: " + Tramos.target(g, 120, 0.0)) }

    @Test fun planoSinNada() {
        val p = (0..160).map { it * 25.0 to 100.0 }
        assertTrue(Tramos.compute(p, emptyList(), 0.0).isEmpty())
    }
}
