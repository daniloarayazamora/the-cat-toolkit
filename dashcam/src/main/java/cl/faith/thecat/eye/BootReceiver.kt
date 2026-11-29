package cl.faith.thecat.eye

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Abre The Cat eye for ABRP al encender el teléfono (en Android 9 se permite abrir una pantalla desde aquí). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
