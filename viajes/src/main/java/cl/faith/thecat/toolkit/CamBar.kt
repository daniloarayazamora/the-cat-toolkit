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
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Barrita flotante bajo la ventanita de Manejo, para el Sidekick (el teléfono del techo), rehecha el 3-dic:
 *  Ícono de Bluetooth: azul si se vio el Sidekick por Bluetooth hace menos de 2 min, gris si no (4-dic, pedido del usuario:
 *  la antena 📶 no se entendía).
 *  📱 pila del Sidekick (⚡ cargando, ⚠ ≤ 20 % sin cargar), 🔋 batería leída en el tablero y ⚡ la última potencia del anillo enviada a ABRP (llegan en el anuncio Bluetooth); "--" si no está leyendo.
 *  Botones: 🗣 verboso 5 min y ▶/⏹ empezar o terminar el viaje a mano (en el Moto y en el Sidekick).
 */
@SuppressLint("SetTextI18n")
class CamBar(private val c: Context, private val onDrag: ((y: Int, fin: Boolean) -> Unit)? = null) {
    private val wm = c.getSystemService(WindowManager::class.java)
    private val d = c.resources.displayMetrics.density
    val heightPx = (46 * d).toInt()
    private val ui = Handler(Looper.getMainLooper())

    private fun label(size: Float) = TextView(c).apply {
        textSize = size; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER_VERTICAL; includeFontPadding = false
        setTextColor(Color.WHITE); maxLines = 1
    }
    private val antenna = android.widget.ImageView(c).apply {
        setImageResource(R.drawable.ic_bluetooth); scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        val p = (9 * d).toInt(); setPadding(p, p, p, p)
    }
    // La letra se achica sola si no cabe (4-dic: en el Moto se cortaba "km/h"), en la ventanita y en la pantalla principal
    private val dash = label(16f).apply { setAutoSizeTextTypeUniformWithConfiguration(9, 16, 1, android.util.TypedValue.COMPLEX_UNIT_SP) }
    private fun button(t: String, f: () -> Unit) = TextView(c).apply {
        text = t; textSize = 20f; gravity = Gravity.CENTER
        background = GradientDrawable().apply { cornerRadius = 10 * d; setColor(Color.argb(255, 55, 55, 55)) }
        setOnClickListener { f() }
    }
    // 12-dic (pedido del usuario): verde = el Sidekick está leyendo el tablero; rojo parpadeante = enlazado pero no lee
    // (se cayó del soporte, algo lo tapa…); gris = sin enlace (no se sabe)
    private val dot = object : android.view.View(c) {
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        var color = Color.GRAY
        override fun onDraw(cv: android.graphics.Canvas) { p.color = color; cv.drawCircle(width / 2f, height / 2f, minOf(width, height) * 0.32f, p) }
    }
    private val blink = android.animation.ObjectAnimator.ofFloat(dot, "alpha", 1f, 0.15f).apply {
        duration = 500; repeatMode = android.animation.ValueAnimator.REVERSE; repeatCount = android.animation.ValueAnimator.INFINITE
    }
    private var note: String? = null
    private var noteUntil = 0L
    private val tripBtn = button("⏹") { trip() }

    private val view = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(Color.argb(225, 20, 20, 20)) }
        val p = (8 * d).toInt(); setPadding(p / 2, p / 2, p / 2, p / 2)
        val bw = (44 * d).toInt(); val m = (4 * d).toInt()
        addView(antenna, LinearLayout.LayoutParams(bw, -1))
        addView(dot, LinearLayout.LayoutParams((26 * d).toInt(), -1))
        addView(dash, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = (6 * d).toInt() })
        addView(button("🗣") { order("verboso", JSONObject().put("arg", "5"), "verboso 5 min") }, LinearLayout.LayoutParams(bw, -1).apply { leftMargin = m })
        addView(tripBtn, LinearLayout.LayoutParams(bw, -1).apply { leftMargin = m })
    }

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, heightPx,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START; x = 0 }
    private var shown = false

    // 9-dic (el usuario no podía moverla): se arrastra desde el ícono o las cifras (los botones siguen siendo botones);
    // si la ventanita está, se mueven juntas
    init {
        if (onDrag != null) {
            var downY = 0f; var startY = 0; var moved = false
            val drag = android.view.View.OnTouchListener { _, e ->
                when (e.action) {
                    android.view.MotionEvent.ACTION_DOWN -> { downY = e.rawY; startY = params.y; moved = false }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dy = e.rawY - downY
                        if (kotlin.math.abs(dy) > 12 * d) moved = true
                        if (moved && shown) onDrag.invoke(startY + dy.toInt(), false)
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                        if (moved && shown) onDrag.invoke(params.y, true)
                }
                true
            }
            antenna.setOnTouchListener(drag); dash.setOnTouchListener(drag)
        }
    }

    /** Orden al Sidekick (Bluetooth primero, internet de respaldo); en la barra queda por dónde salió. */
    private fun order(type: String, extra: JSONObject, what: String) {
        note = "… $what"; noteUntil = System.currentTimeMillis() + 20_000; refresh()
        thread {
            val via = runCatching { Vigilancia.order(c, type, extra) }.getOrNull()
            ui.post {
                note = if (via != null) "✔ $what (por $via)" else "✘ $what: sin Bluetooth ni internet"
                noteUntil = System.currentTimeMillis() + 8_000
                refresh()
            }
        }
    }

    /** ▶/⏹: empieza o termina el viaje en el Moto y le dice al Sidekick que grabe o pare. */
    private fun trip() {
        if (Drive.active) { Drive.stop(c); order("camviaje", JSONObject().put("arg", "fin"), "viaje terminado") }
        else { Drive.start(c, manual = true); order("camviaje", JSONObject().put("arg", "inicio"), "viaje empezado") }
        refresh()
    }

    private fun refresh() {
        val st = status(c)
        antenna.setColorFilter(st.color)
        val linked = st.color == BT_BLUE
        dot.color = when { st.lee -> Color.rgb(46, 158, 68); linked -> Color.rgb(230, 50, 50); else -> Color.GRAY }
        dot.invalidate()
        if (linked && !st.lee) { if (!blink.isStarted) blink.start() } else { if (blink.isStarted) blink.cancel(); dot.alpha = 1f }
        tripBtn.text = if (Drive.active) "⏹" else "▶"
        if (note != null && System.currentTimeMillis() < noteUntil) { dash.text = note; dash.setTextColor(Color.LTGRAY); return }
        note = null
        dash.setTextColor(if (st.reading) Color.WHITE else Color.GRAY)
        // El % de la batería en gris si no es una lectura reciente, aunque el resto esté en blanco
        val i = st.dash.indexOf("🔋"); val j = st.dash.indexOf('%', i)
        dash.text = if (st.reading && !st.socOk && i >= 0 && j > i) android.text.SpannableString(st.dash).apply {
            setSpan(android.text.style.ForegroundColorSpan(Color.GRAY), i, j + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) } else st.dash
    }

    companion object {
        class Status(val color: Int, val dash: String, val reading: Boolean, val lee: Boolean = false, val socOk: Boolean = true)
        val BT_BLUE = Color.rgb(41, 121, 255)

        /** Ícono de Bluetooth del color del estado, para poner junto a un texto. */
        fun btIcon(c: Context, color: Int, sizePx: Int): android.graphics.drawable.Drawable =
            c.getDrawable(R.drawable.ic_bluetooth)!!.mutate().apply { setTint(color); setBounds(0, 0, sizePx, sizePx) }

        /** Antena (color), batería y velocidad leídas en el tablero ("--" si no está leyendo), del último anuncio Bluetooth. */
        fun status(c: Context): Status {
            val s = CarPhoneWatch.lastSeen(c)
            val age = s?.let { System.currentTimeMillis() - it.optLong("ts") } ?: Long.MAX_VALUE
            val color = if (age < 120_000) BT_BLUE else Color.GRAY
            // Solo vale lo de un anuncio reciente en que el Sidekick está leyendo los números del tablero
            val reading = s != null && age < 120_000 && s.optBoolean("lee")
            // 10-dic (pedido del usuario): la pila muestra la última lectura del tablero que llegó del Sidekick, aunque sea
            // vieja (en gris si no está leyendo ahora); "--" solo si nunca llegó ninguna
            // La más nueva entre la recibida por Bluetooth (ultima_soc) y la que ya guardaba el Moto de cada lectura del
            // Sidekick (sidekick_soc, la de salida y llegada de los viajes)
            val pr = c.getSharedPreferences("vigilancia", 0); val dp = Drive.prefs(c)
            val cand = listOfNotNull(
                pr.takeIf { it.contains("ultima_soc") }?.let { it.getLong("ultima_soc_ms", 0L) to it.getInt("ultima_soc", 0) },
                dp.takeIf { it.contains("sidekick_soc") }?.let { it.getLong("sidekick_ms", 0L) to it.getInt("sidekick_soc", 0) },
                s?.takeIf { it.has("tablero_soc") }?.let { it.optLong("tablero_ms") to it.optInt("tablero_soc") })
            // 10-dic: el mismo % de todos (Bateria), "≈" si es estimado; sin %, la última lectura que llegó
            val soc = Bateria.actual(c)?.let { if (it.bajo10 || it.pct < 0) "< 10" else (if (it.exacto) "" else "≈") + Math.round(it.pct) }
                ?: cand.maxByOrNull { it.first }?.second?.let { if (it < 0) "< 10" else "$it" } ?: "--"
            val vel = if (s != null && age < 120_000 && s.has("vel")) "${s.optInt("vel")}" else "--"
            // Pila del propio Sidekick (⚡ cargando; ⚠ bajo 20 % sin cargar: se apaga y deja de leer)
            val phone = if (s != null && age < 600_000) s.optInt("bateria").let { b ->
                "📱 $b %" + if (s.optBoolean("cargando")) "⚡" else if (b <= 20) "⚠" else "" } else "📱 --"
            // 7-dic (pedido del usuario): en vez de la velocidad, la última potencia del anillo que se mandó a ABRP
            val kw = Drive.abrpPowerKw?.takeIf { System.currentTimeMillis() - Drive.abrpPowerAt < 120_000 }
                ?.let { Math.round(it).toInt().let { k -> if (k < 0) "−${-k}" else "$k" } } ?: "--"
            // 17-dic (pedido del usuario): verde solo si lo que muestra la barrita es una lectura de verdad: manejando, la
            // batería tiene que ser una lectura aceptada de hace < 2 min y sin otra en duda; si no, luz roja y % en gris
            val socOk = if (Drive.active) Drive.lecturaReciente && !Drive.dudando else reading
            return Status(color, "$phone   🔋 $soc %   ⚡ $kw kW", reading || vel != "--", reading && socOk, socOk)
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

    /**
     * La misma barra dentro de una pantalla (4-dic, pedido del usuario: también en la principal, bajo el interruptor del
     * cargador). Se puede volver a agregar en cada render; [tick] la actualiza.
     */
    fun embedded(): android.view.View { refresh(); (view.parent as? android.view.ViewGroup)?.removeView(view); return view }
    fun tick() = refresh()

    fun hide() {
        CarPhoneWatch.fast = false
        if (shown) { runCatching { wm.removeView(view) }; shown = false }
    }
}
