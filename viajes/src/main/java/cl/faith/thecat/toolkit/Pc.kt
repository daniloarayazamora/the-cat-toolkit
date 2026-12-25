package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Hablarle al PC por el Wi-Fi de la casa (8-dic): abrir un resumen en la tele y preguntarle al copiloto.
 * El copiloto del PC deja files/pc.json (IP, puerto, llave y huella del certificado); sin eso, o fuera de la casa, no hay PC.
 */
object Pc {
    private fun conf(c: Context): JSONObject? = runCatching {
        JSONObject(File(c.getExternalFilesDir(null) ?: c.filesDir, "pc.json").readText())
    }.getOrNull()

    fun conocido(c: Context) = conf(c) != null

    /** HTTPS con el certificado propio del PC, fijado por su huella SHA-256 (viene en pc.json por adb): no se confía en
     *  ninguna autoridad, solo en ese certificado exacto. Sin huella (pc.json viejo) no habla: el copiloto lo renueva. */
    private fun abrir(k: JSONObject, ruta: String): HttpURLConnection {
        val huella = k.optString("huella").lowercase().takeIf { it.length == 64 } ?: error("pc.json sin huella")
        val tm = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(ch: Array<java.security.cert.X509Certificate>, a: String) = throw java.security.cert.CertificateException()
            override fun checkServerTrusted(ch: Array<java.security.cert.X509Certificate>, a: String) {
                val h = java.security.MessageDigest.getInstance("SHA-256").digest(ch[0].encoded).joinToString("") { "%02x".format(it) }
                if (h != huella) throw java.security.cert.CertificateException("el certificado no es el del PC")
            }
            override fun getAcceptedIssuers() = arrayOf<java.security.cert.X509Certificate>()
        }
        val ssl = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return (URL("https://${k.getString("ip")}:${k.getInt("puerto")}$ruta").openConnection() as javax.net.ssl.HttpsURLConnection).apply {
            sslSocketFactory = ssl.socketFactory
            hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }   // la identidad la da la huella, no el nombre
        }
    }

    /** POST en segundo plano; [listo] recibe la respuesta (o un texto de error) en el hilo principal. */
    fun pedir(c: Context, ruta: String, datos: JSONObject, esperaS: Int = 15, listo: (JSONObject) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val k = conf(c) ?: return listo(JSONObject().put("respuesta", "El PC todavía no se ha presentado: conecta el Moto al Wi-Fi de la casa con la depuración inalámbrica activada."))
        // 25-dic: con el PC apagado responde el teléfono de la casa (casa/pc_respaldo.py: misma escucha, certificado y
        // llave); su IP llega en su informe de cada 10 min ([Casa.enchufes])
        val ipCasa = Casa.enchufes(c)?.optString("ip")?.takeIf { it.isNotBlank() && it != k.optString("ip") }
        Thread {
            fun intentar(ip: String): JSONObject {
                val con = abrir(JSONObject(k.toString()).put("ip", ip), ruta)
                con.connectTimeout = 4000; con.readTimeout = esperaS * 1000; con.requestMethod = "POST"; con.doOutput = true
                con.setRequestProperty("Content-Type", "application/json")
                con.outputStream.use { it.write(JSONObject(datos.toString()).put("llave", k.getString("llave")).toString().toByteArray()) }
                val txt = (if (con.responseCode < 400) con.inputStream else con.errorStream).bufferedReader().readText()
                return JSONObject(txt)
            }
            val r = runCatching { intentar(k.getString("ip")) }.recoverCatching { e ->
                if (ipCasa == null || e !is java.net.ConnectException && e !is java.net.SocketTimeoutException && e !is java.net.NoRouteToHostException) throw e
                intentar(ipCasa)
            }.getOrElse { JSONObject().put("respuesta", "El PC no responde, ni la casa (solo funciona en el Wi-Fi de la casa).") }
            main.post { listo(r) }
        }.start()
    }

    /** El viaje aún no tiene resumen: el PC lo prepara ahora y avisa (y lo abre en la tele si [tele]). */
    fun generar(c: Context, inicioMs: Long, tele: Boolean, viaje: JSONObject? = null, listo: (JSONObject) -> Unit) {
        val datos = JSONObject().put("inicio_ms", inicioMs).put("tele", tele).put("personaje", Resumen.personaje(c))
        // Viajes de antes del registro del Moto: lo que la app guardó (horas, km, batería y el recorrido) para un resumen breve
        if (viaje != null && Resumen.sinRegistro(viaje)) {
            val v = JSONObject()
            for (k in listOf("inicio", "fin", "km", "minutos", "soc_salida", "soc_llegada", "ini_lat", "ini_lon", "fin_lat", "fin_lon", "temp_c"))
                viaje.opt(k)?.takeIf { it != JSONObject.NULL }?.let { v.put(k, it) }
            val pts = TripRoute.points(c, viaje.optLong("id"))
            if (pts.size >= 2) {
                val paso = maxOf(1, pts.size / 400)
                v.put("ruta", org.json.JSONArray().apply { pts.filterIndexed { i, _ -> i % paso == 0 || i == pts.size - 1 }.forEach { put(org.json.JSONArray().put(it.first).put(it.second)) } })
            }
            datos.put("viaje", v)
        }
        pedir(c, "/generar", datos, listo = listo)
    }

    fun aLaTele(c: Context, clave: String, listo: (String) -> Unit) =
        pedir(c, "/tele", JSONObject().put("clave", clave).put("personaje", Resumen.personaje(c))) { listo(it.optString("respuesta")) }
}
