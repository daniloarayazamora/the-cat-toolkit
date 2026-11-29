package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Ventana emergente de Android Auto con cuenta regresiva de [SECONDS] s:
 *  - al desconectarse: "¿Terminó el viaje?" — "Sí, terminé" o el tiempo cumplido → onEnd; "No, fue una falla" o si
 *    Android Auto vuelve → onGlitch;
 *  - al conectarse ([showStart]): "¿Empiezas un viaje?" — "Sí" o el tiempo cumplido → empieza; "No" → nada.
 * Sin permiso para mostrarse sobre otras apps, decide sola al cumplirse el tiempo.
 */
@SuppressLint("SetTextI18n", "StaticFieldLeak")
object TripEndPrompt {
    const val SECONDS = 15
    private val main = Handler(Looper.getMainLooper())
    private var view: LinearLayout? = null
    private var left = SECONDS
    private var onEnd: (() -> Unit)? = null
    private var onGlitch: (() -> Unit)? = null
    private var counter: TextView? = null
    private lateinit var app: Context
    private var texts = Texts.END

    private enum class Texts(val title: String, val auto: String, val no: String, val yes: String) {
        END("Se desconectó Android Auto\n¿Terminó el viaje?", "Termina solo en", "No, fue una falla", "Sí, terminé"),
        START("Se conectó Android Auto\n¿Empiezas un viaje?", "Empieza solo en", "No", "Sí, empezar"),
    }

    val showing get() = onEnd != null

    private val tick = object : Runnable {
        override fun run() {
            left--
            counter?.text = "${texts.auto} $left s"
            if (left <= 0) finish(ended = true) else main.postDelayed(this, 1_000)
        }
    }

    fun show(c: Context, onEnd: () -> Unit, onGlitch: () -> Unit) = open(c, Texts.END, onEnd, onGlitch)

    /** Al conectarse Android Auto: [onStart] con "Sí" o al cumplirse el tiempo; "No" no hace nada. */
    fun showStart(c: Context, onStart: () -> Unit) = open(c, Texts.START, onStart) {}

    /** Android Auto se desconectó antes de contestar "¿Empiezas un viaje?": no empezar. */
    fun cancelStart() = main.post { if (showing && texts == Texts.START) finish(ended = false) }

    private fun open(c: Context, t: Texts, onEnd: () -> Unit, onGlitch: () -> Unit) = main.post {
        if (showing) return@post
        texts = t
        app = c.applicationContext
        this.onEnd = onEnd; this.onGlitch = onGlitch
        left = SECONDS
        if (Settings.canDrawOverlays(app)) build()
        main.postDelayed(tick, 1_000)
    }

    /** Android Auto volvió: era una falla. */
    fun dismissAsGlitch() = main.post { if (showing && texts == Texts.END) finish(ended = false) }

    private fun finish(ended: Boolean) {
        main.removeCallbacks(tick)
        view?.let { v -> runCatching { app.getSystemService(WindowManager::class.java).removeView(v) } }
        view = null; counter = null
        val cb = if (ended) onEnd else onGlitch
        onEnd = null; onGlitch = null
        cb?.invoke()
    }

    private fun build() {
        val c = app
        val d = c.resources.displayMetrics.density
        val title = TextView(c).apply {
            text = texts.title; textSize = 20f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        val cnt = TextView(c).apply {
            text = "${texts.auto} $SECONDS s"; textSize = 15f; setTextColor(Color.LTGRAY); gravity = Gravity.CENTER
            setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
        }
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(c).apply { text = texts.no; isAllCaps = false; textSize = 16f; setOnClickListener { finish(ended = false) } },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(c).apply { text = texts.yes; isAllCaps = false; textSize = 16f; setOnClickListener { finish(ended = true) } },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        val v = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = 24 * d; setColor(Color.argb(240, 22, 22, 22)) }
            val p = (16 * d).toInt(); setPadding(p, p, p, p)
            addView(title); addView(cnt); addView(row)
        }
        val w = minOf((360 * d).toInt(), c.resources.displayMetrics.widthPixels - (16 * d).toInt())
        val params = WindowManager.LayoutParams(w, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.CENTER }
        runCatching { c.getSystemService(WindowManager::class.java).addView(v, params) }
            .onFailure { Events.add("aviso de Android Auto no se pudo mostrar: ${it.message}"); return }
        view = v; counter = cnt
    }
}
