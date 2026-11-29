package cl.faith.thecat.toolkit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Mini gráfico del perfil de altura del último kilómetro (el auto está a la derecha). */
class ProfileView(context: Context) : View(context) {
    var points: List<Pair<Double, Double>> = emptyList()
        set(v) { field = v; invalidate() }
    var color = Color.WHITE
        set(v) { field = v; invalidate() }

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.GRAY }

    override fun onDraw(c: Canvas) {
        text.textSize = minOf(height * 0.28f, width / 24f)
        if (points.size < 3) {
            c.drawText("perfil del último km: aparece al avanzar", 0f, height * 0.6f, text)
            return
        }
        val x0 = points.first().first; val x1 = points.last().first
        val lo = points.minOf { it.second }; val hi = points.maxOf { it.second }
        val span = maxOf(hi - lo, 8.0) // mínimo 8 m de alto: lo plano se ve plano
        val mid = (hi + lo) / 2
        val w = width.toFloat(); val h = height.toFloat()
        fun px(d: Double) = ((d - x0) / maxOf(x1 - x0, 1.0) * (w - 8)).toFloat()
        fun py(a: Double) = (h / 2 - (a - mid) / span * (h * 0.85)).toFloat()

        val path = Path()
        points.forEachIndexed { i, (d, a) -> if (i == 0) path.moveTo(px(d), py(a)) else path.lineTo(px(d), py(a)) }
        val area = Path(path).apply { lineTo(px(x1), h); lineTo(px(x0), h); close() }
        fill.color = Color.argb(60, Color.red(color), Color.green(color), Color.blue(color))
        line.color = color
        c.drawPath(area, fill)
        c.drawPath(path, line)
        c.drawCircle(px(x1), py(points.last().second), 5f, line.apply { style = Paint.Style.FILL })
        line.style = Paint.Style.STROKE
        val diff = points.last().second - points.first().second
        c.drawText("%+.0f m en %.1f km".format(diff, (x1 - x0) / 1000), 0f, text.textSize, text)
    }
}
