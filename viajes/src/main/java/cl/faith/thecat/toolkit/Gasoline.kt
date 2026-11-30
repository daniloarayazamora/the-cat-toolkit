package cl.faith.thecat.toolkit

import kotlin.math.max
import kotlin.math.min

/**
 * Cuánta bencina habría gastado un Kia Morning 1.0 mecánico haciendo el mismo viaje, segundo a segundo
 * (para la línea "ahorro vs bencina" del balance). Mismo modelo que tools/morning.py:
 *  - potencia en las ruedas = inercia + pendiente + rodadura + aire;
 *  - detenido: ralentí ([idleGs]); frenando o bajando: corta inyección sobre 15 km/h y no recupera nada;
 *  - avanzando: ralentí + potencia × [bGkJ].
 * [idleGs] y [bGkJ] se calibran con el ciclo oficial NEDC para que dé las cifras de la ficha de Kia Chile
 * (urbano 15,2 km/l, extraurbano 24,4 km/l). En la calle un Morning gasta algo más: el ahorro es un piso.
 */
object Gasoline {
    const val MASS = 1040.0
    const val CRR = 0.010
    const val CDA = 0.68
    const val RHO = 1.20
    const val G = 9.81
    const val DENSITY = 0.745            // kg/l
    const val URBAN_KML = 15.2
    const val EXTRA_KML = 24.4

    /** Gramos en un segundo, de v0 a v1 (m/s) con esa pendiente (fracción). */
    fun step(v0: Double, v1: Double, grade: Double, idle: Double = idleGs, b: Double = bGkJ): Double {
        val v = (v0 + v1) / 2
        if (v < 0.3) return idle
        val p = (MASS * (v1 - v0) + MASS * G * grade + CRR * MASS * G + 0.5 * RHO * CDA * v * v) * v / 1000
        return if (p <= 0) (if (v * 3.6 > 15) 0.0 else idle) else idle + b * p
    }

    fun grams(kmh: List<Double>, grade: List<Double>? = null, idle: Double = idleGs, b: Double = bGkJ): Double =
        (1 until kmh.size).sumOf { i -> step(kmh[i - 1] / 3.6, kmh[i] / 3.6, grade?.get(i) ?: 0.0, idle, b) }

    fun km(kmh: List<Double>) = (1 until kmh.size).sumOf { (kmh[it - 1] + kmh[it]) / 2 / 3.6 } / 1000
    fun liters(kmh: List<Double>, grade: List<Double>? = null) = grams(kmh, grade) / DENSITY / 1000

    /** Ciclo NEDC: 4 × ECE-15 (urbano) y EUDC (extraurbano), km/h por segundo. */
    fun nedc(): Pair<List<Double>, List<Double>> {
        fun profile(pts: List<Pair<Int, Int>>): List<Double> = pts.zipWithNext().flatMap { (a, b) ->
            (a.first until b.first).map { t -> a.second + (b.second - a.second) * (t - a.first).toDouble() / (b.first - a.first) }
        }
        val ece = profile(listOf(0 to 0, 11 to 0, 15 to 15, 23 to 15, 28 to 0, 49 to 0, 61 to 32, 85 to 32, 96 to 0, 117 to 0,
            143 to 50, 155 to 50, 163 to 35, 176 to 35, 188 to 0, 195 to 0))
        val eudc = profile(listOf(0 to 0, 20 to 0, 61 to 70, 111 to 70, 119 to 50, 188 to 50, 201 to 70, 251 to 70, 286 to 100,
            316 to 100, 336 to 120, 346 to 120, 380 to 0, 400 to 0)) + 0.0
        return (ece + ece + ece + ece + 0.0) to eudc
    }

    private val calibration: Pair<Double, Double> by lazy {
        val (ece, eudc) = nedc()
        fun row(v: List<Double>, kml: Double) = Triple(grams(v, null, 1.0, 0.0), grams(v, null, 0.0, 1.0), km(v) / kml * DENSITY * 1000)
        val (a1, b1, c1) = row(ece, URBAN_KML); val (a2, b2, c2) = row(eudc, EXTRA_KML)
        val det = a1 * b2 - a2 * b1
        (c1 * b2 - c2 * b1) / det to (a1 * c2 - a2 * c1) / det
    }
    val idleGs get() = calibration.first
    val bGkJ get() = calibration.second

    /**
     * Medidor durante el viaje: recibe cada segundo la velocidad (km/h) y la altura del terreno (m, del DEM).
     * Suaviza la velocidad (el GPS salta y cada salto parecería una aceleración), limita la aceleración a ±3 m/s²
     * y saca la pendiente de la altura en los últimos ~150 m.
     */
    class Meter {
        private val raw = ArrayDeque<Double>()
        private var lastV: Double? = null
        private var dist = 0.0
        private val elev = ArrayDeque<Pair<Double, Double>>()      // (distancia m, altura m)
        var grams = 0.0; private set
        val liters get() = grams / DENSITY / 1000

        fun feed(kmh: Double?, elevationM: Double?) {
            raw.addLast(kmh ?: raw.lastOrNull() ?: 0.0)
            if (raw.size > 5) raw.removeFirst()
            val prev = lastV
            var v = raw.average()
            if (prev != null) v = min(max(v, prev - 10.8), prev + 10.8)
            lastV = v
            if (prev == null) return
            dist += (prev + v) / 2 / 3.6
            var grade = 0.0
            if (elevationM != null) {
                elev.addLast(dist to elevationM)
                while (elev.size > 2 && dist - elev[1].first >= 150) elev.removeFirst()
                val (d0, e0) = elev.first()
                if (dist - d0 > 100) grade = ((elevationM - e0) / (dist - d0)).coerceIn(-0.15, 0.15)
            }
            grams += step(prev / 3.6, v / 3.6, grade)
        }
    }
}
