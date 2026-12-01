package cl.faith.thecat.ayudante

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Dibuja sobre la vista previa el recuadro donde se encontró la pantalla del tablero. */
class ZoneView(c: Context) : View(c) {
    var zone: RectF? = null
    private val paint = Paint().apply { color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = 5f }
    override fun onDraw(canvas: Canvas) {
        val z = zone ?: return
        canvas.drawRect(z.left * width, z.top * height, z.right * width, z.bottom * height, paint)
    }
}
