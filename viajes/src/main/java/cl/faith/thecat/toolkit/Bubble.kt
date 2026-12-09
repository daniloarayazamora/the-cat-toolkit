package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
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
 * Ventanita flotante encima de otras apps (Uber, Maps). A la izquierda: flecha grande, la pendiente
 * y SUBE/BAJA/PLANO con el color del tramo (naranjo sube, verde baja, blanco plano). A la derecha: la montañita de
 * 500 m atrás y 4 km adelante con tu posición ([HorizonView]) y, debajo, las velocidades sugeridas.
 * Ocupa todo el ancho de la pantalla; se arrastra solo hacia arriba o abajo (recuerda la altura); un toque abre
 * la pantalla de manejo y un doble toque saca una foto del lugar ([SnapActivity]).
 * Requiere el permiso "Mostrar sobre otras apps".
 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class Bubble(private val c: Context, private val onMoved: () -> Unit = {}) {
    private val wm = c.getSystemService(WindowManager::class.java)
    private val density = c.resources.displayMetrics.density
    private val prefs = Drive.prefs(c)
    private val bg = GradientDrawable().apply { cornerRadius = 28 * density; setColor(Color.argb(225, 20, 20, 20)) }
    private val tall = ((150 + HorizonView.STRIP_DP) * density).toInt()   // + franja de velocidades
    private val short = (150 * density).toInt()
    private fun label(size: Float) = TextView(c).apply {
        textSize = size; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false
    }
    private val arrow = label(54f)
    private val pct = label(26f)
    private val word = label(17f)
    private val horizon = HorizonView(c)
    private val view = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = bg
        val p = (8 * density).toInt()
        setPadding(p, p, p + 4, p)
        addView(LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(arrow); addView(pct); addView(word)
        }, LinearLayout.LayoutParams((96 * density).toInt(), -1))
        addView(horizon, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = (6 * density).toInt() })
    }
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, tall,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = 0
        y = prefs.getInt("bubble_y", (160 * density).toInt())
    }
    private var shown = false
    /** Dónde va la barrita del Sidekick: justo debajo (8-dic: la barra ahora es de [Drive] y se ve aunque la ventanita no). */
    val barY get() = params.y + params.height + (6 * density).toInt()
    val visible get() = shown
    private var lastTapMs = 0L
    private val openDrive = Runnable {
        lastTapMs = 0L
        c.startActivity(Intent(c, DriveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    private companion object { const val DOUBLE_TAP_MS = 350L }

    init {
        var downY = 0f; var startY = 0; var moved = false
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; startY = params.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    if (abs(dy) > 12 * density) moved = true
                    if (moved) {
                        val maxY = c.resources.displayMetrics.heightPixels - tall
                        params.y = (startY + dy.toInt()).coerceIn(0, maxOf(0, maxY))
                        runCatching { wm.updateViewLayout(view, params) }
                        onMoved()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) prefs.edit().putInt("bubble_y", params.y).apply()
                    else if (e.eventTime - lastTapMs < DOUBLE_TAP_MS) {
                        // Doble toque: foto del lugar
                        view.removeCallbacks(openDrive); lastTapMs = 0L
                        c.startActivity(Intent(c, SnapActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } else {
                        // Un toque: abre Manejo, pero espera por si viene el segundo toque
                        lastTapMs = e.eventTime
                        view.postDelayed(openDrive, DOUBLE_TAP_MS)
                    }
                }
            }
            true
        }
    }

    fun show(s: DriveState) {
        if (s.big == "—") {
            arrow.text = "🐱"; pct.text = ""; word.text = if (s.calibrated) "esperando GPS" else "calibrando"
            arrow.setTextColor(Color.WHITE); word.setTextColor(Color.LTGRAY)
        } else {
            val color = Drive.color(s.terrain)
            arrow.text = Drive.arrow(s.terrain); word.text = Drive.word(s.terrain); pct.text = s.big
            arrow.setTextColor(color); word.setTextColor(color); pct.setTextColor(color)
        }
        horizon.reason = Drive.horizonReason
        horizon.points = Drive.horizon
        horizon.hints = Drive.hints
        // Sin números: la ventanita se achica y queda solo la montañita
        val strip = Drive.hints.isNotEmpty()
        horizon.showStrip = strip
        val h = if (strip) tall else short
        if (params.height != h) { params.height = h; if (shown) runCatching { wm.updateViewLayout(view, params) } }
        horizon.gapM = Drive.horizonGapM; horizon.gapText = Drive.horizonGapText
        // Si el sistema la quitó (cambio de pantalla, reinicio de la vista), volver a ponerla
        if (shown && !view.isAttachedToWindow && view.parent == null) shown = false
        if (!shown) {
            // Siempre dentro de la pantalla: una posición guardada por la versión anterior (o en horizontal) podía
            // dejarla fuera de la vista
            val maxY = maxOf(0, c.resources.displayMetrics.heightPixels - tall)
            params.x = 0; params.y = params.y.coerceIn(0, maxY)
            runCatching { wm.addView(view, params); shown = true }
                .onFailure { Events.add("ventanita no se pudo mostrar: ${it.message}") }
        }
    }

    /** Mueve la ventanita para que la barrita quede en [barTop] (la barrita se arrastra y la ventanita la sigue). */
    fun moveForBar(barTop: Int, save: Boolean) {
        val maxY = maxOf(0, c.resources.displayMetrics.heightPixels - tall)
        params.y = (barTop - params.height - (6 * density).toInt()).coerceIn(0, maxY)
        if (shown) runCatching { wm.updateViewLayout(view, params) }
        onMoved()
        if (save) prefs.edit().putInt("bubble_y", params.y).apply()
    }

    fun hide() {
        if (shown) { runCatching { wm.removeView(view) }; shown = false }
    }
}
