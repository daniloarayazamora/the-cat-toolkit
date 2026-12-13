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
        // 12-dic (pedido del usuario): manejando, solo lecturas reales del tablero, nada predicho: la última del viaje
        // (o la de salida si vino del Sidekick); sin ninguna, la última lectura del Sidekick que haya llegado
        if (Drive.active) {
            Drive.lecturaViaje()?.let { return Pct(it, true, true, Drive.below10) }
            return ultimaLectura(c)?.let { Pct(it.first.toDouble(), true, true, it.first < 0) }
        }
        Charger.estimatedSoc?.let { return Pct(it, Charger.socExact(c), false) }
        val now = System.currentTimeMillis()
        Charger.external(c)?.takeIf { it.showing(now) }?.socAt(now)?.let { return Pct(it, false, false) }
        if (!Charger.configured(c)) Charger.lastConfirmed(c)?.let { return Pct(it.toDouble(), false, false) }
        return null
    }

    /** Última lectura del tablero que llegó del Sidekick (%, hora); -1 = "--" (bajo 10 %). */
    fun ultimaLectura(c: Context): Pair<Int, Long>? {
        val pr = c.getSharedPreferences("vigilancia", 0); val dp = Drive.prefs(c)
        return listOfNotNull(
            pr.takeIf { it.contains("ultima_soc") }?.let { it.getInt("ultima_soc", 0) to it.getLong("ultima_soc_ms", 0L) },
            dp.takeIf { it.contains("sidekick_soc") }?.let { it.getInt("sidekick_soc", 0) to it.getLong("sidekick_ms", 0L) })
            .maxByOrNull { it.second }
    }

    fun pct(c: Context): Double? = actual(c)?.pct?.takeIf { it >= 0 }
    fun entero(c: Context): Int? = pct(c)?.let { Math.round(it).toInt() }
}
