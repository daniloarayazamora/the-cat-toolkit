package cl.faith.thecat.eye

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Envía telemetría a ABRP (Iternio Telemetry API):
 *   https://api.iternio.com/1/tlm/send?api_key=…&token=…&tlm={"utc":…,"soc":…,…}
 * api_key: clave de telemetría que se crea en abetterrouteplanner.com (cuenta → API keys).
 * token:   token del auto, desde ABRP → ajustes del auto → Live Data → Generic.
 */
object AbrpSender {

    fun buildTlm(
        utc: Long, soc: Int, speed: Int?, charging: Boolean, odometer: Int?, range: Int?,
        lat: Double?, lon: Double?, elevation: Double?,
    ): JSONObject = JSONObject().apply {
        put("utc", utc)
        put("soc", soc)
        put("is_charging", if (charging) 1 else 0)
        speed?.let { put("speed", it) }
        odometer?.let { put("odometer", it) }
        range?.let { put("est_battery_range", it) }
        if (lat != null && lon != null) { put("lat", lat); put("lon", lon) }
        elevation?.let { put("elevation", it) }
    }

    /** Devuelve "ok" o un mensaje de error legible. Bloqueante: llamar fuera del hilo principal. */
    fun send(apiKey: String, token: String, tlm: JSONObject): String {
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val url = URL("https://api.iternio.com/1/tlm/send?api_key=${enc(apiKey)}&token=${enc(token)}&tlm=${enc(tlm.toString())}")
        val c = url.openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            c.requestMethod = "POST"
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            val status = runCatching { JSONObject(body).optString("status") }.getOrDefault("")
            when {
                code in 200..299 && status == "ok" -> "ok"
                code == 401 || code == 403 -> "clave o token rechazados ($code): ${body.take(120)}"
                else -> "HTTP $code: ${body.take(160)}"
            }
        } catch (e: Exception) {
            "sin conexión: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            c.disconnect()
        }
    }
}
