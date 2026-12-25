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

/** Menú ☰ → Domótica (25-dic, antes "Cargador"): enchufes, reloj de la secadora ([Secadora]) y el cargador: estado completo, Iniciar/Detener, corriente y "Detener al X %" (antes en la pantalla principal). */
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

    /** Pausas (4-dic): detener ahora y reanudar sola después de 15 min … 3 h, o los minutos que escribas. */
    private fun pauseControls() {
        val until = ChargePause.until(this)
        if (until != null) {
            list.addView(TextView(this).apply {
                textSize = 16f; setTypeface(typeface, Typeface.BOLD); setPadding(0, 12, 0, 4)
                text = "⏸ En pausa hasta las " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(until)) +
                    " (se reanuda sola)"
            })
            list.addView(Button(this).apply {
                isAllCaps = false; text = "▶ Reanudar ahora"
                setOnClickListener {
                    ChargePause.cancel(context); Enchufes.cancel(context)
                    Charger.command(context, 18, "true") { err -> runOnUiThread { Toast.makeText(context, err?.let { "No se pudo: $it" } ?: "Carga reanudada", Toast.LENGTH_SHORT).show(); render() } }
                }
            })
        }
        fun pause(min: Int) {
            if (min !in 1..24 * 60) { Toast.makeText(this, "Entre 1 y 1440 minutos", Toast.LENGTH_SHORT).show(); return }
            ChargePause.start(this, min) { err ->
                runOnUiThread {
                    Toast.makeText(this, err?.let { "No se pudo: $it" } ?: "Pausa de ${label(min)}", Toast.LENGTH_SHORT).show(); render()
                }
            }
        }
        list.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = if (until != null) "Otra: " else "Pausa: " })
            for (m in listOf(15, 30, 60, 120, 180)) addView(Button(context).apply {
                oneLine()
                isAllCaps = false; text = label(m); setOnClickListener { pause(m) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        list.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            val field = android.widget.EditText(context).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "minutos"; textSize = 15f
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                setOnFocusChangeListener { _, f -> typing = f }
            }
            addView(field, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply {
                isAllCaps = false; text = "⏸ Pausar"
                setOnClickListener {
                    val m = field.text.toString().toIntOrNull()
                    typing = false
                    if (m == null) Toast.makeText(context, "Escribe los minutos", Toast.LENGTH_SHORT).show() else pause(m)
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    /**
     * Botón de una fila de opciones en una sola línea (4-dic: "10 A" en negrita, "15 min" y "60 %" se partían en dos):
     * letra de 14 sp, que cabe en los 5 botones de la fila.
     */
    private fun Button.oneLine() {
        isAllCaps = false; maxLines = 1; minWidth = 0; minimumWidth = 0
        val p = (4 * resources.displayMetrics.density).toInt(); setPadding(p, paddingTop, p, paddingBottom)
        textSize = 14f
    }

    private fun label(min: Int) = if (min < 60) "$min min" else if (min % 60 == 0) "${min / 60} h" else "${min / 60} h ${min % 60} min"

    /** Escribiendo los minutos de una pausa: la lectura de cada 30 s no rehace la pantalla (se perdería lo escrito). */
    private var typing = false

    private fun render() {
        if (typing) return
        list.removeAllViews()
        if (!Charger.configured(this)) { list.addView(TextView(this).apply { textSize = 16f; text = "Cargador no configurado" }); return }
        val st = Charger.last
        val soc = Bateria.pct(this)
        // Un círculo por enchufe medidor, como en la principal (verde: en uso)
        Enchufes.load(this)
        if (Enchufes.plugs.isNotEmpty() && Charger.onWifi(this)) list.addView(EnchufesDot(this, Enchufes.plugs) { Enchufes.askToggle(this, it) { render() } }, LinearLayout.LayoutParams(-1, -2)
            .apply { topMargin = (12 * resources.displayMetrics.density).toInt() })
        // 25-dic: reloj de la secadora (lectura de su pantalla o a mano)
        if (Secadora.plug() != null) Secadora.bloque(this, list, { typing = it }) { render() }
        // La misma pila de la pantalla principal; tocarla vuelve a la principal
        list.addView(BatteryView(this).apply {
            PilaImagen.configure(this@ChargerActivity, this, live = true)
            isClickable = true
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (12 * resources.displayMetrics.density).toInt() })
        // 10-dic (12-dic: desde la principal): la pila es una estimación y hay una lectura del tablero: botón para usarla como % de todos
        if (Bateria.actual(this)?.exacto != true && !Drive.active) PilaImagen.ultimaLectura(this)?.let { l ->
            list.addView(Button(this).apply {
                isAllCaps = false; textSize = 16f; text = "🔋 Usar la lectura del " + l
                setOnClickListener { Toast.makeText(this@ChargerActivity, Vigilancia.syncFromSidekick(this@ChargerActivity), Toast.LENGTH_LONG).show(); list.postDelayed({ render() }, 300) }
            }, LinearLayout.LayoutParams(-1, -2))
        }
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
            addView(Button(context).apply { text = "Iniciar"; setOnClickListener { ChargePause.cancel(context); Enchufes.cancel(context); cmd(18, "true", "Carga iniciada"); render() } },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply { text = "Detener"; setOnClickListener { ChargePause.cancel(context); Enchufes.cancel(context); cmd(18, "false", "Carga detenida"); render() } },
                LinearLayout.LayoutParams(0, -2, 1f))
        })
        pauseControls()
        // Corriente en botones (4-dic, pedido del usuario): la activa resaltada. El equipo acepta 6, 8, 10, 13 y 16 A
        // (probado: los valores intermedios los baja al escalón anterior)
        val safe = Charger.safeAmps(this)
        val curAmps = st?.takeIf { it.fresh() }?.amps
        list.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = "Corriente: " })
            for (a in Charger.AMP_STEPS) addView(Button(context).apply {
                oneLine()
                isAllCaps = false; text = "$a A"
                alpha = if (a == curAmps) 1f else 0.5f
                if (a == curAmps) setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    when {
                        a == curAmps -> {}
                        a <= safe -> cmd(4, "$a", "Corriente: $a A")
                        else -> AlertDialog.Builder(this@ChargerActivity)
                            .setTitle("¿Subir a $a A?")
                            .setMessage("En esta casa el automático corta cargando a 10 A y el enchufe se calienta. " +
                                "Usa $a A solo en un circuito preparado para eso.")
                            .setPositiveButton("Subir a $a A") { _, _ -> cmd(4, "$a", "Corriente: $a A") }
                            .setNegativeButton("Cancelar", null)
                            .show()
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        val targets = listOf(0, 60, 70, 80, 90)
        val cur = Charger.target(this)
        list.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = "Detener al: " })
            for (t in targets) addView(Button(context).apply {
                oneLine()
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
        // 25-dic: respaldo de la casa, nube de Tuya, consumo de hoy y tele
        Domotica.bloque(this, list)
    }
}
