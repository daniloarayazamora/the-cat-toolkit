package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoachingTest {
    /** Recorre una bajada de 4 % durante 1 km. [speedAt] da la velocidad (m/s) según el segundo. */
    private fun downhill(tr: SavingsTracker, speedAt: (Int) -> Double, accel: Double) {
        var d = 0.0; var s = 0
        tr.update(0, Terrain.PLANO, speedAt(0), 0.0, 0.0)
        while (d < 1000) { val v = speedAt(s); tr.update(1000L + s * 1000L, Terrain.BAJADA, v, accel, -4.0); d += v; s++ }
        tr.update(1000L + s * 1000L, Terrain.PLANO, speedAt(s), 0.0, 0.0)
    }

    @Test fun cruiseOnDownhillIsNotFollowed() {
        val tr = SavingsTracker()
        downhill(tr, { 80 / 3.6 }, 0.0)   // velocidad fija: el auto frena para mantenerla
        assertEquals(1, tr.notFollowedCount)
        assertEquals(11.0, tr.missedWh, 3.0)  // ≈ 114 N · 1000 m · 37 % ≈ 11,7 Wh
    }

    @Test fun lettingSpeedRiseIsFollowed() {
        val tr = SavingsTracker()
        downhill(tr, { s -> minOf(80 / 3.6 + 0.25 * s, 100 / 3.6) }, 0.25)  // deja que suba
        assertEquals(1, tr.followedCount)
        assertTrue(tr.savedWh > 5)
    }

    @Test fun uphillSlowingDownIsFollowed() {
        val tr = SavingsTracker()
        tr.update(0, Terrain.PLANO, 25.0, 0.0, 0.0)
        for (s in 1..40) tr.update(s * 1000L, Terrain.SUBIDA, 25.0 - s * 0.08, -0.08, 4.0)
        tr.update(41_000, Terrain.PLANO, 21.8, 0.0, 0.0)
        assertEquals(1, tr.followedCount)
        assertTrue(tr.savedWh > 1)
    }

    @Test fun cruiseDetector() {
        val c = CruiseDetector()
        for (s in 0..20) c.push(s * 1000L, 90 + (s % 2))
        assertTrue(c.active)
        val foot = CruiseDetector()
        for (s in 0..20) foot.push(s * 1000L, 88 + (s % 4))
        assertFalse(foot.active)
    }

    @Test fun terrainShapes() {
        val flat = (0..100).map { it * 10.0 to 0.0 }
        assertTrue(TerrainShape.steadyFlat(flat))
        assertEquals("Terreno parejo: buen momento para crucero", TerrainShape.cruiseAdvice(Terrain.PLANO, false, 80, 0.0, flat))
        val waves = (0..100).map { it * 10.0 to 6 * kotlin.math.sin(it / 8.0) }
        assertTrue(TerrainShape.rolling(waves))
        assertEquals("Terreno ondulado: mejor sin crucero", TerrainShape.cruiseAdvice(Terrain.SUBIDA, true, 80, 2.0, waves))
        assertEquals("Crucero: súbelo o suéltalo en esta bajada", TerrainShape.cruiseAdvice(Terrain.BAJADA, true, 70, -4.0, flat))
        assertNull(TerrainShape.cruiseAdvice(Terrain.PLANO, true, 80, 0.0, flat))
    }
}
