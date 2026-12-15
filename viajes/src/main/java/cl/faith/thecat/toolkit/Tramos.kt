package cl.faith.thecat.toolkit

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Tramos fijos para las velocidades sugeridas del modo Carretera (12-dic, pedido del usuario: "desde Santos Ossa subo
 * a 60 o 65 hasta donde la máxima es 100, ahí 80-85, y arriba pongo 102, todo con crucero").
 *  - Cada 50 m se calcula el número que corresponde: en subida la velocidad que cuesta [SpeedHints.CLIMB_KW] kW, en bajada
 *    la que el auto sostiene solo, en plano la máxima; nunca más que la máxima del camino. Viento incluido.
 *  - Un tramo es un largo parejo de ese número (≥ [MIN_M] m): empieza donde cambia la pendiente de forma sostenida o
 *    donde cambia la máxima. Tramos vecinos con menos de [JOIN_KMH] km/h de diferencia son uno solo.
 *  - Solo se sugiere donde hay algo que hacer con el crucero: un número distinto de la máxima, o volver a la máxima
 *    después de una cuesta ("arriba, 100").
 *  - Al terminar cada viaje se guardan los tramos del camino recorrido con sus coordenadas ([learn]); en caminos hechos
 *    [FREQUENT]+ veces los bordes salen de ahí ([fixed]) y son siempre los mismos. El número solo cambia con el viento
 *    (ver [HintLock]).
 * Lógica sin Android para poder probarla.
 */
object Tramos {
    const val STEP_M = 50.0
    /** 15-dic (pedido del usuario): ningún tramo de menos de 1 km. */
    const val MIN_M = 1_000.0
    const val JOIN_KMH = 10
    const val FREQUENT = 2
    /** Pendiente mínima (°) para que cuente como cuesta. */
    const val MIN_DEG = 0.7
    /** Sin máxima conocida (ruta): el tope del crucero. */
    const val NO_LIMIT_KMH = SpeedHints.CRUISE_MAX
    const val FILE = "tramos.json"

    class Seg(val start: Double, var end: Double, var kmh: Int, var gradePct: Double, var limit: Int) {
        val len get() = end - start
    }

    /** Número para una pendiente [gradePct] con máxima [limit] y viento en contra [headwind]. */
    fun target(gradePct: Double, limit: Int, headwind: Double): Int {
        val minPct = Math.tan(Math.toRadians(MIN_DEG)) * 100
        val v = when {
            gradePct >= minPct -> SpeedHints.climbKmh(gradePct, headwind)
            gradePct <= -minPct -> SpeedHints.coastKmh(gradePct, headwind)?.takeIf { it >= SpeedHints.MIN_DOWN_KMH } ?: Double.MAX_VALUE
            else -> Double.MAX_VALUE              // plano: el tope ([cap])
        }
        val c = cap(limit)
        return if (v >= c) c else minOf(c, ((v / 5).roundToInt() * 5).coerceAtLeast(40))
    }

    /**
     * Lo más que se sugiere con esa máxima: la máxima, salvo en las de 100 o más, donde es el crucero máximo del auto
     * (102, 12-dic: es lo que él pone donde la máxima es 100; el velocímetro marca algo más que el GPS).
     */
    fun cap(limit: Int) = if (limit >= 100) SpeedHints.CRUISE_MAX else limit

    /**
     * Tramos de [profile] (distancia → altura, x ≥ 0) con la máxima de cada punto [limits] (distancia → km/h, null =
     * no se sabe), en orden. Todos, también los que van a la máxima.
     */
    fun segments(profile: List<Pair<Double, Double>>, limits: List<Pair<Double, Int?>>, headwind: Double): List<Seg> {
        val p = profile.filter { it.first >= -STEP_M }
        if (p.size < 3) return emptyList()
        val end = p.last().first
        val steps = ArrayList<Seg>()
        var x = maxOf(0.0, p.first().first)
        while (x + STEP_M <= end) {
            // Pendiente en una ventana de 200 m (el ruido del mapa de alturas no corta tramos)
            val a = maxOf(p.first().first, x - 75); val b = minOf(end, x + STEP_M + 75)
            val g = (heightAt(p, b) - heightAt(p, a)) / (b - a) * 100
            val lim = limitAt(limits, x + STEP_M / 2)
            steps += Seg(x, x + STEP_M, target(g, lim, headwind), g, lim)
            x += STEP_M
        }
        val segs = ArrayList<Seg>()
        for (s in steps) {
            val l = segs.lastOrNull()
            if (l != null && l.kmh == s.kmh && l.limit == s.limit) merge(l, s) else segs += Seg(s.start, s.end, s.kmh, s.gradePct, s.limit)
        }
        // Los cortos se juntan con el vecino de número más parecido (el más corto primero), salvo al final del camino visto
        while (true) {
            val i = segs.indices.filter { segs[it].len < MIN_M && segs[it].end < end - 1 }.minByOrNull { segs[it].len } ?: break
            if (segs.size < 2) break
            val prev = segs.getOrNull(i - 1); val next = segs.getOrNull(i + 1)
            val into = when {
                prev == null -> i + 1
                next == null -> i - 1
                abs(prev.kmh - segs[i].kmh) <= abs(next.kmh - segs[i].kmh) -> i - 1
                else -> i + 1
            }
            val (lo, hi) = if (into < i) into to i else i to into
            mergeKeep(segs[lo], segs[hi], keepFrom = segs[into]); segs.removeAt(hi)
        }
        // Vecinos casi iguales: un solo tramo (60 y 65 → "60 o 65" = uno)
        var k = 1
        while (k < segs.size) {
            val a = segs[k - 1]; val b = segs[k]
            if (abs(a.kmh - b.kmh) < JOIN_KMH && a.limit == b.limit) {
                val w = (a.kmh * a.len + b.kmh * b.len) / (a.len + b.len)
                merge(a, b); val c = cap(a.limit); a.kmh = if (w >= c - 2.5) c else minOf(c, (w / 5).roundToInt() * 5); segs.removeAt(k)
            } else k++
        }
        return segs
    }

    /**
     * Las sugerencias: donde cambia el número del crucero en una cuesta o al salir de ella (Santos Ossa: 60 → 85 → 100).
     * En plano, de una máxima a otra, nada (eso ya lo dice el letrero).
     */
    fun hints(segs: List<Seg>): List<SpeedHints.Hint> {
        val minPct = Math.tan(Math.toRadians(MIN_DEG)) * 100
        fun slope(s: Seg) = abs(s.gradePct) >= minPct
        val out = ArrayList<SpeedHints.Hint>()
        for ((i, s) in segs.withIndex()) {
            val prev = segs.getOrNull(i - 1)
            val worth = if (prev == null) slope(s) else prev.kmh != s.kmh && (slope(s) || slope(prev))
            if (worth) out += SpeedHints.Hint(s.start, s.end, s.kmh, cruise = true, up = s.gradePct > 0)
        }
        return out
    }

    fun compute(profile: List<Pair<Double, Double>>?, limits: List<Pair<Double, Int?>>, headwind: Double): List<SpeedHints.Hint> =
        if (profile == null) emptyList() else hints(segments(profile, limits, headwind))

    private fun merge(a: Seg, b: Seg) {
        a.gradePct = (a.gradePct * a.len + b.gradePct * b.len) / (a.len + b.len); a.end = b.end
    }
    private fun mergeKeep(a: Seg, b: Seg, keepFrom: Seg) {
        val kmh = keepFrom.kmh; val lim = keepFrom.limit
        merge(a, b); a.kmh = kmh; a.limit = lim
    }

    private fun limitAt(limits: List<Pair<Double, Int?>>, x: Double): Int {
        val v = limits.lastOrNull { it.first <= x } ?: limits.firstOrNull()
        return v?.second ?: NO_LIMIT_KMH
    }

    private fun heightAt(p: List<Pair<Double, Double>>, x: Double): Double {
        val i = p.indexOfFirst { it.first >= x }
        if (i <= 0) return p[if (i < 0) p.size - 1 else 0].second
        val (x0, h0) = p[i - 1]; val (x1, h1) = p[i]
        return if (x1 == x0) h0 else h0 + (h1 - h0) * (x - x0) / (x1 - x0)
    }

    // ---- Máxima a lo largo de un camino (sin estado: no toca la calle "actual" de SpeedLimits) ----

    /** Máxima cada ~100 m del camino [path] (distancia, lat, lon) según las calles [roads]; null = no se sabe. */
    fun limitsAlong(roads: List<SpeedLimits.Road>, path: List<Triple<Double, Double, Double>>): List<Pair<Double, Int?>> {
        if (path.size < 2 || roads.isEmpty()) return emptyList()
        val out = ArrayList<Pair<Double, Int?>>()
        var nextAt = Double.NEGATIVE_INFINITY
        for (i in path.indices) {
            val (d, la, lo) = path[i]
            if (d < nextAt) continue
            nextAt = d + 100
            val j = if (i + 1 < path.size) i + 1 else i - 1
            val br = bearing(la, lo, path[j].second, path[j].third).let { if (j < i) (it + 180) % 360 else it }
            out += d to limitOf(roads, la, lo, br)
        }
        return out
    }

    private fun limitOf(roads: List<SpeedLimits.Road>, lat: Double, lon: Double, br: Double): Int? {
        var best: SpeedLimits.Road? = null; var bestScore = Double.MAX_VALUE
        var residential = 0
        for (r in roads) {
            val (dist, segBr) = distanceTo(r, lat, lon)
            if ((r.type == "residential" || r.type == "living_street") && dist < 300) residential++
            if (dist > SpeedLimits.MAX_DIST_M) continue
            var diff = abs(((br - segBr) % 360 + 540) % 360 - 180)
            if (!r.oneway) diff = minOf(diff, 180 - diff)
            val score = dist + diff * 0.4
            if (score < bestScore) { bestScore = score; best = r }
        }
        val r = best ?: return null
        SpeedLimits.parseMaxspeed(r.maxspeed)?.let { return it }
        return when {
            r.type.startsWith("motorway") || r.type.startsWith("trunk") -> null
            residential >= 3 -> 50
            else -> null
        }
    }

    private fun distanceTo(r: SpeedLimits.Road, lat: Double, lon: Double): Pair<Double, Double> {
        val kx = 111_320.0 * cos(Math.toRadians(lat)); val ky = 110_540.0
        var best = Double.MAX_VALUE; var br = 0.0
        for (i in 0 until r.pts.size - 1) {
            val ax = (r.pts[i].second - lon) * kx; val ay = (r.pts[i].first - lat) * ky
            val bx = (r.pts[i + 1].second - lon) * kx; val by = (r.pts[i + 1].first - lat) * ky
            val dx = bx - ax; val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val dd = hypot(ax + t * dx, ay + t * dy)
            if (dd < best) { best = dd; br = (Math.toDegrees(atan2(dx, dy)) + 360) % 360 }
        }
        return best to br
    }

    fun bearing(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val kx = 111_320.0 * cos(Math.toRadians(la1))
        return (Math.toDegrees(atan2((lo2 - lo1) * kx, (la2 - la1) * 110_540.0)) + 360) % 360
    }

    fun meters(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val kx = 111_320.0 * cos(Math.toRadians(la1))
        return hypot((lo2 - lo1) * kx, (la2 - la1) * 110_540.0)
    }

    // ---- Tramos guardados (caminos frecuentes) ----

    /** Un tramo guardado: bordes con coordenadas, rumbo al empezar, pendiente y máxima, y cuántos viajes lo pasaron. */
    class Stored(val la1: Double, val lo1: Double, val la2: Double, val lo2: Double, val br: Double,
                 val gradePct: Double, val limit: Int, var n: Int, var last: Long) {
        fun json() = JSONObject().put("a", JSONArray().put(la1).put(lo1)).put("b", JSONArray().put(la2).put(lo2))
            .put("rumbo", br.roundToInt()).put("pend", (gradePct * 100).roundToInt() / 100.0).put("max", limit).put("n", n).put("ult", last)
        companion object {
            fun from(o: JSONObject) = Stored(o.getJSONArray("a").getDouble(0), o.getJSONArray("a").getDouble(1),
                o.getJSONArray("b").getDouble(0), o.getJSONArray("b").getDouble(1), o.getDouble("rumbo"),
                o.getDouble("pend"), o.getInt("max"), o.getInt("n"), o.optLong("ult"))
        }
    }

    fun load(f: File): MutableList<Stored> = runCatching {
        val a = JSONArray(f.readText()); MutableList(a.length()) { Stored.from(a.getJSONObject(it)) }
    }.getOrDefault(ArrayList())

    fun save(f: File, list: List<Stored>) {
        val a = JSONArray(); list.forEach { a.put(it.json()) }
        val tmp = File(f.parentFile, f.name + ".tmp"); tmp.writeText(a.toString()); tmp.renameTo(f)
    }

    private fun angle(a: Double, b: Double) = abs(((a - b) % 360 + 540) % 360 - 180)

    /**
     * Suma los tramos de un viaje terminado a [store]: [track] = (lat, lon, máxima o null) del recorrido, [elev] = alturas.
     * Un tramo que ya estaba (bordes a < 80/200 m, mismo rumbo) suma una pasada y conserva sus bordes (fijos).
     * Devuelve cuántos tramos nuevos y cuántos repetidos.
     */
    fun learn(store: MutableList<Stored>, track: List<Triple<Double, Double, Int?>>, elev: (Double, Double) -> Double?, now: Long): Pair<Int, Int> {
        // Camino con distancias, un punto cada ≥ 25 m
        val path = ArrayList<Triple<Double, Double, Double>>()
        val lims = ArrayList<Pair<Double, Int?>>()
        var d = 0.0
        for ((la, lo, lim) in track) {
            val l = path.lastOrNull()
            if (l != null) { val m = meters(l.second, l.third, la, lo); if (m < 25) continue; d += m }
            path += Triple(d, la, lo); lims += d to lim
        }
        if (d < 2_000) return 0 to 0
        val prof = path.mapNotNull { (x, la, lo) -> elev(la, lo)?.let { x to it } }
        if (prof.size < path.size * 0.8) return 0 to 0
        fun at(x: Double): Pair<Double, Double> {
            val i = path.indexOfFirst { it.first >= x }.let { if (it < 0) path.size - 1 else it }
            return path[i].second to path[i].third
        }
        var added = 0; var seen = 0
        for (s in segments(prof, lims, 0.0)) {
            if (s.len < MIN_M) continue
            val (la1, lo1) = at(s.start); val (la2, lo2) = at(s.end)
            val (lb, ob) = at(minOf(s.end, s.start + 100))
            val br = bearing(la1, lo1, lb, ob)
            val old = store.firstOrNull { meters(it.la1, it.lo1, la1, lo1) < 80 && meters(it.la2, it.lo2, la2, lo2) < 200 && angle(it.br, br) < 35 }
            if (old != null) { old.n++; old.last = now; seen++ }
            else {
                // Un tramo nuevo que se monta sobre uno guardado del mismo sentido lo reemplaza solo si el guardado es de 1 pasada
                store.removeAll { it.n < FREQUENT && angle(it.br, br) < 35 && meters(it.la1, it.lo1, la1, lo1) < s.len && meters(it.la2, it.lo2, la2, lo2) < s.len }
                store += Stored(la1, lo1, la2, lo2, br, s.gradePct, s.limit, 1, now); added++
            }
        }
        return added to seen
    }

    /**
     * Tramos guardados frecuentes que están en el camino que viene [ahead] (distancia, lat, lon): con sus bordes en metros
     * desde el auto y el número de hoy (con el viento [headwind]).
     */
    fun fixed(store: List<Stored>, ahead: List<Triple<Double, Double, Double>>, headwind: Double): List<Seg> {
        if (ahead.size < 2) return emptyList()
        fun onPath(la: Double, lo: Double, br: Double?): Double? {
            var best: Double? = null; var bestM = 40.0
            for (i in ahead.indices) {
                val (d, a, o) = ahead[i]
                val m = meters(a, o, la, lo)
                if (m >= bestM) continue
                if (br != null && i + 1 < ahead.size && angle(bearing(a, o, ahead[i + 1].second, ahead[i + 1].third), br) > 45) continue
                bestM = m; best = d
            }
            return best
        }
        val out = ArrayList<Seg>()
        for (s in store) {
            if (s.n < FREQUENT) continue
            if (meters(s.la1, s.lo1, ahead[0].second, ahead[0].third) > ahead.last().first + 500 &&
                meters(s.la2, s.lo2, ahead[0].second, ahead[0].third) > ahead.last().first + 500) continue
            val a = onPath(s.la1, s.lo1, s.br) ?: continue
            val b = onPath(s.la2, s.lo2, null) ?: (if (a < ahead.last().first) ahead.last().first else continue)
            if (b <= a) continue
            out += Seg(a, b, target(s.gradePct, s.limit, headwind), s.gradePct, s.limit)
        }
        return out.sortedBy { it.start }
    }

    /** Une los tramos del momento con los guardados: donde hay uno guardado, manda el guardado. */
    fun withFixed(fresh: List<Seg>, fixed: List<Seg>): List<Seg> {
        if (fixed.isEmpty()) return fresh
        val out = ArrayList<Seg>()
        for (s in fresh) {
            var cur = s.start
            for (f in fixed) {
                if (f.end <= cur || f.start >= s.end) continue
                if (f.start > cur) out += Seg(cur, f.start, s.kmh, s.gradePct, s.limit)
                cur = maxOf(cur, f.end)
            }
            if (cur < s.end) out += Seg(cur, s.end, s.kmh, s.gradePct, s.limit)
        }
        out += fixed
        return out.filter { it.len > 0 }.sortedBy { it.start }
    }
}
