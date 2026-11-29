package cl.faith.thecat.toolkit

import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Calibración automática para un teléfono que se saca y se pone en el soporte (el Moto).
 *
 * - Con el auto detenido y el teléfono quieto, la medida del acelerómetro es la gravedad: da "arriba".
 * - Si el teléfono se manipula (sacudidas fuertes con el auto detenido) y al quedar quieto de nuevo la gravedad
 *   cambió de dirección más de [MOVED_DEG], el teléfono quedó en otra posición: hay que recalibrar.
 *   Como el auto no se movió entre ambas mediciones, la inclinación del lugar es la misma y no confunde.
 * - Si el auto avanzó entre medio, solo se recalibra con cambios grandes ([MOVED_FAR_DEG]); un cambio menor
 *   puede ser la pendiente de otra calle y lo corrige [GradeBias].
 */
class MountWatcher {
    sealed class Event {
        /** Primera calibración: "arriba" aproximado (incluye la pendiente del lugar; GradeBias la corrige después). */
        data class Initial(val up: Vec) : Event()
        /** El teléfono cambió de posición en el soporte. */
        data class Moved(val up: Vec, val degrees: Double) : Event()
    }

    private val window = ArrayDeque<Pair<Long, Vec>>()
    private var reference: Vec? = null
    private var handled = false
    private var movedSinceReference = false
    private var stillSince = 0L
    private var reportedThisStill = false

    /** Muestra del acelerómetro (m/s²) en [tMs]; [speed] m/s del GPS (null si no hay). Devuelve un evento o null. */
    fun onAccel(tMs: Long, a: Vec, speed: Double?, haveUp: Boolean): Event? {
        window.addLast(tMs to a)
        while (window.isNotEmpty() && tMs - window.first().first > WINDOW_MS) window.removeFirst()
        if ((speed ?: 0.0) > 1.0) movedSinceReference = true
        val carStopped = (speed ?: 0.0) < 0.5
        if (window.size < 20 || window.last().first - window.first().first < WINDOW_MS * 0.75) return null

        val mean = window.fold(vec(0.0, 0.0, 0.0)) { s, p -> s + p.second } * (1.0 / window.size)
        val spread = sqrt(window.sumOf { (it.second - mean).let { d -> d dot d } } / window.size)

        if (spread > HANDLED_SPREAD && (speed ?: 0.0) < 2.0) { handled = true; stillSince = 0; return null }
        if (!(carStopped && spread < STILL_SPREAD)) { stillSince = 0; return null }
        if (stillSince == 0L) { stillSince = tMs; reportedThisStill = false }
        if (tMs - stillSince < STILL_MS || reportedThisStill) return null
        reportedThisStill = true

        val g = mean.unit()
        val ref = reference
        reference = g
        val wasHandled = handled
        val moved = movedSinceReference
        handled = false
        movedSinceReference = false
        if (!haveUp) return Event.Initial(g)
        if (ref == null || !wasHandled) return null
        val deg = angleDeg(ref, g)
        val limit = if (moved) MOVED_FAR_DEG else MOVED_DEG
        return if (deg > limit) Event.Moved(g, deg) else null
    }

    companion object {
        const val WINDOW_MS = 2_000L
        const val STILL_MS = 2_000L
        const val STILL_SPREAD = 0.12    // m/s²: teléfono quieto en el soporte
        const val HANDLED_SPREAD = 1.2   // m/s²: alguien lo está tomando o acomodando
        const val MOVED_DEG = 2.5
        const val MOVED_FAR_DEG = 12.0

        fun angleDeg(a: Vec, b: Vec): Double =
            Math.toDegrees(acos((a.unit() dot b.unit()).coerceIn(-1.0, 1.0)))
    }
}

/**
 * Corrige el error fijo de la pendiente comparándola con la altura (barómetro si hay, si no GPS) en tramos de
 * [SEGMENT_M] metros. Un "arriba" mal calibrado (por ejemplo, medido en una calle en pendiente) produce justo
 * un error constante en la pendiente, que este filtro estima y resta.
 */
class GradeBias(var bias: Double = 0.0, var segments: Int = 0) {
    private var dist = 0.0
    private var sumGradeDs = 0.0
    private var altStart: Double? = null

    /** Llamar una vez por segundo. [ds] m recorridos; [rawGrade] % sin corregir; [altitude] m (null si no hay). */
    fun update(ds: Double, speed: Double?, rawGrade: Double?, altitude: Double?) {
        if (rawGrade == null || altitude == null || (speed ?: 0.0) < 3.0) {
            // Sin datos o detenido: el tramo sigue, pero sin sumar distancia
            if (altitude == null) restart()
            return
        }
        if (altStart == null) { altStart = altitude; dist = 0.0; sumGradeDs = 0.0; return }
        dist += ds
        sumGradeDs += rawGrade * ds
        if (dist < SEGMENT_M) return
        val accGrade = sumGradeDs / dist
        val altGrade = (altitude - altStart!!) / dist * 100
        val diff = accGrade - altGrade
        if (kotlin.math.abs(diff) < 25) {
            segments++
            val k = if (segments <= 3) 1.0 / segments else 0.25
            bias += (diff - bias) * k
            bias = bias.coerceIn(-20.0, 20.0)
        }
        altStart = altitude; dist = 0.0; sumGradeDs = 0.0
    }

    fun restart() { altStart = null; dist = 0.0; sumGradeDs = 0.0 }

    fun reset() { bias = 0.0; segments = 0; restart() }

    fun correct(raw: Double?): Double? = raw?.let { it - bias }

    companion object { const val SEGMENT_M = 400.0 }
}
