package cl.faith.thecat.toolkit

import android.content.Context

/**
 * El % de la batería del auto, uno solo para todos (10-dic, pedido del usuario): pila grande, barrita, widget,
 * notificación, Mini Cat, resúmenes. Una lectura del tablero (Sidekick) es exacta y manda; entre lecturas se estima.
 *  - Manejando: lo que lleva el viaje (última lectura menos lo gastado desde ahí); exacto si la lectura es de hace < 2 min.
 *  - Detenido: el del cargador (última lectura o % indicado + lo cargado); exacto si no se ha sumado nada estimado.
 */
object Bateria {
    data class Pct(val pct: Double, val exacto: Boolean, val manejando: Boolean)

    fun actual(c: Context): Pct? {
        if (Drive.active) Drive.liveSoc()?.let { return Pct(it, Drive.lecturaReciente, true) }
        Charger.estimatedSoc?.let { return Pct(it, Charger.socExact(c), false) }
        val now = System.currentTimeMillis()
        Charger.external(c)?.takeIf { it.showing(now) }?.socAt(now)?.let { return Pct(it, false, false) }
        if (!Charger.configured(c)) Charger.lastConfirmed(c)?.let { return Pct(it.toDouble(), false, false) }
        return null
    }

    fun pct(c: Context): Double? = actual(c)?.pct
    fun entero(c: Context): Int? = actual(c)?.let { Math.round(it.pct).toInt() }
}
