package cl.faith.thecat.toolkit

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Respaldo por la nube de Tuya (openapi.tuyaus.com) cuando el cargador no responde por el Wi-Fi local
 * (o el Moto está fuera de casa). Claves del proyecto de iot.tuya.com en prefs "cargador": cloud_key, cloud_secret.
 * Estado: /v2.0/cloud/thing/{id}/shadow/properties (trae los DP por número, como la red local).
 */
class TuyaCloud(private val key: String, private val secret: String, private val region: String = "us") {
    private val base get() = "https://openapi.tuya$region.com"

    /** Los DP actuales como {"dps": {"3": "...", ...}} (mismo formato que [TuyaLocal.status]); null si está desconectado. */
    fun status(deviceId: String): String? {
        val online = request("GET", "/v1.0/devices/$deviceId").optJSONObject("result")?.optBoolean("online") ?: false
        if (!online) return null
        val props = request("GET", "/v2.0/cloud/thing/$deviceId/shadow/properties")
            .optJSONObject("result")?.optJSONArray("properties") ?: JSONArray()
        val dps = JSONObject()
        for (i in 0 until props.length()) {
            val p = props.getJSONObject(i)
            if (p.has("dp_id") && !p.isNull("value")) dps.put(p.getInt("dp_id").toString(), p.get("value"))
        }
        return JSONObject().put("dps", dps).toString()
    }

    /**
     * Los equipos de la misma cuenta que [deviceId] (nombre, categoría, clave local): así el Moto encuentra los
     * enchufes medidores sin copiarle claves a mano.
     */
    fun siblings(deviceId: String): JSONArray {
        val uid = request("GET", "/v1.0/devices/$deviceId").optJSONObject("result")?.optString("uid").orEmpty()
        if (uid.isEmpty()) return JSONArray()
        return request("GET", "/v1.0/users/$uid/devices").optJSONArray("result") ?: JSONArray()
    }

    /** Comando por código de función (switch, charge_cur_set, work_mode). */
    fun command(deviceId: String, code: String, value: Any) {
        val body = JSONObject().put("commands", JSONArray().put(JSONObject().put("code", code).put("value", value))).toString()
        val r = request("POST", "/v1.0/iot-03/devices/$deviceId/commands", body)
        if (!r.optBoolean("success")) throw IllegalStateException("nube: " + r.optString("msg", "rechazado"))
    }

    private fun request(method: String, path: String, body: String = ""): JSONObject {
        val tok = token()
        val r = raw(method, path, body, tok)
        // Token vencido o inválido: se pide otro una vez
        if (!r.optBoolean("success") && r.optInt("code") in setOf(1010, 1011)) { cachedToken = null; return raw(method, path, body, token()) }
        if (!r.optBoolean("success")) throw IllegalStateException("nube: " + r.optString("msg", "error ${r.optInt("code")}"))
        return r
    }

    private fun token(): String {
        cachedToken?.takeIf { System.currentTimeMillis() < tokenExpiry - 60_000 }?.let { return it }
        val r = raw("GET", "/v1.0/token?grant_type=1", "", null)
        val res = r.optJSONObject("result") ?: throw IllegalStateException("nube: " + r.optString("msg", "sin token"))
        cachedToken = res.getString("access_token")
        tokenExpiry = System.currentTimeMillis() + res.optLong("expire_time", 3600) * 1000
        return cachedToken!!
    }

    private fun raw(method: String, path: String, body: String, accessToken: String?): JSONObject {
        val t = System.currentTimeMillis().toString()
        val stringToSign = method + "\n" + sha256(body) + "\n\n" + path
        val sign = hmac(key + (accessToken ?: "") + t + stringToSign)
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 8_000; conn.readTimeout = 8_000
        conn.setRequestProperty("client_id", key)
        conn.setRequestProperty("t", t)
        conn.setRequestProperty("sign_method", "HMAC-SHA256")
        conn.setRequestProperty("sign", sign)
        if (accessToken != null) conn.setRequestProperty("access_token", accessToken)
        if (body.isNotEmpty()) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        val text = (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
        conn.disconnect()
        return JSONObject(text)
    }

    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun hmac(s: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(s.toByteArray()).joinToString("") { "%02X".format(it) }
    }

    companion object {
        @Volatile private var cachedToken: String? = null
        @Volatile private var tokenExpiry = 0L
        /** DP → código de función para los comandos por la nube. */
        val CODES = mapOf(18 to "switch", 4 to "charge_cur_set", 14 to "work_mode")
    }
}
