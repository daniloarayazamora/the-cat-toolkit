package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Viajes: un renglón por viaje (fecha, horas, duración, km, consumo en kWh y %); al tocarlo se abre el detalle. */
class HistoryActivity : Activity() {
    private val es = Locale("es", "CL")
    private fun duration(min: Int) = if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    private fun socRange(t: org.json.JSONObject): String {
        val a = t.opt("soc_salida")?.takeIf { it != org.json.JSONObject.NULL }
        val b = t.opt("soc_llegada")?.takeIf { it != org.json.JSONObject.NULL }
        return if (a != null || b != null) " · ${a ?: "?"} % → ${b ?: "?"} %" else ""
    }
    private lateinit var list: LinearLayout
    /** Cuántos viajes se dibujan (8-dic: con la Cronología de Google son ~1.400). */
    private var shownCount = 60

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
        super.onResume(); render()
        // Viajes de antes: ruta completa y anillo desde el registro por segundo del Moto (una vez por viaje)
        Thread { if (runCatching { TripRoute.completar(this, Store(this)) }.getOrDefault(0) > 0) runOnUiThread { render() } }.start()
    }

    /** Barras como el anillo: azul lo gastado (diferencia de batería), verde lo regenerado (medido en el anillo). */
    private class Barras(c: android.content.Context, val gasto: Double, val gen: Double, val max: Double) : android.view.View(c) {
        private val pa = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val d = c.resources.displayMetrics.density
        override fun onDraw(cv: android.graphics.Canvas) {
            val h = (height - 3 * d) / 2; val r = h / 2
            pa.color = android.graphics.Color.argb(40, 128, 128, 128)
            cv.drawRoundRect(0f, 0f, width.toFloat(), h, r, r, pa); cv.drawRoundRect(0f, h + 3 * d, width.toFloat(), 2 * h + 3 * d, r, r, pa)
            pa.color = Anillo.AZUL
            if (gasto > 0) cv.drawRoundRect(0f, 0f, maxOf(h, (width * gasto / max).toFloat()), h, r, r, pa)
            pa.color = Anillo.VERDE
            if (gen > 0) cv.drawRoundRect(0f, h + 3 * d, maxOf(h, (width * gen / max).toFloat()), 2 * h + 3 * d, r, r, pa)
        }
    }

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Viajes" })
        // Resumen del día animado (8-dic): lo prepara el copiloto del PC; aquí se ve cuando quieras ("lo voy a buscar")
        if (!Edition.amigos) list.addView(Button(this).apply {
            text = "🐱 Resúmenes: viaje · día · semana · mes · año"
            isAllCaps = false
            setOnClickListener { startActivity(Intent(this@HistoryActivity, ResumenActivity::class.java)) }
        })
        // ¿Dónde dejé el auto? (8-dic): donde terminó el último viaje, en Maps
        Store(this).all().firstOrNull { Places.latLon(it, "fin_lat", "fin_lon") != null }?.let { t ->
            val (la, lo) = Places.latLon(t, "fin_lat", "fin_lon")!!
            list.addView(Button(this).apply {
                text = "📍 ¿Dónde dejé el auto? (" + SimpleDateFormat("EEE d HH:mm", es).format(Date(t.optLong("fin"))) + ")"
                isAllCaps = false
                setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:$la,$lo?q=$la,$lo(Aquí quedó el auto)"))) }
            })
        }
        Resumen.indiceViajes = null
        val trips = Store(this).all()
        if (trips.isEmpty()) {
            list.addView(TextView(this).apply {
                textSize = 15f; setPadding(0, 24, 0, 0)
                text = "Todavía no hay viajes.\n\nCon el modo manejo activo, aquí aparece cada viaje."
            })
            return
        }
        val uses = trips.map { TripUseCalc.of(it) }
        // Los de la Cronología de Google se listan pero no suman (8-dic, pedido del usuario)
        val own = trips.indices.filter { !Store.imported(trips[it]) }
        val km = own.sumOf { trips[it].optDouble("km", 0.0) }
        val min = own.sumOf { trips[it].optInt("minutos") }
        val kwh = own.sumOf { uses[it]?.kwh ?: 0.0 }
        val gens = trips.map { Anillo.generado(it) }
        val nImp = trips.size - own.size
        if (nImp > 0) list.addView(TextView(this).apply {
            textSize = 13f; alpha = 0.7f; setPadding(0, 0, 0, 8)
            text = String.format(es, "Además %d viajes de la Cronología de Google (%.0f km): solo como registro, no suman en totales ni gastos.",
                nImp, trips.filter { Store.imported(it) }.sumOf { it.optDouble("km", 0.0) })
        })
        val maxBar = maxOf(0.1, uses.maxOfOrNull { it?.kwh ?: 0.0 } ?: 0.0, gens.maxOfOrNull { it ?: 0.0 } ?: 0.0)
        if (gens.any { it != null }) list.addView(TextView(this).apply {
            textSize = 14f; alpha = 0.8f; setPadding(0, 0, 0, 8)
            text = String.format(es, "Regenerado en los viajes con anillo: %.1f kWh", gens.sumOf { it ?: 0.0 })
        })
        list.addView(TextView(this).apply {
            textSize = 14f; alpha = 0.8f; setPadding(0, 8, 0, 16)
            text = String.format(es, "%d viajes · %.0f km · %s · %.1f kWh (%.0f %% de batería)%s",
                own.size, km, duration(min), kwh, kwh / Charger.BATTERY_KWH * 100,
                if (km > 0) String.format(es, " · %.0f Wh/km", kwh * 1000 / km) else "")
        })
        val day = SimpleDateFormat("EEE d MMM", es)
        val hour = SimpleDateFormat("HH:mm", Locale.US)
        val ripple = TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }.resourceId
        for ((i, tu) in trips.zip(uses).withIndex()) {
            if (i >= shownCount) {
                list.addView(Button(this).apply {
                    text = "Mostrar 100 viajes más (quedan ${trips.size - shownCount})"; isAllCaps = false
                    setOnClickListener { shownCount += 100; render() }
                })
                break
            }
            val (t, use) = tu; val gen = gens[i]
            val ended = TripRoute.ended(t)
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(8, 20, 8, 20)
                setBackgroundResource(ripple)
                isClickable = true
                addView(TextView(context).apply {
                    textSize = 17f; setTypeface(typeface, Typeface.BOLD)
                    text = day.format(Date(t.optLong("inicio"))).replaceFirstChar { it.uppercase() } + "  " +
                        hour.format(Date(t.optLong("inicio"))) + " – " + (if (ended) hour.format(Date(t.optLong("fin"))) else "en curso")
                })
                addView(TextView(context).apply {
                    textSize = 14f; alpha = 0.8f
                    text = String.format(es, "%s · %.1f km", duration(t.optInt("minutos")), t.optDouble("km")) +
                        (use?.let { u -> String.format(es, " · %s%.1f kWh · %s%.0f %%", if (u.measured) "" else "≈", u.kwh, if (u.measured) "−" else "≈ −", u.pct) } ?: "") +
                        socRange(t) +
                        // Viaje que mandó Mini Cat desde el teléfono de otra persona
                        (if (t.optString("origen") == "google") " · 📍 Cronología de Google" else "") +
                        (if (t.optString("origen") == "minicat") " · 🚗 " + (t.optString("conductor", "").takeIf { it.isNotEmpty() && it != "null" } ?: "Mini Cat") else "")
                })
                // 8-dic: kWh gastados (batería) y regenerados (anillo, se recalcula si cambia su escala)
                if (use != null || gen != null) {
                    val sb = android.text.SpannableStringBuilder()
                    fun dot(col: Int) { val a = sb.length; sb.append("● "); sb.setSpan(android.text.style.ForegroundColorSpan(col), a, a + 1, 0) }
                    dot(Anillo.AZUL); sb.append(use?.let { String.format(es, "gastado %s%.1f kWh", if (it.measured) "" else "≈", it.kwh) } ?: "gastado ?")
                    sb.append("   "); dot(Anillo.VERDE)
                    // 8-dic (pedido del usuario): cuenta lo que se vio del anillo, sin advertir cuánto faltó
                    sb.append(gen?.let { g -> String.format(es, "generado %.1f kWh", g) } ?: "generado: sin anillo")
                    addView(TextView(context).apply { textSize = 14f; setPadding(0, 6, 0, 4); text = sb })
                    addView(Barras(context, use?.kwh ?: 0.0, gen ?: 0.0, maxBar), LinearLayout.LayoutParams(-1, (19 * resources.displayMetrics.density).toInt()))
                }
                if (t.has("temp_c")) addView(TextView(context).apply {
                    textSize = 14f; alpha = 0.8f
                    text = Weather.short(t.getDouble("temp_c"), t.optDouble("viento_frente_kmh").takeIf { !it.isNaN() }) +
                        (if (t.has("viento_frente_kmh")) " (promedio)" else "")
                })
                val hasRoute = TripRoute.file(context, t.optLong("id")).exists()
                if (hasRoute || (Places.latLon(t, "ini_lat", "ini_lon") != null && Places.latLon(t, "fin_lat", "fin_lon") != null)) addView(TextView(context).apply {
                    textSize = 15f; setTextColor(android.graphics.Color.rgb(90, 160, 255)); setPadding(0, 6, 0, 0)
                    text = "🗺 Ver recorrido en Maps"
                    // Con la ruta guardada, el link pasa por 8 puntos del camino real (sirve también en las vueltas)
                    setOnClickListener { TripRoute.mapsUrl(context, t)?.let { u -> startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u))) } }
                })
                // 8-dic: el resumen animado de este viaje (lo prepara el copiloto del PC)
                // Los links van en todos los viajes: si el resumen aún no existe, se le pide al PC que lo prepare ahora
                if (!Edition.amigos) Resumen.claveViaje(context, t.optLong("inicio")).let { k ->
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL; setPadding(0, 8, 0, 0)
                        fun link(t: String, accion: () -> Unit) = addView(TextView(context).apply {
                            textSize = 15f; setTextColor(android.graphics.Color.rgb(0xE8, 0x71, 0x0A)); setPadding(0, 0, 48, 0)
                            text = t; setOnClickListener { accion() }
                        })
                        fun avisar(r: String) = android.widget.Toast.makeText(context, r, android.widget.Toast.LENGTH_LONG).show()
                        link("📱 Ver resumen") {
                            val k = k ?: Resumen.claveViaje(context, t.optLong("inicio"))      // pudo llegar recién
                            if (k != null) startActivity(Intent(context, ResumenActivity::class.java).putExtra(ResumenActivity.EXTRA_CLAVE, k))
                            else Pc.generar(context, t.optLong("inicio"), tele = false) { avisar(it) }
                        }
                        link("📺 En la tele") {
                            android.widget.Toast.makeText(context, "Pidiéndole al PC…", android.widget.Toast.LENGTH_SHORT).show()
                            val k = k ?: Resumen.claveViaje(context, t.optLong("inicio"))
                            if (k != null) Pc.aLaTele(context, k) { avisar(it) } else Pc.generar(context, t.optLong("inicio"), tele = true) { avisar(it) }
                        }
                    })
                }
                setOnClickListener {
                    startActivity(Intent(this@HistoryActivity, TripSummaryActivity::class.java)
                        .putExtra(TripSummaryActivity.EXTRA_ID, t.optLong("id")))
                }
            })
        }
        list.addView(Button(this).apply {
            text = "Borrar historial"; isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@HistoryActivity).setMessage("¿Borrar todos los viajes guardados?")
                    .setPositiveButton("Borrar") { _, _ -> Store(this@HistoryActivity).clear(); render() }
                    .setNegativeButton("Cancelar", null).show()
            }
        })
        list.addView(TextView(this).apply {
            textSize = 12f; alpha = 0.7f
            text = "\n≈ = estimado con los km y el consumo aprendido. Sin ≈ = medido con el % de salida y de llegada."
        })
    }
}
