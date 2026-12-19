package cl.faith.thecat.can

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Grabar/detener desde el PC sin abrir la pantalla (18-dic: el Sidekick tiene la pantalla fijada y no deja abrir otras apps):
 * adb shell am broadcast -n cl.faith.thecat.can/.Control --es grabar si|no
 * Solo el shell de adb puede mandarlo (permiso DUMP).
 */
class Control : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.getStringExtra("grabar")) {
            "si" -> if (!Grabador.activo) c.startForegroundService(Intent(c, Grabador::class.java))
            "no" -> if (Grabador.activo) c.startService(Intent(c, Grabador::class.java).setAction("parar"))
        }
        resultData = if (Grabador.activo) "grabando" else "detenida"
    }
}
