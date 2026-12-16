package cl.faith.thecat.ayudante

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo

/**
 * Servicio en primer plano que mantiene vivo el proceso (Android congela los procesos en segundo plano) y
 * mantiene el Ayudante al frente: si otra app lo tapa (o se cerró) por más de 30 s con la pantalla encendida, lo
 * vuelve a abrir maximizado.
 */
class KeepAlive : Service() {
    override fun onBind(i: Intent?) = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ay", "The Cat Sidekick", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "ay").setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle("The Cat Sidekick activo").setOngoing(true).build()
        // Cámara y micrófono también: así siguen funcionando con la pantalla apagada (3-dic)
        runCatching { startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) }
            .onFailure { startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
        // Con la pantalla apagada el procesador no se duerme (graba, escucha la alarma, anuncia por Bluetooth)
        if (wake == null) wake = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "sidekick:pantalla-apagada").apply { acquire() }
        if (watch == null) watch = Thread {
            var vueltas = 0
            while (true) {
                runCatching { Thread.sleep(3_000) }   // 10-dic: antes 10 s
                if (vueltas++ % 20 == 0) DepuracionWifi.ensure(this)   // cada ~1 min
                val on = getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
                // 9-dic: si la pantalla del Sidekick se cerró (no existe), se vuelve a abrir aunque la pantalla del teléfono
                // esté apagada: el grabador vive en ella (el 9-dic se cerró a las 13:05 y no grabó el resto del viaje)
                // 10-dic: a los 5 s (antes 30 s + hasta 10 s de espera: el grabador quedaba ~40 s sin fotos cada vez)
                if (MainActivity.instance == null && System.currentTimeMillis() > MainActivity.freeUntil && System.currentTimeMillis() - MainActivity.leftAt > 5_000) {
                    android.util.Log.i("Ayudante", "la pantalla se había cerrado: vuelvo a abrirla")
                    MainActivity.leftAt = System.currentTimeMillis()
                    runCatching { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    continue
                }
                if (on && !MainActivity.resumed && System.currentTimeMillis() > MainActivity.freeUntil && System.currentTimeMillis() - MainActivity.leftAt > 30_000) {
                    android.util.Log.i("Ayudante", "no estaba al frente: vuelvo a abrirlo")
                    MainActivity.leftAt = System.currentTimeMillis()
                    runCatching { startActivity(Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
                }
            }
        }.apply { isDaemon = true; name = "al-frente"; start() }
        return START_STICKY
    }

    private var watch: Thread? = null
    private var wake: android.os.PowerManager.WakeLock? = null
}

/**
 * 15-dic: depuración inalámbrica siempre pedida, para que el teléfono de la casa (y el PC) bajen los viajes por la red
 * aunque el modo adb por TCP se haya perdido. Android solo la enciende en redes de confianza (la de la casa, marcada
 * "permitir siempre en esta red" al vincular), así que pedirla en otra red no abre nada. Necesita WRITE_SECURE_SETTINGS
 * (concedido una vez por adb: pm grant cl.faith.thecat.ayudante android.permission.WRITE_SECURE_SETTINGS).
 */
object DepuracionWifi {
    private var avisado = false
    fun ensure(c: android.content.Context) {
        val cr = c.contentResolver
        if (android.provider.Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 1) return
        val cm = c.getSystemService(android.net.ConnectivityManager::class.java)
        val wifi = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        if (!wifi) return
        runCatching { android.provider.Settings.Global.putInt(cr, "adb_wifi_enabled", 1) }
            .onFailure { if (!avisado) { avisado = true; android.util.Log.i("Ayudante", "depuración inalámbrica: falta el permiso ($it)") } }
    }
}
