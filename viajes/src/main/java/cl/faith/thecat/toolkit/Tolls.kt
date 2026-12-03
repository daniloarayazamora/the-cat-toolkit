package cl.faith.thecat.toolkit

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.hypot

/**
 * Peajes que no llegan por correo, detectados al terminar cada viaje (pedido del usuario, 30-nov): plazas manuales
 * (Ruta 60 CH, Túnel El Melón) y las de Autopase (Las Vegas, Pichidangui), que cobra por TAG pero no manda boletas.
 * Mismas plazas, tarifas y reglas que tools/peajes_recorridos.py (la historia anterior a la app).
 * - Se pasa por una plaza si el recorrido llega a menos de [NEAR_M] de su caseta.
 * - Las laterales de la Ruta 60 CH no se cuentan: no se sabe si se pagaron (solo al entrar o salir por esa rampa).
 * - Tarifas oficiales de autos por vigencia; hora punta de la Ruta 60 CH según día, hora, sentido, temporada y
 *   fines de semana largos. Después de la última vigencia conocida se usa la última tarifa (avisar para actualizar).
 */
object Tolls {
    data class Plaza(val name: String, val lat: Double, val lon: Double, val operator: String, val payment: String)
    data class Charge(val ms: Long, val plaza: Plaza, val pesos: Int, val kind: String, val towardAndes: Boolean)

    const val NEAR_M = 80.0
    /** Plaza con vías de TAG y de pago manual: con TAG el cobro llega en la boleta, sin aviso ni registro aquí. */
    const val TAG_O_MANUAL = "TAG o manual"

    /** Interruptor "Tengo TAG" (por omisión sí; sin TAG, p. ej. si te lo roban, avisa y anota todas las plazas). */
    fun hasTag(c: android.content.Context) = c.getSharedPreferences("peajes", 0).getBoolean("tag", true)
    fun setTag(c: android.content.Context, on: Boolean) = c.getSharedPreferences("peajes", 0).edit().putBoolean("tag", on).apply()

    /** Plazas que importan: con TAG, las exclusivamente manuales (y las estimadas, solo para anotarlas). */
    fun relevant(p: Plaza, tag: Boolean) = !tag || p.payment != TAG_O_MANUAL
    private val ZONE: ZoneId = ZoneId.of("America/Santiago")
    private const val VINA_LAT = -33.0245
    private const val VINA_LON = -71.5518

    val PLAZAS = listOf(
        Plaza("Troncal Quillota", -32.93497, -71.2883, "Autopista Los Andes (Ruta 60 CH)", "manual"),
        Plaza("Panquehue", -32.76025, -70.8283, "Autopista Los Andes (Ruta 60 CH)", "manual"),
        Plaza("Túnel El Melón", -32.6296, -71.2307, "Túnel El Melón (Ruta 5)", "manual"),
        // Ruta 68 (Rutas del Pacífico), posiciones de OpenStreetMap (2-dic-2026); efectivo o tarjeta, también TAG
        Plaza("Troncal Sur", -33.06314, -71.43409, "Rutas del Pacífico (Troncal Sur)", TAG_O_MANUAL),
        Plaza("Zapata", -33.37110, -71.29977, "Rutas del Pacífico (Ruta 68)", TAG_O_MANUAL),
        Plaza("Lo Prado", -33.45689, -70.89853, "Rutas del Pacífico (Ruta 68)", TAG_O_MANUAL),
        Plaza("Las Vegas", -32.8438, -70.9892, "Autopase (Ruta 5 Norte)", "TAG, estimado"),
        Plaza("Pichidangui", -32.1749, -71.5209, "Autopase (Ruta 5 Norte)", "TAG, estimado"),
    )

    /** Feriados de Chile (2027 aproximado: revisar cuando se publique el calendario oficial). */
    private val HOLIDAYS = ("2025-01-01 2025-04-18 2025-04-19 2025-05-01 2025-05-21 2025-06-20 2025-06-29 2025-07-16 " +
        "2025-08-15 2025-09-18 2025-09-19 2025-10-12 2025-10-31 2025-11-01 2025-11-16 2025-12-08 2025-12-14 2025-12-25 " +
        "2026-01-01 2026-04-03 2026-04-04 2026-05-01 2026-05-21 2026-06-21 2026-06-29 2026-07-16 2026-08-15 2026-09-18 " +
        "2026-09-19 2026-10-12 2026-10-31 2026-11-01 2026-12-08 2026-12-25 " +
        "2027-01-01 2027-03-26 2027-03-27 2027-05-01 2027-05-21 2027-06-21 2027-06-28 2027-07-16 2027-08-15 2027-09-18 " +
        "2027-09-19 2027-10-11 2027-10-31 2027-11-01 2027-12-08 2027-12-25")
        .split(" ").map(LocalDate::parse).toSet()

    /** Fines de semana largos: días libres seguidos con un fin de semana y un feriado en jueves, viernes, lunes o martes. */
    val longWeekends: List<Pair<LocalDate, LocalDate>> by lazy {
        fun free(d: LocalDate) = d.dayOfWeek.value >= 6 || d in HOLIDAYS
        val out = ArrayList<Pair<LocalDate, LocalDate>>()
        var d = LocalDate.of(2025, 1, 1)
        while (d.isBefore(LocalDate.of(2028, 1, 1))) {
            if (free(d)) {
                val a = d
                while (free(d.plusDays(1))) d = d.plusDays(1)
                val days = generateSequence(a) { it.plusDays(1) }.takeWhile { !it.isAfter(d) }.toList()
                if (days.any { it.dayOfWeek.value >= 6 } &&
                    days.any { it in HOLIDAYS && it.dayOfWeek in setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY) })
                    out += a to d
            }
            d = d.plusDays(1)
        }
        out
    }

    /** ¿Hora punta en la Ruta 60 CH? [towardAndes] = sentido oriente (desde Viña hacia Los Andes). */
    fun peak60(t: LocalDateTime, towardAndes: Boolean): Boolean {
        val d = t.toLocalDate(); val h = t.hour + t.minute / 60.0
        for ((a, b) in longWeekends) {
            if (towardAndes && d == b && h >= 17 && h < 21) return true
            if (!towardAndes && ((d == a.minusDays(1) && h >= 18 && h < 22) || (d == a && h >= 11 && h < 14))) return true
            if (!d.isBefore(a.minusDays(1)) && !d.isAfter(b)) return false     // en un fin de semana largo no rige lo demás
        }
        val md = d.monthValue * 100 + d.dayOfMonth
        val high = md >= 1220 || md <= 305
        return if (towardAndes) d.dayOfWeek == DayOfWeek.SUNDAY && h >= 17 && h < (if (high) 21 else 19)
        else high && ((d.dayOfWeek == DayOfWeek.FRIDAY && h >= 18 && h < 22) || (d.dayOfWeek == DayOfWeek.SATURDAY && h >= 11 && h < 14))
    }

    /** (pesos, "normal" | "punta" | "plana"). */
    fun fare(plaza: String, t: LocalDateTime, towardAndes: Boolean): Pair<Int, String> {
        val d = t.toLocalDate()
        if (plaza == "Troncal Quillota" || plaza == "Panquehue") {
            val y2026 = !d.isBefore(LocalDate.of(2026, 1, 10))
            val (normal, peak) = when (plaza) {
                "Troncal Quillota" -> if (y2026) 5350 to 8050 else 5000 to 7550
                else -> if (y2026) 2300 to 3450 else 2150 to 3250
            }
            return if (peak60(t, towardAndes)) peak to "punta" else normal to "normal"
        }
        // Ruta 68, tarifas 2026 del MOP (desde el 1-ene): troncales $2.700 normal / $4.000 punta; Troncal Sur $1.100.
        // El horario punta no está publicado claro: se cobra normal y el aviso dice también el de punta
        if (plaza == "Zapata" || plaza == "Lo Prado") return 2700 to "normal"
        if (plaza == "Troncal Sur") return 1100 to "plana"
        if (plaza == "Túnel El Melón" && d.isBefore(LocalDate.of(2025, 7, 15))) return 3100 to "normal"
        return (if (d.isBefore(LocalDate.of(2026, 1, 1))) 2800 else 2900) to "plana"
    }

    private fun meters(la1: Double, lo1: Double, la2: Double, lo2: Double) = hypot((la1 - la2) * 111_000, (lo1 - lo2) * 93_000)
    private fun fromVina(la: Double, lo: Double) = meters(la, lo, VINA_LAT, VINA_LON)

    /** Peajes de un viaje a partir de sus muestras (una por segundo). */
    fun detect(samples: List<TripTips.Sample>): List<Charge> {
        val pts = samples.filter { it.lat != null && it.lon != null }
        val out = ArrayList<Charge>()
        for (p in PLAZAS) {
            var i = 0
            while (i < pts.size) {
                val d = meters(pts[i].lat!!, pts[i].lon!!, p.lat, p.lon)
                if (d > NEAR_M) { i++; continue }
                // El punto más cercano de esta pasada
                var best = i
                while (i < pts.size && meters(pts[i].lat!!, pts[i].lon!!, p.lat, p.lon) <= NEAR_M * 3) {
                    if (meters(pts[i].lat!!, pts[i].lon!!, p.lat, p.lon) < meters(pts[best].lat!!, pts[best].lon!!, p.lat, p.lon)) best = i
                    i++
                }
                val ms = pts[best].ms
                val before = pts.lastOrNull { it.ms <= ms - 120_000 } ?: pts.first()
                val after = pts.firstOrNull { it.ms >= ms + 120_000 } ?: pts.last()
                val toward = fromVina(after.lat!!, after.lon!!) > fromVina(before.lat!!, before.lon!!)
                val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZONE)
                val (pesos, kind) = fare(p.name, t, toward)
                out += Charge(ms, p, pesos, kind, toward)
                // Otra pasada por la misma plaza cuenta solo si fue al menos 20 min después
                while (i < pts.size && pts[i].ms - ms < 20 * 60_000L) i++
            }
        }
        return out.sortedBy { it.ms }
    }

    /**
     * En vivo, durante el viaje: cada segundo recibe la posición y avisa apenas se pasa por una plaza (al alejarse
     * después de haber estado a menos de [NEAR_M]). El sentido sale de dónde estaba 2 min antes y dónde está ahora.
     */
    class Live(private val tag: Boolean = true) {
        private val recent = ArrayDeque<TripTips.Sample>()              // últimos ~5 min, para el sentido
        private val best = HashMap<String, TripTips.Sample>()           // punto más cercano de la pasada en curso
        private val last = HashMap<String, Long>()
        val charges = ArrayList<Charge>()

        /** Devuelve el cobro si con esta posición se terminó de pasar por una plaza. */
        fun feed(s: TripTips.Sample): Charge? {
            val la = s.lat ?: return null; val lo = s.lon ?: return null
            recent.addLast(s)
            while (recent.isNotEmpty() && s.ms - recent.first().ms > 5 * 60_000) recent.removeFirst()
            var out: Charge? = null
            for (p in PLAZAS) {
                if (!relevant(p, tag)) continue
                val d = meters(la, lo, p.lat, p.lon)
                val b = best[p.name]
                if (d <= NEAR_M && (last[p.name] == null || s.ms - last[p.name]!! > 20 * 60_000L)) {
                    if (b == null || d < meters(b.lat!!, b.lon!!, p.lat, p.lon)) best[p.name] = s
                } else if (b != null && d > NEAR_M * 3) {
                    best.remove(p.name); last[p.name] = b.ms
                    val before = recent.lastOrNull { it.ms <= b.ms - 120_000 } ?: recent.first()
                    val toward = fromVina(la, lo) > fromVina(before.lat!!, before.lon!!)
                    val (pesos, kind) = fare(p.name, LocalDateTime.ofInstant(Instant.ofEpochMilli(b.ms), ZONE), toward)
                    out = Charge(b.ms, p, pesos, kind, toward).also { charges += it }
                }
            }
            return out
        }
    }

    /**
     * Aviso por voz ~2 km antes (pedido del usuario, 30-nov): la plaza tiene que estar EN el camino que viene
     * ([ahead]: puntos (distancia m, lat, lon) del camino por delante, de RoadAhead), así no avisa por un camino paralelo.
     * Devuelve la plaza y a cuántos metros está, si está entre [WARN_MIN_M] y [WARN_MAX_M].
     */
    fun upcoming(ahead: List<Triple<Double, Double, Double>>, tag: Boolean): Pair<Plaza, Double>? {
        for ((d, la, lo) in ahead) {
            if (d > WARN_MAX_M) break
            // Con TAG solo se avisan las exclusivamente manuales (pedido del usuario, 2-dic)
            val p = PLAZAS.firstOrNull { meters(la, lo, it.lat, it.lon) < 60 && (if (tag) it.payment == "manual" else true) } ?: continue
            return if (d >= WARN_MIN_M) p to d else null
        }
        return null
    }

    const val WARN_MIN_M = 1_500.0
    const val WARN_MAX_M = 2_500.0

    /** "Peaje Troncal Quillota en 2 kilómetros: 5350 pesos." (Autopase: "con TAG"). */
    fun warning(p: Plaza, m: Double, nowMs: Long, lat: Double, lon: Double): String {
        val km = Math.round(m / 1000.0).coerceAtLeast(1)
        val head = "Peaje " + p.name + " en " + km + (if (km == 1L) " kilómetro" else " kilómetros")
        if (p.payment != "manual" && p.payment != TAG_O_MANUAL) return "$head, con TAG."
        val toward = fromVina(p.lat, p.lon) > fromVina(lat, lon)
        val (pesos, kind) = fare(p.name, LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZONE), toward)
        if (p.name == "Zapata" || p.name == "Lo Prado") return "$head: $pesos pesos, o 4000 si es hora punta."
        return "$head: $pesos pesos" + (if (kind == "punta") ", hora punta." else ".")
    }

    fun toJson(c: List<Charge>) = JSONArray(c.map {
        JSONObject().put("hora", it.ms).put("plaza", it.plaza.name).put("concesion", it.plaza.operator)
            .put("pago", it.plaza.payment).put("pesos", it.pesos).put("tarifa", it.kind)
            .put("sentido", if (it.towardAndes) "hacia Los Andes" else "hacia Viña")
    })
}
