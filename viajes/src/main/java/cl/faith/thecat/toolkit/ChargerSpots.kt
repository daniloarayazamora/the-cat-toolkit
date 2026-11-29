package cl.faith.thecat.toolkit

import android.content.Context
import android.location.Location
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Cargadores fuera de casa que ya usaste: ubicación y potencia que llega a la batería (kW), medida con dos o más
 * lecturas del tablero. Si vuelves a cargar a menos de [RADIUS_M] m, la estimación usa esa potencia desde la
 * primera lectura. Archivo files/cargadores.json.
 */
class ChargerSpots(context: Context) {
    private val f = File(context.filesDir, "cargadores.json")

    data class Spot(val lat: Double, val lon: Double, val kw: Double, val n: Int, val lastMs: Long)

    fun all(): List<Spot> = runCatching {
        val a = JSONArray(f.readText())
        (0 until a.length()).map { a.getJSONObject(it).let { j -> Spot(j.getDouble("lat"), j.getDouble("lon"), j.getDouble("kw"), j.getInt("n"), j.getLong("ultima")) } }
    }.getOrDefault(emptyList())

    fun near(lat: Double, lon: Double): Spot? = all()
        .map { it to dist(lat, lon, it.lat, it.lon) }.filter { it.second <= RADIUS_M }.minByOrNull { it.second }?.first

    /** Guarda una potencia medida (promedio con las anteriores del mismo lugar). */
    fun record(lat: Double, lon: Double, kw: Double, nowMs: Long) {
        val list = all().toMutableList()
        val i = list.indexOfFirst { dist(lat, lon, it.lat, it.lon) <= RADIUS_M }
        if (i >= 0) {
            val s = list[i]
            list[i] = s.copy(kw = (s.kw * s.n + kw) / (s.n + 1), n = s.n + 1, lastMs = nowMs)
        } else list += Spot(Places.round(lat), Places.round(lon), kw, 1, nowMs)
        f.writeText(JSONArray().apply {
            list.forEach { put(JSONObject().put("lat", it.lat).put("lon", it.lon).put("kw", Math.round(it.kw * 100) / 100.0).put("n", it.n).put("ultima", it.lastMs)) }
        }.toString())
    }

    companion object {
        const val RADIUS_M = 150f
        fun dist(a: Double, b: Double, c: Double, d: Double): Float =
            FloatArray(1).also { Location.distanceBetween(a, b, c, d, it) }[0]
    }
}
