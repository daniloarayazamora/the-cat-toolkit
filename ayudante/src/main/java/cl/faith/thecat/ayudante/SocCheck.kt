package cl.faith.thecat.ayudante

import android.content.Context

/**
 * Validación del % de batería leído en el tablero, antes de mandarlo al Moto (7-dic, pedido del usuario: el modo verboso
 * leyó "G0%" y salió "tablero 0 %"; también 50 por 58 y 20 por 28). Probado con las lecturas del 7-dic: con estas reglas
 * solo habrían salido valores correctos.
 *  1. Bajo 10 % el tablero muestra "--", nunca un número: un número menor que 10 es un error.
 *  2. Con la autonomía en la misma fila: km/% tiene que cuadrar (±12 %) con lo aprendido (~3,0 km por 1 %).
 *  3. Ventana: andando el % solo baja (o sube 1 por regeneración), a lo más ~1 % por minuto más 2 de margen, si la
 *     última lectura buena es de hace menos de 20 min. Más tiempo puede haber sido una carga: sin ventana.
 *  4. Confirmar: dos lecturas iguales que pasaron lo anterior en 5 min (tres si no hay autonomía ni ventana). 16-dic: eran
 *     90 s y con sol de mediodía las lecturas buenas salían cada 92, 96 y 211 s: el 79 % se leyó desde las 13:47 y recién
 *     se confirmó a las 13:54 (el Moto mostró 89 % 21 min)
 *  5. Re-anclar: tres lecturas iguales fuera de la ventana pero que cuadran con la autonomía mandan (la ventana estaba mal).
 */
object SocCheck {
    private class Cand(val t: Long, val soc: Int, val ranged: Boolean)
    private val pend = ArrayDeque<Cand>()
    private val out = ArrayDeque<Cand>()
    private const val PAIR_MS = 5 * 60_000L

    private fun p(c: Context) = c.getSharedPreferences("camara", 0)
    fun last(c: Context): Pair<Int, Long>? = p(c).getInt("soc_ok", -1).takeIf { it >= 10 }?.let { it to p(c).getLong("soc_ok_ms", 0L) }
    private fun kmPerPct(c: Context) = p(c).getFloat("km_por_pct", 3.0f).toDouble()

    /** Una lectura del tablero ([t] hora de la foto). Devuelve el % confirmado para usar, o null. [log] explica descartes. */
    @Synchronized fun offer(c: Context, soc: Int?, rangeKm: Int?, t: Long, log: (String) -> Unit): Int? {
        if (soc == null) return null
        if (soc < 10) { log("% descartado: leí $soc % (bajo 10 el tablero muestra --)"); return null }
        val k = kmPerPct(c)
        val ratio = rangeKm?.let { it.toDouble() / soc }
        val rangeOk = ratio != null && kotlin.math.abs(ratio - k) / k <= 0.12
        if (ratio != null && !rangeOk) {
            log(String.format(java.util.Locale.US, "%% descartado: %d %% con %d km no cuadra (%.2f km/%% y lo normal es %.2f)", soc, rangeKm, ratio, k))
            return null
        }
        val anchor = last(c)?.takeIf { t - it.second in 0 until 20 * 60_000L }
        val inWindow = anchor == null || run {
            val min = (t - anchor.second) / 60_000.0
            soc <= anchor.first + 1 && soc >= anchor.first - (2 + min)
        }
        if (!inWindow) {
            // ¿Re-anclar? Solo con la autonomía cuadrando, tres iguales en 2 min
            if (rangeOk) {
                out.addLast(Cand(t, soc, true)); while (out.isNotEmpty() && t - out.first().t > 120_000) out.removeFirst()
                if (out.count { it.soc == soc } >= 3) { out.clear(); return accept(c, soc, ratio, t, log, "re-anclado: $soc % (la ventana era de ${anchor!!.first} %)") }
            }
            log("% descartado: $soc % fuera de lo esperable (último ${anchor!!.first} % hace ${(t - anchor.second) / 60_000} min)")
            return null
        }
        pend.addLast(Cand(t, soc, ratio != null)); while (pend.isNotEmpty() && t - pend.first().t > PAIR_MS) pend.removeFirst()
        val need = if (ratio != null || anchor != null) 2 else 3
        if (pend.count { it.soc == soc } < need) return null
        return accept(c, soc, ratio, t, log, null)
    }

    private fun accept(c: Context, soc: Int, ratio: Double?, t: Long, log: (String) -> Unit, why: String?): Int {
        val prev = last(c)?.first
        p(c).edit().putInt("soc_ok", soc).putLong("soc_ok_ms", t).apply {
            // km por 1 % se va aprendiendo de las lecturas buenas (cambia con el manejo y la temperatura)
            if (ratio != null) putFloat("km_por_pct", (0.9 * kmPerPct(c) + 0.1 * ratio).toFloat())
        }.apply()
        if (why != null) log("% $why") else if (prev != soc) log("% confirmado: $soc %")
        return soc
    }
}
