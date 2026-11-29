package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedLimitsTest {
    private fun road(id: Long, type: String, max: String?, vararg pts: Pair<Double, Double>, oneway: Boolean = false) =
        SpeedLimits.Road(id, type, max, "calle $id", oneway, pts.toList())

    @Test fun parsesMaxspeedValues() {
        assertEquals(50, SpeedLimits.parseMaxspeed("50"))
        assertEquals(60, SpeedLimits.parseMaxspeed("60 km/h"))
        assertEquals(50, SpeedLimits.parseMaxspeed("CL:urban"))
        assertNull(SpeedLimits.parseMaxspeed("signals"))
    }

    @Test fun picksRoadByDistanceAndHeading() {
        val lim = SpeedLimits()
        // Dos calles paralelas norte-sur separadas ~20 m; la de la izquierda es de 60, la otra de 30
        val lat0 = -33.05; val lon0 = -71.62; val dLon = 20 / (111_320.0 * Math.cos(Math.toRadians(lat0)))
        val roads = listOf(
            road(1, "primary", "60", lat0 to lon0, lat0 + 0.005 to lon0),
            road(2, "residential", "30", lat0 to lon0 + dLon, lat0 + 0.005 to lon0 + dLon),
        ) + (3L..20L).map { road(it, "residential", null, lat0 + 0.02 to lon0 + it * 0.0001, lat0 + 0.021 to lon0 + it * 0.0001) }
        for (k in SpeedLimits.neighborKeys(lat0, lon0)) lim.putTile(k, if (k == SpeedLimits.tileKey(lat0, lon0)) roads else emptyList())
        assertEquals(60, lim.limitAt(lat0 + 0.002, lon0 + dLon * 0.2, 0.0)!!.kmh)
        assertEquals(30, lim.limitAt(lat0 + 0.002, lon0 + dLon * 0.9, 0.0)!!.kmh)
    }

    @Test fun urbanDefaultWhenNoTag() {
        val lim = SpeedLimits()
        val lat0 = -33.05; val lon0 = -71.62
        val roads = (1L..15L).map { road(it, "residential", null, lat0 + it * 0.0003 to lon0, lat0 + it * 0.0003 to lon0 + 0.003) }
        lim.putTile(SpeedLimits.tileKey(lat0, lon0), roads)
        val r = lim.limitAt(lat0 + 0.0003, lon0 + 0.001, 90.0)!!
        assertEquals(50, r.kmh); assertTrue(!r.exact)
    }

    /** Cuadro real del centro de Valparaíso (OpenStreetMap, ODbL) guardado como ejemplo. */
    @Test fun parsesRealTile() {
        val json = javaClass.classLoader!!.getResource("osm_cuadro_valparaiso.json")!!.readText()
        val roads = SpeedLimits.parseOverpass(json)
        val back = SpeedLimits.fromJson(SpeedLimits.toJson(roads))
        println("cuadro: ${roads.size} calles, ${roads.count { it.maxspeed != null }} con máxima; " +
            roads.mapNotNull { it.maxspeed }.groupingBy { it }.eachCount())
        assertTrue(roads.size > 100)
        assertEquals(roads.size, back.size)
        assertEquals(roads.map { it.pts.size }, back.map { it.pts.size })
        assertEquals(roads.map { it.maxspeed }, back.map { it.maxspeed })
        // Sobre una calle del cuadro, con su rumbo, debe encontrar un límite
        val lim = SpeedLimits()
        val r = roads.first { it.maxspeed != null && it.pts.size >= 2 }
        val (a, b) = r.pts[0] to r.pts[1]
        lim.putTile(SpeedLimits.tileKey(a.first, a.second), roads)
        val mid = (a.first + b.first) / 2 to (a.second + b.second) / 2
        val bearing = (Math.toDegrees(Math.atan2((b.second - a.second) * Math.cos(Math.toRadians(a.first)), b.first - a.first)) + 360) % 360
        val found = lim.limitAt(mid.first, mid.second, bearing)
        println("en ${r.name}: $found")
        assertEquals(SpeedLimits.parseMaxspeed(r.maxspeed), found?.kmh)
    }
}
