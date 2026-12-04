package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Lista de viajes recibidos del auto, con el total de lo ahorrado y lo que se dejó de ahorrar. */
class MainActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        // Edición amigos: otra pantalla principal (solo viajes)
        if (Edition.amigos) { startActivity(Intent(this, AmigosActivity::class.java)); finish(); return }
        // Primera vez (y la app no vino configurada): asistente
        if (!Config.wizardDone(this)) { startActivity(Intent(this, WizardActivity::class.java)); finish(); return }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        // Sin nombre (compilada sin owner.name en local.properties): se pregunta una vez, para la planilla
        if (Config.ownerName(this) == null) {
            val input = android.widget.EditText(this).apply { hint = "Tu nombre" }
            android.app.AlertDialog.Builder(this).setTitle("¿Cómo te llamas?")
                .setMessage("Aparece en la planilla como quién hizo cada viaje.")
                .setView(input).setCancelable(false)
                .setPositiveButton("Listo") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { Config.setOwnerName(this, it) } }
                .show()
        }
        ReceiverService.start(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val scroll = ScrollView(this).apply { addView(list) }
        // Android 15+ dibuja de borde a borde: se deja espacio para las barras del sistema
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION") v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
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

    // ------------------------------------------------------------ tarjeta del cargador

    private fun chargerCard() {
        // La pila aparece con cargador o si hay algún % conocido (indicado a mano, leído o de una carga registrada)
        val hasCharger = Charger.configured(this)
        if (!hasCharger && !Charger.socKnown(this)) return
        val st = Charger.last
        val soc = Charger.estimatedSoc ?: (if (hasCharger) null else Charger.lastConfirmed(this)?.toDouble())
        // Pila con el % del auto
        val ext = Charger.external(this)?.takeIf { it.showing(System.currentTimeMillis()) }
        list.addView(BatteryView(this).apply {
            this.soc = soc ?: ext?.socAt(System.currentTimeMillis())
            charging = (st != null && st.fresh() && st.charging) || ext != null
            target = Charger.target(this@MainActivity)
            blink = soc != null && Charger.fullUnverified(this@MainActivity)
            exact = soc != null && Charger.socExact(this@MainActivity)
            base = if (soc != null) Charger.chargeBase(this@MainActivity) else null
            kwhPerPct = Charger.BATTERY_KWH / 100
            ChargeSummary.from(this@MainActivity).let { fullAt = it.fullAtText(); fullAtPct = it.goal }
            setPadding(0, 16, 0, 0)
            // Tocar la pila abre la pantalla completa del cargador (si hay)
            if (hasCharger) { isClickable = true; setOnClickListener { startActivity(Intent(this@MainActivity, ChargerActivity::class.java)) } }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (12 * resources.displayMetrics.density).toInt() })
        ChargeSummary.from(this).takeIf { it.fullAtMs == null }?.eta?.let { e -> list.addView(TextView(this).apply { textSize = 15f; gravity = android.view.Gravity.CENTER; text = e }) }
        Charger.external(this)?.let { e -> list.addView(Button(this).apply {
            isAllCaps = false; textSize = 18f
            text = "⏹ Terminé de cargar aquí"
            setOnClickListener { finishExternalDialog(e) }
        }) }
        if (hasCharger) switchRow()
    }

    // ------------------------------------------------------------ interruptor del cargador (pantalla principal)

    /** El usuario está deslizando el interruptor: no redibujar (se perdería el gesto). */
    private var switchTouching = false
    private var renderPending = false
    /** Comando enviado y aún sin confirmar por el cargador: (encender?, hora). */
    private var switchSent: Pair<Boolean, Long>? = null

    /**
     * Interruptor grande (DP 18) que refleja lo que dice el cargador. Solo cambia DESLIZÁNDOLO
     * ([SlideSwitch]): un toque no hace nada, para no pasarlo a llevar. Sin conexión queda desactivado.
     */
    private fun switchRow() {
        val st = Charger.last
        val now = System.currentTimeMillis()
        val fresh = st != null && st.fresh(now)
        val sent = switchSent?.takeIf { now - it.second < 20_000 && (!fresh || st!!.switchOn != it.first) }
        if (sent == null) switchSent = null
        val d = resources.displayMetrics.density
        val label = TextView(this).apply {
            textSize = 15f
            text = when {
                sent != null -> if (sent.first) "Encendiendo el cargador…" else "Apagando el cargador…"
                st == null -> "Cargador: " + (Charger.lastError ?: "leyendo…")
                !fresh -> "Cargador: sin conexión (se asume que no carga)"
                st.charging -> String.format(java.util.Locale("es", "CL"), "Cargador encendido · cargando %.1f kW · %d A", st.powerKw, st.amps)
                st.switchOn -> "Cargador encendido · " + (ChargerStatus.STATES[st.state] ?: st.state)
                else -> "Cargador apagado · " + (ChargerStatus.STATES[st.state] ?: st.state)
            }
        }
        val sw = SlideSwitch(this).apply {
            checked = sent?.first ?: (fresh && st!!.switchOn)
            isEnabled = fresh && sent == null
            onTouching = { t -> switchTouching = t; if (!t && renderPending) { renderPending = false; post { render() } } }
            onToggle = { on ->
                switchSent = on to System.currentTimeMillis()
                Charger.command(this@MainActivity, 18, if (on) "true" else "false") { err ->
                    runOnUiThread {
                        if (err != null) { switchSent = null; Toast.makeText(this@MainActivity, "No se pudo: $err", Toast.LENGTH_SHORT).show() }
                        Charger.refreshNow(this@MainActivity); render()
                    }
                }
                post { render() }
            }
        }
        if (sent == null && fresh && st!!.cloud) label.append(" · ☁ por la nube")
        label.gravity = android.view.Gravity.CENTER
        list.addView(label, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (12 * d).toInt() })
        // Grande (1/3 del ancho) y centrado, lejos de los bordes donde están los gestos de Android
        list.addView(sw, LinearLayout.LayoutParams(resources.displayMetrics.widthPixels / 3, (56 * d).toInt()).apply {
            gravity = android.view.Gravity.CENTER_HORIZONTAL; topMargin = (8 * d).toInt(); bottomMargin = (8 * d).toInt()
        })
    }

    private fun render() {
        if (switchTouching) { renderPending = true; return }
        list.removeAllViews()
        // Encabezado: título y menú ☰
        list.addView(LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply {
                textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = Config.carName(this@MainActivity)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply {
                text = "☰"; textSize = 22f
                setOnClickListener { v -> menu(v) }
            })
        })
        list.addView(Button(this).apply {
            isAllCaps = false; textSize = 18f
            text = if (Drive.active) "🐱 Manejando: " + (Drive.notificationText() ?: "ver pendiente") else "🐱 Manejo (sube o baja)"
            setOnClickListener { startActivity(Intent(this@MainActivity, DriveActivity::class.java)) }
        })
        list.addView(LinearLayout(this).apply {
            addView(Button(context).apply {
                isAllCaps = false; textSize = 17f
                text = "🔋 Indicar %"
                setOnClickListener {
                    if (!android.provider.Settings.canDrawOverlays(this@MainActivity))
                        Toast.makeText(this@MainActivity, "Falta el permiso \"Mostrar sobre otras apps\"", Toast.LENGTH_LONG).show()
                    val now = Charger.estimatedSoc?.let { Math.round(it).toInt() } ?: Charger.lastConfirmed(this@MainActivity) ?: 50
                    ArrivalPanel.show(this@MainActivity, now, System.currentTimeMillis())
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply {
                isAllCaps = false; textSize = 17f
                text = "➕ Registrar carga"
                setOnClickListener { ManualCharge.show(this@MainActivity) { render() } }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        chargerCard()
        balanceCard()
    }

    /** Ganancias (Uber, DiDi) y gasto en energía: total y últimos 6 meses (solo si hay datos; los trae CloudSync). */
    private fun balanceCard() {
        val b = Finance.load(this) ?: return
        val d = resources.displayMetrics.density
        list.addView(TextView(this).apply {
            textSize = 18f; setTypeface(typeface, Typeface.BOLD); text = "💰 Balance del auto"; setPadding(0, (20 * d).toInt(), 0, (4 * d).toInt())
        })
        // Filas Ganancias/Gastos/Neto, columnas Total y Últimos 6 meses: cada monto en una sola línea
        // (cabe hasta −$10.000.000; si la pantalla es angosta, la letra se achica en vez de cortar el número)
        val grid = android.widget.GridLayout(this).apply { columnCount = 3 }
        fun cell(t: String, bold: Boolean = false, color: Int? = null, alignEnd: Boolean = true, weight: Float = 1f) = grid.addView(TextView(this).apply {
            text = t; textSize = 16f; maxLines = if (alignEnd) 1 else 2; if (bold) setTypeface(typeface, Typeface.BOLD); color?.let { setTextColor(it) }
            gravity = if (alignEnd) android.view.Gravity.END else android.view.Gravity.START
            if (alignEnd) setAutoSizeTextTypeUniformWithConfiguration(10, 16, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            setPadding((4 * d).toInt(), (3 * d).toInt(), (4 * d).toInt(), (3 * d).toInt())
        }, android.widget.GridLayout.LayoutParams().apply {
            columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, weight); width = 0
            height = if (alignEnd) (30 * d).toInt() else android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        })
        val green = android.graphics.Color.rgb(80, 200, 110); val red = android.graphics.Color.rgb(230, 100, 90)
        cell("", alignEnd = false, weight = 0.8f)
        cell("Total", color = android.graphics.Color.GRAY, weight = 1.1f)
        cell("Últimos ${Finance.MONTHS} meses", color = android.graphics.Color.GRAY, weight = 1.1f)
        cell("Ganancias", alignEnd = false, weight = 0.8f)
        cell(Finance.pesos(b.total.income), color = green, weight = 1.1f); cell(Finance.pesos(b.recent.income), color = green, weight = 1.1f)
        cell("Gastos", alignEnd = false, weight = 0.8f)
        cell(Finance.pesos(b.total.spent), color = red, weight = 1.1f); cell(Finance.pesos(b.recent.spent), color = red, weight = 1.1f)
        cell("Neto", alignEnd = false, bold = true, weight = 0.8f)
        for (s in listOf(b.total, b.recent)) cell(Finance.pesos(s.net), bold = true, color = if (s.net >= 0) green else red, weight = 1.1f)
        if (b.total.fuel > 0) {
            cell("Ahorro vs bencina", alignEnd = false, weight = 0.8f)
            for (s in listOf(b.total, b.recent)) cell((if (s.saving > 0) "+" else "") + Finance.pesos(s.saving), bold = true, color = if (s.saving >= 0) green else red, weight = 1.1f)
        }
        list.addView(grid, LinearLayout.LayoutParams(-1, -2))
        list.addView(TextView(this).apply {
            textSize = 12f; alpha = 0.6f
            text = "Ganancias: pagos de Uber y DiDi en tus cartolas. Gastos: energía (boletas de carga y luz de la casa)." +
                if (b.total.fuel > 0) " Ahorro: lo que habría gastado en bencina 93 un Kia Morning 1.0 en tus mismos viajes (uso real: ficha + 20 %) " +
                    "(${Finance.pesos(b.total.fuel)} en total) menos lo que gastaste en energía." else ""
        })
    }

    /** Cerrar a mano la carga fuera de casa: con qué % quedó el auto (parte del estimado). */
    private fun finishExternalDialog(e: ExternalCharge) {
        val est = Math.round(e.socAt(System.currentTimeMillis())).toInt().coerceIn(0, 100)
        val picker = android.widget.NumberPicker(this).apply { minValue = 0; maxValue = 100; value = est; wrapSelectorWheel = false }
        android.app.AlertDialog.Builder(this)
            .setTitle("¿Con cuánto quedó el auto?")
            .setMessage("Estimado: $est %")
            .setView(picker)
            .setPositiveButton("Terminar carga") { _, _ ->
                picker.clearFocus()
                val soc = Charger.finishExternal(this, picker.value.takeIf { it != est })
                Toast.makeText(this, "Carga terminada: ${soc ?: picker.value} %", Toast.LENGTH_LONG).show()
                render()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun menu(anchor: android.view.View) {
        android.widget.PopupMenu(this, anchor).apply {
            val c = this@MainActivity
            // Solo lo que está configurado (ver Config / asistente)
            if (Charger.configured(c)) menu.add(0, 8, 0, "Cargador")
            menu.add(0, 1, 0, "Viajes")
            menu.add(0, 3, 1, "Cargas")
            menu.add(0, 2, 2, "Manejo")
            menu.add(0, 5, 3, "Fotos")
            menu.add(0, 4, 4, "Registro")
            if (Config.camPass(c).isNotEmpty()) {
                menu.add(0, 7, 5, "Calibrar cámara")
                menu.add(0, 6, 6, "Cámara BLE (prueba)")
                if (!Edition.amigos) menu.add(0, 16, 16, "Cámara y vigilancia del auto")
            }
            menu.add(0, 9, 7, "Google (planilla y respaldo)")
            if (Charger.configured(c) && Config.shareKey(c).isNotEmpty()) menu.add(0, 11, 8, "Vincular Mini Cat (QR)")
            if (!Edition.amigos) menu.add(0, 18, 9, "🔋 Batería según el Sidekick")
            menu.add(0, 17, 9, "Tengo TAG (avisar solo peajes manuales)").apply { isCheckable = true; isChecked = Tolls.hasTag(c) }
            menu.add(0, 10, 10, "Configuración")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    8 -> startActivity(Intent(this@MainActivity, ChargerActivity::class.java))
                    1 -> startActivity(Intent(this@MainActivity, HistoryActivity::class.java))
                    2 -> startActivity(Intent(this@MainActivity, DriveActivity::class.java))
                    3 -> startActivity(Intent(this@MainActivity, ChargesActivity::class.java))
                    4 -> startActivity(Intent(this@MainActivity, EventsActivity::class.java))
                    5 -> startActivity(Intent(this@MainActivity, GalleryActivity::class.java))
                    6 -> startActivity(Intent(this@MainActivity, CamTestActivity::class.java))
                    16 -> startActivity(Intent(this@MainActivity, VigilanciaActivity::class.java))
                    7 -> startActivity(Intent(this@MainActivity, CamSetupActivity::class.java))
                    9 -> startActivity(Intent(this@MainActivity, CloudActivity::class.java))
                    10 -> startActivity(Intent(this@MainActivity, WizardActivity::class.java))
                    11 -> PairingQr.show(this@MainActivity)
                    18 -> Toast.makeText(c, Vigilancia.syncFromSidekick(c), Toast.LENGTH_LONG).show()
                    17 -> { val on = !Tolls.hasTag(c); Tolls.setTag(c, on); Events.add("peajes: " + if (on) "con TAG" else "sin TAG (aviso en todas las plazas)")
                        Toast.makeText(c, if (on) "Con TAG: aviso solo en peajes manuales" else "Sin TAG: aviso en todos los peajes", Toast.LENGTH_LONG).show() }
                }
                true
            }
        }.show()
    }

}

/** Arranca la recepción al encender el celular. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Al encender el teléfono y al actualizar la app (si no, queda detenida tras instalar una versión nueva)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (!Edition.amigos) ReceiverService.start(context)   // en amigos el servicio solo vive durante un viaje
        }
    }
}
