package cl.faith.thecat.toolkit

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Pausas programadas de la carga (4-dic, pedido del usuario): detiene el cargador ahora y lo vuelve a encender solo
 * después de N minutos. La hora de reanudar queda guardada (sobrevive a reinicios de la app); la revisa la lectura
 * del cargador cada 30 s y, por si el teléfono duerme, también una alarma de Android. Si no puede reanudar (sin red),
 * reintenta en cada lectura hasta lograrlo. Iniciar o Detener a mano cancelan la pausa.
 */
object ChargePause {
    private fun prefs(c: Context) = c.getSharedPreferences("cargador", Context.MODE_PRIVATE)
    @Volatile private var resuming = false

    /** Hasta cuándo está en pausa (ms), o null. */
    fun until(c: Context): Long? = prefs(c).getLong("pausa_hasta", 0L).takeIf { it > 0 }

    fun start(c: Context, minutes: Int, done: (String?) -> Unit) {
        val at = System.currentTimeMillis() + minutes * 60_000L
        Charger.command(c, 18, "false") { err ->
            if (err == null) {
                prefs(c).edit().putLong("pausa_hasta", at).apply()
                schedule(c, at)
                Events.add("pausa de carga: $minutes min")
            }
            done(err)
        }
    }

    /** Sin pausa (al iniciar o detener a mano). */
    fun cancel(c: Context) {
        if (until(c) == null) return
        prefs(c).edit().remove("pausa_hasta").apply()
        runCatching { c.getSystemService(AlarmManager::class.java).cancel(pending(c)) }
    }

    /**
     * Pausa puesta (o quitada, [at] = 0) desde Mini Cat, que ya apagó el cargador: aquí solo se guarda, para mostrar la
     * hora de llenado y reanudar también desde el Moto (si el teléfono de Mini Cat se va de la casa).
     */
    fun adopt(c: Context, at: Long) {
        if (at <= 0L) { cancel(c); Events.add("Mini Cat quitó la pausa de carga"); return }
        prefs(c).edit().putLong("pausa_hasta", at).apply()
        schedule(c, at)
        Charger.onMiniCatStop()
        Events.add("Mini Cat pausó la carga hasta " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(at)))
    }

    /** Desde la lectura del cargador (cada 30 s) y desde la alarma: si ya es hora, reanuda. */
    fun check(c: Context) {
        val at = until(c) ?: return
        if (System.currentTimeMillis() < at || resuming) return
        resuming = true
        Charger.command(c, 18, "true") { err ->
            resuming = false
            if (err == null) { prefs(c).edit().remove("pausa_hasta").apply(); Events.add("pausa terminada: carga reanudada") }
            else Events.add("pausa terminada, pero no pude reanudar la carga ($err): reintento")
        }
    }

    private fun pending(c: Context) = PendingIntent.getBroadcast(c, 74, Intent(c, ChargePauseEnd::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** Alarma inexacta que despierta al teléfono aunque duerma (no necesita permiso de alarmas exactas). */
    private fun schedule(c: Context, at: Long) = runCatching {
        c.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(c))
    }
}

class ChargePauseEnd : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) = ChargePause.check(c.applicationContext)
}
