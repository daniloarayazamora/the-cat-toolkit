package cl.faith.thecat.toolkit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * Pila de la pantalla principal: se llena según el % del auto (rojo ≤ 20, amarillo ≤ 40, verde), con el número
 * al centro, un rayo si está cargando y una raya en la meta de "Detener al X %". Sin % conocido: vacía con "?".
 * [blink]: el 100 % es solo estimado (aún no se valida con los 2 encendidos del cargador): relleno y número parpadean.
 */
class BatteryView(context: Context) : View(context) {
    var soc: Double? = null; set(v) { field = v; invalidate() }
    var charging = false; set(v) { field = v; invalidate() }
    var target = 0; set(v) { field = v; invalidate() }
    var blink = false; set(v) { field = v; invalidate() }
    /** El % es un dato (lleno validado, leído o indicado), no una estimación: sin "≈". */
    var exact = false; set(v) { field = v; invalidate() }
    /** Cómo se ve el cargador: Wi-Fi local (manda), nube de Tuya, o ninguna (nube con ✕ roja); null = sin ícono. */
    enum class Link { WIFI, CLOUD, NONE }
    var link: Link? = null; set(v) { field = v; invalidate() }
    /**
     * % que tenía antes de cargar (3-dic, pedido del usuario): de 0 a [base] la pila va en tono apagado y lo que agregó
     * el cargador en tono vivo, con una raya entre los dos y abajo "B %" a la izquierda y "+N %" a la derecha. null = un solo tono.
     */
    var base: Double? = null; set(v) { field = v; invalidate() }
    /** kWh de batería por cada 1 % (31,4 / 100): bajo cada % van sus kWh equivalentes. null = sin kWh. */
    var kwhPerPct: Double? = null; set(v) { field = v; invalidate() }
    /**
     * Última lectura del tablero (Sidekick), siempre a la vista arriba al centro aunque el % grande sea otro (10-dic,
     * pedido del usuario): "tablero 89 % · 12:24". null = nunca llegó ninguna.
     */
    var lectura: String? = null; set(v) { field = v; invalidate() }
    /** Hora a la que estará llena (o en la meta), "07:10": va arriba a la derecha dentro de una pilita. */
    var fullAt: String? = null; set(v) { field = v; invalidate() }
    /** Hasta dónde llegará a esa hora (100 = llena; la meta si es menor): la pilita va rellena de verde hasta ahí. */
    var fullAtPct = 100
    /**
     * Pausa de carga hasta esta hora (ms): arriba a la izquierda, un óvalo del tamaño de la pilita con la cuenta
     * regresiva (4-dic, pedido del usuario). Al terminar desaparece solo. null = sin pausa.
     */
    var pauseUntil: Long? = null; set(v) { field = v; invalidate() }
    /** En pantalla la cuenta corre con segundos; en imagen (notificación, widget) va en minutos. */
    var liveCountdown = true
    private fun kwh(pct: Double) = kwhPerPct?.let { String.format(java.util.Locale("es", "CL"), "%.1f kWh", pct * it) }
    private fun shade(col: Int) = Color.rgb(Color.red(col) * 45 / 100, Color.green(col) * 45 / 100, Color.blue(col) * 45 / 100)
    private fun baseOf(v: Double) = base?.takeIf { it in 0.0..(v - 1) }
    /**
     * Versión chica para el ícono de la notificación (Android la muestra ~80×43 dp y recorta al centro lo que sobra):
     * proporción 1,8:1, número grande sin sombra ni "≈", rayo y conexión arriba en pequeño.
     */
    var compact = false
    private val slash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = Color.rgb(230, 60, 50)
    }

    private val d = context.resources.displayMetrics.density
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d; color = Color.LTGRAY }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true; setShadowLayer(4 * d, 0f, 0f, Color.BLACK)
    }
    private val goal = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * d; color = Color.WHITE; pathEffect = DashPathEffect(floatArrayOf(5 * d, 4 * d), 0f)
    }

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        setMeasuredDimension(width, (width * 0.24f).toInt().coerceAtMost((100 * d).toInt()))
    }

    override fun onDraw(c: Canvas) {
        if (compact) { drawCompact(c); return }
        if (slim) { drawSlim(c); return }
        val h = height.toFloat(); val w = width.toFloat()
        val capW = 10 * d
        val body = RectF(4 * d, 4 * d, w - capW - 6 * d, h - 4 * d)
        val r = 18 * d
        // Relleno
        val v = soc
        // Parpadeo suave (pulso de 1,2 s) mientras el 100 % sea solo estimación
        val alpha = if (blink) {
            if (isAttachedToWindow) postInvalidateDelayed(50)
            val t = (android.os.SystemClock.uptimeMillis() % 1200) / 1200.0
            (40 + 215 * (0.5 + 0.5 * kotlin.math.cos(t * 2 * Math.PI))).toInt()
        } else 255
        // Interior oscuro: en la notificación (fondo claro) el texto blanco se lee igual
        fill.color = Color.rgb(30, 32, 36)
        c.drawRoundRect(body, r, r, fill)
        if (v != null) {
            fill.color = when { v <= 20 -> Color.rgb(230, 80, 70); v <= 40 -> Color.rgb(240, 190, 60); else -> Color.rgb(80, 200, 110) }
            val inner = RectF(body.left + 6 * d, body.top + 6 * d, body.right - 6 * d, body.bottom - 6 * d)
            c.save()
            c.clipRect(inner.left, inner.top, inner.left + inner.width() * (v / 100).toFloat().coerceIn(0f, 1f), inner.bottom)
            fill.alpha = alpha
            c.drawRoundRect(inner, r - 6 * d, r - 6 * d, fill)
            val b0 = baseOf(v)
            if (b0 != null) {
                // Lo que ya tenía: mismo color, apagado; raya donde empezó la carga
                val bx = inner.left + inner.width() * (b0 / 100).toFloat()
                c.clipRect(inner.left, inner.top, bx, inner.bottom)
                val col = fill.color; fill.color = shade(col); fill.alpha = alpha
                c.drawRoundRect(inner, r - 6 * d, r - 6 * d, fill)
                fill.color = col
            }
            fill.alpha = 255
            c.restore()
            if (b0 != null) {
                val bx = inner.left + inner.width() * (b0 / 100).toFloat()
                outline.color = Color.WHITE; outline.strokeWidth = 2 * d
                c.drawLine(bx, inner.top, bx, inner.bottom, outline)
                outline.color = Color.LTGRAY; outline.strokeWidth = 3 * d
            }
            if (target in 1..99) {
                val x = inner.left + inner.width() * target / 100f
                c.drawLine(x, inner.top - 2 * d, x, inner.bottom + 2 * d, goal)
            }
        }
        // Contorno y polo
        c.drawRoundRect(body, r, r, outline)
        fill.color = Color.LTGRAY
        c.drawRoundRect(RectF(body.right + 2 * d, h * 0.32f, body.right + capW, h * 0.68f), 4 * d, 4 * d, fill)
        // Número (y rayo si carga)
        text.textSize = body.height() * 0.42f
        val label = (if (charging) "⚡ " else "") + (v?.let { (if (exact) "" else "≈ ") + "%.0f %%".format(it) } ?: "? %")
        text.alpha = maxOf(alpha, 90)
        val b0 = v?.let { baseOf(it) }
        val withKwh = v != null && kwhPerPct != null
        val H = body.height()
        val y = body.centerY() + text.textSize * 0.35f - (if (b0 != null || withKwh) H * 0.12f else 0f)
        c.drawText(label, body.centerX(), y, text)
        val t0 = text.textSize
        val yk = body.bottom - 8 * d                       // fila de los kWh
        val yp = if (withKwh) yk - H * 0.17f else yk        // fila de los % de abajo
        if (v != null) kwh(v)?.let { k ->
            text.textSize = H * 0.15f
            c.drawText(k, body.centerX(), yk, text)
        }
        if (b0 != null && v != null) {
            // Abajo: lo que tenía a la izquierda, lo que agregó el cargador a la derecha; bajo cada uno sus kWh
            val xl = body.left + 14 * d; val xr = body.right - 14 * d
            text.textAlign = Paint.Align.LEFT
            text.textSize = H * 0.18f; c.drawText("%.0f %%".format(b0), xl, yp, text)
            kwh(b0)?.let { text.textSize = H * 0.15f; c.drawText(it, xl, yk, text) }
            text.textAlign = Paint.Align.RIGHT
            text.textSize = H * 0.18f; c.drawText("+%.0f %%".format(v - b0), xr, yp, text)
            kwh(v - b0)?.let { text.textSize = H * 0.15f; c.drawText("+$it", xr, yk, text) }
            text.textAlign = Paint.Align.CENTER
        }
        fullAt?.let { hhmm ->
            // Pilita arriba a la derecha con la hora a la que estará llena
            val ph = H * 0.26f; val pw = ph * 2.6f
            val top = body.top + 9 * d; val right = body.right - 16 * d
            val pb = RectF(right - pw, top, right, top + ph)
            // Rellena de verde (hasta la meta): se lee "llena a esta hora"
            val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.rgb(80, 200, 110) }
            c.save()
            c.clipRect(pb.left, pb.top, pb.left + pb.width() * fullAtPct.coerceIn(1, 100) / 100f, pb.bottom)
            c.drawRoundRect(pb, ph * 0.25f, ph * 0.25f, small)
            c.restore()
            small.style = Paint.Style.STROKE; small.strokeWidth = 1.5f * d; small.color = Color.WHITE
            c.drawRoundRect(pb, ph * 0.25f, ph * 0.25f, small)
            small.style = Paint.Style.FILL; if (fullAtPct >= 100) small.color = Color.rgb(80, 200, 110)
            c.drawRect(pb.right, top + ph * 0.3f, pb.right + ph * 0.14f, top + ph * 0.7f, small)
            text.textSize = ph * 0.68f
            if (fullAtPct >= 100) { text.color = Color.rgb(20, 40, 25); text.clearShadowLayer() }
            c.drawText(hhmm, pb.centerX(), pb.centerY() + text.textSize * 0.36f, text)
            text.color = Color.WHITE; text.setShadowLayer(4 * d, 0f, 0f, Color.BLACK)
        }
        lectura?.let { l ->
            text.textSize = H * 0.14f; text.alpha = 200
            c.drawText(l, body.centerX(), body.top + H * 0.17f, text)
            text.alpha = 255
        }
        var pauseLeft = body.left + 16 * d
        text.textSize = t0
        text.alpha = 255
        link?.let { pauseLeft = body.left + 12 * d + body.height() * 0.26f * 1.6f }
        pauseUntil?.let { until ->
            val left = until - System.currentTimeMillis()
            if (left <= 0) return@let
            // Óvalo del mismo alto que la pilita de la derecha, con la cuenta regresiva (m:ss bajo 1 h, "1 h 23" sobre)
            val ph = H * 0.26f; val pw = ph * 3.0f
            val top = body.top + 9 * d
            val ob = RectF(pauseLeft, top, pauseLeft + pw, top + ph)
            val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.rgb(70, 110, 200) }
            c.drawRoundRect(ob, ph / 2, ph / 2, small)
            small.style = Paint.Style.STROKE; small.strokeWidth = 1.5f * d; small.color = Color.WHITE
            c.drawRoundRect(ob, ph / 2, ph / 2, small)
            val s = (left + 999) / 1000
            val label = when {
                s >= 3600 -> "%d h %02d".format(s / 3600, s % 3600 / 60)
                liveCountdown -> "%d:%02d".format(s / 60, s % 60)
                else -> "%d min".format((s + 59) / 60)
            }
            // Signo de pausa dibujado (dos barras blancas): el emoji ⏸ se veía igual que el ícono 🛜 de la conexión
            val bh = ph * 0.46f; val bw = ph * 0.11f; val bx = ob.left + ph * 0.42f; val by = ob.centerY() - bh / 2
            small.style = Paint.Style.FILL
            c.drawRect(bx, by, bx + bw, by + bh, small)
            c.drawRect(bx + bw * 2.2f, by, bx + bw * 3.2f, by + bh, small)
            val t = text.textSize
            text.textSize = ph * 0.6f
            c.drawText(label, (bx + bw * 3.2f + ob.right) / 2, ob.centerY() + text.textSize * 0.36f, text)
            text.textSize = t
            if (liveCountdown) postInvalidateDelayed(1000)
        }
        link?.let { lk ->
            val t = text.textSize
            val sz = body.height() * 0.26f
            text.textSize = sz
            text.textAlign = Paint.Align.LEFT
            val x = body.left + 12 * d; val base = body.top + 8 * d + sz
            c.drawText(if (lk == Link.WIFI) "🛜" else "☁️", x, base, text)
            if (lk == Link.NONE) {
                // Sin conexión con el cargador: círculo rojo con ✕ blanca en la esquina de la nube
                val r = sz * 0.36f
                val cx = x + sz * 0.95f; val cy = base - sz * 0.05f
                slash.style = Paint.Style.FILL; slash.color = Color.rgb(220, 40, 40)
                c.drawCircle(cx, cy, r, slash)
                slash.style = Paint.Style.STROKE; slash.color = Color.WHITE; slash.strokeWidth = r * 0.28f
                val k = r * 0.45f
                c.drawLine(cx - k, cy - k, cx + k, cy + k, slash)
                c.drawLine(cx - k, cy + k, cx + k, cy - k, slash)
            }
            text.textAlign = Paint.Align.CENTER
            text.textSize = t
        }
    }

    /**
     * Delgada y ancha, para la notificación cerrada (3-dic): una sola línea legible, sin kWh ni conexión:
     * "49 %" a la izquierda, "⚡ ≈ 55 %" al centro, "+6 %" y la pilita con la hora de llenado a la derecha.
     */
    var slim = false

    private fun drawSlim(c: Canvas) {
        val h = height.toFloat(); val w = width.toFloat()
        val u = h / 100f
        val capW = 6 * u
        val body = RectF(3 * u, 3 * u, w - capW - 3 * u, h - 3 * u)
        val r = 22 * u
        fill.color = Color.rgb(30, 32, 36); c.drawRoundRect(body, r, r, fill)
        val v = soc
        val inner = RectF(body.left + 7 * u, body.top + 7 * u, body.right - 7 * u, body.bottom - 7 * u)
        val b0 = v?.let { baseOf(it) }
        if (v != null) {
            fill.color = when { v <= 20 -> Color.rgb(230, 80, 70); v <= 40 -> Color.rgb(240, 190, 60); else -> Color.rgb(80, 200, 110) }
            c.save()
            c.clipRect(inner.left, inner.top, inner.left + inner.width() * (v / 100).toFloat().coerceIn(0f, 1f), inner.bottom)
            c.drawRoundRect(inner, r - 7 * u, r - 7 * u, fill)
            if (b0 != null) {
                val bx = inner.left + inner.width() * (b0 / 100).toFloat()
                c.clipRect(inner.left, inner.top, bx, inner.bottom)
                val col = fill.color; fill.color = shade(col); c.drawRoundRect(inner, r - 7 * u, r - 7 * u, fill); fill.color = col
            }
            c.restore()
            if (b0 != null) {
                val bx = inner.left + inner.width() * (b0 / 100).toFloat()
                val line = Paint(outline).apply { color = Color.WHITE; strokeWidth = 4 * u }
                c.drawLine(bx, inner.top, bx, inner.bottom, line)
            }
        }
        val edge = Paint(outline).apply { strokeWidth = 5 * u }
        c.drawRoundRect(body, r, r, edge)
        fill.color = Color.LTGRAY
        c.drawRoundRect(RectF(body.right + 1.5f * u, h * 0.32f, body.right + capW, h * 0.68f), 3 * u, 3 * u, fill)
        val t0 = text.textSize
        val cy = body.centerY()
        // Centro: el % grande
        text.textSize = 52 * u
        val label = (if (charging) "⚡ " else "") + (v?.let { (if (exact) "" else "≈ ") + "%.0f %%".format(it) } ?: "? %")
        c.drawText(label, body.centerX(), cy + text.textSize * 0.36f, text)
        text.textSize = 34 * u
        // Derecha: pilita verde con la hora y, a su izquierda, lo agregado
        var xr = body.right - 18 * u
        fullAt?.let { hhmm ->
            val ph = 44 * u; val pw = ph * 2.5f
            val pb = RectF(xr - pw, cy - ph / 2, xr, cy + ph / 2)
            val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(80, 200, 110) }
            c.save(); c.clipRect(pb.left, pb.top, pb.left + pb.width() * fullAtPct.coerceIn(1, 100) / 100f, pb.bottom)
            c.drawRoundRect(pb, ph * 0.25f, ph * 0.25f, small); c.restore()
            small.style = Paint.Style.STROKE; small.strokeWidth = 3 * u; small.color = Color.WHITE
            c.drawRoundRect(pb, ph * 0.25f, ph * 0.25f, small)
            val tp = Paint(text).apply { textSize = ph * 0.66f; if (fullAtPct >= 100) { color = Color.rgb(20, 40, 25); clearShadowLayer() } }
            c.drawText(hhmm, pb.centerX(), cy + tp.textSize * 0.36f, tp)
            xr = pb.left - 14 * u
        }
        if (b0 != null && v != null) {
            text.textAlign = Paint.Align.RIGHT
            c.drawText("+%.0f %%".format(v - b0), xr, cy + text.textSize * 0.36f, text)
            text.textAlign = Paint.Align.LEFT
            c.drawText("%.0f %%".format(b0), body.left + 18 * u, cy + text.textSize * 0.36f, text)
            text.textAlign = Paint.Align.CENTER
        }
        text.textSize = t0
    }

    private fun drawCompact(c: Canvas) {
        val h = height.toFloat(); val w = width.toFloat()
        val u = h / 100f   // unidades relativas al alto
        val capW = 7 * u
        val body = RectF(3 * u, 3 * u, w - capW - 3 * u, h - 3 * u)
        val r = 14 * u
        val v = soc
        val inner = RectF(body.left + 6 * u, body.top + 6 * u, body.right - 6 * u, body.bottom - 6 * u)
        if (v != null) {
            fill.color = when { v <= 20 -> Color.rgb(230, 80, 70); v <= 40 -> Color.rgb(240, 190, 60); else -> Color.rgb(80, 200, 110) }
            c.save()
            c.clipRect(inner.left, inner.top, inner.left + inner.width() * (v / 100).toFloat().coerceIn(0f, 1f), inner.bottom)
            c.drawRoundRect(inner, r - 6 * u, r - 6 * u, fill)
            baseOf(v)?.let { b0 ->
                c.clipRect(inner.left, inner.top, inner.left + inner.width() * (b0 / 100).toFloat(), inner.bottom)
                val col = fill.color; fill.color = shade(col); c.drawRoundRect(inner, r - 6 * u, r - 6 * u, fill); fill.color = col
            }
            c.restore()
        }
        val edge = Paint(outline).apply { strokeWidth = 5 * u; color = Color.GRAY }
        c.drawRoundRect(body, r, r, edge)
        fill.color = Color.GRAY
        c.drawRoundRect(RectF(body.right + 1.5f * u, h * 0.33f, body.right + capW, h * 0.67f), 3 * u, 3 * u, fill)
        // Número grande, oscuro y sin sombra (nítido en tamaño chico)
        val t = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER; isFakeBoldText = true; textSize = 44 * u
            color = if (v != null) Color.rgb(25, 25, 25) else Color.GRAY
        }
        c.drawText(v?.let { "%.0f%%".format(it) } ?: "?", body.centerX(), body.bottom - 14 * u, t)
        // Arriba: conexión a la izquierda y rayo a la derecha, en pequeño
        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 26 * u }
        val top = body.top + 8 * u + 26 * u
        link?.let { lk ->
            val x = inner.left + 2 * u
            c.drawText(if (lk == Link.WIFI) "🛜" else "☁️", x, top, small)
            if (lk == Link.NONE) {
                val rr = 9 * u; val cx = x + 26 * u; val cy = top - 2 * u
                slash.style = Paint.Style.FILL; slash.color = Color.rgb(220, 40, 40); c.drawCircle(cx, cy, rr, slash)
                slash.style = Paint.Style.STROKE; slash.color = Color.WHITE; slash.strokeWidth = rr * 0.3f
                val k = rr * 0.45f
                c.drawLine(cx - k, cy - k, cx + k, cy + k, slash); c.drawLine(cx - k, cy + k, cx + k, cy - k, slash)
            }
        }
        if (charging) {
            small.textAlign = Paint.Align.RIGHT
            c.drawText("⚡", inner.right - 2 * u, top, small)
        }
    }
}
