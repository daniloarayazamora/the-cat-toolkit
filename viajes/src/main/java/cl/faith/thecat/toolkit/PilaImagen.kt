package cl.faith.thecat.toolkit

import android.content.Context

/** La pila de la pantalla principal como imagen: notificación, pantalla de bloqueo y widget (3-dic: la misma en todos lados). */
object PilaImagen {
    fun bitmap(c: Context, compact: Boolean = false, slim: Boolean = false): android.graphics.Bitmap? = runCatching {
        if (!Charger.configured(c) && !Charger.socKnown(c)) return@runCatching null
        val v = BatteryView(c).apply {
            this.compact = compact
            this.slim = slim
            configure(c, this, live = false)
        }
        val d = c.resources.displayMetrics.density
        // Compacta: más o menos al tamaño real del ícono de la notificación (así no se achica ni se recorta)
        val h = when { compact -> (48 * d).toInt(); slim -> (44 * d).toInt(); else -> (80 * d).toInt() }
        val w = when { compact -> (h * 1.8f).toInt(); slim -> h * 7; else -> (h / 0.24f).toInt() }
        v.layout(0, 0, w, h)
        android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888).also { v.draw(android.graphics.Canvas(it)) }
    }.getOrNull()

    /**
     * Todo lo que muestra la pila, igual en la pantalla principal, la del cargador, la notificación y el widget
     * (4-dic, pedido del usuario: "unifica los diagramas"): %, carga, meta, lo cargado, hora de llenado, conexión y pausa.
     * [live]: vista en pantalla (parpadea y la cuenta regresiva corre); en imagen, quieta.
     */
    /** La lectura del tablero más nueva que llegó del Sidekick (Bluetooth o internet): "tablero 89 % · 12:24". */
    fun ultimaLectura(c: Context): String? {
        val dp = Drive.prefs(c); val vp = c.getSharedPreferences("vigilancia", 0)
        val (at, soc) = listOf(dp.getLong("sidekick_ms", 0L) to dp.getInt("sidekick_soc", -1),
            vp.getLong("ultima_soc_ms", 0L) to vp.getInt("ultima_soc", -2)).filter { it.first > 0 && it.second >= -1 }.maxByOrNull { it.first } ?: return null
        val cal = java.util.Calendar.getInstance(); val hoy = cal.get(java.util.Calendar.DAY_OF_YEAR)
        cal.timeInMillis = at
        val fmt = if (cal.get(java.util.Calendar.DAY_OF_YEAR) == hoy) "HH:mm" else "d-MMM HH:mm"
        val cuando = java.text.SimpleDateFormat(fmt, java.util.Locale("es", "CL")).format(java.util.Date(at)).replace(".", "")
        return "tablero ${if (soc < 0) "< 10" else "$soc"} % · $cuando"
    }

    fun configure(c: Context, v: BatteryView, live: Boolean) = v.apply {
        val hasCharger = Charger.configured(c)
        val st = Charger.last
        val now = System.currentTimeMillis()
        val ext = Charger.external(c)?.takeIf { it.showing(now) }
        // El mismo % de todos (Bateria): manejando, el del viaje; detenido, el del cargador
        val b = Bateria.actual(c)
        soc = b?.pct?.takeIf { it >= 0 }   // bajo 10 % ("--" en el tablero) no se inventa un número
        charging = (st != null && st.fresh(now) && st.charging) || ext != null
        target = Charger.target(c)
        exact = b?.exacto == true
        val delCargador = b != null && !b.manejando && soc == Charger.estimatedSoc
        blink = live && delCargador && Charger.fullUnverified(c)
        base = if (delCargador) Charger.chargeBase(c) else null
        if (!compact) { kwhPerPct = Charger.BATTERY_KWH / 100; ChargeSummary.from(c).let { fullAt = it.fullAtText(); fullAtPct = it.goal } }
        // La última lectura del tablero arriba, solo si el % grande no es ella misma (estimado después: carga o viaje)
        if (!compact && !slim && !exact) lectura = ultimaLectura(c)
        if (!compact && !slim && exact) Sonda.etiquetaSidekick(c)?.let { lectura = it }   // 25-dic: de dónde viene el % en línea
        pauseUntil = ChargePause.until(c)
        liveCountdown = live
        link = if (!hasCharger) null else when {
            st != null && st.fresh(now) && !st.cloud -> BatteryView.Link.WIFI
            st != null && st.fresh(now) -> BatteryView.Link.CLOUD
            else -> BatteryView.Link.NONE
        }
    }
}
