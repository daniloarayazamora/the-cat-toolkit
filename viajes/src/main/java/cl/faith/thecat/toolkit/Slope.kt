package cl.faith.thecat.toolkit

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.sqrt
import kotlin.math.tan

// ------------------------------------------------------------ vectores 3D mínimos

typealias Vec = DoubleArray

fun vec(x: Double, y: Double, z: Double): Vec = doubleArrayOf(x, y, z)
infix fun Vec.dot(o: Vec) = this[0] * o[0] + this[1] * o[1] + this[2] * o[2]
operator fun Vec.plus(o: Vec) = vec(this[0] + o[0], this[1] + o[1], this[2] + o[2])
operator fun Vec.minus(o: Vec) = vec(this[0] - o[0], this[1] - o[1], this[2] - o[2])
operator fun Vec.times(k: Double) = vec(this[0] * k, this[1] * k, this[2] * k)
fun Vec.norm() = sqrt(this dot this)
fun Vec.unit(): Vec = this * (1.0 / norm())
fun Vec.encode() = joinToString(",")
fun decodeVec(s: String?): Vec? = s?.split(",")?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 3 }?.toDoubleArray()

/**
 * Estima la pendiente con el acelerómetro de un teléfono FIJO en el auto.
 *
 * El acelerómetro mide gravedad + aceleración del auto. A lo largo del eje "adelante" del auto:
 *     medida·adelante = g·sen(pendiente) + dv/dt
 * La aceleración dv/dt se obtiene de la velocidad (GPS) y se resta.
 *
 * [up]: dirección "arriba" del auto en plano, en coordenadas del teléfono (se calibra).
 * [forward]: dirección "adelante" del auto (se aprende sola al acelerar y frenar en línea recta).
 */
class SlopeEstimator(var up: Vec? = null, var forward: Vec? = null) {
    private var lowPass: Vec? = null
    private var lastAccelT = 0L
    private val speeds = ArrayDeque<Pair<Long, Double>>() // (ms, m/s)
    private var learnSum = vec(0.0, 0.0, 0.0)
    private var learnWeight = 0.0

    /** Muestra del acelerómetro (m/s²) en tiempo [t] ms. */
    fun onAccel(t: Long, a: Vec) {
        val lp = lowPass
        lowPass = if (lp == null) a else {
            val dt = ((t - lastAccelT).coerceIn(1, 500)) / 1000.0
            val k = dt / (TAU + dt)
            lp + (a - lp) * k
        }
        lastAccelT = t
        learnForward()
    }

    /** Velocidad del auto (m/s) en tiempo [t] ms. */
    fun onSpeed(t: Long, v: Double) {
        speeds.addLast(t to v)
        while (speeds.isNotEmpty() && t - speeds.first().first > 4_000) speeds.removeFirst()
    }

    fun speed(): Double? = speeds.lastOrNull()?.second

    /** Aceleración del auto por regresión lineal de la velocidad en los últimos 3 s. */
    fun dvdt(): Double? {
        val last = speeds.lastOrNull() ?: return null
        val s = speeds.filter { last.first - it.first <= 3_000 }
        if (s.size < 3 || s.last().first - s.first().first < 1_500) return null
        val t0 = s.first().first
        val xs = s.map { (it.first - t0) / 1000.0 }
        val ys = s.map { it.second }
        val mx = xs.average(); val my = ys.average()
        val den = xs.sumOf { (it - mx) * (it - mx) }
        return if (den == 0.0) null else xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / den
    }

    /** Acumula la dirección de la aceleración horizontal cuando el auto acelera o frena con fuerza. */
    private fun learnForward() {
        val u = up ?: return
        val lp = lowPass ?: return
        val a = dvdt() ?: return
        if (abs(a) < 0.7 || (speed() ?: 0.0) < 3.0) return
        val horizontal = lp - u * (lp dot u)
        learnSum = learnSum + horizontal * (1.0 / a)
        learnWeight += 1.0
        if (learnWeight >= LEARN_SAMPLES) {
            val f = learnSum - u * (learnSum dot u)
            if (f.norm() > 0) forward = f.unit()
        }
    }

    val ready get() = up != null && forward != null

    /** Pendiente en % (positivo = subida), o null si falta calibrar o no hay velocidad. */
    fun gradePercent(): Double? {
        val f = forward ?: return null
        val lp = lowPass ?: return null
        val a = dvdt() ?: if ((speed() ?: return null) < 0.5) 0.0 else return null
        val s = ((lp dot f) - a) / G
        return 100.0 * tan(asin(s.coerceIn(-0.3, 0.3)))
    }

    /** Si el teléfono se movió, hay que volver a aprender "adelante". */
    fun resetForward() { forward = null; learnSum = vec(0.0, 0.0, 0.0); learnWeight = 0.0 }

    companion object {
        const val G = 9.81
        const val TAU = 1.5        // s, suavizado del acelerómetro
        const val LEARN_SAMPLES = 150.0 // ~3 s de aceleración/frenado fuerte a 50 Hz

        /** "Arriba" a partir de dos mediciones detenido en sentidos opuestos: la pendiente del lugar se cancela. */
        fun upFromTwo(a: Vec, b: Vec): Vec = (a.unit() + b.unit()).unit()
    }
}

// ------------------------------------------------------------ consejos de manejo

enum class Terrain { SUBIDA, PLANO, BAJADA }

data class Advice(val terrain: Terrain, val text: String, val speech: String)

/**
 * Sugerencias para ahorrar carga según la pendiente. Valores aproximados del JAC e-JS1.
 * En bajada: velocidad a la que el auto se mantiene solo (la gravedad iguala al roce del aire y de las ruedas),
 *   v = √(2·m·g·(sen θ − Crr) / (ρ·Cd·A)), con tope [cap].
 */
object EcoAdvisor {
    var massKg = 1150.0   // auto + conductor
    var cdA = 0.72        // m² (confirmado 12-dic con bajadas sobre 110 km/h, en caída libre; ver Config.PRESETS)
    var crr = 0.011       // resistencia a la rodadura
    private const val RHO = 1.2

    fun coastSpeedKmh(gradePercent: Double): Double? {
        val sin = -gradePercent / 100.0 / sqrt(1 + (gradePercent / 100.0) * (gradePercent / 100.0))
        val net = massKg * SlopeEstimator.G * (sin - crr)
        if (net <= 0) return null
        return sqrt(2 * net / (RHO * cdA)) * 3.6
    }

    fun advise(gradePercent: Double, speedKmh: Int?, cap: Int = 110): Advice {
        val g = "%.1f".format(abs(gradePercent))
        return when {
            gradePercent <= -1.0 -> {
                val coast = coastSpeedKmh(gradePercent)
                if (coast == null || coast < 30) {
                    Advice(Terrain.BAJADA, "↘ $g %  suelta el acelerador; casi no gasta", "bajada suave, suelta el acelerador")
                } else {
                    val target = minOf(cap, (coast / 5).toInt() * 5)
                    Advice(Terrain.BAJADA, "↘ $g %  deja que suba hasta ~$target km/h sin acelerar",
                        "bajada, deja que suba hasta $target sin acelerar")
                }
            }
            gradePercent >= 1.0 -> {
                // Número fijo por física (no según cómo vas): la velocidad que gasta una potencia razonable
                val v = SpeedHints.climbKmh(gradePercent)
                val t = if (v < SpeedHints.CRUISE_MAX) "; deja que baje a ~${maxOf(40, (v / 5).toInt() * 5)} km/h" else ""
                Advice(Terrain.SUBIDA, "↗ $g %  no aceleres para mantener$t", "subida, deja que baje un poco la velocidad")
            }
            else -> Advice(Terrain.PLANO, "→ plano  acelerador constante, lo más lento que permita el tráfico", "plano, acelerador constante")
        }
    }
}
