package cl.faith.thecat.toolkit

import android.content.Context

/**
 * El % de la batería del auto, uno solo para todos (10-dic, pedido del usuario): pila grande, barrita, widget,
 * notificación, Mini Cat, resúmenes. Una lectura del tablero (Sidekick) es exacta y manda; entre lecturas se estima.
 *  - Manejando: lo que lleva el viaje (última lectura menos lo gastado desde ahí); exacto si la lectura es de hace < 2 min.
 *  - Detenido: el del cargador (última lectura o % indicado + lo cargado); exacto si no se ha sumado nada estimado.
 */
object Bateria {
    data class Pct(val pct: Double, val exacto: Boolean, val manejando: Boolean, val bajo10: Boolean = false)

    fun actual(c: Context): Pct? {
        // 20-dic (pedido del usuario): la sonda CAN manda; es la lectura exacta del auto (paso 0,5 %)
        Sonda.soc?.let { return Pct(it, true, Drive.active) }
        // y con el auto recién apagado (bus en silencio), su último % de hace menos de 30 min, antes que cualquier estimación
        Sonda.reciente(c)?.let { return Pct(it, true, Drive.active) }
        // 12-dic (pedido del usuario): manejando, solo lecturas reales del tablero, nada predicho: la última del viaje
        // (o la de salida si vino del Sidekick); sin ninguna, la última lectura del Sidekick que haya llegado
        if (Drive.active) {
            Drive.lecturaViaje()?.let { return Pct(it, true, true, Drive.below10) }
            return ultimaLectura(c)?.let { Pct(it.first.toDouble(), true, true, it.first < 0) }
        }
        // 12-dic (pedido del usuario): aproximaciones solo con el cargador de la casa (cargando, o ya cargó desde la
        // llegada: lectura + kWh medidos); en cualquier otro caso (carga fuera, sin cargador) solo lecturas reales
        Charger.estimatedSoc?.let { s ->
            if (Charger.socExact(c)) return Pct(s, true, false)
            if (Charger.homeEstimate(c)) return Pct(s, false, false)
        }
        // 21-dic (reporte: "cargué al 100 %, hice un viaje de ~2 % y la app marca 72 %", el 72 era de la sonda del día
        // anterior): si después de la última lectura hubo una llegada estimada por el cargador (llenado + viaje), esa manda
        val ult = ultimaLectura(c)
        val cp = c.getSharedPreferences("cargador", 0)
        val llegada = cp.getLong("arrival_ms", 0L); val llegadaSoc = cp.getInt("arrival_soc", -1)
        if (llegadaSoc in 0..100 && llegada > (ult?.second ?: 0L)) return Pct(llegadaSoc.toDouble(), !cp.getBoolean("arrival_est", false), false)
        return ult?.takeIf { it.first >= 0 }?.let { Pct(it.first.toDouble(), true, false) }
    }

    /** Última lectura del tablero que llegó del Sidekick (%, hora); -1 = "--" (bajo 10 %). */
    fun ultimaLectura(c: Context): Pair<Int, Long>? {
        val pr = c.getSharedPreferences("vigilancia", 0); val dp = Drive.prefs(c)
        return listOfNotNull(
            pr.takeIf { it.contains("ultima_soc") }?.let { it.getInt("ultima_soc", 0) to it.getLong("ultima_soc_ms", 0L) },
            dp.takeIf { it.contains("sidekick_soc") }?.let { it.getInt("sidekick_soc", 0) to it.getLong("sidekick_ms", 0L) },
            // 20-dic: el último % que mandó la sonda (con el auto apagado el bus calla, pero ese dato es el más fiel)
            c.getSharedPreferences("sonda", 0).takeIf { it.contains("soc") }?.let { Math.round(it.getFloat("soc", 0f)) to it.getLong("soc_ms", 0L) },
            // 21-dic: el auto cortó la carga por lleno en la casa (100 %, o el % de la sonda si estaba): también es una lectura
            c.getSharedPreferences("cargador", 0).takeIf { it.getLong("done_ms", 0L) > 0 }
                ?.let { it.getInt("done_soc", 100) to it.getLong("done_ms", 0L) })
            .maxByOrNull { it.second }
    }

    fun pct(c: Context): Double? = actual(c)?.pct?.takeIf { it >= 0 }
    fun entero(c: Context): Int? = pct(c)?.let { Math.round(it).toInt() }
}
