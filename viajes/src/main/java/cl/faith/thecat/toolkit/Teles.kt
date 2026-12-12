package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.view.View
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.URL

/**
 * Elegir la tele (11-dic, pedido del usuario): el ícono típico de "Transmitir" busca las teles de la red de la casa y
 * la elegida queda para los botones 📺 (resumen animado, catálogo).
 *  - LG webOS: por SSDP (su servicio "webos-second-screen"); es la que sabe mostrar el resumen animado (navegador + SSAP).
 *  - Chromecast / Google TV: por mDNS (_googlecast._tcp). Se listan, pero el resumen animado necesita un receptor
 *    propio registrado en Google: por ahora no se pueden elegir.
 *  - Otras teles con DLNA (MediaRenderer): se listan como referencia.
 */
object Teles {
    data class Tv(val nombre: String, val ip: String, val tipo: String) {   // tipo: webos | cast | dlna
        val sirve get() = tipo == "webos"
    }

    private fun conf(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "tele.json")

    /** La tele elegida (nombre para mostrar), o null. */
    fun elegida(c: Context): String? = runCatching { JSONObject(conf(c).readText()) }.getOrNull()
        ?.let { it.optString("nombre").ifEmpty { it.optString("ip").takeIf { ip -> ip.isNotEmpty() }?.let { "la tele" } } }

    /** Deja [tv] como la tele de los botones 📺. La llave de enlace de cada tele se guarda aparte (cada una pregunta una vez). */
    fun elegir(c: Context, tv: Tv) {
        val f = conf(c)
        val cf = runCatching { JSONObject(f.readText()) }.getOrNull() ?: JSONObject()
        val llaves = cf.optJSONObject("llaves") ?: JSONObject()
        cf.optString("ip").takeIf { it.isNotEmpty() }?.let { ip -> cf.optString("llave").takeIf { it.isNotEmpty() }?.let { llaves.put(ip, it) } }
        cf.put("ip", tv.ip).put("nombre", tv.nombre).put("llave", llaves.optString(tv.ip, "")).put("llaves", llaves)
        f.writeText(cf.toString())
    }

    /** Busca ~4 s. Bloqueante: llamar fuera del hilo principal. */
    fun buscar(c: Context): List<Tv> {
        val wifi = c.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi.createMulticastLock("teles").apply { setReferenceCounted(false); acquire() }
        val res = java.util.concurrent.ConcurrentHashMap<String, Tv>()
        val nsd = c.getSystemService(NsdManager::class.java)
        val oyente = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceLost(s: NsdServiceInfo) {}
            @Suppress("DEPRECATION")
            override fun onServiceFound(s: NsdServiceInfo) {
                runCatching {
                    nsd.resolveService(s, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo, e: Int) {}
                        override fun onServiceResolved(s: NsdServiceInfo) {
                            val ip = s.host?.hostAddress ?: return
                            val fn = s.attributes["fn"]?.let { String(it) } ?: s.serviceName
                            res.putIfAbsent(ip, Tv(fn, ip, "cast"))
                        }
                    })
                }
            }
        }
        runCatching { nsd.discoverServices("_googlecast._tcp", NsdManager.PROTOCOL_DNS_SD, oyente) }
        try {
            val sock = MulticastSocket().apply { soTimeout = 500 }
            val grupo = InetAddress.getByName("239.255.255.250")
            for (st in listOf("urn:lge-com:service:webos-second-screen:1", "urn:schemas-upnp-org:device:MediaRenderer:1")) {
                val m = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n".toByteArray()
                repeat(2) { sock.send(DatagramPacket(m, m.size, grupo, 1900)) }
            }
            val fin = System.currentTimeMillis() + 4_000
            val buf = ByteArray(4096)
            val vistos = HashMap<String, Pair<String, String>>()   // ip → (location, tipo)
            while (System.currentTimeMillis() < fin) {
                val p = DatagramPacket(buf, buf.size)
                try { sock.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                val txt = String(p.data, 0, p.length)
                val ip = p.address.hostAddress ?: continue
                val loc = Regex("(?im)^LOCATION:\\s*(\\S+)").find(txt)?.groupValues?.get(1) ?: continue
                val tipo = if (txt.contains("webos-second-screen", true)) "webos" else "dlna"
                if (vistos[ip]?.second != "webos") vistos[ip] = loc to tipo
            }
            sock.close()
            for ((ip, v) in vistos) {
                if (res[ip]?.tipo == "cast" && v.second == "dlna") continue
                val nombre = runCatching {
                    val x = (URL(v.first).openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 1500; readTimeout = 1500 }
                        .inputStream.bufferedReader().use { it.readText() }
                    Regex("<friendlyName>([^<]+)</friendlyName>").find(x)?.groupValues?.get(1)
                }.getOrNull() ?: "Tele $ip"
                res[ip] = Tv(nombre, ip, v.second)
            }
        } finally {
            runCatching { nsd.stopServiceDiscovery(oyente) }
            lock.release()
        }
        return res.values.sortedWith(compareBy({ !it.sirve }, { it.nombre }))
    }

    /** Diálogo "Elegir tele": busca, lista y guarda la elegida; [listo] recibe el nombre (o null si se canceló). */
    fun dialogo(a: Activity, listo: (String?) -> Unit) {
        val espera = AlertDialog.Builder(a).setTitle("Buscando teles en la casa…").setMessage("Unos segundos.")
            .setNegativeButton("Cancelar") { _, _ -> listo(null) }.show()
        Thread {
            val l = runCatching { buscar(a) }.getOrDefault(emptyList())
            a.runOnUiThread {
                if (!espera.isShowing) return@runOnUiThread
                espera.dismiss()
                if (l.isEmpty()) {
                    AlertDialog.Builder(a).setTitle("No encontré teles")
                        .setMessage("Revisa que la tele esté encendida y en el mismo Wi-Fi que el Moto.").setPositiveButton("OK", null).show()
                    listo(null); return@runOnUiThread
                }
                val actual = runCatching { JSONObject(conf(a).readText()).optString("ip") }.getOrDefault("")
                val etiquetas = l.map { tv ->
                    (if (tv.ip == actual) "✓ " else "") + tv.nombre + when (tv.tipo) {
                        "webos" -> "  (LG)"
                        "cast" -> "  (Chromecast: aún no)"
                        else -> "  (DLNA: aún no)"
                    }
                }.toTypedArray()
                AlertDialog.Builder(a).setTitle("Transmitir a…").setItems(etiquetas) { _, i ->
                    val tv = l[i]
                    if (!tv.sirve) {
                        android.widget.Toast.makeText(a, "Por ahora el resumen animado solo se puede mostrar en teles LG.", android.widget.Toast.LENGTH_LONG).show()
                        listo(null)
                    } else { elegir(a, tv); listo(tv.nombre) }
                }.setNegativeButton("Cancelar") { _, _ -> listo(null) }.show()
            }
        }.start()
    }
}

/** El ícono típico de "Transmitir": la pantalla con las ondas en la esquina. Relleno = hay tele elegida. */
class IconoCast(c: Context, private val conectado: () -> Boolean) : View(c) {
    private val d = c.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f * d; strokeCap = Paint.Cap.ROUND }
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((48 * d).toInt(), (48 * d).toInt())
    override fun onDraw(cv: Canvas) {
        p.color = if (conectado()) 0xFFFF9F1C.toInt() else 0xFFC8CED6.toInt()
        val s = 24 * d; val ox = (width - s) / 2f; val oy = (height - s) / 2f
        fun x(v: Float) = ox + v * s / 24
        fun y(v: Float) = oy + v * s / 24
        // Marco de la pantalla, abierto abajo a la izquierda
        val path = android.graphics.Path().apply {
            moveTo(x(2f), y(8f)); lineTo(x(2f), y(5f)); lineTo(x(22f), y(5f)); lineTo(x(22f), y(19f)); lineTo(x(13f), y(19f))
        }
        p.style = Paint.Style.STROKE; cv.drawPath(path, p)
        // Ondas
        cv.drawArc(RectF(x(2f - 9f), y(19f - 9f), x(2f + 9f), y(19f + 9f)), 270f, 90f, false, p)
        cv.drawArc(RectF(x(2f - 5f), y(19f - 5f), x(2f + 5f), y(19f + 5f)), 270f, 90f, false, p)
        p.style = Paint.Style.FILL; cv.drawCircle(x(2.5f), y(18.5f), 1.6f * d, p)
        if (conectado()) { p.alpha = 90; cv.drawRect(x(5f), y(8f), x(19f), y(16f), p); p.alpha = 255 }
    }
}
