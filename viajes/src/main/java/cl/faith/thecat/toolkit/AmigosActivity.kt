package cl.faith.thecat.toolkit

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pantalla principal de la edición amigos (Viajes EV): empezar y terminar el viaje leyendo el % del tablero con la
 * cámara (o escribiéndolo), y la lista de viajes con su consumo y los tips de velocidad de cada tramo largo.
 */
class AmigosActivity : Activity() {
    private lateinit var list: LinearLayout
    private val es = Locale("es", "CL")
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val refresh = object : Runnable { override fun run() { render(); ticker.postDelayed(this, 5_000) } }
    /** Qué se está leyendo: true = salida (empezar), false = llegada (terminar). */
    private var reading = true

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Config.init(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val scroll = ScrollView(this).apply { addView(list) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) insets.getInsets(android.view.WindowInsets.Type.systemBars()).let { v.setPadding(it.left, it.top, it.right, it.bottom) }
            insets
        }
        setContentView(scroll)
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(perms.toTypedArray(), 1)
        if (!Config.prefs(this).getBoolean("amigos_auto_listo", false)) carDialog(first = true)
    }

    override fun onResume() { super.onResume(); ticker.post(refresh) }
    override fun onPause() { ticker.removeCallbacks(refresh); super.onPause() }

    // ------------------------------------------------------------ pantalla

    private fun render() {
        list.removeAllViews()
        val car = Config.car(this)
        title("🚗 Viajes EV", 26f)
        text("${car.name} · batería ${n1(car.batteryKwh)} kWh", 15f, Color.GRAY)

        if (Drive.active) {
            card("🟢 Viaje en curso", Drive.state?.trip ?: "Grabando…")
            big("📷 Terminar viaje (leer tablero)") { scan(start = false) }
            row(small("✎ Escribir el %") { typed(start = false) }, small("Terminar sin %") { finishTrip(null) })
        } else {
            text("Al subir al auto, enciéndelo y escanea el tablero: así queda el % con que sales. " +
                "Al llegar, escanéalo de nuevo y el viaje termina.", 15f)
            big("📷 Empezar viaje (leer tablero)") { scan(start = true) }
            small("✎ Escribir el % a mano") { typed(start = true) }.also { list.addView(it) }
            pendingArrival()?.let { t ->
                card("⏳ Falta el % de llegada", "${fecha(t)} · ${n1(t.optDouble("km"))} km. Escanea el tablero para completar el consumo.")
                big("📷 Leer % de llegada") { scan(start = false) }
            }
        }

        title("Últimos viajes", 20f)
        val trips = Store(this).all().filter { it.optBoolean("terminado") }.take(15)
        if (trips.isEmpty()) text("Todavía no hay viajes.", 15f, Color.GRAY)
        trips.forEach { tripView(it) }

        title("Ajustes", 20f)
        row(small("☁ Google (planilla)") { startActivity(Intent(this, CloudActivity::class.java)) },
            small("🚗 Mi auto") { carDialog(first = false) })
        CloudSync.status?.let { text("⚠ $it", 13f, Color.rgb(230, 150, 40)) }
    }

    private fun tripView(t: JSONObject) {
        val use = TripUseCalc.of(t)
        val km = t.optDouble("km", 0.0)
        val a = t.opt("soc_salida")?.takeIf { it != JSONObject.NULL }; val b = t.opt("soc_llegada")?.takeIf { it != JSONObject.NULL }
        val body = buildString {
            append("${n1(km)} km · ${t.optInt("minutos")} min")
            if (a != null || b != null) append(" · ${a ?: "?"} % → ${b ?: "?"} %")
            if (use != null && use.measured) {
                append("\n−${n1(use.pct)} % = ${n1(use.kwh)} kWh")
                if (km >= 2 && use.pct >= 2) append(" · ${n1(use.kwh / km * 100)} kWh/100 km")
            } else append("\nConsumo sin medir (falta el % de salida o de llegada)")
            val tips = t.optJSONArray("tips")
            if (tips != null && tips.length() > 0) {
                val l = (0 until tips.length()).map { tips.getJSONObject(it) }.sortedByDescending { kotlin.math.abs(it.optDouble("wh")) }.take(3)
                l.forEach { append("\n").append(tip(it)) }
                if (tips.length() > 3) append("\n… y ${tips.length() - 3} tramos más")
            }
        }
        card(fecha(t), body)
    }

    /** Un tip en una línea: "✅ Subida 1,6 km a 3,1° (Ruta 68): 64 km/h vs 94 sugerida → ahorraste 0,08 kWh". */
    private fun tip(x: JSONObject): String {
        val wh = x.optDouble("wh"); val deg = Math.toDegrees(Math.atan(kotlin.math.abs(x.optDouble("pendiente_pct")) / 100))
        val que = when (x.optString("tipo")) {
            "subida" -> "Subida ${n1(x.optDouble("km"))} km a ${n1(deg)}°"
            "bajada" -> "Bajada ${n1(x.optDouble("km"))} km a ${n1(deg)}°"
            else -> "${n1(x.optDouble("km"))} km de ruta"
        }
        val calle = x.optString("calle", "").takeIf { it.isNotEmpty() && it != "null" }?.let { " ($it)" } ?: ""
        val ref = if (x.optString("ref") == "máximo") "máximo" else "sugerida"
        return "${if (wh >= 0) "✅" else "⚠️"} $que$calle: ${x.optInt("vel_media")} km/h vs ${x.optInt("vel_ref")} $ref → " +
            if (wh >= 0) "ahorraste ${n2(wh / 1000)} kWh" else "gastaste ${n2(-wh / 1000)} kWh extra"
    }

    // ------------------------------------------------------------ empezar y terminar

    private fun scan(start: Boolean) {
        reading = start
        startActivityForResult(Intent(this, ReadDashActivity::class.java).putExtra(ReadDashActivity.EXTRA_RESULT, true), REQ_SCAN)
    }

    private fun typed(start: Boolean) {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "%"; gravity = Gravity.CENTER; textSize = 28f }
        AlertDialog.Builder(this).setTitle(if (start) "¿Con qué % sales?" else "¿Con qué % llegaste?").setView(input)
            .setPositiveButton("Listo") { _, _ ->
                val v = input.text.toString().toIntOrNull()
                if (v == null || v !in 0..100) toast("Escribe un número de 0 a 100") else got(v, start)
            }.setNegativeButton("Cancelar", null).show()
    }

    @Deprecated("startActivityForResult")
    override fun onActivityResult(rc: Int, res: Int, data: Intent?) {
        super.onActivityResult(rc, res, data)
        if (rc != REQ_SCAN || res != RESULT_OK) return
        val soc = data?.getIntExtra(ReadDashActivity.EXTRA_SOC, -1)?.takeIf { it in 0..100 } ?: return
        got(soc, reading)
    }

    private fun got(soc: Int, start: Boolean) {
        if (start) startTrip(soc) else finishTrip(soc)
        render()
    }

    private fun startTrip(soc: Int) {
        if (!Drive.hasLocation(this)) { toast("Falta el permiso de ubicación"); requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1); return }
        if (Drive.active) { Drive.setStartSoc(soc); return }
        ReceiverService.start(this)
        Drive.start(this, manual = true)
        Drive.setStartSoc(soc)
        Config.prefs(this).edit().putInt("amigos_soc_salida", soc).apply()
        toast("Viaje empezado con $soc %. ¡Buen viaje!")
    }

    private fun finishTrip(soc: Int?) {
        val id = if (Drive.active) { Drive.stop(this); Drive.lastTripId } else pendingArrival()?.optLong("id")
        if (id == null) { toast("No hay un viaje para terminar"); return }
        if (soc != null) Store(this).setArrival(id, soc)
        CloudSync.syncNow(this, backup = false)
        toast(if (soc != null) "Viaje terminado con $soc %" else "Viaje terminado")
    }

    /** Último viaje terminado (en las últimas 3 h) que aún no tiene el % de llegada. */
    private fun pendingArrival(): JSONObject? = Store(this).all().firstOrNull { it.optBoolean("terminado") }?.takeIf {
        it.isNull("soc_llegada") && System.currentTimeMillis() - it.optLong("fin") < 3 * 3_600_000L
    }

    // ------------------------------------------------------------ auto

    private fun carDialog(first: Boolean) {
        val car = Config.car(this)
        val models = Config.PRESETS + Config.CUSTOM
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val name = EditText(this).apply { hint = "Nombre del auto (ej: el Rayo)"; setText(car.name.takeIf { !first } ?: "") }
        val spin = Spinner(this).apply {
            adapter = ArrayAdapter(this@AmigosActivity, android.R.layout.simple_spinner_dropdown_item, models.map { it.model })
            setSelection(models.indexOfFirst { it.model == car.model }.coerceAtLeast(0).let { if (first) models.lastIndex else it })
        }
        val kwh = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; hint = "Batería útil (kWh)" }
        val kg = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "Peso del auto (kg)" }
        fun fill(m: Config.Car) { kwh.setText(n1(m.batteryKwh).replace(',', '.')); kg.setText(m.massKg.toInt().toString()) }
        fill(if (first) Config.CUSTOM else car)
        spin.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            var firstCall = true
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, i: Int, id: Long) {
                if (firstCall) { firstCall = false; return }
                fill(models[i])
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        listOf<android.view.View>(label("Nombre"), name, label("Modelo"), spin, label("Batería útil (kWh) — está en la ficha del auto"), kwh,
            label("Peso (kg)"), kg).forEach { box.addView(it) }
        AlertDialog.Builder(this).setTitle(if (first) "Tu auto" else "Mi auto").setView(box).setCancelable(!first)
            .setPositiveButton("Guardar") { _, _ ->
                val m = models[spin.selectedItemPosition]
                val k = kwh.text.toString().replace(',', '.').toDoubleOrNull()?.takeIf { it in 5.0..250.0 } ?: m.batteryKwh
                val w = kg.text.toString().toDoubleOrNull()?.takeIf { it in 500.0..4000.0 } ?: m.massKg
                Config.setCar(this, m.copy(name = name.text.toString(), batteryKwh = k, massKg = w))
                Config.apply(this)
                Config.prefs(this).edit().putBoolean("amigos_auto_listo", true).apply()
                Config.setWizardDone(this)
                render()
            }.show()
    }

    // ------------------------------------------------------------ piezas

    private fun title(t: String, size: Float) = list.addView(TextView(this).apply {
        text = t; textSize = size; setTypeface(typeface, Typeface.BOLD); setPadding(0, 24, 0, 8)
    })
    private fun text(t: String, size: Float, color: Int? = null) = list.addView(TextView(this).apply {
        text = t; textSize = size; color?.let { setTextColor(it) }; setPadding(0, 4, 0, 8)
    })
    private fun label(t: String) = TextView(this).apply { text = t; textSize = 13f; setTextColor(Color.GRAY); setPadding(0, 12, 0, 0) }
    private fun card(head: String, body: String) = list.addView(LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 16)
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = 18f; setColor(Color.argb(28, 128, 128, 128)) }
        addView(TextView(context).apply { text = head; textSize = 16f; setTypeface(typeface, Typeface.BOLD) })
        addView(TextView(context).apply { text = body; textSize = 15f; setPadding(0, 6, 0, 0) })
    }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 8, 0, 8) })
    private fun big(t: String, f: () -> Unit) = list.addView(Button(this).apply {
        text = t; textSize = 20f; isAllCaps = false; setPadding(0, 36, 0, 36); setOnClickListener { f() }
    }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 8, 0, 4) })
    private fun small(t: String, f: () -> Unit) = Button(this).apply { text = t; textSize = 15f; isAllCaps = false; setOnClickListener { f() } }
    private fun row(vararg v: Button) = list.addView(LinearLayout(this).apply {
        v.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
    })

    private fun fecha(t: JSONObject) = SimpleDateFormat("EEE d MMM · HH:mm", es).format(Date(t.optLong("inicio", t.optLong("id"))))
    private fun n1(x: Double) = String.format(es, "%.1f", x)
    private fun n2(x: Double) = String.format(es, "%.2f", x)
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    companion object { private const val REQ_SCAN = 7 }
}
