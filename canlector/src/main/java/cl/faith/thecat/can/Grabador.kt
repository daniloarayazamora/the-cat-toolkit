package cl.faith.thecat.can

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

/**
 * Grabación (18-dic, pedido del usuario): se une a la red "JAC-CAN" de la sonda solo para esta app (los datos móviles
 * siguen siendo la salida a internet), lee las tramas por TCP 3333 y las guarda con el GPS en
 * files/can/can_AAAAMMDD_HHMMSS.csv.gz:
 *   C,ms_teléfono,ms_sonda,ID,dlc,bytes_hex      (cada trama)
 *   G,ms_teléfono,lat,lon,km/h,alt_m,precisión_m (cada segundo)
 * Si la conexión se corta, reintenta cada 3 s mientras siga activa. Servicio en primer plano: graba con pantalla apagada.
 */
class Grabador : Service() {
    class Id(val id: String) { var n = 0L; var bytes = ""; var antes = ""; var cambio = LongArray(8); var t0 = 0L }
    companion object {
        @Volatile var activo = false
        @Volatile var estado = "detenido"
        @Volatile var tramas = 0L
        @Volatile var gps: Location? = null
        @Volatile var archivo: File? = null
        val ids = ConcurrentHashMap<String, Id>()
    }

    private var salida: OutputStreamWriter? = null
    private var red: Network? = null
    private var cb: ConnectivityManager.NetworkCallback? = null
    private lateinit var wake: PowerManager.WakeLock
    private val lm by lazy { getSystemService(LocationManager::class.java) }
    private val gpsL = LocationListener { l -> gps = l; escribir("G,${System.currentTimeMillis()},${l.latitude},${l.longitude},${"%.1f".format(Locale.US, l.speed * 3.6f)},${"%.0f".format(Locale.US, l.altitude)},${"%.0f".format(Locale.US, l.accuracy)}") }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == "parar") { stopSelf(); return START_NOT_STICKY }
        if (activo) return START_STICKY
        activo = true; tramas = 0; ids.clear()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("can", "Grabación CAN", NotificationManager.IMPORTANCE_LOW))
        val abrir = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "can").setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("The Cat CAN grabando")
            .setContentIntent(abrir).setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "thecat:can").apply { acquire(6 * 3600_000L) }
        val dir = File(getExternalFilesDir(null), "can").apply { mkdirs() }
        archivo = File(dir, "can_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".csv.gz")
        salida = OutputStreamWriter(GZIPOutputStream(archivo!!.outputStream(), 65536), Charsets.US_ASCII)
        runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsL, Looper.getMainLooper()) }
        unirse()
        return START_STICKY
    }

    @Synchronized private fun escribir(l: String) { runCatching { salida?.write(l); salida?.write("\n") } }

    /** Pide la red JAC-CAN solo para esta app (Android pregunta una vez "¿Conectar a JAC-CAN?"). */
    private fun unirse() {
        estado = "buscando la red JAC-CAN…"
        val cm = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid("JAC-CAN").build()).build()
        cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { red = n; estado = "conectado a JAC-CAN"; thread(name = "can") { leer(n) } }
            override fun onLost(n: Network) { if (red == n) { red = null; estado = "se perdió la red JAC-CAN" } }
            override fun onUnavailable() { estado = "no encontré la red JAC-CAN (¿sonda prendida?)" }
        }
        cm.requestNetwork(req, cb!!)
    }

    private fun leer(n: Network) {
        while (activo && red == n) {
            runCatching {
                n.socketFactory.createSocket().use { s ->
                    s.connect(InetSocketAddress("192.168.4.1", 3333), 4000); s.soTimeout = 10_000
                    estado = "recibiendo tramas"
                    val r = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII), 65536)
                    while (activo) {
                        val l = r.readLine() ?: break
                        val p = l.split(',')
                        if (p.size < 4) continue
                        val ahora = System.currentTimeMillis()
                        escribir("C,$ahora,$l")
                        tramas++
                        val e = ids.getOrPut(p[1]) { Id(p[1]).also { it.t0 = ahora } }
                        e.n++
                        if (e.bytes != p[3]) {
                            for (k in 0 until minOf(8, p[3].length / 2)) if (e.bytes.length < 2 * k + 2 || e.bytes.substring(2 * k, 2 * k + 2) != p[3].substring(2 * k, 2 * k + 2)) e.cambio[k] = ahora
                            e.antes = e.bytes; e.bytes = p[3]
                        }
                    }
                }
            }.onFailure { estado = "sin datos de la sonda (${it.javaClass.simpleName}); reintento…" }
            if (activo) Thread.sleep(3000)
        }
    }

    override fun onDestroy() {
        activo = false; estado = "detenido"
        runCatching { lm.removeUpdates(gpsL) }
        cb?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        synchronized(this) { runCatching { salida?.close() }; salida = null }
        if (::wake.isInitialized && wake.isHeld) wake.release()
        super.onDestroy()
    }
}
