package cl.faith.thecat.toolkit

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

/** Velocidad máxima de la calle actual. [exact] = registrada en el mapa; si no, regla general chilena. */
data class SpeedLimit(val kmh: Int, val exact: Boolean, val road: String?)

/**
 * Velocidad máxima desde OpenStreetMap (gratis). Las calles se piden por cuadros de ~1 km (Overpass) y se guardan;
 * la calle actual se elige por cercanía al GPS y por la dirección de avance.
 * Sin dato en el mapa: 50 km/h en zona urbana (Ley de Tránsito, desde 2018); en autopistas o rutas fuera de la
 * ciudad no se adivina.
 */
class SpeedLimits {
    data class Road(val id: Long, val type: String, val maxspeed: String?, val name: String?, val oneway: Boolean,
                    val pts: List<Pair<Double, Double>>)

    /** Cuadros cargados: clave "x_y" → calles; y cuántas calles residenciales tiene (para saber si es urbano). */
    private val tiles = HashMap<String, List<Road>>()
    private var current: Road? = null

    fun hasTile(key: String) = tiles.containsKey(key)

    /** Calles de los 9 cuadros alrededor del punto. */
    fun roadsNear(lat: Double, lon: Double): List<Road> = neighborKeys(lat, lon).flatMap { tiles[it] ?: emptyList() }
    fun putTile(key: String, roads: List<Road>) { tiles[key] = roads }

    /** Calles de los cuadros cargados a ±[r] cuadros del punto (sin repetir las que cruzan varios cuadros). */
    fun roadsAround(lat: Double, lon: Double, r: Int): List<Road> {
        val x = floor(lat / TILE_DEG).toInt(); val y = floor(lon / TILE_DEG).toInt()
        val seen = HashSet<Long>()
        return (-r..r).flatMap { dx -> (-r..r).flatMap { dy -> tiles["${x + dx}_${y + dy}"] ?: emptyList() } }.filter { seen.add(it.id) }
    }

    /** Calle y límite en [lat],[lon] avanzando hacia [bearing]° (null si no se sabe). */
    fun limitAt(lat: Double, lon: Double, bearing: Double?): SpeedLimit? {
        val keys = neighborKeys(lat, lon)
        val roads = keys.flatMap { tiles[it] ?: emptyList() }
        if (roads.isEmpty()) return null
        var best: Road? = null
        var bestScore = Double.MAX_VALUE
        for (r in roads) {
            val (dist, segBearing) = distanceTo(r, lat, lon)
            if (dist > MAX_DIST_M) continue
            var score = dist
            if (bearing != null) {
                var diff = abs(((bearing - segBearing) % 360 + 540) % 360 - 180)   // 0..180
                if (!r.oneway) diff = minOf(diff, 180 - diff)
                score += diff * 0.4          // 45° de diferencia "pesan" como 18 m
            }
            if (r === current) score -= 6    // histéresis: no saltar entre calles paralelas
            if (score < bestScore) { bestScore = score; best = r }
        }
        current = best
        val r = best ?: return null
        parseMaxspeed(r.maxspeed)?.let { return SpeedLimit(it, true, r.name) }
        val urban = keys.sumOf { k -> tiles[k]?.count { it.type == "residential" || it.type == "living_street" } ?: 0 } >= URBAN_RESIDENTIAL
        return when {
            r.type == "living_street" -> SpeedLimit(20, false, r.name)
            r.type.startsWith("motorway") || r.type.startsWith("trunk") -> null
            urban -> SpeedLimit(50, false, r.name)
            else -> null
        }
    }

    /** Distancia (m) al tramo más cercano y su rumbo (°). */
    private fun distanceTo(r: Road, lat: Double, lon: Double): Pair<Double, Double> {
        val kx = 111_320.0 * cos(Math.toRadians(lat)); val ky = 110_540.0
        var best = Double.MAX_VALUE; var bearing = 0.0
        for (i in 0 until r.pts.size - 1) {
            val ax = (r.pts[i].second - lon) * kx; val ay = (r.pts[i].first - lat) * ky
            val bx = (r.pts[i + 1].second - lon) * kx; val by = (r.pts[i + 1].first - lat) * ky
            val dx = bx - ax; val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val d = hypot(ax + t * dx, ay + t * dy)
            if (d < best) { best = d; bearing = (Math.toDegrees(atan2(dx, dy)) + 360) % 360 }
        }
        return best to bearing
    }

    companion object {
        const val TILE_DEG = 0.01            // ~1,1 km
        const val MAX_DIST_M = 30.0
        const val URBAN_RESIDENTIAL = 12     // calles residenciales en los 9 cuadros vecinos para considerar zona urbana

        fun tileKey(lat: Double, lon: Double) = "${floor(lat / TILE_DEG).toInt()}_${floor(lon / TILE_DEG).toInt()}"

        fun neighborKeys(lat: Double, lon: Double): List<String> {
            val x = floor(lat / TILE_DEG).toInt(); val y = floor(lon / TILE_DEG).toInt()
            return (-1..1).flatMap { dx -> (-1..1).map { dy -> "${x + dx}_${y + dy}" } }
        }

        /** Límites (sur, oeste, norte, este) del cuadro. */
        fun tileBounds(key: String): DoubleArray {
            val (x, y) = key.split("_").map { it.toInt() }
            return doubleArrayOf(x * TILE_DEG, y * TILE_DEG, (x + 1) * TILE_DEG, (y + 1) * TILE_DEG)
        }

        fun overpassQuery(key: String): String {
            val b = tileBounds(key)
            return "[out:json][timeout:25];way[\"highway\"~\"^(motorway|trunk|primary|secondary|tertiary|unclassified|" +
                "residential|living_street|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link)$\"]" +
                "(${b[0]},${b[1]},${b[2]},${b[3]});out tags geom;"
        }

        /** "50", "50 km/h", "CL:urban" → km/h; null si no se entiende. */
        fun parseMaxspeed(v: String?): Int? {
            val s = v?.trim()?.lowercase() ?: return null
            return when {
                s == "cl:urban" -> 50
                s == "cl:rural" -> 100
                s == "cl:motorway" -> 120
                s == "cl:living_street" -> 20
                else -> Regex("^(\\d{1,3})(\\s*km/h)?$").find(s)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 5..130 }
            }
        }

        /** Respuesta de Overpass → calles. */
        fun parseOverpass(json: String): List<Road> {
            val els = JSONObject(json).optJSONArray("elements") ?: return emptyList()
            return (0 until els.length()).mapNotNull { i ->
                val e = els.getJSONObject(i)
                val tags = e.optJSONObject("tags") ?: return@mapNotNull null
                val geom = e.optJSONArray("geometry") ?: return@mapNotNull null
                val pts = (0 until geom.length()).map { j -> geom.getJSONObject(j).let { it.getDouble("lat") to it.getDouble("lon") } }
                if (pts.size < 2) return@mapNotNull null
                val type = tags.optString("highway")
                Road(e.optLong("id"), type, tags.optString("maxspeed").ifEmpty { null }, tags.optString("name").ifEmpty { null },
                    tags.optString("oneway") == "yes" || type.startsWith("motorway"), pts)
            }
        }

        /** Formato compacto para guardar un cuadro en el teléfono. */
        fun toJson(roads: List<Road>): String = JSONArray(roads.map { r ->
            JSONObject().put("i", r.id).put("t", r.type).put("m", r.maxspeed ?: JSONObject.NULL).put("n", r.name ?: JSONObject.NULL)
                .put("o", r.oneway).put("p", JSONArray(r.pts.flatMap { listOf(it.first, it.second) }))
        }).toString()

        fun fromJson(s: String): List<Road> {
            val a = JSONArray(s)
            return (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                val p = o.getJSONArray("p")
                Road(o.getLong("i"), o.getString("t"), o.optString("m").takeIf { !o.isNull("m") && it.isNotEmpty() },
                    o.optString("n").takeIf { !o.isNull("n") && it.isNotEmpty() }, o.getBoolean("o"),
                    (0 until p.length() / 2).map { p.getDouble(2 * it) to p.getDouble(2 * it + 1) })
            }
        }
    }
}
