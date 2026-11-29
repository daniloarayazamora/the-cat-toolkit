package cl.faith.thecat.minicat

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Pantalla única: pila con el % del auto, estado del cargador, interruptor (deslizando) y "Detener al X %". */
class MainActivity : Activity() {
    private lateinit var list: LinearLayout
    private var touching = false
    private var pending = false
    /** Comando enviado y aún sin confirmar: (encender?, hora). */
    private var sent: Pair<Boolean, Long>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        MiniService.start(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val scroll = ScrollView(this).apply { addView(list) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            }
            insets
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        Mini.listener = { runOnUiThread { render() } }
        Mini.refreshNow(this)
        render()
    }

    override fun onPause() { Mini.listener = null; super.onPause() }

    private fun render() {
        if (touching) { pending = true; return }
        list.removeAllViews()
        val d = resources.displayMetrics.density
        val now = System.currentTimeMillis()
        val st = Mini.last?.takeIf { it.fresh(now) }
        val soc = Mini.soc()

        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Mini Cat for Charge" },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply { text = "⚙"; textSize = 20f; setOnClickListener { settings() } })
        })

        list.addView(BatteryView(this).apply {
            this.soc = soc
            charging = st?.charging == true
            target = Mini.target(this@MainActivity)
            blink = soc != null && soc >= 99.5 && Mini.shared?.fullUnverified != false
            link = if (st != null) BatteryView.Link.WIFI else BatteryView.Link.NONE
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (12 * d).toInt() })
        Mini.eta(this)?.let { e -> list.addView(TextView(this).apply { textSize = 15f; gravity = Gravity.CENTER; text = e }) }
        if (soc == null) list.addView(TextView(this).apply {
            textSize = 14f; gravity = Gravity.CENTER
            text = if (Mini.sharedId(this@MainActivity) == null) "Falta el enlace del % (⚙)"
                else Mini.sharedError ?: "Esperando el % del teléfono del papá…"
        })

        // Estado e interruptor
        val s = sent?.takeIf { now - it.second < 20_000 && (st == null || st.switchOn != it.first) }
        if (s == null) sent = null
        list.addView(TextView(this).apply {
            textSize = 15f; gravity = Gravity.CENTER
            text = when {
                s != null -> if (s.first) "Encendiendo el cargador…" else "Apagando el cargador…"
                st == null -> "Cargador: " + (Mini.error ?: "leyendo…")
                st.charging -> "Cargando %.1f kW · %d A".fmt(st.powerKw, st.amps)
                else -> "Cargador " + (if (st.switchOn) "encendido · " else "apagado · ") + (Status.STATES[st.state] ?: st.state)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (16 * d).toInt() })
        list.addView(SlideSwitch(this).apply {
            checked = s?.first ?: (st?.switchOn == true)
            isEnabled = st != null && s == null
            onTouching = { t -> touching = t; if (!t && pending) { pending = false; post { render() } } }
            onToggle = { on ->
                sent = on to System.currentTimeMillis()
                Mini.command(this@MainActivity, on) { err ->
                    runOnUiThread {
                        if (err != null) { sent = null; Toast.makeText(this@MainActivity, "No se pudo: $err", Toast.LENGTH_SHORT).show() }
                        render()
                    }
                }
                post { render() }
            }
        }, LinearLayout.LayoutParams(resources.displayMetrics.widthPixels / 3, (56 * d).toInt()).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = (8 * d).toInt(); bottomMargin = (16 * d).toInt()
        })

        // Meta
        val cur = Mini.target(this)
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = "Detener al: " })
            for (t in listOf(0, 60, 70, 80, 90)) addView(Button(context).apply {
                text = if (t == 0) "no" else "$t%"
                alpha = if (t == cur) 1f else 0.5f
                setOnClickListener { Mini.setTarget(context, t); render() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        list.addView(TextView(this).apply {
            textSize = 13f; alpha = 0.7f; setPadding(0, (12 * d).toInt(), 0, 0)
            text = buildString {
                append("La corriente queda fija (la elige el papá).")
                Mini.shared?.let { sh ->
                    val min = (now - sh.atMs) / 60_000
                    append("\n% del teléfono del papá: hace ${if (min < 1) "menos de 1" else min} min")
                }
            }
        })
    }

    private fun settings() {
        val input = EditText(this).apply { hint = "Enlace de Drive del %"; setText(Mini.sharedId(this@MainActivity)?.let { "https://drive.google.com/file/d/$it/view" } ?: "") }
        AlertDialog.Builder(this)
            .setTitle("Enlace del % del auto")
            .setMessage("Pega el enlace que copia el teléfono del papá (☰ → Google → Copiar enlace para Mini Cat).")
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                val ok = Mini.setSharedLink(this, input.text.toString())
                Toast.makeText(this, if (ok) "Guardado" else "Ese enlace no sirve", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
