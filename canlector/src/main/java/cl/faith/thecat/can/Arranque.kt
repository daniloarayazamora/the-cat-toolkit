package cl.faith.thecat.can

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 19-dic (pedido del usuario: que no sea interactiva): si quedó grabando, vuelve sola tras reiniciar el teléfono o actualizar la app. */
class Arranque : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Grabador.siempre(c) && !Grabador.activo) runCatching { c.startForegroundService(Intent(c, Grabador::class.java)) }
    }
}
