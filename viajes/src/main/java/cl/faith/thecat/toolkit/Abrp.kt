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

    /** 25-dic (pedido del usuario): un envío a pedido, detenido, con el % real del CAN (sonda en vivo, o su último % de
     *  hace < 30 min, propio o vía Sidekick), para planificar en ABRP antes de salir. Sin % real no se manda nada. */
    fun enviarAhora(c: android.content.Context, listo: (String) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val soc = Sonda.soc ?: Sonda.reciente(c) ?: return listo("No hay un % real reciente de la sonda (auto despierto en los últimos 30 min): no mando nada.")
        kotlin.concurrent.thread {
            @Suppress("MissingPermission")
            val loc = runCatching {
                val lm = c.getSystemService(android.location.LocationManager::class.java)
                listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)
                    .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
            }.getOrNull()
            val tlm = buildTlm(System.currentTimeMillis() / 1000, loc?.latitude, loc?.longitude, 0.0, null, null, soc,
                charging = Sonda.cargando == true, powerKw = Sonda.potenciaKw)
            val r = send(tlm)
            Events.init(c); Events.add("ABRP a pedido: $soc % → $r")
            main.post { listo(if (r == "ok") "✔ ABRP actualizado: ${if (soc % 1.0 == 0.0) soc.toInt() else soc} %" else "⚠ ABRP: $r") }
        }
    }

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
