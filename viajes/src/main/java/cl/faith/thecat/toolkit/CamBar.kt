package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * Barrita flotante bajo la ventanita de Manejo, para la cámara del tablero (el teléfono del techo):
 *  ● conexión: verde si se vio por Bluetooth hace menos de 1 min, amarillo < 5 min, rojo más (o nunca).
 *  👁 visión: "veo bien" (lee los números del tablero), "veo el tablero" (lo encuentra pero no lee), "no veo".
 *  Botones: 🔗 ¿qué ves? (respuesta en la barra), 🗣 verboso 5 min, 🧪 modo prueba 10 min, ⏹ terminar,
 *  ⏸ pausa (no graba ni habla; se reanuda con 🔗 "reanudar" en Cámara y vigilancia, en el J6 o sola a las 12 h).
 */
@SuppressLint("SetTextI18n")
class CamBar(private val c: Context) {
    private val wm = c.getSystemService(WindowManager::class.java)
    private val d = c.resources.displayMetrics.density
    val heightPx = (46 * d).toInt()
    private val ui = Handler(Looper.getMainLooper())

    private fun label(size: Float) = TextView(c).apply {
        textSize = size; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER_VERTICAL; includeFontPadding = false
        setTextColor(Color.WHITE); maxLines = 1
    }
    private val link = label(15f)
    private val sight = label(15f)
    private fun button(t: String, f: () -> Unit) = TextView(c).apply {
        text = t; textSize = 20f; gravity = Gravity.CENTER
        background = GradientDrawable().apply { cornerRadius = 10 * d; setColor(Color.argb(255, 55, 55, 55)) }
        setOnClickListener { f() }
    }
    private var note: String? = null
    private var noteUntil = 0L

    private val view = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(Color.argb(225, 20, 20, 20)) }
        val p = (8 * d).toInt(); setPadding(p + 4, p / 2, p / 2, p / 2)
        addView(link, LinearLayout.LayoutParams(-2, -1))
        addView(sight, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = (12 * d).toInt() })
        val bw = (44 * d).toInt(); val m = (4 * d).toInt()
        fun add(t: String, f: () -> Unit) = addView(button(t, f), LinearLayout.LayoutParams(bw, -1).apply { leftMargin = m })
        add("🔗") { order("ves", "camves") }
        add("🗣") { order("verboso 5", "verboso", JSONObject().put("arg", "5")) }
        add("🧪") { order("prueba 10", "camprueba", JSONObject().put("arg", "10")) }
        add("⏹") { order("prueba off", "camprueba", JSONObject().put("arg", "off")) }
        add("⏸") { order("pausa", "campausa") }
    }

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, heightPx,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START; x = 0 }
    private var shown = false

    private fun order(cmd: String, fcm: String, extra: JSONObject = JSONObject()) {
        note = "… enviando"; noteUntil = System.currentTimeMillis() + 15_000; refresh()
        CamControl.send(c, cmd, fcm, extra) { ok, text ->
            ui.post {
                // En la barra, la respuesta corta (primera línea útil); completa en un aviso
                val body = text.lines().drop(1).joinToString(" ").trim()
                note = if (ok) "✔ " + body.ifEmpty { "conectado" } else "✘ sin Bluetooth"
                noteUntil = System.currentTimeMillis() + 12_000
                refresh()
                Toast.makeText(c, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refresh() {
        val s = CarPhoneWatch.lastSeen(c)
        val age = s?.let { System.currentTimeMillis() - it.optLong("ts") } ?: Long.MAX_VALUE
        val (dot, col) = when {
            age < 60_000 -> "●" to Color.rgb(80, 200, 120)
            age < 300_000 -> "●" to Color.rgb(240, 200, 60)
            else -> "●" to Color.rgb(230, 80, 70)
        }
        link.text = "$dot J6" + (s?.let { " ${it.optInt("bateria")}%" } ?: "")
        link.setTextColor(col)
        if (note != null && System.currentTimeMillis() < noteUntil) { sight.text = note; sight.setTextColor(Color.LTGRAY); return }
        note = null
        val fresh = age < 300_000
        when {
            !fresh -> { sight.text = "👁 ?"; sight.setTextColor(Color.GRAY) }
            s!!.optBoolean("lee") -> { sight.text = "👁 Veo bien"; sight.setTextColor(Color.rgb(80, 200, 120)) }
            s.optBoolean("tablero") -> { sight.text = "👁 Veo el tablero, no leo"; sight.setTextColor(Color.rgb(240, 200, 60)) }
            else -> { sight.text = "👁 No veo el tablero"; sight.setTextColor(Color.rgb(230, 80, 70)) }
        }
    }

    /** Muestra o mueve la barra a la altura [y] (justo bajo la ventanita) y actualiza los indicadores. */
    fun show(y: Int) {
        CarPhoneWatch.fast = true
        refresh()
        if (shown && !view.isAttachedToWindow && view.parent == null) shown = false
        val maxY = maxOf(0, c.resources.displayMetrics.heightPixels - heightPx)
        val ny = y.coerceIn(0, maxY)
        if (!shown) {
            params.y = ny
            runCatching { wm.addView(view, params); shown = true }.onFailure { Events.add("barra de cámara: ${it.message}") }
        } else if (params.y != ny) { params.y = ny; runCatching { wm.updateViewLayout(view, params) } }
    }

    fun hide() {
        CarPhoneWatch.fast = false
        if (shown) { runCatching { wm.removeView(view) }; shown = false }
    }
}
