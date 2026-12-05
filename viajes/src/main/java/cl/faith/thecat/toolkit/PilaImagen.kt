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
    fun configure(c: Context, v: BatteryView, live: Boolean) = v.apply {
        val hasCharger = Charger.configured(c)
        val st = Charger.last
        val now = System.currentTimeMillis()
        val ext = Charger.external(c)?.takeIf { it.showing(now) }
        soc = Charger.estimatedSoc ?: ext?.socAt(now) ?: (if (hasCharger) null else Charger.lastConfirmed(c)?.toDouble())
        charging = (st != null && st.fresh(now) && st.charging) || ext != null
        target = Charger.target(c)
        exact = soc != null && soc == Charger.estimatedSoc && Charger.socExact(c)
        blink = live && soc != null && soc == Charger.estimatedSoc && Charger.fullUnverified(c)
        base = if (soc != null && soc == Charger.estimatedSoc) Charger.chargeBase(c) else null
        if (!compact) { kwhPerPct = Charger.BATTERY_KWH / 100; ChargeSummary.from(c).let { fullAt = it.fullAtText(); fullAtPct = it.goal } }
        pauseUntil = ChargePause.until(c)
        liveCountdown = live
        link = if (!hasCharger) null else when {
            st != null && st.fresh(now) && !st.cloud -> BatteryView.Link.WIFI
            st != null && st.fresh(now) -> BatteryView.Link.CLOUD
            else -> BatteryView.Link.NONE
        }
    }
}
