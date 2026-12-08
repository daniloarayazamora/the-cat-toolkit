package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Modo de manejo (8-dic, pedido del usuario), se elige con el botón redondo flotante ([ModoBoton]) o en Manejo:
 *  - Ciudad: ventanita de alturas, sin recomendaciones de velocidad.
 *  - Carretera: ventanita y recomendaciones siempre (sin esperar ir rápido y parejo, cuestas más cortas: [SpeedHints.compute] easy).
 *  - Uber: sin ventanita de alturas y sin el aviso hablado de exceso de velocidad ("Máximo 50").
 * La barrita del Sidekick ([CamBar]) se ve en los tres mientras haya viaje.
 */
enum class Modo(val emoji: String, val nombre: String, val corto: String) {
    CIUDAD("🏙", "Ciudad", "Ciudad"),
    CARRETERA("🛣", "Carretera", "Ruta"),
    UBER("🚕", "Uber", "Uber");

    val ventana get() = this != UBER
    val recomendaciones get() = this == CARRETERA
    val avisoExceso get() = this != UBER

    companion object {
        fun get(c: Context): Modo = runCatching { valueOf(Drive.prefs(c).getString("modo", CIUDAD.name)!!) }.getOrDefault(CIUDAD)
        fun set(c: Context, m: Modo) {
            Drive.prefs(c).edit().putString("modo", m.name).apply()
            Events.add("modo de manejo: ${m.nombre}")
            Drive.modoChanged()
        }
        fun next(c: Context) = entries[(get(c).ordinal + 1) % entries.size].also { set(c, it) }
    }
}

/** Botón redondo flotante con el modo; un toque pasa al siguiente (Ciudad → Carretera → Uber); se arrastra a cualquier lado. */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class ModoBoton(private val c: Context, private val onChange: (Modo) -> Unit) {
    private val wm = c.getSystemService(WindowManager::class.java)
    private val d = c.resources.displayMetrics.density
    private val size = (64 * d).toInt()
    private val prefs = Drive.prefs(c)
    private val emoji = TextView(c).apply { textSize = 24f; gravity = Gravity.CENTER; includeFontPadding = false }
    private val word = TextView(c).apply {
        textSize = 11f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false
        setTextColor(Color.WHITE)
    }
    private val bg = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke((2 * d).toInt(), Color.WHITE) }
    private val view = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = bg
        addView(emoji); addView(word)
    }
    private val params = WindowManager.LayoutParams(size, size,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = prefs.getInt("modo_x", c.resources.displayMetrics.widthPixels - size - (12 * d).toInt())
        y = prefs.getInt("modo_y", c.resources.displayMetrics.heightPixels / 2)
    }
    private var shown = false

    init {
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = params.x; sy = params.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - dx) > 12 * d || abs(e.rawY - dy) > 12 * d) moved = true
                    if (moved) {
                        val m = c.resources.displayMetrics
                        params.x = (sx + (e.rawX - dx).toInt()).coerceIn(0, maxOf(0, m.widthPixels - size))
                        params.y = (sy + (e.rawY - dy).toInt()).coerceIn(0, maxOf(0, m.heightPixels - size))
                        runCatching { wm.updateViewLayout(view, params) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) prefs.edit().putInt("modo_x", params.x).putInt("modo_y", params.y).apply()
                    else { val m = Modo.next(c); paint(m); onChange(m) }
                }
            }
            true
        }
    }

    private fun paint(m: Modo) {
        emoji.text = m.emoji; word.text = m.corto
        bg.setColor(when (m) {
            Modo.CIUDAD -> Color.argb(230, 40, 90, 160)
            Modo.CARRETERA -> Color.argb(230, 30, 130, 70)
            Modo.UBER -> Color.argb(230, 25, 25, 25)
        })
    }

    fun show() {
        paint(Modo.get(c))
        if (shown && !view.isAttachedToWindow && view.parent == null) shown = false
        if (shown) return
        val m = c.resources.displayMetrics
        params.x = params.x.coerceIn(0, maxOf(0, m.widthPixels - size))
        params.y = params.y.coerceIn(0, maxOf(0, m.heightPixels - size))
        runCatching { wm.addView(view, params); shown = true }.onFailure { Events.add("botón de modo: ${it.message}") }
    }

    fun hide() { if (shown) { runCatching { wm.removeView(view) }; shown = false } }
}
