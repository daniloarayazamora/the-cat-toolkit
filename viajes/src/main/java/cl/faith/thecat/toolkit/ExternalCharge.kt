package cl.faith.thecat.toolkit

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** Una lectura del tablero cargando: hora (del teléfono), %, minutos para lleno que dice el auto y autonomía NEDC. */
data class DashPoint(val tMs: Long, val soc: Int, val minutesToFull: Int?, val range: Int?) {
    fun toJson(): JSONObject = JSONObject().put("t", tMs).put("soc", soc)
        .put("min", minutesToFull ?: JSONObject.NULL).put("km", range ?: JSONObject.NULL)

    companion object {
        fun fromJson(j: JSONObject) = DashPoint(j.getLong("t"), j.getInt("soc"),
            j.optInt("min", -1).takeIf { !j.isNull("min") && it >= 0 }, j.optInt("km", -1).takeIf { !j.isNull("km") && it >= 0 })
        fun listToJson(l: List<DashPoint>) = JSONArray().apply { l.forEach { put(it.toJson()) } }.toString()
        fun listFromJson(s: String?): List<DashPoint> = runCatching {
            val a = JSONArray(s ?: return emptyList()); (0 until a.length()).map { fromJson(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }
}

/**
 * Carga fuera de casa (cargador lento AC) a partir de las lecturas del tablero. Velocidad (%/h), en este orden:
 *  1. medida: entre la primera y la última lectura (≥ 10 min y ≥ 2 % de diferencia);
 *  2. la de este cargador, recordada de cargas anteriores en el mismo lugar ([knownRate]);
 *  3. la que se deduce del tiempo que dice el auto (promedio hasta 100 %, ya incluye el final lento).
 * Con 1 y 2 la carga se considera a esa velocidad hasta 90 % y a la mitad desde ahí (el final siempre es más lento).
 * Lógica pura (probada).
 */
class ExternalCharge(val points: List<DashPoint>, val knownRate: Double? = null) {
    init { require(points.isNotEmpty()) }
    val first get() = points.first()
    val last get() = points.last()
    val t0Ms get() = first.tMs
    val soc0 get() = first.soc

    val measuredRate: Double? get() {
        val dtH = (last.tMs - first.tMs) / 3_600_000.0
        val dSoc = last.soc - first.soc
        return if (dtH >= 10 / 60.0 && dSoc >= 2) dSoc / dtH else null
    }
    /** Velocidad promedio hasta 100 % según el auto (última lectura con tiempo). */
    val carRate: Double? get() = points.lastOrNull { it.minutesToFull != null && it.minutesToFull > 0 }
        ?.let { p -> (100 - p.soc) / (p.minutesToFull!! / 60.0) }?.takeIf { it > 0 }

    enum class Source { MEDIDA, ESTE_CARGADOR, AUTO, NINGUNA }
    val source: Source get() = when {
        measuredRate != null -> Source.MEDIDA; knownRate != null -> Source.ESTE_CARGADOR
        carRate != null -> Source.AUTO; else -> Source.NINGUNA
    }
    /** %/h usada para estimar (null si no hay ninguna). */
    val rate: Double? get() = measuredRate ?: knownRate ?: carRate
    private val tapered get() = source == Source.MEDIDA || source == Source.ESTE_CARGADOR

    /** Potencia que llega a la batería (kW), con la velocidad usada. */
    val batteryKw: Double? get() = rate?.let { it * Charger.BATTERY_KWH / 100 }

    fun socAt(tMs: Long): Double {
        val r = rate ?: return last.soc.toDouble()
        val h = (tMs - last.tMs).coerceAtLeast(0) / 3_600_000.0
        return if (tapered) advance(last.soc.toDouble(), h, r) else (last.soc + r * h).coerceAtMost(100.0)
    }
    fun socAtInt(tMs: Long) = socAt(tMs).roundToInt()

    /** Hora estimada de 100 %. */
    val fullMs: Long get() {
        val r = rate ?: return last.tMs + 12 * 3_600_000L
        val h = if (tapered) hoursToFull(last.soc.toDouble(), r) else (100 - last.soc) / r
        return last.tMs + (h * 3_600_000).toLong()
    }
    /** Se muestra hasta 1 h después de la hora de lleno. */
    fun showing(tMs: Long) = tMs < fullMs + 60 * 60_000L

    companion object {
        const val TAPER_FROM = 90.0
        fun advance(soc: Double, hours: Double, r: Double): Double {
            var s = soc; var h = hours
            if (s < TAPER_FROM) {
                val h90 = (TAPER_FROM - s) / r
                if (h <= h90) return s + r * h
                s = TAPER_FROM; h -= h90
            }
            return (s + r / 2 * h).coerceAtMost(100.0)
        }
        fun hoursToFull(soc: Double, r: Double) =
            (if (soc < TAPER_FROM) (TAPER_FROM - soc) / r else 0.0) + (100 - maxOf(soc, TAPER_FROM)) / (r / 2)

        fun fromReading(soc: Int, minutesToFull: Int, nowMs: Long) =
            ExternalCharge(listOf(DashPoint(nowMs, soc.coerceIn(0, 100), minutesToFull, null)))
    }
}

/**
 * ¿La lectura es creíble? La autonomía NEDC dividida por el % es casi constante (≈ 3 km por %); si una lectura se
 * aleja más de 35 % de lo aprendido, el lector se equivocó en algún número. Lógica pura (probada).
 */
object DashCheck {
    fun consistent(soc: Int?, range: Int?, kmPerPct: Double?): Boolean {
        if (soc == null || range == null || kmPerPct == null || soc < 5) return true
        return abs(range.toDouble() / soc / kmPerPct - 1) <= 0.35
    }
    /** Actualiza el km por % aprendido con una lectura aceptada. */
    fun learn(old: Double?, soc: Int, range: Int): Double? {
        if (soc < 5 || range <= 0) return old
        val r = range.toDouble() / soc
        return if (old == null) r else 0.8 * old + 0.2 * r
    }
}
