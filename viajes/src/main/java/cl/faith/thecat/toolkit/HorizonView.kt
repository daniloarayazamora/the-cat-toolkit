package cl.faith.thecat.toolkit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * Montañita de la ventanita: 500 m atrás y 4 km adelante; el auto es el punto blanco con la raya vertical.
 * Cada tramo se pinta naranjo si sube, verde si baja y blanco si es plano; lo ya recorrido va más apagado.
 * Debajo, una franja con las velocidades sugeridas ([SpeedHints]) donde empieza cada tramo: blanco sobre verde
 * oscuro = usar crucero a esa velocidad; gris claro sin recuadro = solo sugerencia, sin crucero. Rayas verticales
 * punteadas marcan dónde empieza y termina cada sugerencia.
 */
class HorizonView(context: Context) : View(context) {
    var points: List<Pair<Double, Double>>? = null
        set(v) { field = v; invalidate() }
    /** Por qué no hay montañita (se muestra en su lugar). */
    var reason: String = "sin mapa de esta calle"
    /** Desde dónde (m adelante) faltan alturas, y el texto para esa zona ("bajando alturas…", "no hay datos…"). */
    var gapM: Double? = null
        set(v) { if (v != field) { field = v; invalidate() } }
    var gapText = ""
        set(v) { if (v != field) { field = v; invalidate() } }
    /** Velocidades sugeridas de lo que viene (vacío = no hay sugerencias). */
    var hints: List<SpeedHints.Hint> = emptyList()
        set(v) { if (v != field) { field = v; invalidate() } }
    /** Resaltos que vienen (metros, nivel) y el próximo a distancia de aviso ([Resaltos], 10-dic). */
    var resaltos: List<Pair<Double, Resaltos.Nivel>> = emptyList()
        set(v) { if (v != field) { field = v; invalidate() } }
    var resaltoCerca: Double? = null
        set(v) { if (v != field) { field = v; invalidate() } }

    private val d = context.resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3.5f * d; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.GRAY; textSize = 11 * d }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * d
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * d, 4 * d), 0f)
    }
    private val hintBox = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = CRUISE_BG }
    /** Sin franja (la ventanita se achica cuando no hay números): solo la montañita. */
    var showStrip = true
        set(v) { if (v != field) { field = v; invalidate() } }
    /** Alto de la franja de velocidades bajo el gráfico. */
    private val stripH get() = if (showStrip) STRIP_DP * d else 0f

    private val big = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.LTGRAY; typeface = android.graphics.Typeface.DEFAULT_BOLD }

    /** El motivo en varias líneas, con la letra más grande que quepa en todo el espacio. */
    private fun drawReason(c: Canvas, w: Float, h: Float) {
        val pad = 4 * d
        val bw = (w - 2 * pad).toInt().coerceAtLeast(1); val bh = h - 2 * pad
        fun layout(size: Float): android.text.StaticLayout {
            big.textSize = size
            return android.text.StaticLayout.Builder.obtain(reason, 0, reason.length, big, bw)
                .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER).setIncludePad(false).build()
        }
        fun fits(l: android.text.StaticLayout) = l.height <= bh &&
            (0 until l.lineCount).all { l.getLineWidth(it) <= bw } &&
            // no cortar palabras a la mitad
            (0 until l.lineCount - 1).all { reason[l.getLineEnd(it) - 1].isWhitespace() }
        var lo = 8 * d; var hi = h
        repeat(12) { val m = (lo + hi) / 2; if (fits(layout(m))) lo = m else hi = m }
        val l = layout(lo)
        c.save(); c.translate(pad, pad + (bh - l.height) / 2); l.draw(c); c.restore()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val graphH = h - stripH          // abajo, la franja de velocidades
        val axis = graphH - 14 * d     // espacio para los km
        val top = 16 * d               // espacio para el desnivel
        val x0 = -Horizon.BACK_M; val x1 = Horizon.AHEAD_M
        fun px(x: Double) = ((x - x0) / (x1 - x0) * w).toFloat()
        // Se calcula más allá de lo que se muestra (Horizon.CALC_M): solo se dibuja hasta x1
        val p = points?.filter { it.first <= x1 + 50 }
        if (p == null || p.size < 3) { drawReason(c, w, h); return }
        val shown = drawHints(c, w, h, ::px)

        // Escala vertical: al menos 30 m de alto, para que lo plano se vea plano
        val lo = p.minOf { it.second }; val hi = p.maxOf { it.second }
        val span = maxOf(hi - lo, 30.0); val mid = (hi + lo) / 2
        fun py(a: Double) = (top + (axis - top) / 2 - (a - mid) / span * (axis - top)).toFloat()

        // Relleno suave bajo la línea
        val area = Path().apply {
            moveTo(px(p.first().first), axis)
            p.forEach { (x, a) -> lineTo(px(x), py(a)) }
            lineTo(px(p.last().first), axis); close()
        }
        fill.color = Color.argb(45, 255, 255, 255)
        c.drawPath(area, fill)

        // Desde y hasta dónde vale cada sugerencia (4-dic, pedido del usuario): rayas verticales punteadas del color
        // de su número, desde arriba del gráfico hasta la franja
        for (hint in shown) {
            guide.color = if (hint.cruise) GUIDE_CRUISE else Color.GRAY
            for (m in listOf(hint.startM, hint.endM)) if (m in x0..x1) {
                val x = px(m); c.drawLine(x, top, x, h - stripH + 2 * d, guide)
            }
        }

        // Línea por tramos con el color de la pendiente
        val kinds = Horizon.segmentTerrains(p)
        for (k in 1 until p.size) {
            val a = p[k - 1]; val b = p[k]
            val col = Drive.color(kinds[k - 1])
            line.color = if (b.first <= 0) Color.argb(110, Color.red(col), Color.green(col), Color.blue(col)) else col
            c.drawLine(px(a.first), py(a.second), px(b.first), py(b.second), line)
        }

        // Sin alturas más allá: zona gris con el motivo
        gapM?.let { g ->
            val xg = px(g)
            fill.color = Color.argb(40, 255, 255, 255)
            c.drawRect(xg, top, w, axis, fill)
            marker.strokeWidth = 1 * d
            c.drawLine(xg, top, xg, axis, marker.apply { color = Color.GRAY })
            marker.color = Color.WHITE
            val gp = android.text.TextPaint(text).apply { textSize = 20 * d; color = Color.LTGRAY; textAlign = Paint.Align.CENTER }
            val label = android.text.TextUtils.ellipsize(gapText, gp, maxOf(w - xg - 6 * d, 0f), android.text.TextUtils.TruncateAt.END).toString()
            if (label.isNotEmpty()) c.drawText(label, (xg + w) / 2, (top + axis) / 2 + 5 * d, gp)
        }

        // Resaltos (10-dic): un lomito del color del nivel sobre el eje; el próximo a distancia de aviso, grande y con raya
        for ((m, n) in resaltos) if (m in 0.0..x1) {
            val big = resaltoCerca?.let { kotlin.math.abs(it - m) < 1 } == true
            val x = px(m); val rw = (if (big) 11f else 6f) * d; val rh = (if (big) 12f else 7f) * d
            fill.color = n.color
            if (big) { marker.strokeWidth = 2 * d; marker.color = n.color; c.drawLine(x, top, x, axis, marker); marker.color = Color.WHITE }
            c.drawArc(x - rw, axis - rh, x + rw, axis + rh, 180f, 180f, true, fill)
        }

        // Km 1–4
        text.textAlign = Paint.Align.CENTER
        for (km in 1..4) c.drawText("$km", px(km * 1000.0), graphH - 2 * d, text)

        // Tú: raya y punto
        val here = p.minByOrNull { kotlin.math.abs(it.first) }!!
        val xh = px(0.0)
        marker.strokeWidth = 1.5f * d
        c.drawLine(xh, top / 2, xh, axis, marker)
        c.drawCircle(xh, py(here.second), 6 * d, marker)
        // Dónde estás: un punto en el eje
        c.drawCircle(xh, axis, 5 * d, marker)

        // Desnivel de lo que viene
        val (up, down) = Horizon.climbAhead(p)
        text.textAlign = Paint.Align.RIGHT
        c.drawText("↗ %.0f m   ↘ %.0f m".format(up, down), w - 2 * d, 11 * d, text)
    }

    /**
     * Números de la franja en UNA fila, cada uno donde empieza su sección, con una raya bajo el largo de la sección
     * (máximo 4 en los 4 km). Si dos chocan se omite el segundo (mejor uno legible que encimados).
     */
    private fun drawHints(c: Canvas, w: Float, h: Float, px: (Double) -> Float): List<SpeedHints.Hint> {
        if (hints.isEmpty()) return emptyList()
        val shown = mutableListOf<SpeedHints.Hint>()
        hintText.textSize = stripH * 0.62f
        val padX = 6 * d; val gap = 8 * d
        val top = h - stripH + 2 * d
        val bottom = h - 6 * d
        var lastRight = -Float.MAX_VALUE
        for (hint in hints.sortedBy { it.startM }) {
            // 15-dic: el número entra por la derecha junto con el comienzo de su tramo (no aparece antes en el borde)
            if (hint.startM >= Horizon.AHEAD_M || hint.endM <= 0) continue
            val label = "${hint.kmh}"
            val half = hintText.measureText(label) / 2 + padX
            // Pegado a la izquierda mientras dura su tramo, pero sin pasarse de su fin
            val cx = maxOf(px(hint.startM) + half, minOf(half, px(hint.endM) - half))
            if (cx - half < lastRight + gap) continue
            lastRight = cx + half
            shown += hint
            // Raya: el largo de la sección
            fill.color = if (hint.cruise) CRUISE_BG else Color.DKGRAY
            c.drawRect(px(maxOf(hint.startM, 0.0)), bottom + 2 * d, px(minOf(hint.endM, Horizon.AHEAD_M)), bottom + 5 * d, fill)
            val box = android.graphics.RectF(cx - half, top, cx + half, bottom)
            if (hint.cruise) {
                c.drawRoundRect(box, 6 * d, 6 * d, hintBox)
                hintText.color = Color.WHITE
            } else hintText.color = Color.LTGRAY
            val fm = hintText.fontMetrics
            c.drawText(label, cx, box.centerY() - (fm.ascent + fm.descent) / 2, hintText)
        }
        return shown
    }

    companion object {
        /** Alto (dp) de la franja de velocidades (1 fila, letra 2/3 de la de antes); quien usa la vista suma esto a su alto. */
        const val STRIP_DP = 38f
        val CRUISE_BG = Color.rgb(16, 100, 45)
        /** Rayas de inicio y fin de una sugerencia con crucero: el verde del recuadro, más claro para verse sobre negro. */
        val GUIDE_CRUISE = Color.rgb(60, 190, 100)
    }
}
