package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONArray

/**
 * Lecturas del odómetro ("ODO 45232km") que hace la cámara al leer el tablero para ajustar la batería.
 * Se suben a la pestaña "Odómetro" de la planilla; el script ajusta con ellas los km estimados del ahorro vs bencina.
 */
object Odometer {
    data class Reading(val ms: Long, val km: Int)

    private fun prefs(c: Context) = c.getSharedPreferences("odometro", Context.MODE_PRIVATE)

    fun all(c: Context): List<Reading> = runCatching {
        val a = JSONArray(prefs(c).getString("lecturas", "[]"))
        (0 until a.length()).map { a.getJSONArray(it).let { e -> Reading(e.getLong(0), e.getInt(1)) } }
    }.getOrDefault(emptyList())

    /** Guarda la lectura si es creíble: no menor que la anterior ni más de 3.000 km por día desde ella. */
    fun record(c: Context, km: Int, now: Long = System.currentTimeMillis()): Boolean {
        val list = all(c)
        if (!plausible(list.lastOrNull(), km, now)) return false
        val last = list.lastOrNull()
        val keep = if (last != null && last.km == km) list.dropLast(1) else list     // misma lectura: se actualiza la hora
        val out = (keep + Reading(now, km)).takeLast(500)
        prefs(c).edit().putString("lecturas", JSONArray().apply { out.forEach { put(JSONArray().put(it.ms).put(it.km)) } }.toString()).apply()
        if (last?.km != km) Events.add("odómetro: $km km")
        return true
    }

    fun plausible(last: Reading?, km: Int, now: Long): Boolean {
        if (km < 10 || km > 2_000_000) return false
        if (last == null) return true
        val days = ((now - last.ms) / 86_400_000.0).coerceAtLeast(0.0) + 1
        return km >= last.km && km - last.km <= days * 3_000
    }
}
