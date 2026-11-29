package cl.faith.thecat.toolkit

import java.io.File
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Altura del terreno (modelo Copernicus GLO-30, ~30 m) desde bloques de 0,25° preparados en el computador
 * con tools/dem_bloques.py y copiados al teléfono, o bajados en ruta por [DemFetch]. Guarda en memoria los últimos [CACHE] bloques.
 */
class Dem(private val dir: File) {
    private val cache = object : LinkedHashMap<String, ShortArray?>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ShortArray?>) = size > CACHE
    }

    fun available() = dir.isDirectory && (dir.list()?.any { it.endsWith(".dem") } == true)

    /** Altura (m) con interpolación bilineal, o null si no hay datos de esa zona. */
    fun elevation(lat: Double, lon: Double): Double? {
        val fila = floor(lat / BLOCK).toInt(); val col = floor(lon / BLOCK).toInt()
        val b = block("${fila}_$col") ?: return null
        val top = (fila + 1) * BLOCK
        val y = (top - lat) / BLOCK * N - 0.5
        val x = (lon - col * BLOCK) / BLOCK * N - 0.5
        val x0 = floor(x).toInt().coerceIn(0, N - 2); val y0 = floor(y).toInt().coerceIn(0, N - 2)
        val fx = (x - x0).coerceIn(0.0, 1.0); val fy = (y - y0).coerceIn(0.0, 1.0)
        fun v(i: Int, j: Int) = b[j * N + i].toDouble()
        return v(x0, y0) * (1 - fx) * (1 - fy) + v(x0 + 1, y0) * fx * (1 - fy) +
            v(x0, y0 + 1) * (1 - fx) * fy + v(x0 + 1, y0 + 1) * fx * fy
    }

    /** Olvida los bloques que no estaban (se acaban de bajar): se vuelven a buscar en el disco. */
    @Synchronized fun forgetMissing() { cache.entries.removeAll { it.value == null } }

    @Synchronized private fun block(key: String): ShortArray? {
        if (cache.containsKey(key)) return cache[key]
        val f = File(dir, "$key.dem")
        val data = if (!f.exists()) null else runCatching {
            val inf = Inflater(); inf.setInput(f.readBytes())
            val raw = ByteArray(N * N * 2); var n = 0
            while (n < raw.size && !inf.finished()) n += inf.inflate(raw, n, raw.size - n)
            inf.end()
            ShortArray(N * N) { i -> ((raw[2 * i].toInt() shl 8) or (raw[2 * i + 1].toInt() and 0xFF)).toShort() }
        }.getOrNull()
        cache[key] = data
        return data
    }

    companion object {
        const val BLOCK = 0.25
        const val N = 900
        const val CACHE = 12
    }
}

/**
 * Perfil de altura del camino que viene por delante: sigue la calle actual (de OpenStreetMap, las mismas que se
 * descargan para las velocidades) y, al terminar, la que continúa más derecho. Sin navegación no se sabe si vas
 * a doblar, así que esto es una predicción que el teléfono confirma después.
 */
object RoadAhead {
    /** Puntos (distancia m, lat, lon) cada [step] m a lo largo del camino, hasta [maxM] m. */
    fun pathAhead(roads: List<SpeedLimits.Road>, lat: Double, lon: Double, bearing: Double,
                  maxM: Double = 1_600.0, step: Double = 25.0, known: KnownRoutes? = null): List<Triple<Double, Double, Double>> {
        val kx = 111_320.0 * cos(Math.toRadians(lat)); val ky = 110_540.0
        fun xy(p: Pair<Double, Double>) = (p.second - lon) * kx to (p.first - lat) * ky
        fun ll(x: Double, y: Double) = lat + y / ky to lon + x / kx

        // 1) Tramo más cercano alineado con el rumbo
        var bestRoad: SpeedLimits.Road? = null; var bestI = 0; var bestT = 0.0; var bestScore = Double.MAX_VALUE; var forward = true
        for (r in roads) for (i in 0 until r.pts.size - 1) {
            val (ax, ay) = xy(r.pts[i]); val (bx, by) = xy(r.pts[i + 1])
            val dx = bx - ax; val dy = by - ay; val len2 = dx * dx + dy * dy
            if (len2 == 0.0) continue
            val t = (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val d = hypot(ax + t * dx, ay + t * dy)
            if (d > 30) continue
            val segB = (Math.toDegrees(atan2(dx, dy)) + 360) % 360
            val diffF = angDiff(bearing, segB); val diffB = angDiff(bearing, (segB + 180) % 360)
            val fwd = diffF <= diffB
            if (!fwd && r.oneway) continue
            val score = d + minOf(diffF, diffB) * 0.4
            if (minOf(diffF, diffB) < 50 && score < bestScore) { bestScore = score; bestRoad = r; bestI = i; bestT = t; forward = fwd }
        }
        val start = bestRoad ?: return emptyList()

        // 2) Recorrer: polilínea en el sentido de avance, encadenando la calle que sigue más derecho
        val path = mutableListOf<Pair<Double, Double>>()   // en metros locales
        var road = start
        var pts = if (forward) road.pts else road.pts.reversed()
        var idx = if (forward) bestI else road.pts.size - 2 - bestI
        val t0 = if (forward) bestT else 1 - bestT
        val (sx, sy) = xy(pts[idx]); val (ex, ey) = xy(pts[idx + 1])
        path += (sx + (ex - sx) * t0) to (sy + (ey - sy) * t0)
        var total = 0.0
        val used = mutableSetOf(road.id)
        while (total < maxM) {
            for (k in idx + 1 until pts.size) {
                val p = xy(pts[k]); val q = path.last()
                total += hypot(p.first - q.first, p.second - q.second)
                path += p
                if (total >= maxM) break
            }
            if (total >= maxM) break
            // Siguiente calle: comparte el punto final; la de menor cambio de rumbo (< 60°), mejor si tiene el mismo nombre
            val end = pts.last(); val prev = pts[pts.size - 2]
            val inB = bearingOf(prev, end)
            var next: List<Pair<Double, Double>>? = null; var nextRoad: SpeedLimits.Road? = null; var nextScore = Double.MAX_VALUE
            // Con caminos conocidos: si una salida es claramente la que sueles tomar, se sigue esa (aunque doble)
            val options = ArrayList<Triple<SpeedLimits.Road, List<Pair<Double, Double>>, Double>>()
            for (r in roads) {
                if (r.id in used) continue
                val cands = buildList {
                    if (same(r.pts.first(), end)) add(r.pts)
                    if (same(r.pts.last(), end) && !r.oneway) add(r.pts.reversed())
                }
                for (c in cands) {
                    val turn = angDiff(inB, bearingOf(c[0], c[1]))
                    if (turn > 135) continue
                    options += Triple(r, c, turn)
                    if (turn > 60) continue
                    val score = turn - (if (r.name != null && r.name == road.name) 20 else 0)
                    if (score < nextScore) { nextScore = score; next = c; nextRoad = r }
                }
            }
            if (known != null && options.size > 1) {
                val fam = options.map { it to known.familiarity(it.second) }.sortedByDescending { it.second }
                if (fam[0].second >= 0.5 && fam[0].second - fam[1].second >= 0.25) { nextRoad = fam[0].first.first; next = fam[0].first.second }
            }
            if (next == null || nextRoad == null) break
            road = nextRoad; used += road.id; pts = next; idx = 0
        }

        // 3) Remuestrear cada [step] m
        val out = mutableListOf<Triple<Double, Double, Double>>()
        var acc = 0.0; var nextAt = 0.0
        for (k in 0 until path.size - 1) {
            val (ax, ay) = path[k]; val (bx, by) = path[k + 1]
            val seg = hypot(bx - ax, by - ay)
            while (seg > 0 && nextAt <= acc + seg && nextAt <= maxM) {
                val f = (nextAt - acc) / seg
                val (la, lo) = ll(ax + (bx - ax) * f, ay + (by - ay) * f)
                out += Triple(nextAt, la, lo)
                nextAt += step
            }
            acc += seg
        }
        return out
    }

    /**
     * Tramo largo que comienza cerca: busca en el perfil [profile] (distancia, altura) una subida o bajada de al menos
     * [minLen] m con pendiente media ≥ [minPct] % que empiece dentro de los primeros [startWithin] m.
     * Devuelve (tipo, largo m, pendiente media %) o null.
     */
    fun longSectionAhead(profile: List<Pair<Double, Double>>, minLen: Double = 1_000.0, minPct: Double = 3.0,
                         startWithin: Double = 150.0): Triple<Terrain, Double, Double>? {
        if (profile.size < 5) return null
        // Pendiente local suavizada sobre 100 m
        val g = profile.indices.map { i ->
            val j = profile.indexOfFirst { it.first >= profile[i].first + 100 }.takeIf { it >= 0 } ?: return@map null
            (profile[j].second - profile[i].second) / (profile[j].first - profile[i].first) * 100
        }
        for (i in profile.indices) {
            if (profile[i].first > startWithin) break
            val gi = g[i] ?: break
            if (abs(gi) < SectionTracker.EXIT_PCT) continue
            val down = gi < 0
            var end = i
            var outside = 0.0
            for (k in i + 1 until profile.size) {
                val gk = g[k] ?: break
                val ok = if (down) gk <= -SectionTracker.EXIT_PCT else gk >= SectionTracker.EXIT_PCT
                if (ok) { end = k; outside = 0.0 } else { outside += profile[k].first - profile[k - 1].first; if (outside >= 100) break }
            }
            val endD = profile[end].first + 100
            val endIdx = profile.indexOfFirst { it.first >= endD }.takeIf { it >= 0 } ?: profile.lastIndex
            val len = profile[endIdx].first - profile[i].first
            val grade = (profile[endIdx].second - profile[i].second) / len * 100
            if (len >= minLen && abs(grade) >= minPct) return Triple(if (down) Terrain.BAJADA else Terrain.SUBIDA, len, grade)
            return null   // el primer tramo con pendiente no es largo: no adivinar más allá
        }
        return null
    }

    private fun angDiff(a: Double, b: Double) = abs(((a - b) % 360 + 540) % 360 - 180)
    private fun same(a: Pair<Double, Double>, b: Pair<Double, Double>) = abs(a.first - b.first) < 2e-6 && abs(a.second - b.second) < 2e-6
    private fun bearingOf(a: Pair<Double, Double>, b: Pair<Double, Double>): Double {
        val dx = (b.second - a.second) * cos(Math.toRadians(a.first)); val dy = b.first - a.first
        return (Math.toDegrees(atan2(dx, dy)) + 360) % 360
    }
}
