package cl.faith.thecat.toolkit

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Envío a ABRP (Iternio Telemetry API) mientras se maneja:
 *   https://api.iternio.com/1/tlm/send?api_key=…&token=…&tlm={"utc":…,"lat":…,…}
 * La clave (de la app) y el token (del auto: ABRP → ajustes del auto → Live Data → Generic) vienen de
 * local.properties al compilar. ABRP acepta datos sin el % de batería (solo avisa qué falta); el % se agregará
 * cuando la cámara del tablero lo entregue.
 */
object Abrp {
    /** Cada cuánto se envía mientras se maneja. */
    const val EVERY_MS = 10_000L

    fun buildTlm(utcSec: Long, lat: Double?, lon: Double?, speedKmh: Double?, elevation: Double?, heading: Double?,
                 soc: Number?, charging: Boolean = false, extTempC: Double? = null, powerKw: Double? = null,
                 voltage: Double? = null, current: Double? = null): JSONObject = JSONObject().apply {
        put("utc", utcSec)
        if (lat != null && lon != null) { put("lat", Math.round(lat * 1e6) / 1e6); put("lon", Math.round(lon * 1e6) / 1e6) }
        put("is_charging", if (charging) 1 else 0)
        speedKmh?.let { put("speed", Math.round(it * 10) / 10.0) }
        elevation?.let { put("elevation", Math.round(it)) }
        heading?.let { put("heading", Math.round(it)) }
        soc?.let { put("soc", it) }
        extTempC?.let { put("ext_temp", Math.round(it * 10) / 10.0) }
        // kW de la batería (positivo gastando, negativo regenerando): del anillo del tablero (7-dic)
        powerKw?.let { put("power", Math.round(it * 10) / 10.0) }
        // 19-dic: de la sonda CAN (batería 0x236)
        voltage?.let { put("voltage", Math.round(it * 10) / 10.0) }
        current?.let { put("current", Math.round(it * 10) / 10.0) }
    }

    /** Clave de la app y token del auto: los pone [Config.apply]. */
    @Volatile var apiKey = ""
    @Volatile var token = ""
    fun configured() = apiKey.isNotEmpty() && token.isNotEmpty()

    /** Devuelve "ok" o un mensaje de error legible. Bloqueante: llamar fuera del hilo principal. */
    fun send(tlm: JSONObject): String {
        if (!configured()) return "falta la clave o el token"
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val url = URL("https://api.iternio.com/1/tlm/send?api_key=${enc(apiKey)}" +
            "&token=${enc(token)}&tlm=${enc(tlm.toString())}")
        val c = url.openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 10_000; c.readTimeout = 10_000
            c.requestMethod = "POST"
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull()
            when {
                code in 200..299 && json?.optString("status") == "ok" -> "ok"
                else -> "HTTP $code: " + (json?.optString("errortext")?.ifEmpty { null } ?: body.take(120))
            }
        } catch (e: Exception) {
            "sin conexión: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            c.disconnect()
        }
    }
}
