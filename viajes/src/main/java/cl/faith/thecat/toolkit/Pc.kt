package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Hablarle al PC por el Wi-Fi de la casa (8-dic): abrir un resumen en la tele y preguntarle al copiloto.
 * El copiloto del PC deja files/pc.json (IP, puerto y llave); sin eso, o fuera de la casa, no hay PC.
 */
object Pc {
    private fun conf(c: Context): JSONObject? = runCatching {
        JSONObject(File(c.getExternalFilesDir(null) ?: c.filesDir, "pc.json").readText())
    }.getOrNull()

    fun conocido(c: Context) = conf(c) != null

    /** POST en segundo plano; [listo] recibe la respuesta (o un texto de error) en el hilo principal. */
    fun pedir(c: Context, ruta: String, datos: JSONObject, esperaS: Int = 15, listo: (JSONObject) -> Unit) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val k = conf(c) ?: return listo(JSONObject().put("respuesta", "El PC todavía no se ha presentado: conecta el Moto al Wi-Fi de la casa con la depuración inalámbrica activada."))
        Thread {
            val r = runCatching {
                val con = URL("http://${k.getString("ip")}:${k.getInt("puerto")}$ruta").openConnection() as HttpURLConnection
                con.connectTimeout = 4000; con.readTimeout = esperaS * 1000; con.requestMethod = "POST"; con.doOutput = true
                con.setRequestProperty("Content-Type", "application/json")
                con.outputStream.use { it.write(datos.put("llave", k.getString("llave")).toString().toByteArray()) }
                val txt = (if (con.responseCode < 400) con.inputStream else con.errorStream).bufferedReader().readText()
                JSONObject(txt)
            }.getOrElse { JSONObject().put("respuesta", "El PC no responde (solo funciona en el Wi-Fi de la casa, con el PC prendido).") }
            main.post { listo(r) }
        }.start()
    }

    /** El viaje aún no tiene resumen: el PC lo prepara ahora y avisa (y lo abre en la tele si [tele]). */
    fun generar(c: Context, inicioMs: Long, tele: Boolean, listo: (String) -> Unit) =
        pedir(c, "/generar", JSONObject().put("inicio_ms", inicioMs).put("tele", tele).put("personaje", Resumen.personaje(c))) { listo(it.optString("respuesta")) }

    fun aLaTele(c: Context, clave: String, listo: (String) -> Unit) =
        pedir(c, "/tele", JSONObject().put("clave", clave).put("personaje", Resumen.personaje(c))) { listo(it.optString("respuesta")) }
}
