package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class HorizonTest {
    /** Terreno de mentira: la altura sube 5 m por cada 0,001° de latitud hacia el norte. */
    private val slope = { la: Double, _: Double -> (la + 33.0) * 5_000 }

    @Test fun backIsNegativeAndAheadPositive() {
        val back = (0..30).map { i -> Triple(i * 25.0, -33.0 + i * 0.000225, -71.6) }      // ~750 m hacia el norte
        val now = back.last()
        val ahead = (0..160).map { i -> Triple(i * 25.0, now.second + i * 0.000225, -71.6) }
        val h = Horizon.build(back, ahead, slope)!!
        assertTrue(h.first().first >= -Horizon.BACK_M)
        assertTrue(h.last().first <= Horizon.AHEAD_M)
        assertTrue(h.any { it.first < 0 } && h.any { it.first > 0 })
        // Sube parejo (~4,5 %): todo el tramo es subida
        assertEquals(Terrain.SUBIDA, Horizon.terrainBetween(h[h.size / 2], h[h.size / 2 + 1]))
        val (up, down) = Horizon.climbAhead(h)
        assertTrue("subida $up", up > 100)
        assertEquals(0.0, down, 0.01)
    }

    @Test fun segmentColorsIgnoreSmallBumps() {
        // Plano con un saltito de 1 m en 25 m (4 %): no debe pintarse como subida
        val p = (0..40).map { i -> i * 25.0 to (if (i == 20) 1.0 else 0.0) }
        assertTrue(Horizon.segmentTerrains(p).all { it == Terrain.PLANO })
    }

    @Test fun noElevationGivesNull() {
        val ahead = (0..10).map { i -> Triple(i * 25.0, -33.0, -71.6) }
        assertNull(Horizon.build(emptyList(), ahead) { _, _ -> null })
    }

    @Test fun smoothingRemovesSpikes() {
        val p = (0..40).map { i -> i * 25.0 to (if (i == 20) 30.0 else 0.0) }
        assertTrue(Horizon.smooth(p)[20].second < 10.0)
    }

    /** Caso real: arriba en Santos Ossa bajando a Valparaíso (necesita DEM_DIR con los bloques de altura). */
    @Test fun santosOssaHorizon() {
        val dem = System.getenv("DEM_DIR")?.let { Dem(File(it)) }
        assumeTrue("falta DEM_DIR", dem?.available() == true)
        val roads = SpeedLimits.parseOverpass(javaClass.classLoader!!.getResource("osm_santos_ossa.json")!!.readText())
        val ahead = RoadAhead.pathAhead(roads, -33.0928, -71.5498, 320.0, maxM = Horizon.AHEAD_M)
        val h = Horizon.build(emptyList(), ahead) { la, lo -> dem!!.elevation(la, lo) }
        assertNotNull(h)
        File(System.getProperty("java.io.tmpdir"), "horizon_santos_ossa.csv").writeText(h!!.joinToString("\n") { "${it.first},${it.second}" })
        println("camino ${ahead.lastOrNull()?.first} m; desnivel ${Horizon.climbAhead(h)}")
        assertTrue(Horizon.climbAhead(h).second > 50)   // es una bajada fuerte
    }
}
