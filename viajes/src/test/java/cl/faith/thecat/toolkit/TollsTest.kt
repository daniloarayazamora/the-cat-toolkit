package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class TollsTest {
    private fun ms(s: String) = LocalDateTime.parse(s).atZone(ZoneId.of("America/Santiago")).toInstant().toEpochMilli()

    /** Recta de A a B, un punto por segundo durante [secs]. */
    private fun line(t0: Long, a: Pair<Double, Double>, b: Pair<Double, Double>, secs: Int) = (0..secs).map { i ->
        val f = i.toDouble() / secs
        TripTips.Sample(t0 + i * 1000L, 90.0, null, a.first + (b.first - a.first) * f, a.second + (b.second - a.second) * f, null, null)
    }

    @Test fun troncalQuillotaTowardAndes() {
        // De Villa Alemana hacia Quillota por la Ruta 60 CH, un martes de 2026
        val c = Tolls.detect(line(ms("2026-03-10T10:00:00"), -32.97 to -71.3100, -32.89994 to -71.2666, 400))
        assertEquals(1, c.size)
        assertEquals("Troncal Quillota", c[0].plaza.name); assertEquals(5350, c[0].pesos); assertTrue(c[0].towardAndes)
    }

    /** En vivo: el cobro sale apenas se aleja de la caseta, igual que el cálculo con el viaje completo. */
    @Test fun liveMatchesBatch() {
        val pts = line(ms("2026-03-10T10:00:00"), -32.97 to -71.3100, -32.89994 to -71.2666, 400)
        val live = Tolls.Live()
        val firstAt = pts.indexOfFirst { live.feed(it) != null }
        assertTrue("avisó en el punto " + firstAt, firstAt in 200..260)   // pasa la caseta a los ~200 s
        assertEquals(Tolls.detect(pts).map { it.plaza.name to it.pesos }, live.charges.map { it.plaza.name to it.pesos })
        assertTrue(live.charges[0].towardAndes)
    }

    /** Aviso 2 km antes solo si la plaza está en el camino que viene. */
    @Test fun warnsOnlyIfOnTheRoadAhead() {
        val q = Tolls.PLAZAS.first { it.name == "Troncal Quillota" }
        // Camino recto que pasa por la caseta a 2 km
        val onRoad = (0..160).map { i -> val d = i * 25.0; Triple(d, q.lat + (d - 2000) / 111_000 * 0.7, q.lon + (d - 2000) / 93_000 * 0.7) }
        val (p, m) = Tolls.upcoming(onRoad, true)!!
        assertEquals("Troncal Quillota", p.name); assertEquals(2000.0, m, 80.0)
        // Camino paralelo a 1 km: nada
        assertEquals(null, Tolls.upcoming(onRoad.map { Triple(it.first, it.second, it.third + 0.011) }, true))
        // Ya a 500 m: tampoco (el aviso es antes)
        assertEquals(null, Tolls.upcoming(onRoad.map { Triple(it.first - 1500, it.second, it.third) }.filter { it.first >= 0 }, true))
        assertTrue(Tolls.warning(p, m, ms("2026-03-10T10:00:00"), -32.95, -71.30).startsWith("Peaje Troncal Quillota en 2 kilómetros: 5350 pesos"))
        assertEquals("Peaje Las Vegas en 2 kilómetros, con TAG.", Tolls.warning(Tolls.PLAZAS.first { it.name == "Las Vegas" }, 2100.0, 0, -32.8, -71.0))
    }

    @Test fun farFromPlazaNoCharge() {
        assertTrue(Tolls.detect(line(ms("2026-03-10T10:00:00"), -33.02 to -71.55, -33.05 to -71.60, 300)).isEmpty())
    }

    @Test fun peakRules() {
        // Víspera del fin de semana largo de Fiestas Patrias 2025, de noche hacia Viña: punta
        assertTrue(Tolls.peak60(LocalDateTime.parse("2025-09-17T20:54"), towardAndes = false))
        assertFalse(Tolls.peak60(LocalDateTime.parse("2025-09-17T20:54"), towardAndes = true))
        // Domingo de temporada baja hacia Los Andes 17-19: punta; a las 19:30 ya no
        assertTrue(Tolls.peak60(LocalDateTime.parse("2026-05-10T18:00"), towardAndes = true))
        assertFalse(Tolls.peak60(LocalDateTime.parse("2026-05-10T19:30"), towardAndes = true))
        // Temporada alta: viernes 19:00 hacia Viña punta; martes no
        assertTrue(Tolls.peak60(LocalDateTime.parse("2026-01-16T19:00"), towardAndes = false))
        assertFalse(Tolls.peak60(LocalDateTime.parse("2026-01-13T19:00"), towardAndes = false))
        assertEquals(3450 to "punta", Tolls.fare("Panquehue", LocalDateTime.parse("2026-01-16T19:00"), false))
        assertEquals(2800 to "plana", Tolls.fare("Las Vegas", LocalDateTime.parse("2025-12-01T12:00"), true))
    }
}
