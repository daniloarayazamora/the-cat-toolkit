package cl.faith.thecat.toolkit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * Barra de resaltos (12-dic, pedido del usuario): debajo de la montañita, independiente de ella (la montañita mira 4 km,
 * demasiado para los resaltos). A la izquierda un círculo: verde = sin resaltos o vas a buena velocidad; amarillo = baja
 * la velocidad; rojo = ya te lo vas a comer rápido. La barra abarca 400 m (más si viene un tramo de 3 o más resaltos);
 * cada resalto es un lomito del color de su nivel. Los bips no cambian.
 */
class ResaltosBar(c: Context) : View(c) {
    var barra: Resaltos.Barra? = null
        set(v) { field = v; invalidate() }
    private val d = c.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.GRAY; textSize = 11 * d; textAlign = Paint.Align.RIGHT }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (H_DP * d).toInt())

    override fun onDraw(cv: Canvas) {
        val b = barra
        val cy = height / 2f
        val r = 10 * d
        // Círculo
        p.style = Paint.Style.FILL
        p.color = when (b?.estado) { null -> Color.DKGRAY; 2 -> Color.rgb(220, 50, 50); 1 -> Color.rgb(240, 200, 30); else -> Color.rgb(46, 158, 68) }
        cv.drawCircle(4 * d + r, cy, r, p)
        // Barra
        val x0 = 4 * d + 2 * r + 10 * d
        val label = b?.let { "${(Math.round(it.rangoM / 50) * 50)} m" } ?: ""
        val x1 = width - 6 * d - txt.measureText("0000 m")
        p.color = Color.rgb(90, 90, 90); p.strokeWidth = 3 * d; p.strokeCap = Paint.Cap.ROUND; p.style = Paint.Style.STROKE
        cv.drawLine(x0, cy + 4 * d, x1, cy + 4 * d, p)
        p.style = Paint.Style.FILL; p.color = Color.WHITE
        cv.drawCircle(x0, cy + 4 * d, 3.5f * d, p)                 // tú
        if (b != null) {
            cv.drawText(label, width - 4 * d, cy + 8 * d, txt)
            val w = 9 * d; val hh = 9 * d
            for ((m, n) in b.marcas) {
                val x = x0 + ((m / b.rangoM).coerceIn(0.0, 1.0) * (x1 - x0)).toFloat()
                p.color = n.color
                cv.drawPath(Path().apply { moveTo(x - w, cy + 4 * d); quadTo(x, cy + 4 * d - 2 * hh, x + w, cy + 4 * d); close() }, p)
            }
        }
    }

    companion object { const val H_DP = 30 }
}
