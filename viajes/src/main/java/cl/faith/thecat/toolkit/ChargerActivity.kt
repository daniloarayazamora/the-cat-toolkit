package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Menú ☰ → Cargador: estado completo, Iniciar/Detener, corriente y "Detener al X %" (antes en la pantalla principal). */
class ChargerActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        Charger.listener = { runOnUiThread { render() } }
        Charger.refreshNow(this)
        render()
    }

    override fun onPause() { Charger.listener = null; super.onPause() }

    private fun render() {
        list.removeAllViews()
        if (!Charger.configured(this)) { list.addView(TextView(this).apply { textSize = 16f; text = "Cargador no configurado" }); return }
        val st = Charger.last
        val soc = Charger.estimatedSoc
        // La misma pila de la pantalla principal; tocarla vuelve a la principal
        val ext = Charger.external(this)?.takeIf { it.showing(System.currentTimeMillis()) }
        list.addView(BatteryView(this).apply {
            this.soc = soc ?: ext?.socAt(System.currentTimeMillis())
            charging = (st != null && st.fresh() && st.charging) || ext != null
            target = Charger.target(this@ChargerActivity)
            blink = soc != null && Charger.fullUnverified(this@ChargerActivity)
            exact = soc != null && Charger.socExact(this@ChargerActivity)
            base = if (soc != null) Charger.chargeBase(this@ChargerActivity) else null
            kwhPerPct = Charger.BATTERY_KWH / 100
            ChargeSummary.from(this@ChargerActivity).let { fullAt = it.fullAtText(); fullAtPct = it.goal }
            isClickable = true
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (12 * resources.displayMetrics.density).toInt() })
        ChargeSummary.from(this).takeIf { it.fullAtMs == null }?.eta?.let { e -> list.addView(TextView(this).apply { textSize = 15f; gravity = android.view.Gravity.CENTER; text = e }) }
        list.addView(TextView(this).apply { textSize = 18f; setTypeface(typeface, Typeface.BOLD); text = "Cargador"; setPadding(0, 16, 0, 0) })
        list.addView(TextView(this).apply {
            textSize = 15f
            text = buildString {
                val fresh = st != null && st.fresh()
                if (st == null) append(Charger.lastError ?: "Leyendo…")
                else if (!fresh) {
                    // Sin conexión: no se sabe si carga, se asume que no (no mostrar el último estado como actual)
                    append("Sin conexión con el cargador: se asume que no está cargando")
                    append("\nÚltimo dato: " + java.text.SimpleDateFormat("dd-MM HH:mm", java.util.Locale.US).format(java.util.Date(st.atMs)))
                    Charger.lastError?.let { append("\n⚠ $it") }
                } else {
                    append((ChargerStatus.STATES[st.state] ?: st.state).replaceFirstChar { it.uppercase() })
                    if (st.cloud) append(" · ☁ por la nube de Tuya")
                    if (st.charging) append(String.format(java.util.Locale("es", "CL"), " · %.1f kW", st.powerKw))
                    append(" · ${st.amps} A · ${st.tempC} °C")
                    append(String.format(java.util.Locale("es", "CL"), "\nEsta carga: %.2f kWh", Charger.sessionKwh(this@ChargerActivity)))
                    Charger.phase?.let { append(String.format(java.util.Locale("es", "CL"), "\nVoltaje: %.0f V · %.1f A · %d W", it.volts, it.amps, it.watts)) }
                    Charger.lastError?.let { append("\n⚠ $it") }
                }
                if (soc != null) {
                    append(String.format(java.util.Locale("es", "CL"), "\nPartió de ${Charger.arrivalSoc(this@ChargerActivity)} %%, +%.1f kWh", Charger.deliveredKwh(this@ChargerActivity)))
                } else append("\n\n% del auto: indícalo con 🔋 o leyendo el tablero")
            }
        })

        fun cmd(dp: Int, v: String, label: String) = Charger.command(this, dp, v) { err ->
            runOnUiThread { Toast.makeText(this, err?.let { "No se pudo: $it" } ?: label, Toast.LENGTH_SHORT).show() }
        }
        list.addView(LinearLayout(this).apply {
            addView(Button(context).apply { text = "Iniciar"; setOnClickListener { cmd(18, "true", "Carga iniciada") } },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply { text = "Detener"; setOnClickListener { cmd(18, "false", "Carga detenida") } },
                LinearLayout.LayoutParams(0, -2, 1f))
        })
        val safe = Charger.safeAmps(this)
        list.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = "Corriente: ${st?.amps ?: "—"} A  " })
            // El equipo acepta 6, 8, 10, 13 y 16 A (probado: los valores intermedios los baja al escalón anterior)
            val steps = Charger.AMP_STEPS
            addView(Button(context).apply { text = "−"; setOnClickListener {
                val a = steps.lastOrNull { it < (st?.amps ?: 10) }
                if (a != null) cmd(4, "$a", "Corriente: $a A")
                else Toast.makeText(context, "Mínimo ${steps.first()} A", Toast.LENGTH_SHORT).show() } })
            addView(Button(context).apply { text = "+"; setOnClickListener {
                val a = steps.firstOrNull { it > (st?.amps ?: 10) }
                when {
                    a == null -> Toast.makeText(context, "Máximo ${steps.last()} A (límite del cargador)", Toast.LENGTH_SHORT).show()
                    a <= safe -> cmd(4, "$a", "Corriente: $a A")
                    else -> AlertDialog.Builder(this@ChargerActivity)
                        .setTitle("¿Subir a $a A?")
                        .setMessage("En esta casa el automático corta cargando a 10 A y el enchufe se calienta. " +
                            "Usa $a A solo en un circuito preparado para eso.")
                        .setPositiveButton("Subir a $a A") { _, _ -> cmd(4, "$a", "Corriente: $a A") }
                        .setNegativeButton("Cancelar", null)
                        .show()
                } } })
        })
        val targets = listOf(0, 60, 70, 80, 90)
        val cur = Charger.target(this)
        list.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = "Detener al: " })
            for (t in targets) addView(Button(context).apply {
                text = if (t == 0) "no" else "$t%"
                alpha = if (t == cur) 1f else 0.5f
                setOnClickListener { Charger.setTarget(context, t); render() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        // Historial de cargas (4-dic: salió del menú ☰ y vive aquí)
        list.addView(Button(this).apply {
            isAllCaps = false; textSize = 17f; text = "📋 Cargas"
            setOnClickListener { startActivity(android.content.Intent(this@ChargerActivity, ChargesActivity::class.java)) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (24 * resources.displayMetrics.density).toInt() })
    }
}
