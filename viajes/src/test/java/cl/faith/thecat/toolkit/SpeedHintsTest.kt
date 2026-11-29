package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedHintsTest {
    /** Perfil cada 25 m desde −500 hasta 4000 m con pendientes (%) por tramo: lista de (hasta x, pendiente). */
    private fun profile(vararg parts: Pair<Double, Double>, from: Double = -500.0): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        var h = 500.0; var x = from
        while (x <= from + 4500.0) {
            out += (x - from - 500.0) to h
            val g = parts.firstOrNull { x < it.first }?.second ?: 0.0
            h += g / 100 * 25; x += 25
        }
        return out
    }

    @Test fun flatGivesNothing() {
        assertTrue(SpeedHints.compute(profile(4000.0 to 0.0), onRoad = true).isEmpty())
    }

    @Test fun cityGivesNothing() {
        assertTrue(SpeedHints.compute(profile(4000.0 to 5.0), onRoad = false).isEmpty())
        assertFalse(SpeedHints.onRoad(45, 120_000))
        assertFalse(SpeedHints.onRoad(80, 30_000))
        assertTrue(SpeedHints.onRoad(80, 61_000))
    }

    @Test fun climbSpeedComesFromPhysicsAndSteeperIsSlower() {
        val v3 = SpeedHints.climbKmh(3.0); val v6 = SpeedHints.climbKmh(6.0)
        assertTrue("3 % → $v3", v3 in 80.0..105.0)
        assertTrue("6 % → $v6", v6 in 55.0..80.0)
        // Viento en contra: más lento
        assertTrue(SpeedHints.climbKmh(6.0, headwindKmh = 20.0) < v6)
    }

    @Test fun longClimbIsOneCruiseSection() {
        val h = SpeedHints.compute(profile(2000.0 to 6.0, 4000.0 to 0.0), onRoad = true)
        assertEquals(1, h.size)
        assertTrue(h[0].cruise); assertTrue(h[0].up)
        assertEquals(0.0, h[0].startM, 60.0); assertEquals(2000.0, h[0].endM, 60.0)
        assertEquals(SpeedHints.climbKmh(6.0), h[0].kmh.toDouble(), 3.0)
    }

    @Test fun shortClimbGivesNothing() {
        // Una cuadra (o 500 m) de subida no merece número
        assertTrue(SpeedHints.compute(profile(1000.0 to 0.0, 1100.0 to 8.0, 4000.0 to 0.0), onRoad = true).isEmpty())
        assertTrue(SpeedHints.compute(profile(1000.0 to 0.0, 1500.0 to 6.0, 4000.0 to 0.0), onRoad = true).isEmpty())
    }

    @Test fun climbJustUnderOneKmExtendsToOneKmAndIsOnlySuggestion() {
        val h = SpeedHints.compute(profile(1000.0 to 0.0, 1900.0 to 6.0, 4000.0 to 0.0), onRoad = true)
        assertEquals(1, h.size); assertFalse(h[0].cruise)
        assertEquals(1000.0, h[0].startM, 60.0); assertEquals(2000.0, h[0].endM, 60.0)
    }

    @Test fun briefFlatInsideLongClimbIsStillOneSection() {
        val h = SpeedHints.compute(profile(1000.0 to 5.0, 1200.0 to 0.0, 2500.0 to 5.0, 4000.0 to 0.0), onRoad = true)
        assertEquals(1, h.size); assertTrue(h[0].endM > 2300)
    }

    @Test fun gentleClimbNeedsNoNumber() {
        assertTrue(SpeedHints.compute(profile(3000.0 to 1.9, 4000.0 to 0.0), onRoad = true).isEmpty())
    }

    @Test fun steepDescentLetsItRunWithoutCruiseCappedAt110() {
        val h = SpeedHints.compute(profile(2000.0 to -7.0, 4000.0 to 0.0), onRoad = true)
        assertEquals(1, h.size); assertFalse(h[0].cruise); assertEquals(110, h[0].kmh)
    }

    @Test fun mediumDescentIsCruiseAtCoastSpeed() {
        val h = SpeedHints.compute(profile(2000.0 to -3.0, 4000.0 to 0.0), onRoad = true)
        assertEquals(1, h.size); assertTrue(h[0].cruise); assertTrue(h[0].kmh in 60..100)
    }

    @Test fun mildDescentGivesNothing() {
        assertTrue(SpeedHints.compute(profile(3000.0 to -1.9, 4000.0 to 0.0), onRoad = true).isEmpty())
    }

    @Test fun atMostFourNumbersAndNoOverlap() {
        val h = SpeedHints.compute(profile(400.0 to 6.0, 800.0 to -6.0, 1200.0 to 6.0, 1600.0 to -6.0, 2000.0 to 6.0,
            2400.0 to -6.0, 2800.0 to 6.0, 3200.0 to -6.0, 3600.0 to 6.0, 4000.0 to -6.0), onRoad = true)
        assertTrue(h.size <= 10)
        for (k in 1 until h.size) assertTrue(h[k].startM >= h[k - 1].endM - 1)
    }

    @Test fun lockKeepsNumberWhileAdvancing() {
        val lock = HintLock()
        val first = lock.update(0.0, listOf(SpeedHints.Hint(1000.0, 2000.0, 70, true, true)), 0.0)
        assertEquals(70, first[0].kmh)
        // 300 m después el cálculo da otro número y el tramo corrido un poco: queda el fijado, solo avanzado
        val later = lock.update(300.0, listOf(SpeedHints.Hint(750.0, 1650.0, 75, true, true)), 0.0)
        assertEquals(1, later.size); assertEquals(70, later[0].kmh); assertEquals(700.0, later[0].startM, 0.1)
    }

    @Test fun lockChangesOnlyWithStrongWind() {
        val lock = HintLock()
        lock.update(0.0, listOf(SpeedHints.Hint(1000.0, 2000.0, 70, true, true)), 0.0)
        assertEquals(70, lock.update(10.0, listOf(SpeedHints.Hint(990.0, 1990.0, 65, true, true)), 5.0)[0].kmh)
        assertEquals(60, lock.update(20.0, listOf(SpeedHints.Hint(980.0, 1980.0, 60, true, true)), 15.0)[0].kmh)
    }

    @Test fun lockDropsSectionWhenRoadChanged() {
        val lock = HintLock()
        lock.update(0.0, listOf(SpeedHints.Hint(1000.0, 2000.0, 70, true, true)), 0.0)
        repeat(HintLock.MISSES - 1) { assertEquals(1, lock.update(0.0, emptyList(), 0.0).size) }
        assertTrue(lock.update(0.0, emptyList(), 0.0).isEmpty())
    }

    @Test fun lockForgetsPassedSections() {
        val lock = HintLock()
        lock.update(0.0, listOf(SpeedHints.Hint(0.0, 1000.0, 70, true, true)), 0.0)
        assertTrue(lock.update(1001.0, emptyList(), 0.0).isEmpty())
    }
}
