package cl.faith.thecat.eye

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/**
 * Envía el resumen del viaje a la app "Viajes" del celular personal, por la misma conexión Bluetooth
 * que da internet: el celular es la "puerta de enlace" de esa red, y su app escucha en el puerto 47621.
 */
class PhoneSync(private val context: Context) {

    /** Dirección del celular que comparte internet (la puerta de enlace de la red actual). */
    fun phoneAddress(): InetAddress? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork ?: return null
        return cm.getLinkProperties(net)?.routes?.firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway
    }

    /** Devuelve "ok" o el motivo del error. Bloqueante. */
    fun send(trip: JSONObject): String {
        val addr = phoneAddress() ?: return "sin conexión con el celular"
        val c = URL("http://${addr.hostAddress}:$PORT/viaje").openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 4_000; c.readTimeout = 4_000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(trip.toString().toByteArray()) }
            if (c.responseCode == 200) "ok" else "HTTP ${c.responseCode}"
        } catch (e: Exception) {
            "la app Viajes no responde (${e.javaClass.simpleName})"
        } finally { c.disconnect() }
    }

    companion object { const val PORT = 47621 }
}
