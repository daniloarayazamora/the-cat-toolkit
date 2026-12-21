package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Balance del auto para la pantalla principal: ganancias (Uber, DiDi; pestaña Ingresos, sacadas de las cartolas) y
 * gasto en energía (costo de cada carga: boleta, o kWh × precio de Chilquinta) y lo que habría costado en bencina
 * un Kia Morning haciendo lo mismo (pestaña "Bencina equivalente", la arma el script). Total y últimos [MONTHS] meses.
 * CloudSync lo guarda al escribir la planilla; la pantalla solo lo lee.
 */
object Finance {
    data class Entry(val ms: Long, val amount: Int)
    data class Summary(val income: Long, val spent: Long, val fuel: Long = 0) {
        val net get() = income - spent
        /** Ahorro vs bencina: lo que habría costado en bencina menos lo que costó la energía. */
        val saving get() = fuel - spent
    }
    data class Balance(val total: Summary, val recent: Summary)

    const val MONTHS = 6

    fun summarize(income: List<Entry>, spent: List<Entry>, now: Long, fuel: List<Entry> = emptyList()): Balance {
        val from = Calendar.getInstance().apply { timeInMillis = now; add(Calendar.MONTH, -MONTHS) }.timeInMillis
        fun sum(l: List<Entry>, a: Long = Long.MIN_VALUE) = l.filter { it.ms in a..now }.sumOf { it.amount.toLong() }
        return Balance(Summary(sum(income), sum(spent), sum(fuel)), Summary(sum(income, from), sum(spent, from), sum(fuel, from)))
    }

    private fun file(c: Context) = File(c.filesDir, "balance.json")

    fun save(c: Context, income: List<Entry>, spent: List<Entry>, fuel: List<Entry> = emptyList()) {
        fun arr(l: List<Entry>) = JSONArray().apply { l.forEach { put(JSONArray().put(it.ms).put(it.amount)) } }
        val old = runCatching { JSONObject(file(c).readText()) }.getOrNull()
        val j = JSONObject().put("ganancias", arr(income)).put("gastos", arr(spent)).put("bencina", arr(fuel))
        for (k in listOf("creditos", "opex", "precio", "morning")) old?.opt(k)?.let { j.put(k, it) }   // los deja saveCosts
        file(c).writeText(j.toString())
        runCatching { CostWidget.updateAll(c) }
    }

    /** Balance guardado, o null si no hay ningún dato (la tarjeta no se muestra). */
    fun load(c: Context, now: Long = System.currentTimeMillis()): Balance? = runCatching {
        val j = JSONObject(file(c).readText())
        fun list(k: String) = (j.optJSONArray(k) ?: org.json.JSONArray()).let { a -> (0 until a.length()).map { a.getJSONArray(it).let { e -> Entry(e.getLong(0), e.getInt(1)) } } }
        val inc = list("ganancias"); val sp = list("gastos")
        if (inc.isEmpty() && sp.isEmpty()) null else summarize(inc, sp, now, list("bencina"))
    }.getOrNull()

    // ------------------------------------------------------------ capex / opex (21-dic, pedido del usuario)
    // Capex: los créditos del auto según su contrato (pestaña "Créditos": cuotas vencidas = pagadas; lo que falta,
    // con la cuota final del crédito inteligente). Opex: energía + seguro, mantención, peajes, estacionamientos y
    // accesorios (pestaña "Movimientos auto"). Comparación con un Kia Morning: mismo crédito a escala de su precio
    // y bencina en vez de energía (el resto se supone igual).
    data class Credit(val name: String, val count: Int, val fee: Long, val last: Long, val firstMs: Long, val lastMs: Long?, val total: Long)
    data class Costs(val capexPaid: Long, val capexLeft: Long, val nextFinal: Pair<Long, Long>?, val monthly: Long,
                     val opexTotal: Long, val opexRecent: Long, val opexByCat: Map<String, Long>, val morningCapexPaid: Long,
                     val fuel: Long, val energy: Long, val capexRecent: Long = 0, val morningCapexRecent: Long = 0,
                     val fuelRecent: Long = 0, val energyRecent: Long = 0) {
        val capexTotal get() = capexPaid + capexLeft
        /** + = Miau-to va adelante vs el Morning (bencina − energía − diferencia de cuotas pagadas). */
        val vsMorning get() = (fuel - energy) - (capexPaid - morningCapexPaid)
        val vsMorningRecent get() = (fuelRecent - energyRecent) - (capexRecent - morningCapexRecent)
    }

    /** Fila de la tabla del balance (tarjeta y widget): [kind] 0 = ingreso, 1 = gasto, 2 = resultado (+/−). */
    data class Row(val label: String, val total: Long, val recent: Long, val kind: Int)

    fun table(c: Context): List<Row>? {
        val b = load(c) ?: return null
        val k = costs(c)
        val rows = mutableListOf(Row("Ganancias", b.total.income, b.recent.income, 0), Row("Energía", b.total.spent, b.recent.spent, 1))
        var extraT = 0L; var extraR = 0L
        if (k != null) {
            val oT = k.opexTotal - k.energy; val oR = k.opexRecent - k.energyRecent
            rows += Row("Operación", oT, oR, 1); rows += Row("Capex", k.capexPaid, k.capexRecent, 1)
            extraT = oT + k.capexPaid; extraR = oR + k.capexRecent
        }
        rows += Row("Neto", b.total.net - extraT, b.recent.net - extraR, 2)
        if (b.total.fuel > 0) rows += Row("Ahorro vs bencina", b.total.saving, b.recent.saving, 2)
        if (k != null) rows += Row("vs Kia Morning", k.vsMorning, k.vsMorningRecent, 2)
        return rows
    }

    /** "falta $X · $Y/mes · final $Z mm-aaaa" (o null sin créditos). */
    fun capexLeft(c: Context): String? = costs(c)?.let { k ->
        "Capex: falta ${pesos(k.capexLeft)} · ${pesos(k.monthly)}/mes" + (k.nextFinal?.let { (ms, v) ->
            " · cuota final ${pesos(v)} " + java.text.SimpleDateFormat("MM-yyyy", java.util.Locale.US).format(java.util.Date(ms)) } ?: "")
    }
    val OPEX = listOf("Seguro", "Mantención", "Peaje", "Estacionamiento", "Accesorios/insumos")

    private fun monthsAfter(ms: Long, k: Int) = Calendar.getInstance().apply { timeInMillis = ms; add(Calendar.MONTH, k) }.timeInMillis

    fun costs(c: Context, now: Long = System.currentTimeMillis()): Costs? = runCatching {
        val j = JSONObject(file(c).readText())
        val cr = j.optJSONArray("creditos") ?: return null
        if (cr.length() == 0) return null
        val from = Calendar.getInstance().apply { timeInMillis = now; add(Calendar.MONTH, -MONTHS) }.timeInMillis
        var paid = 0L; var left = 0L; var monthly = 0L; var final: Pair<Long, Long>? = null; var recent = 0L
        for (i in 0 until cr.length()) {
            val o = cr.getJSONObject(i)
            val n = o.getInt("cuotas"); val fee = o.getLong("cuota"); val first = o.getLong("primera")
            val done = (0 until n).count { monthsAfter(first, it) <= now }
            paid += done * fee; left += (n - done) * fee
            recent += (0 until n).count { monthsAfter(first, it) in from..now } * fee
            if (done < n) monthly += fee
            val last = o.optLong("final"); val lastMs = o.optLong("final_ms")
            if (last > 0) { if (lastMs in 1..now) { paid += last; if (lastMs >= from) recent += last } else { left += last; final = lastMs to last } }
        }
        val ratio = j.optDouble("morning", 0.0) / j.optDouble("precio", 1.0)
        val ox = j.optJSONArray("opex") ?: JSONArray()
        val rows = (0 until ox.length()).map { ox.getJSONArray(it) }.filter { it.getLong(0) <= now }
        val byCat = rows.groupBy { it.getString(2) }.mapValues { (_, l) -> l.sumOf { it.getLong(1) } }
        fun list(k: String) = (j.optJSONArray(k) ?: JSONArray()).let { a -> (0 until a.length()).map { a.getJSONArray(it) } }
        val energy = list("gastos").filter { it.getLong(0) <= now }; val fuelL = list("bencina"); val fuel = fuelL.sumOf { it.getLong(1) }
        val eTot = energy.sumOf { it.getLong(1) }; val eRec = energy.filter { it.getLong(0) >= from }.sumOf { it.getLong(1) }
        Costs(paid, left, final, monthly, eTot + byCat.values.sum(), eRec + rows.filter { it.getLong(0) >= from }.sumOf { it.getLong(1) },
            mapOf("Energía" to eTot) + byCat, if (ratio > 0) Math.round(paid * ratio) else paid, fuel, eTot,
            recent, if (ratio > 0) Math.round(recent * ratio) else recent, fuelL.filter { it.getLong(0) in from..now }.sumOf { it.getLong(1) }, eRec)
    }.getOrNull()

    /** Lo agrega CloudSync al balance: contratos de crédito y gastos de operación por categoría. */
    fun saveCosts(c: Context, credits: JSONArray, opex: List<Triple<Long, Long, String>>, price: Long, morning: Long) = runCatching {
        val j = JSONObject(file(c).readText())
        j.put("creditos", credits).put("precio", price).put("morning", morning)
            .put("opex", JSONArray().apply { opex.forEach { put(JSONArray().put(it.first).put(it.second).put(it.third)) } })
        file(c).writeText(j.toString())
        runCatching { CostWidget.updateAll(c) }
    }

    /** "$1.234.567" (o "−$…"), como en Chile. */
    fun pesos(v: Long) = (if (v < 0) "−$" else "$") + String.format(java.util.Locale("es", "CL"), "%,d", kotlin.math.abs(v))
}
