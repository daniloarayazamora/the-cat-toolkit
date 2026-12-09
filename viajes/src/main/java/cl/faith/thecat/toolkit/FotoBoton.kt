package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Botón flotante 📷 (9-dic, pedido del usuario; reemplaza el doble toque en la ventanita): un toque saca una foto del
 * lugar ([SnapActivity]). Se arrastra a cualquier parte; para botarlo se arrastra a la ✕ que aparece abajo al
 * moverlo. Se vuelve a poner con el botón "📷 Fotos" de la pantalla principal. Queda puesto (también tras reiniciar)
 * hasta que lo botes.
 */
@SuppressLint("StaticFieldLeak", "ClickableViewAccessibility")
object FotoBoton {
    private const val PREF = "foto_boton"
    private var app: Context? = null
    private var view: TextView? = null
    private var trash: TextView? = null
    private var params: WindowManager.LayoutParams? = null

    val visible get() = view != null

    /** Al iniciar la app: si estaba puesto, vuelve. */
    fun restore(c: Context) { if (Drive.prefs(c).getBoolean(PREF, false)) show(c) }

    /** Lo pone (botón de la pantalla principal). Devuelve false si falta el permiso de mostrarse sobre otras apps. */
    fun show(c: Context): Boolean {
        val a = c.applicationContext; app = a
        if (!Settings.canDrawOverlays(a)) return false
        Drive.prefs(a).edit().putBoolean(PREF, true).apply()
        if (view != null) return true
        val wm = a.getSystemService(WindowManager::class.java)
        val d = a.resources.displayMetrics.density
        val size = (60 * d).toInt()
        val m = a.resources.displayMetrics
        val p = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = Drive.prefs(a).getInt("foto_x", m.widthPixels - size - (12 * d).toInt()).coerceIn(0, maxOf(0, m.widthPixels - size))
            y = Drive.prefs(a).getInt("foto_y", m.heightPixels / 3).coerceIn(0, maxOf(0, m.heightPixels - size))
        }
        val v = TextView(a).apply {
            text = "📷"; textSize = 26f; gravity = Gravity.CENTER; includeFontPadding = false
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(230, 25, 25, 25)); setStroke((2 * d).toInt(), Color.WHITE) }
        }
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = p.x; sy = p.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - dx) > 12 * d || abs(e.rawY - dy) > 12 * d) { if (!moved) showTrash(); moved = true }
                    if (moved) {
                        p.x = (sx + (e.rawX - dx).toInt()).coerceIn(0, maxOf(0, m.widthPixels - size))
                        p.y = (sy + (e.rawY - dy).toInt()).coerceIn(0, maxOf(0, m.heightPixels - size))
                        runCatching { wm.updateViewLayout(v, p) }
                        trash?.alpha = if (overTrash(e.rawX, e.rawY)) 1f else 0.6f
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val drop = moved && overTrash(e.rawX, e.rawY)
                    hideTrash()
                    when {
                        drop -> { hide(); Events.add("botón de fotos: botado (se vuelve a poner con 📷 Fotos en la pantalla principal)") }
                        moved -> Drive.prefs(a).edit().putInt("foto_x", p.x).putInt("foto_y", p.y).apply()
                        e.action == MotionEvent.ACTION_UP ->
                            a.startActivity(Intent(a, SnapActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
            true
        }
        runCatching { wm.addView(v, p); view = v; params = p }.onFailure { Events.add("botón de fotos: ${it.message}") }
        return view != null
    }

    /** Lo bota (queda apagado hasta volver a ponerlo). */
    fun hide() {
        val a = app ?: return
        Drive.prefs(a).edit().putBoolean(PREF, false).apply()
        view?.let { v -> runCatching { a.getSystemService(WindowManager::class.java).removeView(v) } }
        view = null; params = null
    }

    private fun trashCenter(): Pair<Float, Float> {
        val m = app!!.resources.displayMetrics
        return m.widthPixels / 2f to m.heightPixels - 90 * m.density
    }

    private fun overTrash(x: Float, y: Float): Boolean {
        val (cx, cy) = trashCenter(); val d = app!!.resources.displayMetrics.density
        return hypot(x - cx, y - cy) < 70 * d
    }

    private fun showTrash() {
        val a = app ?: return
        if (trash != null) return
        val d = a.resources.displayMetrics.density
        val size = (72 * d).toInt()
        val (cx, cy) = trashCenter()
        val t = TextView(a).apply {
            text = "✕"; textSize = 30f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); alpha = 0.6f
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(200, 180, 30, 30)) }
        }
        val p = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = (cx - size / 2).toInt(); y = (cy - size / 2).toInt()
        }
        runCatching { a.getSystemService(WindowManager::class.java).addView(t, p); trash = t }
    }

    private fun hideTrash() {
        val a = app ?: return
        trash?.let { t -> runCatching { a.getSystemService(WindowManager::class.java).removeView(t) } }
        trash = null
    }
}
