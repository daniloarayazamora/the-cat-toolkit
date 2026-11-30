package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GasolineTest {
    private fun kml(v: List<Double>, g: List<Double>? = null) = Gasoline.km(v) / Gasoline.liters(v, g)

    @Test fun reproducesOfficialFigures() {
        val (ece, eudc) = Gasoline.nedc()
        assertEquals(15.2, kml(ece), 0.05)
        assertEquals(24.4, kml(eudc), 0.05)
        assertEquals(20.0, kml(ece + eudc), 0.2)          // el mixto oficial sale solo
    }

    @Test fun cityStopsCostMoreThanSteadyRoad() {
        val stopGo = List(20) { List(10) { 0.0 } + (1..10).map { it * 4.0 } + List(10) { 40.0 } + (9 downTo 0).map { it * 4.0 } }.flatten()
        val steady = List(1200) { 80.0 }
        assertTrue(kml(stopGo) < 16); assertTrue(kml(steady) > 25)
    }

    @Test fun climbingCostsAndDescendingDoesNotRefund() {
        val v = List(600) { 60.0 }
        val up = kml(v, List(600) { 0.05 }); val down = kml(v, List(600) { -0.05 }); val flat = kml(v)
        assertTrue(up < flat)
        // Subir y bajar lo mismo gasta más que el plano: la bencina no regenera
        val litersUpDown = Gasoline.liters(v, List(600) { 0.05 }) + Gasoline.liters(v, List(600) { -0.05 })
        assertTrue(litersUpDown > 2 * Gasoline.liters(v))
        assertTrue(down > flat)
    }

    @Test fun meterMatchesBatchOnCleanSignal() {
        val (ece, _) = Gasoline.nedc()
        val m = Gasoline.Meter(); ece.forEach { m.feed(it, null) }
        assertEquals(Gasoline.liters(ece), m.liters, Gasoline.liters(ece) * 0.08)
    }
}
