package cl.faith.thecat.ayudante

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Al encender el teléfono abre The Cat Sidekick (necesita "mostrar sobre otras apps", que se da por adb). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
