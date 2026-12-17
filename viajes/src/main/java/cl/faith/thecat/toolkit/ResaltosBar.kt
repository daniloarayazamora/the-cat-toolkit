package cl.faith.thecat.toolkit

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Barra de resaltos (12-dic, pedido del usuario), independiente de la montañita de alturas: una línea horizontal, como la
 * de alturas, que se levanta en una montañita en cada resalto (más alta y del color de su nivel: rojo alto, naranjo medio,
 * amarillo bajo; la del próximo, más grande y con raya). A la izquierda un círculo: verde = sin resaltos o vas a buena
 * velocidad; amarillo = baja la velocidad; rojo = ya te lo vas a comer rápido. Abarca 400 m (más si viene un tramo de
 * 3 o más resaltos). Los bips no cambian.
 */
class ResaltosBar(c: Context) : View(c) {
    var barra: Resaltos.Barra? = null
        set(v) { field = v; invalidate() }
    private val d = c.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3.5f * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = Color.rgb(200, 206, 214)
    }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 1.5f * d }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2f * d }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.GRAY; textSize = 10 * d; textAlign = Paint.Align.CENTER }

    // Doble toque = "vamos a medir" (17-dic): ver ResaltoSenal.marcar
    private val gestos = android.view.GestureDetector(c, object : android.view.GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: android.view.MotionEvent) = true
        override fun onDoubleTap(e: android.view.MotionEvent): Boolean { ResaltoSenal.marcar(context); invalidate(); return true }
    })
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent) = gestos.onTouchEvent(e)
    private val oficial = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 11 * d; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val rojo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(239, 83, 80); textSize = 11 * d; textAlign = Paint.Align.RIGHT; isFakeBoldText = true }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (H_DP * d).toInt())

    private fun alto(n: Resaltos.Nivel) = when (n) { Resaltos.Nivel.ALTO -> 20f; Resaltos.Nivel.MEDIO -> 15f; Resaltos.Nivel.BAJO -> 10f } * d

    override fun onDraw(cv: Canvas) {
        val b = barra
        val r = 10 * d
        val axis = height / 2f + 2 * d                      // la línea a la altura del centro del círculo
        // Círculo
        fill.color = when (b?.estado) { null -> Color.DKGRAY; 2 -> Color.rgb(220, 50, 50); 1 -> Color.rgb(240, 200, 30); else -> Color.rgb(46, 158, 68) }
        cv.drawCircle(4 * d + r, axis, r, fill)
        val x0 = 4 * d + 2 * r + 12 * d
        val x1 = width - 8 * d
        val rango = b?.rangoM ?: Resaltos.BAR_M
        fun px(m: Double) = x0 + ((m / rango).coerceIn(0.0, 1.0) * (x1 - x0)).toFloat()
        val marcas = b?.marcas.orEmpty()
        val half = 14 * d                                     // media base de cada montañita
        fun bump(x: Float): Float {
            var y = 0f
            marcas.forEachIndexed { i, (m, n) ->
                val t = (x - px(m)) / (if (i == 0) half * 1.25f else half)
                if (abs(t) < 1f) y = maxOf(y, alto(n) * (if (i == 0) 1.25f else 1f) * ((cos(PI * t) + 1) / 2).toFloat())
            }
            return y
        }
        // 15-dic (pedido del usuario: "líneas que me hagan sentir que avanzo"): rayas fijas al suelo que corren hacia la
        // izquierda, cada 100 m del viaje; donde cruza una calle perpendicular la raya va en la calle (más marcada) y se
        // omite la de los 100 m que quede a menos de 35 m
        val cruces = b?.cruces.orEmpty()
        val odo = b?.odoM ?: 0.0
        grid.color = Color.rgb(140, 146, 154); grid.strokeWidth = 2.5f * d      // 17-dic: más visibles (casi no se veían)
        var g = Math.ceil(odo / 100.0) * 100.0 - odo
        while (g <= rango) {
            if (g > 0 && cruces.none { abs(it - g) < 35 }) cv.drawLine(px(g), axis - 14 * d, px(g), axis + 10 * d, grid)
            g += 100.0
        }
        grid.color = Color.rgb(215, 220, 228); grid.strokeWidth = 3f * d
        for (m in cruces) if (m in 0.0..rango) cv.drawLine(px(m), 4 * d, px(m), axis + 14 * d, grid)
        // Relleno de cada montañita con el color de su nivel
        marcas.forEachIndexed { i, (m, n) ->
            val xc = px(m); val hw = if (i == 0) half * 1.25f else half
            val p = Path().apply {
                moveTo(xc - hw, axis)
                var x = xc - hw
                while (x <= xc + hw) { lineTo(x, axis - bump(x)); x += 1.5f * d }
                lineTo(xc + hw, axis); close()
            }
            fill.color = n.color; fill.alpha = 200; cv.drawPath(p, fill); fill.alpha = 255
        }
        // La línea: plana, con las montañitas
        val path = Path().apply {
            moveTo(x0, axis - bump(x0))
            var x = x0
            while (x <= x1) { lineTo(x, axis - bump(x)); x += 1.5f * d }
        }
        cv.drawPath(path, line)
        // El próximo: raya del color de su nivel
        marcas.firstOrNull()?.let { (m, n) ->
            val x = px(m); marker.color = n.color; marker.strokeWidth = 2 * d
            cv.drawLine(x, 2 * d, x, axis - alto(n) * 1.25f, marker)
            marker.color = Color.WHITE; marker.strokeWidth = 1.5f * d
        }
        // 17-dic: los medidos a mano (oficiales) llevan su alto encima ("✓" si no se pudo estimar)
        b?.cms?.forEachIndexed { i, cm ->
            if (cm == null || i >= marcas.size) return@forEachIndexed
            val (m, n) = marcas[i]
            cv.drawText(if (cm < 0) "✓" else "${Math.round(cm)} cm", px(m), axis - alto(n) * (if (i == 0) 1.25f else 1f) - 3 * d, oficial)
        }
        // Tú
        cv.drawLine(x0, 4 * d, x0, axis, marker)
        cv.drawCircle(x0, axis, 4.5f * d, marker)
        // Midiendo (doble toque): punto rojo y segundos que quedan
        val quedan = ResaltoSenal.midiendoHasta - android.os.SystemClock.elapsedRealtime()
        if (quedan > 0) { cv.drawText("● midiendo ${quedan / 1000} s", width - 2 * d, 12 * d, rojo); postInvalidateDelayed(1000) }
        // Metros
        val paso = if (rango <= 450) 100 else if (rango <= 1000) 200 else 500
        var m = paso
        while (m <= rango) { cv.drawText("$m", px(m.toDouble()), height - 2 * d, txt); m += paso }
    }

    companion object { const val H_DP = 60 }
}
