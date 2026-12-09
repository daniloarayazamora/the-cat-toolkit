package cl.faith.thecat.toolkit

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Resumen del día (8-dic, pedido del usuario): el copiloto del PC deja aquí un "guion" por día (resumenes/AAAAMMDD.json:
 * frases de la IA local + datos para dibujar) y esta parte decide cuándo avisar: a la hora elegida, salvo que estés
 * manejando (entonces se espera a que termines), o nunca ("lo voy a buscar": el resumen te espera en Viajes).
 * Es la segunda notificación permitida además de la batería: llega con el auto estacionado, nunca manejando.
 */
object Resumen {
    private const val CH = "resumen_dia"
    private const val ID = 7301
    const val ACCION = "cl.faith.thecat.toolkit.RESUMEN_LISTO"

    fun prefs(c: Context) = c.getSharedPreferences("resumen", Context.MODE_PRIVATE)
    fun avisar(c: Context) = prefs(c).getBoolean("avisar", true)
    /** Minutos desde medianoche (por omisión 21:00). */
    fun hora(c: Context) = prefs(c).getInt("hora", 21 * 60)
    /** gato · luces · visor */
    fun personaje(c: Context) = prefs(c).getString("personaje", "visor")!!

    /** La crea la app (si la crea adb queda de "shell" y la app no puede leerla). */
    fun carpeta(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "resumenes").also { it.mkdirs() }
    fun guiones(c: Context): List<File> = carpeta(c).listFiles { f -> f.name.endsWith(".json") }?.sortedByDescending { it.name } ?: emptyList()
    fun leer(f: File): JSONObject? = runCatching { JSONObject(f.readText()) }.getOrNull()

    /** Manejando = el registro por segundo del viaje se escribió hace menos de 5 min. */
    fun manejando(c: Context): Boolean {
        if (Drive.active) return true
        val d = File(c.getExternalFilesDir(null) ?: c.filesDir, "viajes_moto")
        val ultimo = d.listFiles()?.maxOfOrNull { it.lastModified() } ?: return false
        return System.currentTimeMillis() - ultimo < 5 * 60_000L
    }

    private fun hoy(): String = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())

    /** Revisa si toca avisar ahora; deja programada la próxima revisión. */
    fun revisar(c: Context) {
        val p = prefs(c)
        val ahora = Calendar.getInstance()
        val minutos = ahora.get(Calendar.HOUR_OF_DAY) * 60 + ahora.get(Calendar.MINUTE)
        if (!avisar(c)) { programar(c, null); return }
        if (minutos < hora(c)) { programar(c, null); return }
        val f = File(carpeta(c), "${hoy()}.json")
        val g = if (f.exists()) leer(f) else null
        val version = g?.optLong("version") ?: 0L
        if (g == null || p.getLong("avisado_${hoy()}", 0L) == version) { programar(c, null); return }
        if (manejando(c)) {
            Events.init(c); Events.add("resumen del día: listo, se avisa al terminar de manejar")
            programar(c, System.currentTimeMillis() + 10 * 60_000L); return
        }
        notificar(c, g, f.nameWithoutExtension)
        p.edit().putLong("avisado_${hoy()}", version).apply()
        programar(c, null)
    }

    /** Avisar ya el resumen de [dia] (prueba desde el PC: am broadcast … --es dia AAAAMMDD), salvo manejando. */
    fun avisarYa(c: Context, dia: String) {
        val f = File(carpeta(c), "$dia.json")
        val g = (if (f.exists()) leer(f) else null) ?: return
        if (manejando(c)) { Events.init(c); Events.add("resumen del $dia: no se avisa, estás manejando"); return }
        notificar(c, g, dia)
    }

    private fun notificar(c: Context, g: JSONObject, dia: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(NotificationChannel(CH, "Resumen del día", NotificationManager.IMPORTANCE_DEFAULT))
        val abrir = PendingIntent.getActivity(c, 7301, Intent(c, ResumenActivity::class.java).putExtra(ResumenActivity.EXTRA_DIA, dia)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(ID, Notification.Builder(c, CH)
            .setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle("Tu resumen del día está listo")
            .setContentText(g.optString("resumen") + " · tócalo para verlo")
            .setContentIntent(abrir).setAutoCancel(true).build())
        Events.init(c); Events.add("resumen del día: avisado (${g.optString("resumen")})")
    }

    /** Próxima revisión: [en] si se pide (esperando que termines de manejar), si no a la hora elegida (hoy o mañana). */
    fun programar(c: Context, en: Long?) {
        val am = c.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(c, 7302, Intent(c, ResumenAviso::class.java).setAction(ACCION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (!avisar(c)) { am.cancel(pi); return }
        val cuando = en ?: Calendar.getInstance().run {
            set(Calendar.HOUR_OF_DAY, hora(c) / 60); set(Calendar.MINUTE, hora(c) % 60); set(Calendar.SECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 30_000L) add(Calendar.DAY_OF_YEAR, 1)
            timeInMillis
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cuando, pi)
    }
}

/** La alarma de la hora elegida y el aviso del PC ("adb shell am broadcast …") al dejar un guion nuevo. */
class ResumenAviso : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Edition.amigos) return
        val dia = i.getStringExtra("dia")
        runCatching { if (dia != null) Resumen.avisarYa(c, dia) else Resumen.revisar(c) }
    }
}
