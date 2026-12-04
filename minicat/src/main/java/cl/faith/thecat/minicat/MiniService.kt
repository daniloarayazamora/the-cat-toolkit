package cl.faith.thecat.minicat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.IBinder

/** Servicio en primer plano: lee el cargador cada 30 s y mantiene la notificación con la pila y los avisos. */
class MiniService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    private var lastUpdate = 0L

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        // Normal (no "silenciosa", que Android esconde en el bloqueo) pero sin sonido ni vibración
        nm.createNotificationChannel(NotificationChannel(CH_STATE, "Estado de la carga", NotificationManager.IMPORTANCE_DEFAULT).apply {
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC; setShowBadge(false)
            setSound(null, null); enableVibration(false)
        })
        nm.createNotificationChannel(NotificationChannel(CH_EVENTS, "Avisos de la carga", NotificationManager.IMPORTANCE_HIGH))
        goForeground()
        Mini.onEvent = { title, text ->
            val b = Notification.Builder(this, CH_EVENTS)
                .setSmallIcon(R.drawable.ic_stat_cat).setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp()).setAutoCancel(true)
            // Al empezar una carga: pedir el % del tablero (opcional; si no, queda la estimación)
            if (title == "Empezó la carga") b.addAction(Notification.Action.Builder(null, "✎ ¿Cuánto marca el tablero?",
                PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_ASK_SOC, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
            nm.notify(ID_EVENT + (System.currentTimeMillis() % 1000).toInt(), b.build())
        }
        Mini.serviceListener = {
            val now = System.currentTimeMillis()
            if (now - lastUpdate > 5_000) { lastUpdate = now; nm.notify(ID_STATE, stateNotification()) }
        }
        Update.onNew = { u ->
            // ¿Actualizar? Sí: la baja de Drive y la instala sola (UpdateActivity); No: se cierra el aviso
            val yes = PendingIntent.getActivity(this, 3, Intent(this, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
            val no = PendingIntent.getBroadcast(this, 4, Intent(this, UpdateNo::class.java), PendingIntent.FLAG_IMMUTABLE)
            nm.notify(ID_UPDATE, Notification.Builder(this, CH_EVENTS)
                .setSmallIcon(R.drawable.ic_stat_cat).setContentTitle("¿Actualizar Mini Cat a la ${u.name}?")
                .setContentText(u.notes.ifEmpty { "Versión nueva disponible" })
                .setStyle(Notification.BigTextStyle().bigText(u.notes.ifEmpty { "Versión nueva disponible" }))
                .setContentIntent(yes)
                .addAction(Notification.Action.Builder(null, "Sí, actualizar", yes).build())
                .addAction(Notification.Action.Builder(null, "No", no).build())
                .setAutoCancel(true).build())
        }
        // ¿Se acaba de actualizar? Avisa una vez con la versión nueva
        val vp = getSharedPreferences("version", MODE_PRIVATE)
        val seen = vp.getInt("instalada", 0)
        if (seen in 1 until BuildConfig.VERSION_CODE) nm.notify(ID_UPDATE + 1, Notification.Builder(this, CH_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_cat).setContentTitle("Mini Cat se actualizó a la ${BuildConfig.VERSION_NAME}")
            .setContentText(vp.getString("novedades", null)?.ifEmpty { null } ?: "Ya tienes la versión nueva")
            .setAutoCancel(true).build())
        if (seen != BuildConfig.VERSION_CODE) vp.edit().putInt("instalada", BuildConfig.VERSION_CODE).apply()
        Mini.start(this)
    }

    // Al volver a llamarlo (p. ej. al activar los viajes) se vuelve a declarar el tipo del servicio
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int { goForeground(); return START_STICKY }

    /**
     * Con los viajes activados (y permiso de ubicación) el servicio también es de "ubicación": así el GPS sigue
     * funcionando con la pantalla apagada mientras va en el auto.
     */
    private fun goForeground() {
        val n = stateNotification()
        val loc = Trips.enabled(this) && Trips.hasPermissions(this)
        if (Build.VERSION.SDK_INT >= 34) runCatching {
            startForeground(ID_STATE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or (if (loc) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0))
        }.onFailure { startForeground(ID_STATE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
        else startForeground(ID_STATE, n)
        Trips.watch(this)
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun stateNotification(): Notification {
        val st = Mini.last?.takeIf { it.fresh() }
        val soc = Mini.soc()
        val title = soc?.let { (Mini.carName(this).takeIf { n -> n != "el auto" } ?: "Auto") + " ${Mini.approx()}%.0f %%".fmt(it) } ?: "Mini Cat"
        val text = listOfNotNull(
            when {
                st == null -> Mini.error?.let { "Cargador: $it" } ?: "Leyendo el cargador…"
                st.charging -> "Cargando %.1f kW · %d A".fmt(st.powerKw, st.amps)
                else -> "Cargador " + (if (st.switchOn) "encendido · " else "apagado · ") + (Status.STATES[st.state] ?: st.state)
            },
            Mini.eta(this),
        ).joinToString(" · ")
        val b = Notification.Builder(this, CH_STATE)
            .setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle(title).setContentText(text)
            .setContentIntent(openApp())
            .setOnlyAlertOnce(true).setShowWhen(false).setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setLargeIcon(battery(soc, st))
        val p = soc?.toInt()
        if (Build.VERSION.SDK_INT >= 36) {
            val color = when { p == null -> Color.GRAY; p <= 20 -> Color.rgb(230, 80, 70); p <= 40 -> Color.rgb(240, 190, 60); else -> Color.rgb(80, 200, 110) }
            val ps = Notification.ProgressStyle().setStyledByProgress(true)
                .setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(color)))
                .setProgress(p ?: 0)
            val goal = Mini.target(this)
            if (goal in 1..99) ps.setProgressPoints(listOf(Notification.ProgressStyle.Point(goal).setColor(Color.WHITE)))
            if (p == null) ps.setProgressIndeterminate(true)
            b.setStyle(ps).setShortCriticalText(p?.let { "$it %" } ?: "? %")
                .addExtras(android.os.Bundle().apply { putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true) })
        } else {
            b.setStyle(Notification.BigTextStyle().bigText(text))
            if (p != null) b.setProgress(100, p, false)
        }
        return b.build()
    }

    /** La pila (con 🛜 si se ve el cargador, ☁️✕ si no) como imagen para la notificación. */
    private fun battery(soc: Double?, st: Status?): Bitmap {
        val v = BatteryView(this).apply {
            this.soc = soc
            charging = st?.charging == true
            target = Mini.target(this@MiniService)
            link = if (st != null) BatteryView.Link.WIFI else BatteryView.Link.NONE
            compact = true   // versión chica: nítida al tamaño del ícono de la notificación
        }
        val h = (48 * resources.displayMetrics.density).toInt(); val w = (h * 1.8f).toInt()
        v.layout(0, 0, w, h)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }
    }

    companion object {
        private const val CH_STATE = "estado"
        private const val CH_EVENTS = "avisos"
        private const val ID_STATE = 1
        private const val ID_EVENT = 100
        const val ID_UPDATE = 50

        fun start(c: Context) = c.startForegroundService(Intent(c, MiniService::class.java))
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Al encender el teléfono y al actualizar la app (si no, queda detenida tras instalar una versión nueva)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) MiniService.start(context)
    }
}
