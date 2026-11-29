package cl.faith.thecat.toolkit

import kotlin.math.roundToInt

/** % de llegada sugerido para el panel: el % al salir menos lo que gastó el viaje. Lógica pura (probada). */
object Arrival {
    /**
     * [startSoc]: % al empezar el viaje (estimado por la carga), [km] y [whPerKm] del viaje,
     * [lastKnown]: último % confirmado por ti (si no se sabe el de salida). Sin nada: 50.
     */
    fun suggest(startSoc: Double?, km: Double, whPerKm: Double, lastKnown: Int?): Int {
        val used = km * whPerKm / 1000 / Charger.BATTERY_KWH * 100
        val v = when {
            startSoc != null -> startSoc - used
            lastKnown != null -> lastKnown - used
            else -> 50.0
        }
        return v.roundToInt().coerceIn(0, 100)
    }
}
