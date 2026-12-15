package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cinta de tramos (15-dic): continua, tramos ≥ 1 km, y nada nuevo aparece dentro de la pantalla. */
class CintaTest {
    // Camino recto al norte, 20 km: plano, subida de 2 km al 6 %, plano, bajada de 1,5 km al 5 %, plano
    private fun alt(x: Double) = when {
        x < 5_000 -> 0.0
        x < 7_000 -> (x - 5_000) * 0.06
        x < 11_000 -> 120.0
        x < 12_500 -> 120 - (x - 11_000) * 0.05
        else -> 45.0
    }
    private fun latAt(x: Double) = -33.0 + x / 110_540.0

    @Test fun conveyor() {
        val cinta = Cinta()
        val seen = HashMap<Int, Int>()                      // inicio absoluto redondeado → número al verlo por primera vez
        val ends = HashMap<Int, Double>()                   // → fin absoluto desde que el fin entró en pantalla
        var odo = 0.0
        var prevVisible = emptySet<Long>()
        while (odo < 14_000) {
            val ahead = (0..(Horizon.CALC_M / 25).toInt()).map { i -> val d = i * 25.0; Triple(d, latAt(odo + d), -71.0) }
            val profile = (-20..(Horizon.CALC_M / 25).toInt()).map { i -> val d = i * 25.0; d to alt(odo + d) }
            val segs = Tramos.segments(profile, emptyList(), 0.0)
            val hints = cinta.update(odo, segs, ahead, profile.last().first, 0.0)
            // Continua desde el auto y cada tramo ≥ 1 km (salvo el primero, que empieza donde partió)
            for (k in 1 until hints.size) assertEquals(hints[k - 1].endM, hints[k].startM, 0.5)
            hints.drop(1).forEach { assertTrue("tramo corto ${it.startM}–${it.endM}", it.endM - it.startM >= 999) }
            // Lo que está en pantalla ya estaba en la cinta antes y no cambió
            val visible = hints.filter { it.startM < Horizon.AHEAD_M && it.startM > 100 }
            for (h in visible) {
                val key = Math.round((odo + h.startM) / 10).toInt()
                val first = seen[key]
                if (first == null) {
                    assertTrue("número nuevo dentro de la pantalla a ${h.startM} m", odo < 50 || h.startM > Horizon.AHEAD_M - 60)
                    seen[key] = h.kmh
                } else assertEquals(first, h.kmh)
                if (h.endM < Horizon.AHEAD_M - 60) ends[key]?.let { assertEquals(it, odo + h.endM, 1.0) } ?: run { ends[key] = odo + h.endM }
            }
            odo += 30.0
        }
        assertTrue(seen.values.distinct().size >= 2)
    }
}

class CrucesTest {
    @Test fun perpendicularOnly() {
        val path = (0..80).map { i -> val d = i * 25.0; Triple(d, -33.0 + d / 110_540.0, -71.0) }   // al norte, 2 km
        val kx = 111_320.0 * Math.cos(Math.toRadians(-33.0))
        fun lat(m: Double) = -33.0 + m / 110_540.0
        val roads = listOf(
            // Perpendicular a 500 m
            SpeedLimits.Road(1, "residential", null, "A", false, listOf(lat(500.0) to -71.0 - 100 / kx, lat(500.0) to -71.0 + 100 / kx)),
            // Empalme casi paralelo (20°) a 1 km: no cuenta
            SpeedLimits.Road(2, "residential", null, "B", false, listOf(lat(950.0) to -71.0 - 20 / kx, lat(1_050.0) to -71.0 + 16 / kx)),
            // Peatonal a 1,5 km: no cuenta
            SpeedLimits.Road(3, "footway", null, null, false, listOf(lat(1_500.0) to -71.0 - 50 / kx, lat(1_500.0) to -71.0 + 50 / kx)))
        val c = Cruces.crossings(roads, path)
        assertEquals(1, c.size)
        assertEquals(lat(500.0), c[0].first, 1e-5)
    }
}

class TuVelocidadTest {
    private fun flat(theoryGrade: Double = 0.0): Cinta {
        val c = Cinta()
        val ahead = (0..240).map { i -> val d = i * 25.0; Triple(d, -33.0 + d / 110_540.0, -71.0) }
        val prof = (0..240).map { i -> val d = i * 25.0; d to d * theoryGrade / 100 }
        c.update(0.0, Tramos.segments(prof, emptyList(), 0.0), ahead, 6_000.0, 0.0)
        return c
    }
    private fun shown(c: Cinta) = c.update(0.0, emptyList(), (0..240).map { i -> val d = i * 25.0; Triple(d, -33.0 + d / 110_540.0, -71.0) }, 6_000.0, 0.0).first().kmh
    private fun drive(c: Cinta, from: Long, secs: Int, kmh: Double): Long { var t = from; repeat(secs) { c.noteSpeed(t, kmh, 10.0, 0.0); t += 1_000 }; return t }

    @Test fun adoptsCloseAndKeepsFar() {
        // Plano: teórica 102. A 99 pareja → 99; a 80 → vuelve a 102 (ir a 102 cuesta mucho más que a 80, pero es la teórica)
        val c = flat()
        assertEquals(102, shown(c))
        var t = drive(c, 0, 5, 99.0); assertEquals(102, shown(c))        // aún no es pareja 10 s
        t = drive(c, t, 8, 99.0); assertEquals(99, shown(c))
        t = drive(c, t, 4, 80.0); assertEquals(99, shown(c))              // frenazo corto: nada
        t = drive(c, t, 12, 80.0); assertEquals(102, shown(c))
        // Sobre el tope: nunca
        t = drive(c, t, 12, 108.0); assertEquals(102, shown(c))
        // Histéresis: 100 entra (≤ 5 %); 98 sigue y queda 100 (se movió < 3 km/h); 95,5 sale (> 8 %)
        t = drive(c, t, 12, 100.0); assertEquals(100, shown(c))
        t = drive(c, t, 12, 98.0); assertEquals(100, shown(c))
        drive(c, t, 12, 95.5); assertEquals(102, shown(c))
        assertTrue(Cinta.extraRel(97.0, 102.0, 0.0, 0.0) in 0.05..0.08)
    }
}
