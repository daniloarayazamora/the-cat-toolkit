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
        if (intent?.getBooleanExtra(EXTRA_ASK_SOC, false) == true) scroll.post { socDialog() }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_ASK_SOC, false)) list.post { socDialog() }
    }

    /** Viajes en el auto: pide los permisos de a uno (Android obliga a pedir "todo el tiempo" aparte). */
    private fun tripsToggle(on: Boolean) {
        if (!on) { Trips.setEnabled(this, false); render(); return }
        val missing = Trips.permissions().filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        when {
            missing.isNotEmpty() -> requestPermissions(missing.toTypedArray(), REQ_TRIPS)
            !Trips.hasPermissions(this) -> AlertDialog.Builder(this).setTitle("Ubicación todo el tiempo")
                .setMessage("Para medir los km del viaje con la pantalla apagada, en la siguiente pantalla elige " +
                    "\"Permitir todo el tiempo\". Mini Cat solo usa el GPS mientras vas en un vehículo.")
                .setPositiveButton("Continuar") { _, _ -> requestPermissions(arrayOf(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_TRIPS) }
                .setNegativeButton("Cancelar", null).show()
            Trips.driver(this) == null -> {
                val input = EditText(this).apply { setText(Trips.deviceName(this@MainActivity) ?: ""); hint = "Tu nombre" }
                AlertDialog.Builder(this).setTitle("¿Cómo te llamas?")
                    .setMessage("Así el teléfono principal sabe de quién es cada viaje.")
                    .setView(input)
                    .setPositiveButton("Listo") { _, _ ->
                        val n = input.text.toString().trim()
                        if (n.isEmpty()) Toast.makeText(this, "Escribe tu nombre", Toast.LENGTH_SHORT).show()
                        else { Trips.setDriver(this, n); tripsToggle(true) }
                    }.setNegativeButton("Cancelar", null).show()
            }
            else -> { Trips.setEnabled(this, true); MiniService.start(this); render() }
        }
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        if (rc == REQ_TRIPS && r.isNotEmpty() && r.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED }) tripsToggle(true)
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
        if (!Mini.paired(this)) { pairingCard(); return }

        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Mini Cat for Charge" },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply { text = "⚙"; textSize = 20f; setOnClickListener { settings() } })
        })

        Update.available?.let { u -> list.addView(Button(this).apply {
            isAllCaps = false; textSize = 16f
            text = "⬆ Hay una versión nueva (${u.name}): descargar"
            setOnClickListener { startActivity(Update.updateIntent(this@MainActivity)) }
        }) }
        // Un círculo por enchufe medidor, con su nombre (verde: en uso)
        if (Enchufes.plugs.isNotEmpty() && Mini.onWifi(this)) list.addView(EnchufesDot(this, Enchufes.plugs) { Enchufes.askToggle(this, it) { render() } }, LinearLayout.LayoutParams(-1, -2)
            .apply { topMargin = (12 * d).toInt() })
        // 25-dic: reloj de la secadora (lectura de su pantalla o a mano), como en Domótica del Toolkit
        if (Secadora.plug() != null && Mini.onWifi(this)) Secadora.bloque(this, list, { touching = it }) { render() }
        // 25-dic: respaldo de la casa y consumo de hoy (informe del teléfono de la casa cada 10 min, por el Wi-Fi)
        getSharedPreferences("casa", MODE_PRIVATE).getString("enchufes", null)?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }?.let { e ->
            val mudo = (now - e.optLong("recibido")) / 60_000L
            list.addView(TextView(this).apply {
                textSize = 14f; alpha = 0.8f
                text = buildString {
                    append(if (mudo < 30) "🏠 Respaldo de la casa funcionando" else "⚠ Sin noticias del teléfono de la casa hace $mudo min")
                    if (e.optString("nube") == "vencida") append(" · ☁ nube de Tuya vencida")
                    if (e.optString("pc") == "apagado") append("\n🖥 PC apagado: la casa hace su trabajo")
                    e.optJSONObject("kwh")?.takeIf { e.optString("dia") == java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()) }?.let { k ->
                        append(String.format(java.util.Locale("es", "CL"), "\n⚡ Hoy: secadora %.2f kWh · cocina %.2f kWh", k.optDouble("secadora", 0.0), k.optDouble("cocina", 0.0)))
                    }
                }
            })
        }
        list.addView(BatteryView(this).apply {
            this.soc = soc
            charging = st?.charging == true
            target = Mini.target(this@MainActivity)
            blink = soc != null && soc >= 99.5 && Mini.shared?.fullUnverified != false
            exact = soc != null && Mini.exact()
            link = if (st != null) BatteryView.Link.WIFI else BatteryView.Link.NONE
            Mini.decorate(this@MainActivity, this)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (12 * d).toInt() })
        // La hora de llenado va en la pila; aquí nada más
        if (Mini.fullAt(this) == null) Mini.eta(this)?.let { e -> list.addView(TextView(this).apply { textSize = 15f; gravity = Gravity.CENTER; text = e }) }
        if (soc == null) list.addView(TextView(this).apply {
            textSize = 14f; gravity = Gravity.CENTER
            text = if (Mini.sharedId(this@MainActivity) == null) "Falta el enlace del % (⚙)"
                else Mini.sharedError ?: "Esperando el % del teléfono principal…"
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
                Mini.cancelPause(this@MainActivity); Enchufes.cancel(this@MainActivity)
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

        ampsRow(st)
        pauseControls()

        // Viajes en el auto: para estimar con cuánto llega aunque nadie lea el tablero
        val tripsOn = Trips.enabled(this) && Trips.hasPermissions(this)
        list.addView(Button(this).apply {
            isAllCaps = false; textSize = 14f
            text = if (tripsOn) "🚗 Registrando los viajes de " + (Trips.driver(context) ?: "este teléfono") + " (tocar para apagar)"
                else "🚗 Registrar mis viajes en el auto"
            setOnClickListener { tripsToggle(!tripsOn) }
        })
        if (tripsOn) Trips.lastTrips(this).takeIf { it.isNotEmpty() }?.let { ts ->
            list.addView(TextView(this).apply {
                textSize = 12f; setTextColor(android.graphics.Color.GRAY)
                val f = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US)
                text = "Últimos viajes: " + ts.joinToString(" · ") { f.format(java.util.Date(it.startMs)) + " " + "%.1f km".fmt(it.km) }
            })
        }

        // El % del auto lo puede indicar quien lo enchufa (se le manda al Moto)
        list.addView(Button(this).apply {
            isAllCaps = false; textSize = 16f
            text = if (soc == null) "✎ ¿Cuánto % marca el tablero?" else "✎ Corregir el % del auto"
            setOnClickListener { socDialog() }
        })

        // Meta
        val cur = Mini.target(this)
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = "Detener al: " })
            for (t in listOf(0, 60, 70, 80, 90)) addView(Button(context).apply {
                oneLine()
                text = if (t == 0) "no" else "$t%"
                alpha = if (t == cur) 1f else 0.5f
                setOnClickListener { Mini.setTarget(context, t); render() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        list.addView(TextView(this).apply {
            textSize = 13f; alpha = 0.7f; setPadding(0, (12 * d).toInt(), 0, 0)
            text = buildString {
                Mini.shared?.let { sh ->
                    val min = (now - sh.atMs) / 60_000
                    append("% del teléfono principal: hace ${if (min < 1) "menos de 1" else min} min")
                }
            }
        })
    }

    private fun toast(err: String?, ok: String) = runOnUiThread {
        Toast.makeText(this, err?.let { "No se pudo: $it" } ?: ok, Toast.LENGTH_SHORT).show(); render()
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

    /** Corriente en botones, la activa resaltada (4-dic, como en el Toolkit); sobre 10 A pide confirmar. */
    private fun ampsRow(st: Status?) {
        val cur = st?.amps
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = "Corriente: " })
            for (a in Mini.AMP_STEPS) addView(Button(context).apply {
                oneLine()
                isAllCaps = false; text = "$a A"
                alpha = if (a == cur) 1f else 0.5f
                if (a == cur) setTypeface(typeface, Typeface.BOLD)
                isEnabled = st != null
                setOnClickListener {
                    when {
                        a == cur -> {}
                        a <= Mini.SAFE_AMPS -> Mini.setAmps(context, a) { toast(it, "Corriente: $a A") }
                        else -> AlertDialog.Builder(this@MainActivity)
                            .setTitle("¿Subir a $a A?")
                            .setMessage("En la casa el automático corta cargando sobre 10 A y el enchufe se calienta. " +
                                "Usa $a A solo en un circuito preparado para eso.")
                            .setPositiveButton("Subir a $a A") { _, _ -> Mini.setAmps(context, a) { toast(it, "Corriente: $a A") } }
                            .setNegativeButton("Cancelar", null).show()
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    /** Pausas: detener ya y reanudar sola en 15 min … 3 h o los minutos que escribas (4-dic, como en el Toolkit). */
    private fun pauseControls() {
        val until = Mini.pauseUntil(this)
        if (until != null) {
            list.addView(TextView(this).apply {
                textSize = 16f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER; setPadding(0, 12, 0, 4)
                text = "⏸ En pausa hasta las " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(until)) + " (se reanuda sola)"
            })
            list.addView(Button(this).apply {
                isAllCaps = false; text = "▶ Reanudar ahora"
                setOnClickListener { Mini.cancelPause(context); Enchufes.cancel(context); Mini.command(context, true) { toast(it, "Carga reanudada") } }
            })
        }
        fun label(m: Int) = if (m < 60) "$m min" else if (m % 60 == 0) "${m / 60} h" else "${m / 60} h ${m % 60} min"
        fun pause(m: Int) {
            if (m !in 1..24 * 60) { Toast.makeText(this, "Entre 1 y 1440 minutos", Toast.LENGTH_SHORT).show(); return }
            Mini.pause(this, m) { toast(it, "Pausa de ${label(m)}") }
        }
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { textSize = 15f; text = if (until != null) "Otra: " else "Pausa: " })
            for (m in listOf(15, 30, 60, 120, 180)) addView(Button(context).apply {
                oneLine()
                isAllCaps = false; text = label(m); setOnClickListener { pause(m) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            val field = EditText(context).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "minutos"; textSize = 15f
                setOnFocusChangeListener { _, f -> touching = f; if (!f && pending) { pending = false; post { render() } } }
            }
            addView(field, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply {
                isAllCaps = false; text = "⏸ Pausar"
                setOnClickListener {
                    val m = field.text.toString().toIntOrNull()
                    touching = false
                    if (m == null) Toast.makeText(context, "Escribe los minutos", Toast.LENGTH_SHORT).show() else pause(m)
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    /** Sin vincular: explica y abre el lector de QR. */
    private fun pairingCard() {
        val d = resources.displayMetrics.density
        list.addView(TextView(this).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Mini Cat for Charge" })
        list.addView(TextView(this).apply {
            textSize = 16f; setPadding(0, (16 * d).toInt(), 0, (16 * d).toInt())
            text = "Para usar Mini Cat hay que vincularla una vez con el teléfono principal (el que tiene The Cat Toolkit):\n\n" +
                "1. En el teléfono principal abre The Cat Toolkit → ☰ → Vincular Mini Cat (QR).\n" +
                "2. Aquí toca \"Escanear QR\" y apunta a ese código.\n\n" +
                "Después Mini Cat funciona sola con el Wi‑Fi de la casa."
        })
        list.addView(Button(this).apply { text = "📷 Escanear QR"; textSize = 18f; isAllCaps = false; setOnClickListener { scan() } })
    }

    private fun scan() {
        val opts = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE).build()
        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(this, opts).startScan()
            .addOnSuccessListener { code ->
                val err = Mini.pair(this, code.rawValue ?: "")
                Toast.makeText(this, err ?: "✔ Vinculada con ${Mini.carName(this)}", Toast.LENGTH_LONG).show()
                render()
            }
            .addOnFailureListener { Toast.makeText(this, "No se pudo abrir el lector: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    private fun socDialog() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "%"; gravity = Gravity.CENTER; textSize = 30f
        }
        AlertDialog.Builder(this).setTitle("¿Cuánto % marca el tablero ahora?")
            .setMessage("El número que se ve ahora, aunque ya esté cargando: el teléfono principal descuenta lo cargado.")
            .setView(input)
            .setPositiveButton("Listo") { _, _ ->
                val v = input.text.toString().toIntOrNull()
                if (v == null || v !in 0..100) Toast.makeText(this, "Escribe un número de 0 a 100", Toast.LENGTH_SHORT).show()
                else { Mini.setSoc(this, v); Toast.makeText(this, "Auto: $v %. Avisado al teléfono principal.", Toast.LENGTH_SHORT).show(); render() }
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun settings() {
        AlertDialog.Builder(this).setTitle("Configuración")
            .setItems(arrayOf("📷 Vincular de nuevo (escanear QR)", "🔗 Pegar el enlace del %")) { _, i -> if (i == 0) scan() else linkDialog() }
            .show()
    }

    private fun linkDialog() {
        val input = EditText(this).apply { hint = "Enlace de Drive del %"; setText(Mini.sharedId(this@MainActivity)?.let { "https://drive.google.com/file/d/$it/view" } ?: "") }
        AlertDialog.Builder(this)
            .setTitle("Enlace del % del auto")
            .setMessage("Pega el enlace que copia el teléfono principal (☰ → Google → Copiar enlace para Mini Cat).")
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                val ok = Mini.setSharedLink(this, input.text.toString())
                Toast.makeText(this, if (ok) "Guardado" else "Ese enlace no sirve", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    companion object {
        const val EXTRA_ASK_SOC = "pedir_soc"
        private const val REQ_TRIPS = 31
    }
}
