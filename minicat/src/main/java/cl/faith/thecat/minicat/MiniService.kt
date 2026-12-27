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
            // 27-dic: el de "se apagó el enchufe de la secadora" con id fijo para borrarlo al volver a prenderse
            nm.notify(if (title.startsWith("⚠ Se apagó el enchufe")) ID_EVENT + 501 else ID_EVENT + (System.currentTimeMillis() % 1000).toInt(), b.build())
        }
        Secadora.anularEnchufe = { nm.cancel(ID_EVENT + 501) }
        escucharCasa(nm)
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
        if (seen in 1 until BuildConfig.VERSION_CODE) nm.cancel(ID_UPDATE)   // 27-dic: ya quedó en la versión ofrecida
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

    /**
     * Avisos del teléfono de la casa por el Wi-Fi (18-dic, pedido del usuario): UDP 8092, {"m": {"t":"aviso","titulo",
     * "texto","ts"}, "s": firma}. Por ahora: "pon la secadora en pausa" / "volví a encender la cocina".
     */
    private fun escucharCasa(nm: NotificationManager) = kotlin.concurrent.thread(isDaemon = true, name = "casa-avisos") {
        runCatching {
            java.net.DatagramSocket(8092).use { s ->
                val buf = ByteArray(4096)
                while (true) {
                    val pk = java.net.DatagramPacket(buf, buf.size); s.receive(pk)
                    runCatching {
                        val j = org.json.JSONObject(String(pk.data, 0, pk.length))
                        val m = j.getString("m")
                        if (ShareCrypto.sign(m) != j.optString("s")) return@runCatching
                        val a = org.json.JSONObject(m)
                        if (kotlin.math.abs(System.currentTimeMillis() - a.optLong("ts")) > 10 * 60_000) return@runCatching
                        // 25-dic: informe de la regla de enchufes de la casa (vivo, nube, kWh de hoy), sin notificación
                        if (a.optString("t") == "enchufes") {
                            getSharedPreferences("casa", MODE_PRIVATE).edit().putString("enchufes", a.put("recibido", System.currentTimeMillis()).toString()).apply()
                            return@runCatching
                        }
                        if (a.optString("t") != "aviso") return@runCatching
                        // 27-dic: avisos con etiqueta (se reemplazan) y "anular" (se borran cuando ya se cumplió)
                        val tag = a.optString("etiqueta").ifBlank { a.optString("anular").ifBlank { null } }
                        if (a.optString("anular").isNotBlank()) { nm.cancel(tag, ID_EVENT + 500); return@runCatching }
                        nm.notify(tag, ID_EVENT + 500, Notification.Builder(this, CH_EVENTS).setSmallIcon(R.drawable.ic_stat_cat)
                            .setContentTitle(a.optString("titulo")).setContentText(a.optString("texto"))
                            .setStyle(Notification.BigTextStyle().bigText(a.optString("texto"))).setAutoCancel(true).build())
                    }
                }
            }
        }
    }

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
        // Solo la pila (4-dic, pedido del usuario: sin texto extra): cerrada la delgada de una línea, abierta la grande.
        val pila = battery(soc, st, compact = false)
        val slim = battery(soc, st, compact = false, slim = true)
        val info = ""   // solo la pila en toda circunstancia (4-dic, pedido del usuario): sin cargador, su ícono ☁✕ lo dice
        fun views(layout: Int) = android.widget.RemoteViews(packageName, layout).apply {
            setImageViewBitmap(R.id.n_pila, pila)
            setViewVisibility(R.id.n_title, android.view.View.GONE)
            setTextViewText(R.id.n_text, info)
            setViewVisibility(R.id.n_text, if (info.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE)
        }
        val slimView = android.widget.RemoteViews(packageName, R.layout.notif_solo_pila).apply { setImageViewBitmap(R.id.n_pila, slim) }
        b.setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(if (info.isEmpty()) slimView else views(R.layout.notif_carga))
            .setCustomBigContentView(views(R.layout.notif_carga_grande))
        return b.build()
    }

    /** La pila (con 🛜 si se ve el cargador, ☁️✕ si no) como imagen para la notificación. */
    private fun battery(soc: Double?, st: Status?, compact: Boolean = true, slim: Boolean = false): Bitmap {
        val v = BatteryView(this).apply {
            this.soc = soc
            charging = st?.charging == true
            target = Mini.target(this@MiniService)
            link = if (st != null) BatteryView.Link.WIFI else BatteryView.Link.NONE
            this.compact = compact   // chica: nítida al tamaño del ícono de la notificación
            this.slim = slim
            if (!compact) Mini.decorate(this@MiniService, this)
            liveCountdown = false   // imagen quieta: la pausa en minutos
        }
        val d = resources.displayMetrics.density
        val h = when { compact -> (48 * d).toInt(); slim -> (44 * d).toInt(); else -> (80 * d).toInt() }
        val w = when { compact -> (h * 1.8f).toInt(); slim -> h * 7; else -> (h / 0.24f).toInt() }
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
