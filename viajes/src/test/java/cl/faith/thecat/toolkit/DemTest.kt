package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Pruebas con datos reales: bloques de altura (variable DEM_DIR) y calles de OpenStreetMap guardadas. */
class DemTest {
    private val dem = System.getenv("DEM_DIR")?.let { Dem(File(it)) }

    @Test fun knownHeights() {
        assumeTrue("falta DEM_DIR", dem?.available() == true)
        assertEquals(11.0, dem!!.elevation(-33.0388, -71.6273)!!, 6.0)     // Plaza Sotomayor
        assertEquals(0.0, dem.elevation(-33.02, -71.70) ?: 0.0, 1.0)        // mar
        assertTrue(dem.elevation(-33.45, -70.66)!! in 450.0..650.0)        // Santiago centro
        assertTrue(dem.elevation(-29.25, -71.47)!! in 0.0..120.0)          // Punta de Choros
    }

    @Test fun santosOssaDescentPredicted() {
        assumeTrue("falta DEM_DIR", dem?.available() == true)
        val roads = SpeedLimits.parseOverpass(javaClass.classLoader!!.getResource("osm_santos_ossa.json")!!.readText())
        // Arriba en Santos Ossa (Ruta 68 llegando a Valparaíso), bajando hacia el noroeste
        val path = RoadAhead.pathAhead(roads, -33.0928, -71.5498, 320.0, maxM = 6_000.0)
        val profile = path.map { (d, la, lo) -> d to dem!!.elevation(la, lo)!! }
        println("camino: ${path.size} puntos, ${path.lastOrNull()?.first} m; alturas " +
            profile.filterIndexed { i, _ -> i % 8 == 0 }.joinToString { "%.0f m→%.0f".format(it.first, it.second) })
        val s = RoadAhead.longSectionAhead(profile)
        println("predicción: $s")
        println("ruta: " + path.filterIndexed { i, _ -> i % 10 == 0 }.joinToString { "%.0f:(%.4f,%.4f)".format(it.first, it.second, it.third) })
        assertNotNull(s)
        assertEquals(Terrain.BAJADA, s!!.first)
        assertTrue(s.second >= 1_000)
    }
}
