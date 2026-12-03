package cl.faith.thecat.toolkit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Alarma del auto en el reloj (Huawei Health reenvía las notificaciones): una notificación normal (las fijas no se
 * reenvían) cada [EVERY_MS] para que el reloj vibre una y otra vez, hasta que tomes el teléfono y hagas algo en la
 * alerta (tocarla, Detener o Apagar) o pasen [MAX_MS]. Al verla se le avisa al teléfono del auto ("visto"); si no la ves
 * en 2 min, el teléfono del auto te llama (pedido del usuario, 2-dic).
 */
object RelojAviso {
    private const val CH = "alarma_reloj"
    private const val ID = 72
    private const val EVERY_MS = 20_000L
    private const val MAX_MS = 5 * 60_000L
    private val main = Handler(Looper.getMainLooper())
    @Volatile var active = false; private set
    private var startAt = 0L
    private var n = 0
    private var app: Context? = null
    private var text = ""
    private var aviso = "{}"

    fun start(c: Context, j: JSONObject) {
        val a = c.applicationContext; app = a
        val nm = a.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(
            NotificationChannel(CH, "Alarma del auto en el reloj", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Se repite cada 20 s hasta que revises la alarma en el teléfono"
                enableVibration(true); vibrationPattern = longArrayOf(0, 1000, 300, 1000); setBypassDnd(true)
            })
        aviso = j.toString()
        text = if (j.optString("t") == "prueba") "Prueba de alarma" else "¡Sonó la alarma del auto!"
        startAt = System.currentTimeMillis(); n = 0; active = true
        main.removeCallbacks(tick); main.post(tick)
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            val c = app ?: return
            if (!active) return
            if (System.currentTimeMillis() - startAt > MAX_MS) { active = false; return }
            n++
            val open = PendingIntent.getActivity(c, 73, Intent(c, AlertActivity::class.java).putExtra("aviso", aviso)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val nb = Notification.Builder(c, CH).setSmallIcon(R.drawable.ic_stat_cat)
                .setContentTitle("🚨 $text").setContentText("Toma el teléfono y revisa la alarma (aviso $n)")
                .setCategory(Notification.CATEGORY_ALARM).setOnlyAlertOnce(false).setAutoCancel(true)
                .setWhen(System.currentTimeMillis()).setShowWhen(true).setContentIntent(open).build()
            c.getSystemService(NotificationManager::class.java).notify(ID, nb)
            main.postDelayed(this, EVERY_MS)
        }
    }

    /** Tomaste el teléfono e hiciste algo con la alarma: el reloj se calla y el auto ya no llama. */
    fun ack(c: Context, why: String, force: Boolean = false) {
        if (!active && !force) return
        active = false
        main.removeCallbacks(tick)
        c.getSystemService(NotificationManager::class.java).cancel(ID)
        Events.init(c); Events.add("alarma revisada ($why): el reloj se calla y el auto no llama")
        Thread { runCatching { Vigilancia.order(c, "visto") } }.start()
    }
}
