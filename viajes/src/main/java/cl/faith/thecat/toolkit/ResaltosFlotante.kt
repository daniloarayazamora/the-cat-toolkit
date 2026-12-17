package cl.faith.thecat.toolkit

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * La barra de resaltos como ventanita propia (12-dic, pedido del usuario: otra barrita, no dentro de la de alturas).
 * Va pegada justo debajo de la ventanita de alturas; la barrita del Sidekick queda debajo de esta.
 */
class ResaltosFlotante(private val c: Context) {
    private val wm = c.getSystemService(WindowManager::class.java)
    private val density = c.resources.displayMetrics.density
    private val bar = ResaltosBar(c)
    private val pad = (6 * density).toInt()
    val height = (ResaltosBar.H_DP * density).toInt() + 2 * pad
    private val view = FrameLayout(c).apply {
        background = GradientDrawable().apply { cornerRadius = 18 * density; setColor(Color.argb(225, 20, 20, 20)) }
        setPadding(pad + 4, pad, pad + 4, pad)
        addView(bar, FrameLayout.LayoutParams(-1, -1))
    }
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, height,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        // 17-dic: tocable (doble toque = medir); los toques fuera de la barra siguen pasando a la app de abajo
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START; x = 0 }
    var shown = false; private set

    fun show(y: Int, barra: Resaltos.Barra?) {
        bar.barra = barra
        if (!shown || view.parent == null) {
            params.y = y
            runCatching { wm.addView(view, params); shown = true }.onFailure { Events.add("barra de resaltos: ${it.message}") }
        } else if (params.y != y) { params.y = y; runCatching { wm.updateViewLayout(view, params) } }
    }

    fun hide() { if (shown) { runCatching { wm.removeView(view) }; shown = false } }
}
