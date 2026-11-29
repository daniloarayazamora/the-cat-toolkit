package cl.faith.thecat.toolkit

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

/** Subida o bajada larga ya recorrida: dónde empieza, hacia dónde, cuánto mide y su pendiente media. */
data class LearnedSection(val lat: Double, val lon: Double, val bearing: Double, val lengthM: Double,
                          val gradePct: Double, val count: Int = 1)

/**
 * Tramos largos de subida o bajada, para dar pocos consejos y solo donde importan.
 *
 * - La pendiente se mide sobre los últimos [WINDOW_M] m (no segundo a segundo).
 * - Empieza un tramo con pendiente media ≥ [ENTER_PCT] %; termina cuando baja de [EXIT_PCT] % durante [EXIT_M] m.
 * - Los tramos de más de [LEARN_M] m se guardan. Al llegar otra vez a su comienzo en la misma dirección, se avisa
 *   de inmediato ("bajada de 1,4 km al 7 %"). En un tramo desconocido se avisa una vez, al llevar [UNKNOWN_ANNOUNCE_M] m.
 * - En plano o en tramos cortos no hay consejo.
 */
class SectionTracker(learned: List<LearnedSection> = emptyList()) {
    data class Point(val d: Double, val h: Double, val lat: Double?, val lon: Double?, val bearing: Double?)

    /** Aviso para decir y mostrar. */
    data class Announcement(val type: Terrain, val lengthM: Double?, val gradePct: Double, val known: Boolean)

    val learned = learned.toMutableList()
    var learnedChanged = false

    private val points = ArrayDeque<Point>()
    var type: Terrain? = null; private set
    private var start: Point? = null
    private var exitSince: Double? = null
    var announced: Announcement? = null; private set
    private var predicted: LearnedSection? = null
    private var predictedAt = 0.0

    /** Pendiente media de los últimos [WINDOW_M] m, o null si aún no hay recorrido suficiente. */
    fun windowGrade(): Double? {
        val last = points.lastOrNull() ?: return null
        val first = points.firstOrNull { last.d - it.d <= WINDOW_M } ?: return null
        val dd = last.d - first.d
        return if (dd < WINDOW_M * 0.8) null else (last.h - first.h) / dd * 100
    }

    /**
     * Llamar cada vez que se avanzan unos metros. [d] distancia acumulada (m), [h] altura relativa (m).
     * Devuelve un aviso nuevo, o null.
     */
    fun update(d: Double, h: Double, lat: Double?, lon: Double?, bearing: Double?): Announcement? {
        if (points.isNotEmpty() && d < points.last().d) { points.clear(); type = null; start = null; announced = null; predicted = null } // viaje nuevo
        if (points.isNotEmpty() && d - points.last().d < 10) return null
        points.addLast(Point(d, h, lat, lon, bearing))
        while (points.isNotEmpty() && d - points.first().d > 3_000) points.removeFirst()

        var out: Announcement? = null
        // Tramo conocido por delante: avisar al llegar a su comienzo
        if (type == null && lat != null && lon != null && bearing != null && predicted == null) {
            learned.firstOrNull { near(it, lat, lon, bearing) }?.let { s ->
                predicted = s; predictedAt = d
                val t = if (s.gradePct < 0) Terrain.BAJADA else Terrain.SUBIDA
                out = Announcement(t, s.lengthM, s.gradePct, known = true).also { announced = it }
            }
        }
        if (predicted != null && type == null && d - predictedAt > 400) { predicted = null; announced = null } // no empezó

        val g = windowGrade() ?: return out
        when (type) {
            null -> if (abs(g) >= ENTER_PCT) {
                type = if (g < 0) Terrain.BAJADA else Terrain.SUBIDA
                // Comienzo real: el primer punto de la ventana desde donde la pendiente local (50 m) ya es del tipo
                val win = points.filter { d - it.d <= WINDOW_M }
                start = win.firstOrNull { p -> localGrade(p, forward = true)?.let { inSection(it) } == true } ?: win.firstOrNull()
                exitSince = null
            }
            else -> {
                val stillIn = if (type == Terrain.BAJADA) g <= -EXIT_PCT else g >= EXIT_PCT
                if (stillIn) exitSince = null
                else {
                    if (exitSince == null) exitSince = d
                    if (d - exitSince!! >= EXIT_M) finish(exitSince!!)
                }
            }
        }
        // Tramo desconocido que ya es largo: avisar una vez
        val s = start
        if (type != null && exitSince == null && announced == null && s != null && d - s.d >= UNKNOWN_ANNOUNCE_M) {
            out = Announcement(type!!, null, (h - s.h) / (d - s.d) * 100, known = false).also { announced = it }
        }
        return out
    }

    private var lastMapAt = -1e9

    /**
     * Predicción del mapa (altura del terreno por la calle que sigue): tramo largo que empieza en los próximos ~150 m.
     * Se avisa al tiro; si en 400 m el teléfono no mide esa pendiente (doblaste, o el mapa se equivocó), se cancela
     * en silencio. Lo aprendido de viajes anteriores tiene prioridad (se revisa antes, en [update]).
     */
    fun predictFromMap(t: Terrain, lengthM: Double, gradePct: Double): Announcement? {
        if (type != null || announced != null || predicted != null) return null
        val d = points.lastOrNull()?.d ?: return null
        if (d - lastMapAt < 1_500) return null      // no repetir el mismo aviso
        lastMapAt = d
        predicted = LearnedSection(0.0, 0.0, 0.0, lengthM, gradePct, 0); predictedAt = d
        return Announcement(t, lengthM, gradePct, known = true).also { announced = it }
    }

    /** Tramo largo activo (anunciado), para consejos y para medir el ahorro. */
    fun activeType(): Terrain? = if (type != null && announced != null) type else null

    /** Pendiente (%) de los 50 m que siguen ([forward]) o que preceden a [p]. */
    private fun localGrade(p: Point, forward: Boolean): Double? {
        val q = if (forward) points.firstOrNull { it.d >= p.d + LOCAL_M } else points.lastOrNull { it.d <= p.d - LOCAL_M }
        q ?: return null
        return (q.h - p.h) / (q.d - p.d) * 100
    }

    private fun inSection(g: Double) = if (type == Terrain.BAJADA) g <= -EXIT_PCT else g >= EXIT_PCT

    private fun finish(endD: Double) {
        val s = start
        // Fin real: el último punto (antes de que la ventana lo notara) al que se llega todavía en pendiente
        val endPoint = points.lastOrNull { it.d <= endD && it.d > (s?.d ?: 0.0) && localGrade(it, forward = false)?.let { g -> inSection(g) } == true }
            ?: points.lastOrNull { it.d <= endD }
        if (s != null && endPoint != null) {
            val len = endPoint.d - s.d
            val grade = (endPoint.h - s.h) / len * 100
            if (len >= LEARN_M && s.lat != null && s.lon != null && s.bearing != null) remember(LearnedSection(s.lat, s.lon, s.bearing, len, grade))
        }
        type = null; start = null; exitSince = null; announced = null; predicted = null
    }

    private fun remember(n: LearnedSection) {
        val i = learned.indexOfFirst { near(it, n.lat, n.lon, n.bearing) }
        if (i >= 0) {
            val o = learned[i]; val k = o.count.coerceAtMost(9).toDouble()
            learned[i] = LearnedSection(o.lat, o.lon, o.bearing, (o.lengthM * k + n.lengthM) / (k + 1),
                (o.gradePct * k + n.gradePct) / (k + 1), o.count + 1)
        } else {
            learned += n
            if (learned.size > MAX_LEARNED) learned.removeAt(learned.indices.minBy { learned[it].count })
        }
        learnedChanged = true
    }

    private fun near(s: LearnedSection, lat: Double, lon: Double, bearing: Double): Boolean {
        val dx = (lon - s.lon) * 111_320.0 * cos(Math.toRadians(lat)); val dy = (lat - s.lat) * 110_540.0
        val diff = abs(((bearing - s.bearing) % 360 + 540) % 360 - 180)
        return hypot(dx, dy) < NEAR_M && diff < 35
    }

    companion object {
        const val WINDOW_M = 200.0
        const val ENTER_PCT = 3.0
        const val EXIT_PCT = 1.5
        const val EXIT_M = 100.0
        const val LOCAL_M = 50.0
        const val LEARN_M = 1_000.0
        const val UNKNOWN_ANNOUNCE_M = 500.0
        const val NEAR_M = 60.0
        const val MAX_LEARNED = 300

        fun toJson(list: List<LearnedSection>): String = JSONArray(list.map {
            JSONObject().put("la", it.lat).put("lo", it.lon).put("b", it.bearing).put("m", it.lengthM)
                .put("g", it.gradePct).put("n", it.count)
        }).toString()

        fun fromJson(s: String?): List<LearnedSection> = runCatching {
            val a = JSONArray(s ?: return emptyList())
            (0 until a.length()).map { i -> a.getJSONObject(i).let {
                LearnedSection(it.getDouble("la"), it.getDouble("lo"), it.getDouble("b"), it.getDouble("m"), it.getDouble("g"), it.optInt("n", 1))
            } }
        }.getOrDefault(emptyList())
    }
}
