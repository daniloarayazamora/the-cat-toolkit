package cl.faith.thecat.toolkit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.io.File
import android.net.ConnectivityManager
import android.util.Log
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Escucha en el puerto 47621 los resúmenes que envía el teléfono del auto (The Cat eye for ABRP) por la red
 * compartida por Bluetooth. Solo acepta conexiones que llegan por esa interfaz Bluetooth.
 */
class ReceiverService : Service() {
    private var server: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Config.init(this)
        if (!Edition.amigos) runCatching { Vigilancia.start(this) }   // avisos del teléfono cámara del auto (Firebase)
        if (!Edition.amigos) runCatching { CarPhoneWatch.start(this) } // y su estado por Bluetooth, de respaldo
        runCatching { ChargeWidget.updateAll(this) }   // al partir, el widget con el estado actual
        val nm = getSystemService(NotificationManager::class.java)
        // Importancia normal (las "silenciosas" Android las esconde en el bloqueo) pero SIN sonido ni vibración,
        // y pública: así la pila se ve en la pantalla de bloqueo
        nm.deleteNotificationChannel("servicio"); nm.deleteNotificationChannel("servicio_pila")
        nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "Carga del auto (pila)", NotificationManager.IMPORTANCE_DEFAULT).apply {
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC; setShowBadge(false)
            setSound(null, null); enableVibration(false); enableLights(false)
        })
        nm.createNotificationChannel(NotificationChannel(CH_TRIP, "Resumen de viaje", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_CHARGE, "Progreso de carga", NotificationManager.IMPORTANCE_LOW))
        nm.deleteNotificationChannel(CH_DRIVE)   // la pendiente ya no va en la notificación: está en la ventanita
        val n = serviceNotification()
        goForeground(n)
        // Bloqueado: la notificación muestra solo la pila; al desbloquear vuelve la completa
        val f = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenReceiver, f)
        if (Edition.amigos) { amigos(); return }
        thread(name = "viajes-server", isDaemon = true) { serve() }
        thread(name = "migrar", isDaemon = true) { runCatching { Migration.run(this) } }
        thread(name = "minicat", isDaemon = true) { listenMiniCat() }
        Charger.onTargetReached = { target ->
            nm.notify(ID_TRIP, Notification.Builder(this, CH_TRIP)
                .setSmallIcon(R.drawable.ic_stat_cat)
                .setContentTitle("Carga detenida")
                .setContentText("El auto llegó a ≈ $target % (estimado)")
                .setContentIntent(openApp()).setAutoCancel(true).build())
        }
        Charger.onFull = {
            nm.notify(ID_FULL, Notification.Builder(this, CH_CHARGE)   // canal de la carga: sin sonido
                .setSmallIcon(R.drawable.ic_stat_cat)
                .setContentTitle("Auto cargado al 100 %")
                .setContentText("El auto terminó la carga solo. Enviado a ABRP: 100 %")
                .setContentIntent(openApp()).setAutoCancel(true).build())
        }
        Charger.onAlert = { title, text ->
            nm.notify(ID_ALERT, Notification.Builder(this, CH_TRIP)
                .setSmallIcon(R.drawable.ic_stat_cat)
                .setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp()).setAutoCancel(true).build())
        }
        Charger.start(this) {
            Charger.tickExternal(this)
            CloudSync.tick(this)
            nm.notify(ID_SERVICE, serviceNotification())
            updateChargeViews(nm)
        }
        // La conexión en vivo (mientras carga) actualiza más seguido: notificación y widget cada ≥10 s
        Charger.serviceListener = {
            val now = System.currentTimeMillis()
            if (now - lastChargeUpdate > 10_000) updateChargeViews(nm)
        }
        // Modo manejo: resumen del viaje igual que los que enviaba el teléfono del tablero (la pendiente va en la ventanita)
        Drive.onTrip = { trip -> onTrip(trip) }
        Drive.init(this)
    }

    /** Servicio en primer plano; con permiso de ubicación se declara también como "ubicación" (para el modo manejo). */
    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (Drive.hasLocation(this)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            runCatching { startForeground(ID_SERVICE, n, type) }
                .onFailure { startForeground(ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
        } else if (Build.VERSION.SDK_INT >= 29 && Drive.hasLocation(this)) {
            startForeground(ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else startForeground(ID_SERVICE, n)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Al volver a llamarlo (por ejemplo tras dar permiso de ubicación) se actualiza el tipo del servicio
        goForeground(serviceNotification())
        if (!Edition.amigos) Drive.watchForDriving()
        return START_STICKY
    }

    /** Avisos de Mini Cat for Charge por el Wi-Fi de la casa (UDP 47622): "minicat-stop <hora>" y "minicat-soc <%> …". */
    private fun listenMiniCat() {
        runCatching {
            java.net.DatagramSocket(MINICAT_PORT).use { sock ->
                val buf = ByteArray(256)
                var lastMs = 0L
                while (true) {
                    val pkt = java.net.DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length).trim()
                    // "minicat-viaje <inicio> <fin> <km> <firma>": un viaje en el auto que registró un teléfono con Mini Cat
                    if (msg.startsWith("minicat-viaje ")) {
                        val p = msg.split(" ")
                        val ini = p.getOrNull(1)?.toLongOrNull(); val fin = p.getOrNull(2)?.toLongOrNull(); val km = p.getOrNull(3)?.toDoubleOrNull()
                        // 1.8+: "… <km> <nombre en Base64> <firma>"; 1.7: "… <km> <firma>" (sin nombre)
                        val named = p.size >= 6
                        val body = if (named) "minicat-viaje ${p[1]} ${p[2]} ${p[3]} ${p[4]}" else "minicat-viaje ${p.getOrNull(1)} ${p.getOrNull(2)} ${p.getOrNull(3)}"
                        val who = if (named) runCatching { String(java.util.Base64.getUrlDecoder().decode(p[4])).take(30) }.getOrNull() else null
                        if (ini != null && fin != null && km != null && p.last() == ShareCrypto.sign(body))
                            Charger.onMiniCatTrip(this, ini, fin, km, who?.ifBlank { null })
                        continue
                    }
                    // "minicat-soc <%> <hora> <firma>": el % que indicó quien enchufó el auto
                    if (msg.startsWith("minicat-soc ")) {
                        val p = msg.split(" ")
                        val soc = p.getOrNull(1)?.toIntOrNull(); val at = p.getOrNull(2)?.toLongOrNull()
                        if (soc != null && at != null && at != lastMs && soc in 0..100 &&
                            p.getOrNull(3) == ShareCrypto.sign("minicat-soc $soc $at") &&
                            kotlin.math.abs(System.currentTimeMillis() - at) < 10 * 60_000L) {
                            lastMs = at
                            Charger.onMiniCatSoc(this, soc)
                        }
                        continue
                    }
                    val t = msg.removePrefix("minicat-stop ").toLongOrNull() ?: continue
                    if (!msg.startsWith("minicat-stop") || t == lastMs) continue   // se envía repetido
                    lastMs = t
                    Charger.onMiniCatStop()
                }
            }
        }.onFailure { Log.w("Viajes", "aviso Mini Cat", it) }
    }

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val nm = getSystemService(NotificationManager::class.java)
            // Al desbloquear, el aviso llega con el bloqueo aún marcado (3-dic quedaba solo la pila): forzar la completa
            // y volver a armarla un momento después, cuando Android ya terminó la transición
            unlockedHint = i.action == Intent.ACTION_USER_PRESENT
            nm.notify(ID_SERVICE, serviceNotification())
            unlockedHint = false
            loop.postDelayed({ nm.notify(ID_SERVICE, serviceNotification()) }, 1_500)
        }
    }

    /** Pantalla apagada o con el bloqueo puesto. */
    @Volatile private var unlockedHint = false
    private fun locked(): Boolean = !unlockedHint && (
        !getSystemService(android.os.PowerManager::class.java).isInteractive ||
            getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked)

    override fun onDestroy() {
        loop.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenReceiver) }
        if (Drive.active) Drive.stop(this)
        runCatching { server?.close() }
        super.onDestroy()
    }

    private fun serve() {
        val s = runCatching { ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(PORT)) } }
            .onFailure { Log.e("Viajes", "no se pudo abrir el puerto $PORT", it) }.getOrNull() ?: return
        server = s
        Log.i("Viajes", "escuchando en el puerto $PORT")
        while (!s.isClosed) {
            val c = runCatching { s.accept() }.getOrNull() ?: continue
            runCatching { handle(c) }.onFailure { Log.w("Viajes", "conexión fallida", it) }
            runCatching { c.close() }
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 5_000
        val out = c.getOutputStream()
        fun reply(code: Int, text: String) {
            out.write("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
        }
        if (!fromSharedNetwork(c.inetAddress)) { Log.i("Viajes", "rechazado ${c.inetAddress}"); reply(403, "Forbidden"); return }

        val input = c.getInputStream().buffered()
        val request = readLine(input)
        var length = 0
        while (true) {
            val h = readLine(input)
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", true)) length = h.substringAfter(":").trim().toIntOrNull() ?: 0
        }
        if (!request.startsWith("POST /viaje") || length !in 1..200_000) { reply(400, "Bad Request"); return }
        val body = ByteArray(length)
        var read = 0
        while (read < length) { val n = input.read(body, read, length - read); if (n < 0) break; read += n }
        val trip = runCatching { JSONObject(String(body, 0, read)) }.getOrNull() ?: run { reply(400, "Bad Request"); return }
        reply(200, "OK")
        onTrip(trip)
    }

    /**
     * Solo se aceptan conexiones de la red que este celular comparte (Bluetooth): direcciones privadas
     * que NO pertenecen a las redes de las que el celular es cliente (Wi-Fi, datos móviles).
     */
    private fun fromSharedNetwork(remote: InetAddress): Boolean {
        if (remote.isLoopbackAddress || !remote.isSiteLocalAddress) return false
        val cm = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val own = cm.allNetworks.mapNotNull { cm.getLinkProperties(it) }.flatMap { it.linkAddresses }
        return own.none { sameSubnet(it.address, it.prefixLength, remote) }
    }

    private fun sameSubnet(a: InetAddress, prefix: Int, b: InetAddress): Boolean {
        val x = a.address; val y = b.address
        if (x.size != y.size) return false
        var bits = prefix
        for (i in x.indices) {
            if (bits <= 0) return true
            val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            if ((x[i].toInt() and mask) != (y[i].toInt() and mask)) return false
            bits -= 8
        }
        return true
    }

    private fun readLine(input: java.io.InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun onTrip(trip: JSONObject) {
        Charger.onTrip(this, trip)
        val store = Store(this)
        val isNewEnd = store.save(trip)
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(ID_SERVICE, serviceNotification())
        // Viaje terminado: ventana de resumen encima de lo que esté abierto (permiso "mostrar sobre otras apps");
        // sin ese permiso Android no deja abrirla desde segundo plano, y queda como notificación.
        if (isNewEnd && android.provider.Settings.canDrawOverlays(this)) {
            startActivity(Intent(this, TripSummaryActivity::class.java)
                .putExtra(TripSummaryActivity.EXTRA_ID, trip.optLong("id"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        } else if (isNewEnd) {
            nm.notify(ID_TRIP, Notification.Builder(this, CH_TRIP)
                .setSmallIcon(R.drawable.ic_stat_cat)
                .setContentTitle("Resumen del viaje")
                .setContentText(Store.shortText(trip))
                .setStyle(Notification.BigTextStyle().bigText(Store.longText(trip)))
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build())
        }
    }

    private var lastChargeUpdate = 0L

    /** Notificación con barra de progreso mientras carga (se quita al terminar) y widget de inicio. */
    private fun updateChargeViews(nm: NotificationManager) {
        lastChargeUpdate = System.currentTimeMillis()
        nm.cancel(ID_CHARGE)   // antes había una segunda notificación de carga; ahora todo va en la fija
        nm.notify(ID_SERVICE, serviceNotification())
        ChargeWidget.updateAll(this)
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /**
     * Notificación fija del servicio (Android la exige para seguir funcionando en segundo plano). Canal de
     * importancia mínima: queda plegada al final, sin ícono en la barra ni sonido.
     */
    /** Única notificación: la fija del servicio muestra la carga (título, detalle, barra de progreso). */
    // ------------------------------------------------------------ edición amigos

    private val loop = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastActiveMs = System.currentTimeMillis()

    /** Solo viajes: guarda cada viaje, sube la planilla y se apaga solo 15 min después del último viaje. */
    private fun amigos() {
        Drive.onTrip = { trip -> Store(this).save(trip); getSystemService(NotificationManager::class.java).notify(ID_SERVICE, serviceNotification()) }
        Drive.init(this)
        loop.post(object : Runnable {
            override fun run() {
                CloudSync.tick(this@ReceiverService)
                getSystemService(NotificationManager::class.java).notify(ID_SERVICE, serviceNotification())
                val now = System.currentTimeMillis()
                if (Drive.active) lastActiveMs = now
                if (!Drive.active && now - lastActiveMs > 15 * 60_000L && !CloudSync.busy) { stopSelf(); return }
                loop.postDelayed(this, 30_000)
            }
        })
    }

    private fun amigosNotification(): Notification = Notification.Builder(this, CH_SERVICE)
        .setSmallIcon(R.drawable.ic_stat_cat)
        .setContentTitle(if (Drive.active) "Viaje en curso" else "Viajes EV")
        .setContentText(if (Drive.active) (Drive.state?.trip ?: "Grabando…") + " · al llegar, escanea el tablero" else "Subiendo los viajes a tu planilla…")
        .setContentIntent(openApp()).setOngoing(true).setShowWhen(false).build()

    private fun serviceNotification(): Notification {
        if (Edition.amigos) return amigosNotification()
        val sum = ChargeSummary.from(this)
        val text = listOfNotNull(sum.detail.ifEmpty { null }, sum.eta, noDataReason()).joinToString(" · ")
        val b = Notification.Builder(this, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle(sum.title)
            .setContentText(text)
            .setContentIntent(openApp())
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        // La pila (la misma de la pantalla principal) dibujada como imagen
        val pila = batteryBitmap()
        if (pila != null && locked()) {
            // En la pantalla de bloqueo: solo la pila
            fun views(layout: Int) = android.widget.RemoteViews(packageName, layout).apply { setImageViewBitmap(R.id.n_pila, pila) }
            b.setStyle(Notification.DecoratedCustomViewStyle())
                .setCustomContentView(views(R.layout.notif_solo_pila))
                .setCustomBigContentView(views(R.layout.notif_solo_pila_grande))
        } else if (pila != null && Build.VERSION.SDK_INT >= 36) {
            // "Actualización en vivo" de Android 16: queda abierta en la pantalla de bloqueo (como Spotify) y con
            // el % en un chip de la barra de estado. Exige estilo estándar (no vista propia): barra de progreso + pila.
            val soc = sum.soc
            val color = when { soc == null -> android.graphics.Color.GRAY; soc <= 20 -> android.graphics.Color.rgb(230, 80, 70)
                soc <= 40 -> android.graphics.Color.rgb(240, 190, 60); else -> android.graphics.Color.rgb(80, 200, 110) }
            val ps = Notification.ProgressStyle()
                .setStyledByProgress(true)
                .setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(color)))
                .setProgress(soc ?: 0)
            if (sum.goal in 1..99) ps.setProgressPoints(listOf(Notification.ProgressStyle.Point(sum.goal).setColor(android.graphics.Color.WHITE)))
            if (soc == null) ps.setProgressIndeterminate(true)
            b.setStyle(ps)
                .setLargeIcon(android.graphics.drawable.Icon.createWithBitmap(batteryBitmap(compact = true) ?: pila))
                .setShortCriticalText(soc?.let { "$it %" } ?: "? %")
                .addExtras(android.os.Bundle().apply { putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true) })
        } else if (pila != null) {
            fun views(layout: Int) = android.widget.RemoteViews(packageName, layout).apply {
                setImageViewBitmap(R.id.n_pila, pila)
                setTextViewText(R.id.n_title, sum.title)
                setTextViewText(R.id.n_text, text)
            }
            b.setStyle(Notification.DecoratedCustomViewStyle())
                .setCustomContentView(views(R.layout.notif_carga))
                .setCustomBigContentView(views(R.layout.notif_carga_grande))
        } else {
            b.setStyle(Notification.BigTextStyle().bigText(text))
            if (sum.active) { if (sum.soc != null) b.setProgress(100, sum.soc, false) else b.setProgress(0, 0, true) }
        }
        return b.build()
    }

    /** Pila de [BatteryView] como imagen (sin parpadeo: en la notificación no hay animación). */
    private fun batteryBitmap(compact: Boolean = false): android.graphics.Bitmap? = runCatching {
        val hasCharger = Charger.configured(this)
        if (!hasCharger && !Charger.socKnown(this)) return null
        val st = Charger.last
        val now = System.currentTimeMillis()
        val ext = Charger.external(this)?.takeIf { it.showing(now) }
        val v = BatteryView(this).apply {
            soc = Charger.estimatedSoc ?: ext?.socAt(now) ?: (if (hasCharger) null else Charger.lastConfirmed(this@ReceiverService)?.toDouble())
            charging = (st != null && st.fresh(now) && st.charging) || ext != null
            target = Charger.target(this@ReceiverService)
            exact = soc != null && soc == Charger.estimatedSoc && Charger.socExact(this@ReceiverService)
            this.compact = compact
            link = if (!hasCharger) null else when {
                st != null && st.fresh(now) && !st.cloud -> BatteryView.Link.WIFI
                st != null && st.fresh(now) -> BatteryView.Link.CLOUD
                else -> BatteryView.Link.NONE
            }
        }
        val d = resources.displayMetrics.density
        // Compacta: más o menos al tamaño real del ícono de la notificación (así no se achica ni se recorta)
        val h = if (compact) (48 * d).toInt() else (80 * d).toInt()
        val w = if (compact) (h * 1.8f).toInt() else (h / 0.24f).toInt()
        v.layout(0, 0, w, h)
        android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888).also { v.draw(android.graphics.Canvas(it)) }
    }.getOrNull()

    /** Sin datos frescos del cargador: por qué (p. ej. el Moto no está en el Wi-Fi de la casa). */
    private fun noDataReason(): String? {
        val st = Charger.last
        if (Charger.external(this) != null || (st != null && st.fresh())) return null
        return Charger.lastError
    }

    companion object {
        const val PORT = 47621
        const val MINICAT_PORT = 47622
        private const val CH_SERVICE = "servicio_bloqueo"
        private const val CH_TRIP = "viaje"
        private const val ID_SERVICE = 1
        private const val ID_TRIP = 2
        private const val ID_ALERT = 3
        private const val ID_CHARGE = 4
        private const val ID_FULL = 5
        private const val CH_CHARGE = "carga"
        private const val CH_DRIVE = "manejo"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ReceiverService::class.java))
        }
    }
}

/** Guarda cada viaje como un archivo JSON (se reemplaza con cada actualización del mismo viaje). */
class Store(context: Context) {
    private val dir = File(context.filesDir, "viajes").apply { mkdirs() }

    /** Guarda; devuelve true si el viaje acaba de terminar (para avisar una sola vez). */
    fun save(trip: JSONObject): Boolean {
        val f = File(dir, "${trip.optLong("id")}.json")
        // Viaje terminado de menos de 2 min (se activó por error): no se registra ni se muestra el resumen
        if (TooShort.trip(trip)) {
            if (f.exists()) { f.delete(); Events.add("viaje descartado: duró menos de 2 min (%.1f km)".format(java.util.Locale("es", "CL"), trip.optDouble("km", 0.0))) }
            return false
        }
        val old = runCatching { JSONObject(f.readText()) }.getOrNull()
        val wasEnded = old?.optBoolean("terminado") ?: false
        old?.opt("soc_llegada")?.let { if (!trip.has("soc_llegada")) trip.put("soc_llegada", it) }
        f.writeText(trip.toString())
        return trip.optBoolean("terminado") && !wasEnded
    }

    fun all(): List<JSONObject> = (dir.listFiles()?.toList() ?: emptyList())
        .mapNotNull { runCatching { JSONObject(it.readText()) }.getOrNull() }
        .sortedByDescending { it.optLong("inicio") }

    fun latest() = all().firstOrNull()

    /** % con que llegó el auto (panel al bajarte), para el consumo del viaje. */
    fun setArrival(tripId: Long, soc: Int) {
        val f = File(dir, "$tripId.json")
        if (!f.exists()) return
        runCatching { f.writeText(JSONObject(f.readText()).put("soc_llegada", soc).toString()) }
    }

    fun clear() { dir.listFiles()?.forEach { it.delete() } }

    companion object {
        /** "Último viaje: 23.8 km · 41 min · 12.3 kWh/100 km" (sin consejos: ya no se dan). */
        fun shortText(t: JSONObject): String = buildString {
            append("Último viaje: %.1f km · %d min".format(t.optDouble("km"), t.optInt("minutos")))
            if (!t.isNull("kwh_100km")) append(" · %.1f kWh/100 km".format(t.optDouble("kwh_100km")))
        }

        fun longText(t: JSONObject): String = buildString {
            append("%.1f km en %d min".format(t.optDouble("km"), t.optInt("minutos")))
            if (!t.isNull("carga_usada")) append(" · usó %d %% de batería".format(t.optInt("carga_usada")))
            if (!t.isNull("kwh_100km")) append(" · %.1f kWh/100 km".format(t.optDouble("kwh_100km")))
        }

        /** Consumo real típico (si el auto aún no envía el suyo) para convertir Wh en metros de autonomía. */
        const val WH_PER_KM = 130.0
    }
}
