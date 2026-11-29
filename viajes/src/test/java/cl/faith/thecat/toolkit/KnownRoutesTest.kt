package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class KnownRoutesTest {
    /** Puntos cada ~25 m desde (lat, lon) con rumbo [deg] por [m] metros. */
    private fun line(lat: Double, lon: Double, deg: Double, m: Double): List<Pair<Double, Double>> {
        val kx = 111_320.0 * Math.cos(Math.toRadians(lat))
        return (0..(m / 25).toInt()).map { k ->
            val d = k * 25.0
            lat + d * Math.cos(Math.toRadians(deg)) / 110_540.0 to lon + d * Math.sin(Math.toRadians(deg)) / kx
        }
    }

    @Test fun keyMatchesPythonTool() {
        // Mismo valor que calcula tools/rutas_conocidas.py para un punto cualquiera, rumbo 3
        assertEquals(PY_KEY, KnownRoutes.key(-33.5, -71.0, 3))
    }

    @Test fun familiarOnlyInTheDirectionDriven() {
        val k = KnownRoutes()
        k.addTrack(line(-33.2, -71.5, 90.0, 2000.0))   // hacia el este
        assertEquals(1.0, k.familiarity(line(-33.2, -71.5, 90.0, 500.0)), 0.01)
        assertEquals(0.0, k.familiarity(line(-33.2, -71.5 + 0.02, 270.0, 500.0)), 0.01)   // al revés
        assertTrue(k.familiarity(line(-33.2, -71.49, 0.0, 500.0)) < 0.3)                   // otra calle hacia el norte
    }

    @Test fun gapsWithoutSignalAreNotJoined() {
        val k = KnownRoutes()
        k.addTrack(listOf(-33.2 to -71.5, -33.2 to -71.45))   // 4,7 km de salto
        assertEquals(0, k.size)
    }

    @Test fun saveAndLoad() {
        val k = KnownRoutes().apply { addTrack(line(-33.2, -71.5, 45.0, 1000.0)) }
        val f = File.createTempFile("rutas", ".txt"); f.deleteOnExit()
        k.save(f)
        val k2 = KnownRoutes().apply { load(f) }
        assertEquals(k.size, k2.size)
    }

    @Test fun forkFollowsKnownRoute() {
        // Calle recta hacia el norte que se bifurca: derecho (norte) o 45° a la derecha. Sueles tomar la de la derecha.
        val lat = -33.2; val lon = -71.5
        val kx = 111_320.0 * Math.cos(Math.toRadians(lat))
        val fork = lat + 500 / 110_540.0 to lon
        val straight = listOf(fork, fork.first + 800 / 110_540.0 to fork.second)
        val right = listOf(fork, fork.first + 566 / 110_540.0 to fork.second + 566 / kx)
        val roads = listOf(
            SpeedLimits.Road(1, "primary", null, "A", false, listOf(lat to lon, fork)),
            SpeedLimits.Road(2, "primary", null, "A", false, straight),
            SpeedLimits.Road(3, "primary", null, "B", false, right),
        )
        val noKnown = RoadAhead.pathAhead(roads, lat, lon, 0.0, maxM = 1200.0)
        assertTrue(noKnown.last().third < lon + 50 / kx)   // sin historia: sigue derecho (misma calle)
        val k = KnownRoutes().apply { addTrack(listOf(lat to lon) + right) }
        val withKnown = RoadAhead.pathAhead(roads, lat, lon, 0.0, maxM = 1200.0, known = k)
        assertTrue(withKnown.last().third > lon + 300 / kx) // con historia: dobla a la derecha
    }

    private companion object { const val PY_KEY = 34148914987931L }
}
