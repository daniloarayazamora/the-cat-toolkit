package cl.faith.thecat.toolkit

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

/**
 * Boletas de la pestaña "Boletas" (las escribe el script de Google, google_apps_script/boletas.gs) cruzadas con las
 * cargas de la app, para la pestaña "Cargas" (pedido del usuario, 29-nov):
 *  - Carga fuera de casa + su boleta (Copec, Enel X, Enex) → costo, $/kWh y link a la boleta.
 *  - Boleta sin carga en la app (p. ej. de antes de la app) → fila propia "fuera (boleta)".
 *  - Carga en casa medida por la app → costo = kWh × precio marginal de la boleta de Chilquinta de ese período.
 *  - Antes de la app: por cada boleta de Chilquinta, una fila "casa (estimada por boleta)" en la fecha de término:
 *    kWh = consumo del mes − consumo base sin auto (mismo mes) − lo que la app ya midió en ese período.
 * Lógica pura (sin Android) para poder probarla.
 */
object Receipts {
    data class Receipt(
        val provider: String, val kind: String, val startMs: Long, val kwh: Double?, val price: Int?, val total: Int?,
        val place: String, val link: String?, val id: String,
        val fromMs: Long? = null, val toMs: Long? = null, val baseKwh: Double? = null, val marginal: Int? = null,
    ) {
        val dateOnly get() = provider == "Enex"    // Enex no trae la hora: se cruza por día
    }

    /** Carga registrada por la app (lo necesario para cruzar). */
    data class Charge(val startMs: Long, val endMs: Long, val home: Boolean, val kwh: Double, val freeAt: String? = null)

    /** Costo de una carga de la app (o null si no hay datos). */
    data class Cost(val provider: String, val total: Int, val pricePerKwh: Int?, val link: String?)

    /** Fila que no viene de la app: boleta sin carga, o carga en casa estimada por la boleta. */
    data class Extra(val startMs: Long, val endMs: Long?, val place: String, val kwh: Double?, val cost: Cost)

    data class Result(val costs: Map<Int, Cost>, val extras: List<Extra>)

    const val MATCH_MS = 90 * 60_000L

    /** Lee la pestaña Boletas (con encabezado). Las fechas son texto "yyyy-MM-dd HH:mm" en hora de Chile. */
    fun parse(rows: List<List<String>>, tz: TimeZone = TimeZone.getTimeZone("America/Santiago")): List<Receipt> {
        if (rows.isEmpty()) return emptyList()
        val h = rows[0].map { it.trim() }
        fun col(r: List<String>, name: String) = h.indexOf(name).takeIf { it >= 0 }?.let { r.getOrNull(it)?.trim() }?.takeIf { it.isNotEmpty() }
        val dt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = tz }
        val d = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
        fun time(s: String?) = s?.let { runCatching { dt.parse(it)!!.time }.getOrNull() ?: runCatching { d.parse(it)!!.time }.getOrNull() }
        fun dbl(s: String?) = s?.replace(',', '.')?.toDoubleOrNull()
        fun int(s: String?) = dbl(s)?.let { Math.round(it).toInt() }
        return rows.drop(1).mapNotNull { r ->
            val start = time(col(r, "Inicio")) ?: return@mapNotNull null
            Receipt(
                provider = col(r, "Proveedor") ?: "", kind = col(r, "Tipo") ?: "carga", startMs = start,
                kwh = dbl(col(r, "kWh")), price = int(col(r, "Precio kWh")), total = int(col(r, "Total")),
                place = col(r, "Lugar") ?: "", link = col(r, "Boleta"), id = col(r, "ID") ?: "",
                fromMs = time(col(r, "Periodo desde")),
                // El período termina al final de ese día
                toMs = time(col(r, "Periodo hasta"))?.let { it + 86_399_000L },
                baseKwh = dbl(col(r, "kWh base")), marginal = int(col(r, "Precio marginal")),
            )
        }
    }

    /**
     * [homeSinceMs]: desde cuándo se puede cargar en casa (instalación). Antes de eso lo que sube la cuenta de luz es de
     * la casa, no del auto: no se estima carga en casa por boleta (pestaña Config, "carga_casa_desde" = AAAA-MM-DD).
     */
    fun merge(charges: List<Charge>, receipts: List<Receipt>, homeSinceMs: Long? = null): Result {
        val costs = HashMap<Int, Cost>()
        val extras = ArrayList<Extra>()
        val bills = receipts.filter { it.kind == "casa" && it.toMs != null }.sortedBy { it.toMs }

        // 1) Cargas fuera ↔ boletas de carga: la más cercana en tiempo, cada una una sola vez
        val free = receipts.filter { it.kind == "carga" }.toMutableList()
        // 20-dic (pedido del usuario): cargadores gratis (p. ej. el de la Municipalidad de Casablanca): costo 0, sin boleta
        charges.withIndex().filter { it.value.freeAt != null }.forEach { (i, ch) -> costs[i] = Cost(ch.freeAt!!, 0, 0, null) }
        charges.withIndex().filter { !it.value.home && it.value.freeAt == null }.sortedBy { it.value.startMs }.forEach { (i, ch) ->
            val best = free.filter { r -> if (r.dateOnly) sameDay(r.startMs, ch.startMs) else abs(r.startMs - ch.startMs) <= MATCH_MS }
                .minByOrNull { abs(it.startMs - ch.startMs) } ?: return@forEach
            free.remove(best)
            best.total?.let { costs[i] = Cost(best.provider, it, best.price ?: best.kwh?.takeIf { k -> k > 0 }?.let { k -> Math.round(it / k).toInt() }, best.link) }
        }
        free.forEach { r ->
            if (r.total != null) extras += Extra(r.startMs, null, "fuera (boleta)" + if (r.place.isNotEmpty()) ": ${r.place}" else "", r.kwh,
                Cost(r.provider, r.total, r.price, r.link))
        }

        // 2) Cargas en casa medidas por la app: kWh × precio marginal de la boleta de ese período
        charges.withIndex().filter { it.value.home }.forEach { (i, ch) ->
            val bill = billFor(bills, ch.endMs) ?: return@forEach
            val p = bill.marginal ?: return@forEach
            costs[i] = Cost("Chilquinta", Math.round(ch.kwh * p).toInt(), p, bill.link)
        }

        // 3) Antes de la app: lo cargado en casa estimado por cada boleta
        for (b in bills) {
            val from = b.fromMs ?: continue; val to = b.toMs ?: continue
            if (homeSinceMs != null && to < homeSinceMs) continue          // aún no había cargador en casa
            val base = b.baseKwh ?: continue; val total = b.kwh ?: continue
            val measured = charges.filter { it.home && it.endMs in from..to }.sumOf { it.kwh }
            val firstApp = charges.filter { it.home }.minOfOrNull { it.startMs }
            if (firstApp != null && firstApp <= from) continue          // período completo medido por la app
            val est = max(0.0, total - base - measured)
            if (est < 1) continue
            val p = b.marginal ?: continue
            extras += Extra(to - 59_000L, null, "casa (estimada por boleta)", Math.round(est * 10) / 10.0,
                Cost("Chilquinta", Math.round(est * p).toInt(), p, b.link))
        }
        return Result(costs, extras.sortedBy { it.startMs })
    }

    /** Boleta de la casa que cubre ese momento; si no hay (p. ej. el mes en curso), la más reciente anterior. */
    fun billFor(bills: List<Receipt>, ms: Long): Receipt? =
        bills.firstOrNull { (it.fromMs ?: Long.MIN_VALUE) <= ms && ms <= (it.toMs ?: Long.MIN_VALUE) }
            ?: bills.lastOrNull { (it.toMs ?: Long.MAX_VALUE) < ms } ?: bills.firstOrNull()

    private fun sameDay(a: Long, b: Long): Boolean {
        val f = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = TimeZone.getTimeZone("America/Santiago") }
        return f.format(a) == f.format(b)
    }
}
