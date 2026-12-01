package cl.faith.thecat.ayudante

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo

/**
 * Servicio en primer plano que solo mantiene vivo el proceso: así el mouse BLE y los comandos por adb
 * siguen funcionando aunque se cambie a otra app (Android congela los procesos en segundo plano).
 */
class KeepAlive : Service() {
    override fun onBind(i: Intent?) = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ay", "Ayudante", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "ay").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Ayudante activo").setContentText("Mouse Bluetooth y cámara listos").setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        return START_STICKY
    }
}
