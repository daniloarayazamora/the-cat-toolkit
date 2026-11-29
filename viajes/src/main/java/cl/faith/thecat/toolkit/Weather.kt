package cl.faith.thecat.toolkit

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Viento y temperatura del lugar (Open-Meteo: gratis, sin clave). La posición se redondea a ~2 km antes de
 * consultar, así no se envía la ubicación exacta. El viento viene medido a 10 m de altura; a la altura del auto
 * se usa [CAR_HEIGHT_FACTOR] de eso.
 */
data class Wx(
    val tMs: Long, val tempC: Double, val windKmh: Double, val windFromDeg: Double, val gustKmh: Double?,
    val pressureHpa: Double?, val humidity: Double?,
) {
    /**
     * Componente del viento a la altura del auto en la dirección en que vas (km/h): positivo = en contra,
     * negativo = a favor. El viento se informa por la dirección DESDE donde sopla.
     */
    fun headwindKmh(headingDeg: Double): Double =
        windKmh * Weather.CAR_HEIGHT_FACTOR * cos(Math.toRadians(windFromDeg - headingDeg))

    /** Densidad del aire (kg/m³) con presión y temperatura; 1,225 si falta la presión. */
    fun airDensity(): Double = pressureHpa?.let { it * 100 / (287.05 * (tempC + 273.15)) } ?: 1.225

    /** "18 °C · viento 22 km/h del SO" */
    fun text(): String = String.format(Locale("es", "CL"), "%.0f °C · viento %d km/h del %s", tempC, windKmh.roundToInt(), Weather.compass(windFromDeg))
}

object Weather {
    /** "🌡 18 °C · 🍃 12 km/h en contra" (o "a favor"; "de costado" si casi no empuja ni frena). */
    fun short(tempC: Double, headKmh: Double?): String {
        val t = String.format(Locale("es", "CL"), "🌡 %.0f °C", tempC)
        val h = headKmh ?: return t
        val v = kotlin.math.abs(h).roundToInt()
        return t + " · 🍃 " + when { v < 3 -> "viento de costado o calma"; h > 0 -> "$v km/h en contra"; else -> "$v km/h a favor" }
    }

    const val CAR_HEIGHT_FACTOR = 0.65
    /** Cada cuánto se vuelve a consultar durante el viaje, o antes si te alejaste [REFRESH_KM]. */
    const val REFRESH_MS = 10 * 60_000L
    const val REFRESH_KM = 5.0

    fun round(v: Double) = Math.round(v * 50) / 50.0   // 0,02° ≈ 2 km

    fun url(lat: Double, lon: Double) = "https://api.open-meteo.com/v1/forecast?latitude=${round(lat)}&longitude=${round(lon)}" +
        "&current=temperature_2m,relative_humidity_2m,surface_pressure,wind_speed_10m,wind_direction_10m,wind_gusts_10m" +
        "&wind_speed_unit=kmh&timezone=UTC"

    fun parse(body: String, nowMs: Long): Wx? = runCatching {
        val c = JSONObject(body).getJSONObject("current")
        fun opt(k: String) = c.optDouble(k).takeIf { !it.isNaN() }
        Wx(nowMs, c.getDouble("temperature_2m"), c.getDouble("wind_speed_10m"), c.getDouble("wind_direction_10m"),
            opt("wind_gusts_10m"), opt("surface_pressure"), opt("relative_humidity_2m"))
    }.getOrNull()

    /** Bloqueante: llamar fuera del hilo principal. */
    fun fetch(lat: Double, lon: Double): Wx? {
        val c = URL(url(lat, lon)).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 10_000; c.readTimeout = 10_000
            if (c.responseCode != 200) null else parse(c.inputStream.bufferedReader().readText(), System.currentTimeMillis())
        } catch (e: Exception) { null } finally { c.disconnect() }
    }

    fun compass(deg: Double): String {
        val names = arrayOf("N", "NE", "E", "SE", "S", "SO", "O", "NO")
        return names[(((deg % 360 + 360) % 360 + 22.5) / 45).toInt() % 8]
    }
}

/** Promedios del viaje ponderados por distancia (el viento cuenta donde andas, no detenido). */
class WxTrip {
    private var m = 0.0; private var temp = 0.0; private var head = 0.0; private var wind = 0.0
    private var mHead = 0.0

    fun add(wx: Wx, meters: Double, headingDeg: Double?) {
        if (meters <= 0) return
        m += meters; temp += wx.tempC * meters; wind += wx.windKmh * meters
        headingDeg?.let { head += wx.headwindKmh(it) * meters; mHead += meters }
    }

    fun toJson(j: JSONObject): JSONObject {
        if (m < 100) return j
        j.put("temp_c", (temp / m * 10).roundToInt() / 10.0).put("viento_kmh", (wind / m).roundToInt())
        if (mHead >= 100) j.put("viento_frente_kmh", (head / mHead * 10).roundToInt() / 10.0)
        return j
    }
}
