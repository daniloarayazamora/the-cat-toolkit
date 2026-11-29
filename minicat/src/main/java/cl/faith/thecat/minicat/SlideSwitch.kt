package cl.faith.thecat.minicat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/**
 * Interruptor grande que solo cambia si se DESLIZA la perilla más allá de la mitad (un toque no hace nada): para
 * no encender o apagar el cargador por pasarlo a llevar. Va centrado y se excluye de los gestos de Android para
 * que el deslizamiento no se confunda con "volver" o con la barra de navegación. [onToggle] se llama solo cuando
 * el cambio lo hizo el dedo; [checked] lo pone el programa.
 */
class SlideSwitch(c: Context) : View(c) {
    var checked = false; set(v) { field = v; if (!dragging) invalidate() }
    var onToggle: ((Boolean) -> Unit)? = null
    var onTouching: ((Boolean) -> Unit)? = null

    private val d = c.resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 18 * d; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
    }
    private var dragging = false
    private var downX = 0f
    private var startPos = 0f
    /** Posición de la perilla: 0 = apagado (izquierda), 1 = encendido (derecha). */
    private var pos = 0f

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); alpha = if (enabled) 1f else 0.4f }

    private val travel get() = (width - height).toFloat().coerceAtLeast(1f)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true; downX = e.x; startPos = if (checked) 1f else 0f; pos = startPos
                onTouching?.invoke(true)
            }
            MotionEvent.ACTION_MOVE -> { pos = (startPos + (e.x - downX) / travel).coerceIn(0f, 1f); invalidate() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                val now = if (e.actionMasked == MotionEvent.ACTION_UP) pos > 0.5f else checked
                if (now != checked) { checked = now; onToggle?.invoke(now) }
                invalidate()
                onTouching?.invoke(false)
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat(); val r = h / 2
        val p = if (dragging) pos else if (checked) 1f else 0f
        track.color = if (p > 0.5f) Color.rgb(30, 140, 60) else Color.rgb(90, 90, 90)
        c.drawRoundRect(RectF(0f, 0f, width.toFloat(), h), r, r, track)
        // Texto en el lado libre: "ON" a la izquierda de la perilla, "OFF" a la derecha
        val y = h / 2 - (text.descent() + text.ascent()) / 2
        if (p > 0.5f) c.drawText("ON", (width - h) / 2, y, text) else c.drawText("OFF", h + (width - h) / 2, y, text)
        val m = 4 * d
        val cx = r + p * travel
        c.drawCircle(cx, r, r - m, knob)
    }
}
