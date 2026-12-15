package cl.faith.thecat.toolkit

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Velocidades sugeridas para las subidas y bajadas de lo que viene (pedido del usuario, 29-nov).
 * NINGÚN número depende de tu velocidad del momento: salen de la física del auto ([EcoAdvisor]) y del viento.
 *  - Solo en ruta: ≥ [MIN_KMH] km/h y al menos [STEADY_MS] sin bajar de [SLOW_KMH] (descarta semáforos).
 *  - Solo tramos LARGOS (pedido del usuario: "no espero una sugerencia de una cuadra"): pendiente de ≥ [MIN_LEN_M] m,
 *    ≥ [MIN_DEG]° y ≥ [MIN_RISE_M] m de desnivel. La sección empieza donde empieza la pendiente; dura al menos 1 km
 *    y, si la pendiente es más larga, es UNA sola sección.
 *  - En plano no se sugiere nada (máximo 4 números en los 4 km).
 *  - Subida: la velocidad con la que el auto entrega [CLIMB_KW] kW (potencia razonable), entre 40 y [CRUISE_MAX].
 *    Si la subida es tan suave que eso da ≥ [CRUISE_MAX], no hace falta número.
 *  - Bajada: la velocidad a la que se estabiliza sin acelerar. Si es ≤ [CRUISE_MAX] → crucero a esa velocidad;
 *    si es más, déjalo correr sin crucero hasta [CAR_MAX]. Si la bajada es tan suave que eso da < [MIN_DOWN_KMH], nada.
 *  - El viento en contra/a favor entra en el aire que empuja: es lo único que cambia un número ya fijado ([HintLock]).
 * Lógica sin Android para poder probarla.
 */
object SpeedHints {
    data class Hint(val startM: Double, val endM: Double, val kmh: Int, val cruise: Boolean, val up: Boolean)

    const val MIN_KMH = 50
    const val SLOW_KMH = 20
    const val STEADY_MS = 60_000L
    const val MIN_LEN_M = 800.0
    const val MIN_RISE_M = 15.0
    const val SECTION_M = 1_000.0
    const val MIN_DEG = 1.0
    /** Crucero máximo del auto (12-dic, dato del usuario): 102 km/h. */
    const val CRUISE_MAX = 102
    /** Tope del auto: 110 km/h (en bajadas pronunciadas, sin acelerar, ha llegado a 130). */
    const val CAR_MAX = 110
    const val MIN_DOWN_KMH = 60
    /** Potencia en las ruedas que se considera razonable en subida (el motor da ~50 kW). */
    const val CLIMB_KW = 20.0
    private const val STEP_M = 50.0
    /** Un plano más corto que esto entre dos tramos del mismo tipo no los separa. */
    private const val JOIN_FLAT_M = 300.0
    private const val RHO = 1.2

    /** ¿Vas por ruta? [speedKmh] ahora y [slowAgoMs] = hace cuánto fuiste a menos de [SLOW_KMH]. */
    fun onRoad(speedKmh: Int?, slowAgoMs: Long) = (speedKmh ?: 0) >= MIN_KMH && slowAgoMs >= STEADY_MS

    /** Velocidad (km/h) con la que subir esa pendiente cuesta [CLIMB_KW] kW, con [headwindKmh] en contra (negativo = a favor). */
    fun climbKmh(gradePct: Double, headwindKmh: Double = 0.0): Double {
        val th = Math.atan(gradePct / 100)
        val m = EcoAdvisor.massKg; val g = SlopeEstimator.G
        val w = headwindKmh / 3.6
        fun power(v: Double) = m * g * v * (sin(th) + EcoAdvisor.crr * cos(th)) + 0.5 * RHO * EcoAdvisor.cdA * (v + w) * abs(v + w) * v
        var lo = 0.5; var hi = 60.0
        if (power(hi) < CLIMB_KW * 1000) return hi * 3.6
        repeat(40) { val mid = (lo + hi) / 2; if (power(mid) < CLIMB_KW * 1000) lo = mid else hi = mid }
        return lo * 3.6
    }

    /** Velocidad (km/h) a la que el auto se estabiliza solo en esa bajada (pendiente negativa), o null si no avanza solo. */
    fun coastKmh(gradePct: Double, headwindKmh: Double = 0.0): Double? {
        val th = Math.atan(-gradePct / 100)
        val net = EcoAdvisor.massKg * SlopeEstimator.G * (sin(th) - EcoAdvisor.crr * cos(th))
        if (net <= 0) return null
        return (sqrt(2 * net / (RHO * EcoAdvisor.cdA)) * 3.6 - headwindKmh).takeIf { it > 0 }
    }

    /**
     * Modo carretera (8-dic, pedido del usuario: "siempre hay recomendaciones, habría que disminuir las condiciones"):
     * sin esperar ir rápido y parejo, y cuestas desde [EASY_LEN_M] m, [EASY_DEG]° y [EASY_RISE_M] m de desnivel.
     */
    const val EASY_LEN_M = 400.0
    const val EASY_RISE_M = 8.0
    const val EASY_DEG = 0.7
    const val EASY_DOWN_KMH = 50

    fun compute(profile: List<Pair<Double, Double>>?, onRoad: Boolean, headwindKmh: Double = 0.0, easy: Boolean = false): List<Hint> {
        if (!onRoad || profile == null) return emptyList()
        val minPct = Math.tan(Math.toRadians(if (easy) EASY_DEG else MIN_DEG)) * 100
        val minLen = if (easy) EASY_LEN_M else MIN_LEN_M
        val minRise = if (easy) EASY_RISE_M else MIN_RISE_M
        val slopes = runs(profile, if (easy) EASY_DEG else MIN_DEG).filter { it.kind != 0 }.let(::join)
            .filter { it.len >= minLen && abs(it.gradePct) >= minPct && abs(it.dh) >= minRise }
        val out = ArrayList<Hint>()
        for ((i, r) in slopes.withIndex()) {
            val nextStart = slopes.getOrNull(i + 1)?.start ?: Double.MAX_VALUE
            val end = minOf(maxOf(r.end, r.start + SECTION_M), nextStart)
            if (out.isNotEmpty() && r.start < out.last().endM) continue
            hintFor(r, end, headwindKmh, if (easy) EASY_DOWN_KMH else MIN_DOWN_KMH)?.let { out += it }
        }
        return out
    }

    private fun hintFor(r: Run, end: Double, headwindKmh: Double, minDown: Int): Hint? = if (r.kind > 0) {
        val v = climbKmh(r.gradePct, headwindKmh)
        if (v >= CRUISE_MAX) null
        // Subida de 1 km o más: crucero a ese número; más corta: deja que baje a ese número sin acelerar
        else Hint(r.start, end, round5(v).coerceIn(40, CRUISE_MAX), cruise = r.len >= SECTION_M, up = true)
    } else {
        val v = coastKmh(r.gradePct, headwindKmh)
        when {
            v == null || v < minDown -> null
            v <= CRUISE_MAX -> Hint(r.start, end, round5(v).coerceAtMost(CRUISE_MAX), cruise = true, up = false)
            else -> Hint(r.start, end, minOf(CAR_MAX, round5(v)), cruise = false, up = false)
        }
    }

    private fun round5(v: Double) = (v / 5).roundToInt() * 5

    internal class Run(val kind: Int, val start: Double, var end: Double, var dh: Double) {
        val len get() = end - start
        val gradePct get() = if (len > 0) dh / len * 100 else 0.0
    }

    /** Une subidas (o bajadas) separadas por un plano corto: es la misma cuesta. */
    private fun join(slopes: List<Run>): List<Run> {
        val out = ArrayList<Run>()
        for (r in slopes) {
            val last = out.lastOrNull()
            if (last != null && last.kind == r.kind && r.start - last.end < JOIN_FLAT_M) { last.dh += r.dh; last.end = r.end }
            else out += Run(r.kind, r.start, r.end, r.dh)
        }
        return out
    }

    /** Lo que viene (x ≥ 0) en pasos de 50 m, agrupado en subidas (+1), bajadas (−1) y plano (0). */
    internal fun runs(p: List<Pair<Double, Double>>, minDeg: Double = MIN_DEG): List<Run> {
        val ahead = p.filter { it.first >= -STEP_M }
        if (ahead.size < 3) return emptyList()
        val end = ahead.last().first
        val minPct = Math.tan(Math.toRadians(minDeg)) * 100
        val steps = ArrayList<Triple<Double, Double, Int>>()   // (x, pendiente %, tipo)
        var x = 0.0
        while (x + STEP_M <= end) {
            val g = (heightAt(ahead, x + STEP_M) - heightAt(ahead, x)) / STEP_M * 100
            steps += Triple(x, g, if (g >= minPct) 1 else if (g <= -minPct) -1 else 0)
            x += STEP_M
        }
        // Un paso suelto distinto entre dos iguales es ruido: se une a sus vecinos
        for (k in 1 until steps.size - 1)
            if (steps[k - 1].third == steps[k + 1].third && steps[k].third != steps[k - 1].third)
                steps[k] = steps[k].copy(third = steps[k - 1].third)
        val out = ArrayList<Run>()
        for ((sx, g, kind) in steps) {
            val last = out.lastOrNull()
            if (last != null && last.kind == kind) { last.end = sx + STEP_M; last.dh += g / 100 * STEP_M }
            else out += Run(kind, sx, sx + STEP_M, g / 100 * STEP_M)
        }
        return out
    }

    private fun heightAt(p: List<Pair<Double, Double>>, x: Double): Double {
        val i = p.indexOfFirst { it.first >= x }
        if (i <= 0) return p[if (i < 0) p.size - 1 else 0].second
        val (x0, h0) = p[i - 1]; val (x1, h1) = p[i]
        return h0 + (h1 - h0) * (x - x0) / (x1 - x0)
    }
}

/**
 * Fija los números: una sección, una vez calculada, queda con su número y solo avanza con el auto (no salta cada vez
 * que se recalcula la montañita). Trabaja en metros recorridos del viaje ([odoM]); entrega posiciones relativas al auto.
 *  - Una sección nueva solo se agrega más allá de las ya fijadas.
 *  - Si el camino cambió (doblaste) y una sección fijada por delante ya no aparece en [MISSES] cálculos seguidos, se borra.
 *  - El número de una sección fijada solo cambia si el viento en contra cambió más de [WIND_KMH] km/h.
 */
class HintLock {
    private class Locked(var startAbs: Double, var endAbs: Double, var kmh: Int, var cruise: Boolean, val up: Boolean,
                         var windAt: Double, var misses: Int = 0)
    private val locked = ArrayList<Locked>()

    fun clear() = locked.clear()

    fun update(odoM: Double, fresh: List<SpeedHints.Hint>, headwindKmh: Double): List<SpeedHints.Hint> {
        locked.removeAll { it.endAbs <= odoM }
        val freshAbs = fresh.map { Triple(odoM + it.startM, odoM + it.endM, it) }
        for (l in locked) {
            val match = freshAbs.firstOrNull { (s, e, h) -> h.up == l.up && s < l.endAbs && e > l.startAbs }
            if (match == null) { if (l.startAbs > odoM + 200) l.misses++ } else {
                l.misses = 0
                if (abs(headwindKmh - l.windAt) > WIND_KMH) { l.kmh = match.third.kmh; l.cruise = match.third.cruise; l.windAt = headwindKmh }
            }
        }
        locked.removeAll { it.misses >= MISSES }
        for ((s, e, h) in freshAbs) {
            val lastEnd = locked.maxOfOrNull { it.endAbs } ?: Double.NEGATIVE_INFINITY
            if (s < lastEnd - OVERLAP_M) continue
            locked += Locked(maxOf(s, lastEnd), e, h.kmh, h.cruise, h.up, headwindKmh)
        }
        return locked.sortedBy { it.startAbs }.map { SpeedHints.Hint(it.startAbs - odoM, it.endAbs - odoM, it.kmh, it.cruise, it.up) }
    }

    companion object {
        const val MISSES = 3
        const val WIND_KMH = 10.0
        private const val OVERLAP_M = 100.0
    }
}

/**
 * Cinta de tramos de la franja (15-dic, pedido del usuario: "secciones fijas donde debo ir a cierta velocidad; mientras
 * manejo no quiero ver aparecer números, solo que vengan de derecha a izquierda a medida que avanzo").
 *  - Todo el camino que viene queda cortado en tramos de ≥ [Tramos.MIN_M] con su número, también los planos (la máxima
 *    o 102): la franja es continua.
 *  - Se calcula [Horizon.CALC_M] adelante y se muestra [Horizon.AHEAD_M]. Un tramo se fija solo cuando se conoce
 *    [CONFIRM_M] más allá de su fin (o, si es muy largo, su parte ya conocida, que después se alarga fuera de pantalla):
 *    lo que entra por la derecha ya está fijo.
 *  - Los bordes de un tramo fijado no cambian nunca; su número solo si el viento cambió más de [WIND_KMH] km/h.
 *  - Si doblas y un tramo por delante ya no está en el camino nuevo (2 cálculos seguidos), se borran él y los siguientes.
 * Trabaja en metros recorridos del viaje. Lógica sin Android para poder probarla.
 */
class Cinta {
    private class T(val start: Double, var end: Double, var kmh: Int, var grade: Double, val limit: Int, var wind: Double,
                    val la: Double, val lo: Double, var misses: Int = 0, var mine: Int? = null)
    private val fixed = ArrayList<T>()

    fun clear() { fixed.clear(); speeds.clear() }

    /**
     * [odo]: metros del viaje donde se armó [segs] (relativos al auto); [ahead]: el camino (distancia, lat, lon);
     * [knownM]: hasta dónde hay alturas por delante.
     */
    fun update(odo: Double, segs: List<Tramos.Seg>, ahead: List<Triple<Double, Double, Double>>, knownM: Double,
               headwind: Double): List<SpeedHints.Hint> {
        fixed.removeAll { it.end <= odo }
        // ¿Sigue cada tramo en el camino? (doblaste)
        for (t in fixed) {
            val rel = t.start - odo
            if (rel <= 0) { t.misses = 0; continue }
            val p = pointAt(ahead, rel)
            if (p == null) continue
            if (meters(p.first, p.second, t.la, t.lo) > OFF_PATH_M) t.misses++ else t.misses = 0
        }
        val bad = fixed.indexOfFirst { it.misses >= 2 }
        if (bad >= 0) while (fixed.size > bad) fixed.removeAt(fixed.size - 1)
        // Viento (15-dic, pedido del usuario): lo único que cambia un número, también en pantalla; los bordes nunca
        for (t in fixed) if (abs(headwind - t.wind) > WIND_KMH) {
            t.kmh = Tramos.target(t.grade, t.limit, headwind); t.wind = headwind
        }
        // Tramos nuevos al final de la cinta
        val sure = minOf(knownM, ahead.lastOrNull()?.first ?: 0.0) - CONFIRM_M
        var front = maxOf(fixed.lastOrNull()?.end ?: odo, odo)
        for (s in segs) {
            val ea = odo + minOf(s.end, sure)
            if (ea <= front + 1) { if (s.end > sure) break else continue }
            val start = maxOf(odo + s.start, front)
            val last = fixed.lastOrNull()
            val hidden = last != null && last.end > odo + Horizon.AHEAD_M && abs(last.end - start) < 1
            // El mismo número a continuación, o un pedazo corto: se alarga el último (si su fin aún no se ve)
            if (hidden && (last!!.kmh == s.kmh || ea - start < Tramos.MIN_M)) {
                if (last.kmh == s.kmh || s.end <= sure) {
                    last.grade = (last.grade * (last.end - last.start) + s.gradePct * (ea - last.end)) / (ea - last.start)
                    last.end = ea; front = ea
                }
                if (s.end > sure) break else continue
            }
            if (ea - start < Tramos.MIN_M) break          // todavía no se sabe lo suficiente
            val p = pointAt(ahead, start - odo) ?: break
            fixed += T(start, ea, s.kmh, s.gradePct, s.limit, headwind, p.first, p.second)
            front = ea
            if (s.end > sure) break
        }
        return fixed.map { SpeedHints.Hint(it.start - odo, it.end - odo, it.mine ?: it.kmh, cruise = true, up = it.grade > 0) }
    }

    // ---- Tu velocidad en vez de la teórica (15-dic, pedido del usuario) ----
    // "Si voy a 102 y me sugieres 101, cambia a 102; si voy a 80, cambia a 80 o mantén la teórica solo si seguirla es
    // mucho mejor". En el tramo en que vas, con velocidad pareja ≥ [STEADY_MS] (±[STEADY_KMH]): si la fuerza para ir
    // a tu velocidad (rodadura + pendiente + aire con viento) difiere de la de la teórica en ≤ [ADOPT_IN] de la fuerza en
    // plano a la teórica, el número pasa a ser el tuyo. Histéresis: se vuelve a la teórica recién sobre [ADOPT_OUT] y con
    // la nueva velocidad pareja (un frenazo por un camión no cambia nada); el número adoptado solo se mueve si tu
    // velocidad pareja se aleja ≥ [STEP_KMH]. Nunca sobre el tope del tramo (máxima, o 102 donde es 100).
    private val speeds = ArrayDeque<Pair<Long, Double>>()

    /** [kmh]: tu velocidad del tablero (o GPS corregido); llamar en cada vuelta antes de [update]. */
    fun noteSpeed(nowMs: Long, kmh: Double?, odo: Double, headwind: Double) {
        if (kmh == null) { speeds.clear(); return }
        speeds.addLast(nowMs to kmh)
        while (speeds.size > 2 && nowMs - speeds.first().first > STEADY_MS + 2_000) speeds.removeFirst()
        val t = fixed.firstOrNull { it.start <= odo && it.end > odo } ?: return
        val win = speeds.filter { nowMs - it.first <= STEADY_MS }
        val steady = speeds.isNotEmpty() && nowMs - speeds.first().first >= STEADY_MS &&
            win.maxOf { it.second } - win.minOf { it.second } <= 2 * STEADY_KMH
        if (!steady) return
        val v = win.map { it.second }.average()
        val cap = Tramos.cap(t.limit)
        val rel = extraRel(v, t.kmh.toDouble(), t.grade, headwind)
        val cur = t.mine
        t.mine = when {
            v > cap + 0.5 -> null
            cur == null -> if (rel <= ADOPT_IN) v.roundToInt().coerceAtMost(cap) else null
            rel > ADOPT_OUT -> null
            abs(v - cur) >= STEP_KMH -> v.roundToInt().coerceAtMost(cap)
            else -> cur
        }
    }

    companion object {
        const val CONFIRM_M = 1_000.0
        const val WIND_KMH = 10.0
        const val OFF_PATH_M = 60.0
        const val STEADY_MS = 10_000L
        const val STEADY_KMH = 2.0
        const val ADOPT_IN = 0.05
        const val ADOPT_OUT = 0.08
        const val STEP_KMH = 3.0

        /** Fuerza para mantener [kmh] en esa pendiente con ese viento en contra (N). */
        fun force(kmh: Double, gradePct: Double, headwind: Double): Double {
            val th = Math.atan(gradePct / 100); val v = kmh / 3.6; val w = headwind / 3.6
            return EcoAdvisor.massKg * SlopeEstimator.G * (sin(th) + EcoAdvisor.crr * cos(th)) + 0.5 * 1.2 * EcoAdvisor.cdA * (v + w) * abs(v + w)
        }

        /** Diferencia de fuerza entre tu velocidad y la teórica, relativa a la fuerza en plano a la teórica. */
        fun extraRel(mine: Double, theory: Double, gradePct: Double, headwind: Double): Double =
            abs(force(mine, gradePct, headwind) - force(theory, gradePct, headwind)) / force(theory, 0.0, headwind).coerceAtLeast(50.0)
    }

    private fun pointAt(path: List<Triple<Double, Double, Double>>, d: Double): Pair<Double, Double>? {
        if (path.size < 2 || d > path.last().first) return null
        val i = path.indexOfFirst { it.first >= d }
        if (i <= 0) return path.first().let { it.second to it.third }
        val a = path[i - 1]; val b = path[i]
        val f = if (b.first == a.first) 0.0 else (d - a.first) / (b.first - a.first)
        return a.second + (b.second - a.second) * f to a.third + (b.third - a.third) * f
    }

    private fun meters(la1: Double, lo1: Double, la2: Double, lo2: Double) =
        Math.hypot((la2 - la1) * 110_540.0, (lo2 - lo1) * 111_320.0 * cos(Math.toRadians(la1)))

}
