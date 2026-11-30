package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Panel flotante "¿Con cuánto llegó el auto?" que aparece al bajarte (fin del viaje). Trae el % sugerido;
 * se corrige arrastrando el dedo sobre el número (izquierda/derecha) o con − / +; "📷 Leer tablero" lo lee con
 * la cámara ([ReadDashActivity]). Al confirmar queda como % de llegada ([Charger.setArrival]). Se cierra solo
 * a los 2 minutos sin tocarlo.
 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n", "StaticFieldLeak")
object ArrivalPanel {
    private const val TIMEOUT_MS = 2 * 60_000L
    private val main = Handler(Looper.getMainLooper())
    private var view: LinearLayout? = null
    private var number: TextView? = null
    private var value = 50
    private var tripId = 0L
    /** Modo salida: "¿Con cuánto sales?" (sugerencia al empezar el viaje); al confirmar es el % de salida. */
    @Volatile var departure = false; private set
    private var title: TextView? = null
    private lateinit var app: Context
    private val close = Runnable { hide() }

    val showing get() = view != null
    private var lp: WindowManager.LayoutParams? = null
    private var paused = false

    /** Se abre la cámara: el panel se aparta para que se vea la foto (no se pierde lo que tenía). */
    fun pauseForCamera() { main.post {
        val v = view ?: return@post
        main.removeCallbacks(close)
        runCatching { app.getSystemService(WindowManager::class.java).removeView(v) }
        paused = true
    } }

    /** Se cerró la cámara: si no se guardó una lectura, el panel vuelve. */
    fun resumeAfterCamera() { main.post {
        if (!paused) return@post
        paused = false
        val v = view ?: return@post
        runCatching { app.getSystemService(WindowManager::class.java).addView(v, lp) }.onFailure { view = null; return@post }
        render(); bumpTimeout()
    } }

    /** Con la carga en curso la lectura es la de ahora (la llegada se calcula hacia atrás con lo ya cargado). */
    private fun arrivalTitle() = if (Charger.chargingAtHomeNow()) "¿Cuánto marca el tablero ahora?" else "¿Con cuánto llegó el auto?"

    /** Al empezar un viaje: sugiere leer el % de salida (opcional). [estimated] = la estimación que queda si no. */
    fun showDeparture(c: Context, estimated: Int) { main.post {
        app = c.applicationContext
        if (!Settings.canDrawOverlays(app) || view != null) return@post
        departure = true
        value = estimated.coerceIn(0, 100)
        minutesToFull = null; range = null; fromCamera = false
        build()
        render()
        bumpTimeout()
    } }

    fun show(c: Context, suggested: Int, tripId: Long) { main.post {
        app = c.applicationContext
        if (!Settings.canDrawOverlays(app)) return@post
        departure = false
        title?.text = arrivalTitle()
        this.tripId = tripId
        value = suggested.coerceIn(0, 100)
        minutesToFull = null; range = null; fromCamera = false
        if (view == null) build()
        render()
        bumpTimeout()
    } }

    /** Minutos para llenarse que mostró el tablero (el auto está cargando); null si no. */
    private var minutesToFull: Int? = null
    private var info: TextView? = null

    /** Lo llama la lectura con cámara: % y, si el auto está cargando, los minutos que faltan. */
    private var range: Int? = null
    private var fromCamera = false
    fun setReading(c: Context, v: Int, minutes: Int?, range: Int? = null) {
        main.post {
            if (!::app.isInitialized) app = c.applicationContext
            value = v.coerceIn(0, 100); minutesToFull = minutes; this.range = range; fromCamera = true
            // La lectura de la cámara (3 iguales) se guarda al tiro, aunque no toques ✔ o el panel se haya cerrado
            commit(app)
        }
    }

    /** Guarda el % del panel: lectura cargando (con minutos) o % de llegada. */
    private fun commit(c: Context) {
        if (departure) {
            Drive.setStartSoc(value)
            Events.add("% de salida leído: $value %")
            Toast.makeText(c, "Salida: $value %", Toast.LENGTH_SHORT).show()
            hide(); return
        }
        val m = minutesToFull
        // Cargando: el tablero dio el tiempo, o es otra lectura de una carga fuera que ya está en curso
        val charging = m != null || (fromCamera && Charger.external(c)?.showing(System.currentTimeMillis()) == true)
        if (charging) Charger.setChargingReading(c, value, m, range) else {
            Charger.setArrival(c, value, tripId); if (fromCamera) Charger.learnKmPerPct(c, value, range)
        }
        Toast.makeText(c, if (charging) "Auto: $value %, cargando" else "Guardado: $value %", Toast.LENGTH_SHORT).show()
        hide()
    }

    fun hide() { main.post {
        main.removeCallbacks(close); paused = false
        view?.let { v -> runCatching { app.getSystemService(WindowManager::class.java).removeView(v) } }
        view = null; number = null; info = null; title = null; departure = false
    } }

    private fun bumpTimeout() { main.removeCallbacks(close); main.postDelayed(close, TIMEOUT_MS) }

    private fun render() {
        info?.text = minutesToFull?.let { m ->
            val at = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(System.currentTimeMillis() + m * 60_000L))
            "⚡ Cargando: lleno en " + (if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min") + " (a las $at)"
        } ?: ""
        info?.visibility = if (minutesToFull != null) android.view.View.VISIBLE else android.view.View.GONE
        number?.text = "$value %"
        number?.setTextColor(when { value <= 20 -> Color.rgb(255, 110, 90); value <= 40 -> Color.rgb(255, 200, 80); else -> Color.rgb(120, 220, 130) })
    }

    private fun build() {
        val c = app
        val d = c.resources.displayMetrics.density
        fun btn(t: String, size: Float = 22f, onClick: () -> Unit) = Button(c).apply {
            text = t; textSize = size; isAllCaps = false; setOnClickListener { bumpTimeout(); onClick() }
        }
        val title = TextView(c).apply {
            text = if (departure) "¿Con cuánto sales? (opcional)" else arrivalTitle()
            textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        this.title = title
        val num = TextView(c).apply {
            textSize = 52f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false
        }
        // Arrastrar el dedo hacia arriba (sube) o abajo (baja); de lado también sirve. Recorrer ~70 % del alto de la
        // pantalla equivale a 100 %, así que desde el centro se alcanza casi todo el rango.
        val pxPerPct = c.resources.displayMetrics.heightPixels * 0.7f / 100
        var startX = 0f; var startY = 0f; var startV = 0
        num.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { startX = e.rawX; startY = e.rawY; startV = value }
                MotionEvent.ACTION_MOVE -> {
                    val delta = (e.rawX - startX) - (e.rawY - startY)
                    val v = (startV + (delta / pxPerPct).toInt()).coerceIn(0, 100)
                    if (v != value) { value = v; render(); num.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) }
                }
                MotionEvent.ACTION_UP -> bumpTimeout()
            }
            true
        }
        val inf = TextView(c).apply { textSize = 15f; setTextColor(Color.rgb(255, 210, 90)); gravity = Gravity.CENTER }
        val hint = TextView(c).apply {
            text = "arrastra el número hacia arriba o abajo ↕"; textSize = 12f; setTextColor(Color.GRAY); gravity = Gravity.CENTER
        }
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(btn("−", 28f) { value = (value - 1).coerceAtLeast(0); render() }, LinearLayout.LayoutParams((64 * d).toInt(), -2))
            addView(num, LinearLayout.LayoutParams(0, -2, 1f))
            addView(btn("+", 28f) { value = (value + 1).coerceAtMost(100); render() }, LinearLayout.LayoutParams((64 * d).toInt(), -2))
        }
        val actions = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("✕", 18f) { hide() }, LinearLayout.LayoutParams((56 * d).toInt(), -2))
            addView(btn("📷 Leer tablero", 16f) {
                pauseForCamera()
                c.startActivity(Intent(c, ReadDashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(btn("✔ Listo", 18f) { commit(c) }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val v = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = 24 * d; setColor(Color.argb(240, 22, 22, 22)) }
            val p = (14 * d).toInt(); setPadding(p, p, p, p)
            addView(title); addView(row); addView(inf); addView(hint); addView(actions)
        }
        val w = minOf((360 * d).toInt(), c.resources.displayMetrics.widthPixels - (16 * d).toInt())
        val params = WindowManager.LayoutParams(w, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.CENTER
            flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        }
        runCatching { c.getSystemService(WindowManager::class.java).addView(v, params) }.onFailure { return }
        view = v; number = num; info = inf; lp = params
    }
}
