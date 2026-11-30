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
        file(c).writeText(JSONObject().put("ganancias", arr(income)).put("gastos", arr(spent)).put("bencina", arr(fuel)).toString())
    }

    /** Balance guardado, o null si no hay ningún dato (la tarjeta no se muestra). */
    fun load(c: Context, now: Long = System.currentTimeMillis()): Balance? = runCatching {
        val j = JSONObject(file(c).readText())
        fun list(k: String) = (j.optJSONArray(k) ?: org.json.JSONArray()).let { a -> (0 until a.length()).map { a.getJSONArray(it).let { e -> Entry(e.getLong(0), e.getInt(1)) } } }
        val inc = list("ganancias"); val sp = list("gastos")
        if (inc.isEmpty() && sp.isEmpty()) null else summarize(inc, sp, now, list("bencina"))
    }.getOrNull()

    /** "$1.234.567" (o "−$…"), como en Chile. */
    fun pesos(v: Long) = (if (v < 0) "−$" else "$") + String.format(java.util.Locale("es", "CL"), "%,d", kotlin.math.abs(v))
}
