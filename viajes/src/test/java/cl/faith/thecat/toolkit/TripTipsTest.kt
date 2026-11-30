package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class TripTipsTest {
    /** Viaje sintético: [kmh] constante, altura según la distancia, máximo [limit]. */
    private fun trip(seconds: Int, limit: Int?, kmh: (Int) -> Double, elev: (Double) -> Double): List<TripTips.Sample> {
        var d = 0.0
        return (0 until seconds).map { t ->
            val v = kmh(t); d += v / 3.6
            TripTips.Sample(t * 1000L, v, elev(d), -33.0, -71.5, limit, "Ruta de prueba")
        }
    }

    @Test fun fastOnFlatRoadCostsExtra() {
        val tips = TripTips.analyze(trip(600, 100, { 120.0 }) { 0.0 })
        assertEquals(1, tips.size)
        val t = tips[0]
        assertEquals("ruta", t.kind); assertEquals(100, t.refKmh); assertEquals("máximo", t.refWhy)
        assertTrue("120 vs 100 en 20 km debería costar ~1 kWh: ${t.wh}", t.wh < -500 && t.wh > -2000)
    }

    @Test fun slowOnFlatRoadSaves() {
        val t = TripTips.analyze(trip(900, 100, { 85.0 }) { 0.0 }).single()
        assertTrue(t.wh > 200)
    }

    @Test fun noLimitNoFlatTip() {
        assertTrue(TripTips.analyze(trip(600, null, { 110.0 }) { 0.0 }).isEmpty())
    }

    /** Más lento que el máximo pero con tirones (tráfico): el gasto extra no es por la velocidad → sin tip. */
    @Test fun stopAndGoBelowLimitGivesNoExtraTip() {
        val jerky = TripTips.analyze(trip(400, 120, { t -> if (t % 40 < 20) 50.0 + t % 20 * 4 else 130.0 - t % 20 * 4 }) { 0.0 })
        assertTrue(jerky.none { it.avgKmh < it.refKmh && it.wh < 0 })
    }

    @Test fun cityIsIgnored() {
        assertTrue(TripTips.analyze(trip(900, 50, { if (it % 60 < 20) 0.0 else 40.0 }) { 0.0 }).isEmpty())
    }

    @Test fun downhill() {
        // 2 km al 6 %: frenar regenerando a 60 gasta algo MENOS que dejarlo correr a 100 (el aire se pierde entero,
        // la regeneración recupera ~63 %); la diferencia es chica
        val steep = { x: Double -> if (x < 1000) 200.0 else if (x < 3000) 200.0 - (x - 1000) * 0.06 else 80.0 }
        val slow = TripTips.analyze(trip(400, 100, { 60.0 }, steep)).first { it.kind == "bajada" }
        assertTrue(slow.wh > 0 && slow.wh < 300)
        assertEquals(3.4, Math.toDegrees(Math.atan(-slow.gradePct / 100)), 0.4)
        // 2 km al 2 %: solo llegaría a ~60; ir a 95 es acelerar en bajada → gasto extra
        val gentle = { x: Double -> if (x < 1000) 100.0 else if (x < 3000) 100.0 - (x - 1000) * 0.02 else 60.0 }
        val fast = TripTips.analyze(trip(250, 100, { 95.0 }, gentle)).first { it.kind == "bajada" }
        assertTrue(fast.wh < 0); assertTrue(fast.refKmh < 70)
    }

    @Test fun climbingSlowerThanSuggestedSaves() {
        val uphill = { x: Double -> if (x < 2000) x * 0.05 else 100.0 }
        val tips = TripTips.analyze(trip(200, 100, { 60.0 }, uphill))
        val up = tips.first { it.kind == "subida" }
        assertTrue(up.refKmh > 60); assertTrue(up.wh > 0)
    }

    /** Con viajes grabados reales (variables DEM_DIR y VIAJES_DIR): que no reviente y dé números razonables. */
    @Test fun realTrips() {
        val demDir = System.getenv("DEM_DIR"); val dir = System.getenv("VIAJES_DIR")
        assumeTrue(demDir != null && dir != null)
        val dem = Dem(File(demDir!!))
        for (f in File(dir!!).listFiles { x -> x.name.endsWith(".csv") }!!.sorted()) {
            val lines = f.readLines(); if (lines.size < 2) continue
            val h = lines[0].split(","); fun col(r: List<String>, k: String) = r.getOrNull(h.indexOf(k))?.toDoubleOrNull()
            val s = lines.drop(1).map { it.split(",") }.map { r ->
                val la = col(r, "lat"); val lo = col(r, "lon")
                TripTips.Sample((col(r, "utc") ?: 0.0).toLong() * 1000, col(r, "vel_gps_kmh"),
                    if (la != null && lo != null) dem.elevation(la, lo) else null, la, lo, 100, null)
            }
            val tips = TripTips.analyze(s)
            tips.forEach { println("${f.name}: ${it.kind} ${"%.1f".format(it.km)} km ${"%.1f".format(it.gradePct)} % " +
                "a ${"%.0f".format(it.avgKmh)} (ref ${it.refKmh} ${it.refWhy}) → ${"%.0f".format(it.wh)} Wh") }
            tips.forEach { assertTrue(abs(it.wh) < 5000) }
        }
    }

    private fun abs(x: Double) = kotlin.math.abs(x)
}
