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
        runCatching { Resumen.programar(this, null) }   // resumen del día a la hora elegida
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
                // 17-dic: con el teclado abierto (caja del copiloto) el fondo se sube hasta encima del teclado
                val ime = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
                v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime))
                if (ime > 0) currentFocus?.let { f -> v.post { val r = android.graphics.Rect(); f.getDrawingRect(r); (v as ScrollView).offsetDescendantRectToMyCoords(f, r); v.smoothScrollTo(0, r.bottom + (120 * resources.displayMetrics.density).toInt() - v.height + v.paddingBottom) } }
            } else {
                @Suppress("DEPRECATION") v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(scroll)
    }

    private val sidekickBar by lazy { CamBar(this) }
    private val barTick = object : Runnable {
        override fun run() { sidekickBar.tick(); list.postDelayed(this, 5_000) }
    }

    override fun onResume() {
        super.onResume()
        CarPhoneWatch.fast = true   // con la barra a la vista, el Sidekick se busca más seguido
        kotlin.concurrent.thread { ResumenDrive.sincronizar(applicationContext, forzar = false) }   // resúmenes nuevos del PC por Drive
        list.removeCallbacks(barTick); list.postDelayed(barTick, 5_000)
        Charger.listener = { runOnUiThread { render() } }
        Charger.refreshNow(this)
        // La última lectura del Sidekick como % actual si es más nueva que la base y no hubo carga (10-dic)
        Thread { runCatching { Vigilancia.autoSyncFromSidekick(applicationContext) }; runOnUiThread { if (!isFinishing) render() } }.start()
        render()
    }

    override fun onPause() { Charger.listener = null; list.removeCallbacks(barTick); CarPhoneWatch.fast = false; super.onPause() }

    // ------------------------------------------------------------ tarjeta del cargador

    // 26-dic: órdenes a la sonda por Bluetooth y sus respuestas en vivo (la sonda rechaza las que transmiten si hay bus)
    private fun ordenesSonda(c: android.content.Context) {
        val nombres = arrayOf("Autoprueba (solo en la mesa)", "Simular 2 min (solo en la mesa)", "Diagnóstico de pines", "Buscar CTX/CRX", "Estado", "Abrir actualización (wifi 10 min)")
        val ordenes = arrayOf("autoprueba", "simular", "diagnostico", "buscar", "estado", "ota")
        android.app.AlertDialog.Builder(c).setTitle("Órdenes a la sonda").setItems(nombres) { _, i ->
            synchronized(Sonda.respuestas) { Sonda.respuestas.clear() }
            if (!Sonda.orden(ordenes[i])) { android.widget.Toast.makeText(c, "La sonda no está conectada (${Sonda.estado})", android.widget.Toast.LENGTH_LONG).show(); return@setItems }
            val tv = android.widget.TextView(c).apply { setPadding(40, 20, 40, 20); textSize = 13f; text = "Orden enviada…" }
            val sv = android.widget.ScrollView(c).apply { addView(tv) }
            val dlg = android.app.AlertDialog.Builder(c).setTitle(nombres[i]).setView(sv).setPositiveButton("Cerrar", null).show()
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            val r = object : Runnable { override fun run() {
                if (!dlg.isShowing) return
                val l = synchronized(Sonda.respuestas) { Sonda.respuestas.filterNot { it.contains("buscando el bus") }.joinToString("\n") }
                tv.text = l.ifEmpty { "Orden enviada, esperando respuesta…" }; h.postDelayed(this, 1000)
            } }
            h.post(r)
        }.show()
    }

    private fun chargerCard() {
        // La pila aparece con cargador o si hay algún % conocido (indicado a mano, leído o de una carga registrada)
        val hasCharger = Charger.configured(this)
        if (!hasCharger && !Charger.socKnown(this)) return
        val st = Charger.last
        val soc = Bateria.pct(this)
        // Un círculo por enchufe medidor, con su nombre (verde: en uso)
        Enchufes.load(this)
        if (Enchufes.plugs.isNotEmpty() && Charger.onWifi(this)) list.addView(EnchufesDot(this, Enchufes.plugs) { Enchufes.askToggle(this, it) { render() } }, LinearLayout.LayoutParams(-1, -2)
            .apply { topMargin = (12 * resources.displayMetrics.density).toInt() })
        // Pila con el % del auto
        list.addView(BatteryView(this).apply {
            PilaImagen.configure(this@MainActivity, this, live = true)
            setPadding(0, 16, 0, 0)
            // Tocar la pila abre la pantalla completa del cargador (si hay)
            if (hasCharger) { isClickable = true; setOnClickListener { startActivity(Intent(this@MainActivity, ChargerActivity::class.java)) } }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (12 * resources.displayMetrics.density).toInt() })
        // 12-dic (pedido del usuario): el botón "Usar la lectura del tablero" va solo en la pantalla del cargador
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
                switchSent = on to System.currentTimeMillis(); Enchufes.cancel(this@MainActivity)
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
                    val now = Bateria.entero(this@MainActivity) ?: Charger.lastConfirmed(this@MainActivity) ?: 50
                    ArrivalPanel.show(this@MainActivity, now, System.currentTimeMillis())
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(context).apply {
                isAllCaps = false; textSize = 17f
                text = "➕ Registrar carga"
                setOnClickListener { ManualCharge.show(this@MainActivity) { render() } }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            // 9-dic: botón flotante de fotos del lugar (se bota arrastrándolo a la ✕; aquí se vuelve a poner)
            addView(Button(context).apply {
                isAllCaps = false; textSize = 17f
                text = if (FotoBoton.visible) "📷 Quitar" else "📷 Fotos"
                setOnClickListener {
                    if (FotoBoton.visible) FotoBoton.hide()
                    else if (!FotoBoton.show(this@MainActivity))
                        Toast.makeText(this@MainActivity, "Falta el permiso \"Mostrar sobre otras apps\"", Toast.LENGTH_LONG).show()
                    render()
                }
            }, LinearLayout.LayoutParams(0, -2, 0.8f))
        })
        chargerCard()
        // Barra del Sidekick (la misma que va bajo la ventanita de Manejo): antena, pilas, velocidad, verboso y viaje
        val d = resources.displayMetrics.density
        list.addView(sidekickBar.embedded(), LinearLayout.LayoutParams(-1, sidekickBar.heightPx).apply { topMargin = (4 * d).toInt(); bottomMargin = (8 * d).toInt() })
        // 17-dic (pedido del usuario): preguntas al copiloto del PC en la pantalla principal; la caja es una sola (no se
        // pierde lo escrito ni la barra de "pensando" cuando la pantalla se redibuja)
        if (Pc.conocido(this)) { (copiloto.parent as? android.view.ViewGroup)?.removeView(copiloto); list.addView(copiloto, LinearLayout.LayoutParams(-1, -2)) }
        balanceCard()
    }

    private val copiloto by lazy { Copiloto.Caja(this) }

    @Deprecated("API de Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        copiloto.resultado(requestCode, resultCode, data)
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
        // 21-dic (pedido del usuario): capex, operación y la comparación con el Morning en la misma tabla (igual que el widget)
        for (r in Finance.table(this) ?: emptyList()) {
            cell(r.label, alignEnd = false, bold = r.kind == 2, weight = 0.8f)
            for (v in listOf(r.total, r.recent)) when (r.kind) {
                0 -> cell(Finance.pesos(v), color = green, weight = 1.1f)
                1 -> cell(Finance.pesos(v), color = red, weight = 1.1f)
                else -> cell((if (v > 0 && r.label != "Neto") "+" else "") + Finance.pesos(v), bold = true, color = if (v >= 0) green else red, weight = 1.1f)
            }
        }
        list.addView(grid, LinearLayout.LayoutParams(-1, -2))
        Finance.capexLeft(this)?.let { t -> list.addView(TextView(this).apply { textSize = 14f; setPadding(0, (6 * d).toInt(), 0, 0); text = "🏦 $t" }) }
        list.addView(TextView(this).apply {
            textSize = 12f; alpha = 0.6f
            text = "Ganancias: pagos de Uber y DiDi en tus cartolas. Energía: boletas de carga y luz de la casa. Operación: seguro, " +
                "mantención, peajes, estacionamientos y accesorios. Capex: cuotas de los créditos vencidas. vs Kia Morning: ahorro en " +
                "bencina menos la diferencia de cuotas con el mismo crédito a su precio." +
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
            // 4-dic (pedido del usuario): solo los conceptos principales; lo demás vive dentro de cada pantalla
            // (Cargas en Cargador; calibrar cámara y batería según el Sidekick en Sidekick; QR en Google y Mini Cat;
            // TAG y Registro en Configuración; Manejo ya tiene su botón en la pantalla principal)
            if (Charger.configured(c)) menu.add(0, 8, 0, "Domótica")
            menu.add(0, 1, 1, "Viajes")
            if (!Edition.amigos) menu.add(0, 16, 2, "Sidekick")
            if (!Edition.amigos) menu.add(0, 17, 2, "Casa")
            if (!Edition.amigos) menu.add(0, 18, 2, "Teléfonos")
            if (!Edition.amigos) menu.add(0, 19, 6, "Diagnóstico de la sonda")
            if (!Edition.amigos && Abrp.configured()) menu.add(0, 20, 6, "Enviar % a ABRP ahora")
            if (!Edition.amigos) menu.add(0, 21, 6, "Órdenes a la sonda")
            menu.add(0, 5, 3, "Fotos")
            menu.add(0, 9, 4, "Google y Mini Cat")
            menu.add(0, 10, 5, "Configuración")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    8 -> startActivity(Intent(this@MainActivity, ChargerActivity::class.java))
                    21 -> ordenesSonda(c)   // 26-dic: sin USB a la sonda
                    20 -> Abrp.enviarAhora(c) { r -> android.widget.Toast.makeText(c, r, android.widget.Toast.LENGTH_LONG).show() }   // 25-dic
                    19 -> {   // 25-dic: informe de la sonda CAN a Drive (pedido del usuario)
                        val dlg = android.app.AlertDialog.Builder(c).setTitle("Diagnóstico de la sonda")
                            .setMessage("Mirando la sonda 90 s… (deja el auto en READY y la app abierta)").setPositiveButton("Cerrar", null).show()
                        Sonda.diagnostico(c) { r -> if (dlg.isShowing) dlg.setMessage(r) else android.widget.Toast.makeText(c, r.lineSequence().first(), android.widget.Toast.LENGTH_LONG).show() }
                    }
                    1 -> startActivity(Intent(this@MainActivity, HistoryActivity::class.java))
                    16 -> startActivity(Intent(this@MainActivity, VigilanciaActivity::class.java))
                    17 -> startActivity(Intent(this@MainActivity, CasaActivity::class.java))
                    18 -> startActivity(Intent(this@MainActivity, TelefonosActivity::class.java))
                    5 -> startActivity(Intent(this@MainActivity, GalleryActivity::class.java))
                    9 -> startActivity(Intent(this@MainActivity, CloudActivity::class.java))
                    10 -> startActivity(Intent(this@MainActivity, WizardActivity::class.java))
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
            if (!Edition.amigos) runCatching { Resumen.programar(context, null) }
        }
    }
}
