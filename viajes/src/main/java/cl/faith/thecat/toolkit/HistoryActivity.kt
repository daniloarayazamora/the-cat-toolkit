package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Viajes (rediseño 8-dic): totales en tres cifras, viajes agrupados por día y una tarjeta limpia por viaje
 * (horas, km, duración, energía y una barra). El resumen animado de cada viaje tiene un ícono de estado que
 * muestra su ciclo: 🐱 Pedir → ⏳ Preparando → ▶ Nuevo → ▶ Visto. El detalle (y el mapa) se abre al tocar la tarjeta.
 */
class HistoryActivity : Activity() {
    private val es = Locale("es", "CL")
    private val d by lazy { resources.displayMetrics.density }
    private fun px(v: Int) = (v * d).toInt()
    private fun duration(min: Int) = if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    private lateinit var list: LinearLayout
    /** Cuántos viajes se dibujan (con la Cronología de Google son ~1.400). */
    private var shownCount = 60

    private val NARANJO = Color.rgb(0xE8, 0x71, 0x0A)
    private val AMBAR = Color.rgb(0xF2, 0xB1, 0x34)
    private val GRIS = Color.rgb(0x8B, 0x94, 0x9E)
    private val ROJO = Color.rgb(0xE5, 0x53, 0x4B)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14), px(14), px(14), px(24)) }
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
        Resumen.alLlegar = { render() }                    // llegó un resumen: el ícono cambia solo
        // Viajes de antes: ruta completa y anillo desde el registro por segundo del Moto (una vez por viaje)
        Thread { if (runCatching { TripRoute.completar(this, Store(this)) }.getOrDefault(0) > 0) runOnUiThread { render() } }.start()
    }

    override fun onPause() { super.onPause(); Resumen.alLlegar = null }

    /** Dos barras finas como el anillo: azul lo gastado (batería), verde lo regenerado (anillo). */
    private class Barras(c: android.content.Context, val gasto: Double, val gen: Double, val max: Double) : View(c) {
        private val pa = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val d = c.resources.displayMetrics.density
        override fun onDraw(cv: android.graphics.Canvas) {
            val h = (height - 2 * d) / 2; val r = h / 2
            pa.color = Color.argb(35, 128, 128, 128)
            cv.drawRoundRect(0f, 0f, width.toFloat(), h, r, r, pa); cv.drawRoundRect(0f, h + 2 * d, width.toFloat(), 2 * h + 2 * d, r, r, pa)
            pa.color = Anillo.AZUL
            if (gasto > 0) cv.drawRoundRect(0f, 0f, maxOf(h, (width * gasto / max).toFloat()), h, r, r, pa)
            pa.color = Anillo.VERDE
            if (gen > 0) cv.drawRoundRect(0f, h + 2 * d, maxOf(h, (width * gen / max).toFloat()), 2 * h + 2 * d, r, r, pa)
        }
    }

    private fun fondo(color: Int, radio: Float = 14f, borde: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = radio * d
        borde?.let { setStroke(px(1), it) }
    }

    private fun texto(t: CharSequence, sp: Float, color: Int? = null, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = sp; color?.let { setTextColor(it) }; if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    // ------------------------------------------------------------ cabecera

    private fun cabecera(trips: List<JSONObject>, uses: List<TripUse?>) {
        val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fila.addView(texto("Viajes", 24f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        // Atajos compactos (antes eran dos botones anchos)
        if (!Edition.amigos) fila.addView(chip("🐱 Resúmenes", NARANJO, relleno = false) {
            startActivity(Intent(this, ResumenActivity::class.java))
        })
        Store(this).all().firstOrNull { Places.latLon(it, "fin_lat", "fin_lon") != null }?.let { t ->
            val (la, lo) = Places.latLon(t, "fin_lat", "fin_lon")!!
            fila.addView(chip("📍 El auto", GRIS, relleno = false) {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:$la,$lo?q=$la,$lo(Aquí quedó el auto)")))
            }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = px(8) })
        }
        list.addView(fila)

        val own = trips.indices.filter { !Store.imported(trips[it]) }
        val km = own.sumOf { trips[it].optDouble("km", 0.0) }
        val kwh = own.sumOf { uses[it]?.kwh ?: 0.0 }
        val min = own.sumOf { trips[it].optInt("minutos") }
        val cifras = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(12), 0, px(4)) }
        fun cifra(v: String, et: String) = cifras.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = fondo(Color.argb(28, 128, 128, 128))
            setPadding(px(6), px(10), px(6), px(10))
            addView(texto(v, 19f, bold = true).apply { gravity = Gravity.CENTER })
            addView(texto(et, 12f, GRIS).apply { gravity = Gravity.CENTER })
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(px(3), 0, px(3), 0) })
        cifra("${own.size}", "viajes")
        cifra(String.format(es, "%.0f km", km), duration(min))
        cifra(String.format(es, "%.0f kWh", kwh), if (km > 0) String.format(es, "%.0f Wh/km", kwh * 1000 / km) else "consumo")
        list.addView(cifras)
        // 🧳 Viajes largos (8-dic): acceso directo, aunque sus tramos queden muy abajo en la lista
        if (!Edition.amigos) {
            val largos = Resumen.guiones(this, "viaje").mapNotNull { f -> Resumen.leer(f)?.takeIf { it.optBoolean("travesia") }?.let { f.nameWithoutExtension to it } }
                .sortedByDescending { it.second.optLong("inicio_ms") }
            if (largos.isNotEmpty()) {
                list.addView(texto("🧳 Viajes largos", 13f, GRIS, bold = true).apply { setPadding(px(4), px(10), 0, px(4)) })
                val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for ((k, g) in largos) {
                    val ini = Date(g.optLong("inicio_ms"))
                    val nombre = g.optString("titulo").substringAfter("Viaje a ").substringBefore(",")
                    val nuevo = !Resumen.prefs(this).getBoolean("visto_$k", false)
                    fila.addView(chip("$nombre · " + SimpleDateFormat("MMM yyyy", es).format(ini), NARANJO, relleno = nuevo) {
                        startActivity(Intent(this, ResumenActivity::class.java).putExtra(ResumenActivity.EXTRA_CLAVE, k))
                    }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = px(8) })
                }
                list.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(fila) })
            }
        }
        val nImp = trips.size - own.size
        if (nImp > 0) list.addView(texto("+ $nImp viajes de la Cronología de Google (solo registro, no suman)", 12f, GRIS).apply { setPadding(px(4), px(4), 0, 0) })
    }

    /** Pastilla tocable (atajos y estado del resumen). */
    private fun chip(t: String, color: Int, relleno: Boolean, accion: () -> Unit) = TextView(this).apply {
        text = t; textSize = 13f; setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (relleno) Color.WHITE else color)
        background = if (relleno) fondo(color, 16f) else fondo(Color.TRANSPARENT, 16f, color)
        setPadding(px(11), px(6), px(11), px(6))
        setOnClickListener { accion() }
    }

    // ------------------------------------------------------------ estado del resumen de un viaje

    private fun estadoResumen(t: JSONObject): View? {
        // Los de la Cronología de Google y Mini Cat también: breve (inicio, fin, horas y km), o el de un viaje largo armado en el PC
        if (Edition.amigos || !TripRoute.ended(t)) return null
        val ini = t.optLong("inicio")
        val k = Resumen.claveViaje(this, ini)
        val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun pedir(tele: Boolean) {
            Resumen.marcarPedido(this, ini); render()
            Pc.generar(this, ini, tele, t) { j ->
                val r = j.optString("respuesta")
                when {
                    j.optBoolean("no_aplica") -> Resumen.marcarSinResumen(this, ini)          // no se vuelve a ofrecer
                    // Si el PC no contesta, el pedido no quedó: se vuelve a "Pedir"
                    r.startsWith("El PC no responde") || r.startsWith("El PC todavía") -> Resumen.prefs(this).edit().remove("pedido_$ini").apply()
                }
                Toast.makeText(this, r, Toast.LENGTH_LONG).show(); render()
            }
        }
        when (Resumen.estado(this, ini, k, t.optDouble("km", 99.0))) {
            Resumen.Estado.NO_APLICA -> return texto("Sin resumen · el auto casi no se movió", 12f, GRIS)
            Resumen.Estado.SIN_PEDIR -> {
                val breve = Resumen.breve(ini, t.optDouble("km", 99.0))
                fila.addView(chip(if (breve) "🐱 Pedir resumen breve" else "🐱 Pedir resumen", GRIS, relleno = false) {
                AlertDialog.Builder(this).setTitle(if (breve) "Resumen breve de este viaje" else "Resumen de este viaje")
                    .setMessage((if (breve) (if (ini < Resumen.DESDE_MS) "Este viaje es de antes del registro por segundo del Moto: " else "Es un viaje corto: ") +
                        "sale un resumen breve con el mapa, el tiempo, los km, la batería y el clima.\n\n" else "") +
                        "El PC lo prepara en unos minutos (en el Wi-Fi de la casa). Te llega un aviso cuando esté listo.")
                    .setPositiveButton("📱 Para el teléfono") { _, _ -> pedir(false) }
                    .setNeutralButton("📺 Y abrirlo en la tele") { _, _ -> pedir(true) }
                    .setNegativeButton("Cancelar", null).show()
                })
            }
            Resumen.Estado.PENDIENTE -> fila.addView(chip("🕓 Pendiente", AMBAR, relleno = false) {
                AlertDialog.Builder(this).setTitle("Resumen pendiente")
                    .setMessage("El PC ya tiene este viaje en su cola y lo hará solo (va de a 3 viajes cada pocos minutos, primero los más nuevos). Te avisa cuando esté.\n\n¿Lo adelantas?")
                    .setPositiveButton("📱 Adelantar") { _, _ -> pedir(false) }
                    .setNeutralButton("📺 Adelantar y abrir en la tele") { _, _ -> pedir(true) }
                    .setNegativeButton("Esperar", null).show()
            })
            Resumen.Estado.PREPARANDO -> {
                val desde = SimpleDateFormat("HH:mm", es).format(Date(Resumen.pedidoMs(this, ini)))
                fila.addView(chip("⏳ Preparando…", AMBAR, relleno = false) {
                    Toast.makeText(this, "Pedido a las $desde. El PC lo está preparando; te avisa cuando esté.", Toast.LENGTH_LONG).show()
                })
                fila.addView(texto("  pedido $desde", 12f, GRIS))
            }
            Resumen.Estado.NO_LLEGO -> fila.addView(chip("⚠ No llegó · pedir de nuevo", ROJO, relleno = false) { pedir(false) })
            Resumen.Estado.NUEVO, Resumen.Estado.VISTO -> {
                val nuevo = Resumen.estado(this, ini, k) == Resumen.Estado.NUEVO
                fila.addView(chip(if (nuevo) "▶ Resumen nuevo" else "▶ Ver resumen", NARANJO, relleno = nuevo) {
                    startActivity(Intent(this, ResumenActivity::class.java).putExtra(ResumenActivity.EXTRA_CLAVE, k))
                })
                fila.addView(chip("📺", NARANJO, relleno = false) {
                    Toast.makeText(this, "Abriéndolo en la tele…", Toast.LENGTH_SHORT).show()
                    Tele.mostrar(this, k!!) { r -> Toast.makeText(this, r, Toast.LENGTH_LONG).show() }
                }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = px(8) })
            }
        }
        return fila
    }

    // ------------------------------------------------------------ lista

    /** Ofrece unir [t] con el viaje que viene después (si se puede) y lo hace fuera de la pantalla. */
    private fun ofrecerUnir(trips: List<JSONObject>, t: JSONObject) {
        val hour = SimpleDateFormat("HH:mm", Locale.US)
        val sig = Unir.siguiente(trips, t)
        fun desc(v: JSONObject) = String.format(es, "%s → %s · %.1f km", hour.format(Date(v.optLong("inicio"))), hour.format(Date(v.optLong("fin"))), v.optDouble("km"))
        val msg = when {
            sig == null -> "No hay un viaje después de este para unir."
            !Unir.sePuede(t, sig) -> "Este viaje o el siguiente sigue en curso, o no es del Moto (Cronología, Mini Cat): no se pueden unir."
            else -> null
        }
        if (msg != null) { AlertDialog.Builder(this).setMessage(msg).setPositiveButton("OK", null).show(); return }
        val pausa = ((sig!!.optLong("inicio") - t.optLong("fin")) / 60_000).coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("¿Unir con el viaje siguiente?")
            .setMessage(String.format(es, "%s\n%s\n\nQuedan como un solo viaje de %.1f km (con una pausa de %d min). El PC rehace la nota y el resumen del viaje completo.",
                desc(t), desc(sig), t.optDouble("km") + sig.optDouble("km"), pausa))
            .setPositiveButton("Unir") { _, _ ->
                Thread {
                    val u = runCatching { Unir.unir(this, t, sig) }.getOrNull()
                    runOnUiThread {
                        if (u == null) AlertDialog.Builder(this).setMessage("No se pudo unir.").setPositiveButton("OK", null).show()
                        render()
                    }
                }.start()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun render() {
        list.removeAllViews()
        Resumen.indiceViajes = null; Resumen.cola = null; Resumen.lugaresCache.clear()
        val trips = Store(this).all()
        val uses = trips.map { TripUseCalc.of(it) }
        cabecera(trips, uses)
        if (trips.isEmpty()) {
            list.addView(texto("\nTodavía no hay viajes.\n\nCon el modo manejo activo, aquí aparece cada viaje.", 15f))
            return
        }
        val gens = trips.map { Anillo.generado(it) }
        val maxBar = maxOf(0.1, uses.maxOfOrNull { it?.kwh ?: 0.0 } ?: 0.0, gens.maxOfOrNull { it ?: 0.0 } ?: 0.0)
        val diaFmt = SimpleDateFormat("EEEE d 'de' MMMM", es)
        val hour = SimpleDateFormat("HH:mm", Locale.US)
        val diaClave = SimpleDateFormat("yyyyMMdd", Locale.US)
        val ripple = TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }.resourceId
        val diasConResumen = Resumen.guiones(this, "dia").map { it.nameWithoutExtension.removePrefix("dia_") }.toSet()
        // Viajes largos cuyo primer tramo ya tiene su propio resumen: van en el encabezado del día en que partiste
        val largos = Resumen.guiones(this, "viaje").filter { it.name.endsWith("_largo.json") }.associate { it.nameWithoutExtension.substring(6, 14) to it.nameWithoutExtension }
        var diaActual = ""
        for ((i, tu) in trips.zip(uses).withIndex()) {
            if (i >= shownCount) {
                list.addView(chip("Mostrar 100 viajes más (quedan ${trips.size - shownCount})", GRIS, relleno = false) { shownCount += 100; render() },
                    LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(14); gravity = Gravity.CENTER_HORIZONTAL })
                break
            }
            val (t, use) = tu; val gen = gens[i]
            val ini = t.optLong("inicio"); val ended = TripRoute.ended(t)

            // Encabezado del día (con su resumen del día, si existe)
            val dk = diaClave.format(Date(ini))
            if (dk != diaActual) {
                diaActual = dk
                val delDia = trips.filter { diaClave.format(Date(it.optLong("inicio"))) == dk && !Store.imported(it) }
                val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(px(4), px(20), 0, px(6)) }
                val hoy = diaClave.format(Date()); val ayer = diaClave.format(Calendar.getInstance().apply { add(Calendar.DATE, -1) }.time)
                val nombre = when (dk) { hoy -> "Hoy"; ayer -> "Ayer"; else -> diaFmt.format(Date(ini)).replaceFirstChar { it.uppercase() } }
                fila.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(texto(nombre, 15f, bold = true))
                    if (delDia.size > 1) addView(texto(String.format(es, "%d viajes · %.0f km", delDia.size, delDia.sumOf { it.optDouble("km", 0.0) }), 12f, GRIS))
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (!Edition.amigos && dk in diasConResumen) fila.addView(chip("▶ Día", NARANJO, relleno = false) {
                    startActivity(Intent(this, ResumenActivity::class.java).putExtra(ResumenActivity.EXTRA_CLAVE, "dia_$dk"))
                })
                if (!Edition.amigos) largos[dk]?.let { kl ->
                    fila.addView(chip("▶ Viaje largo", NARANJO, relleno = !Resumen.prefs(this).getBoolean("visto_$kl", false)) {
                        startActivity(Intent(this, ResumenActivity::class.java).putExtra(ResumenActivity.EXTRA_CLAVE, kl))
                    }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = px(8) })
                }
                list.addView(fila)
            }

            // Tarjeta del viaje
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = fondo(Color.argb(24, 128, 128, 128))
                foreground = getDrawable(ripple)
                setPadding(px(14), px(12), px(14), px(12))
                isClickable = true
                setOnClickListener {
                    startActivity(Intent(this@HistoryActivity, TripSummaryActivity::class.java).putExtra(TripSummaryActivity.EXTRA_ID, t.optLong("id")))
                }
                // 9-dic: mantener apretado → unir con el viaje siguiente (una ida y vuelta partida en varios)
                setOnLongClickListener { ofrecerUnir(trips, t); true }
            }
            // Fila 1: horas a la izquierda, km a la derecha
            card.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(texto(hour.format(Date(ini)) + " → " + (if (ended) hour.format(Date(t.optLong("fin"))) else "en curso"), 17f, bold = true),
                    LinearLayout.LayoutParams(0, -2, 1f))
                addView(texto(String.format(es, "%.1f km", t.optDouble("km")), 17f, bold = true))
            })
            // De dónde a dónde (17-dic, pedido del usuario): el mismo origen → destino del resumen, si ya llegó
            if (!Edition.amigos && ended) Resumen.claveViaje(this, ini)?.let { Resumen.lugaresViaje(this, it) }?.let { lug ->
                card.addView(texto(lug, 14f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, px(2), 0, 0) })
            }
            // Fila 2: duración, energía y batería en una sola línea gris
            val partes = mutableListOf(duration(t.optInt("minutos")))
            use?.let { u -> partes += String.format(es, "%s%.1f kWh", if (u.measured) "" else "≈", u.kwh) }
            gen?.let { g -> partes += String.format(es, "♻ %.1f kWh", g) }
            val a = t.opt("soc_salida")?.takeIf { it != JSONObject.NULL }; val b = t.opt("soc_llegada")?.takeIf { it != JSONObject.NULL }
            if (a != null || b != null) partes += "${a ?: "?"} → ${b ?: "?"} %"
            if (t.has("temp_c")) partes += String.format(es, "%.0f °C", t.getDouble("temp_c"))
            t.optJSONArray("unidos")?.let { partes += "🔗 ${it.length() + 1} tramos" }
            when (t.optString("origen")) {
                "google" -> partes += "📍 Cronología"
                "minicat" -> partes += "🚗 " + (t.optString("conductor", "").takeIf { it.isNotEmpty() && it != "null" } ?: "Mini Cat")
            }
            card.addView(texto(partes.joinToString(" · "), 13f, GRIS).apply { setPadding(0, px(3), 0, 0) })
            if (use != null || gen != null)
                card.addView(Barras(this, use?.kwh ?: 0.0, gen ?: 0.0, maxBar), LinearLayout.LayoutParams(-1, px(9)).apply { topMargin = px(8) })
            estadoResumen(t)?.let { card.addView(it, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(10) }) }
            list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
        }

        // Pie: leyenda y borrar (discreto, al final)
        list.addView(texto("● azul gastado · ● verde regenerado (anillo) · ≈ estimado con los km", 12f, GRIS).apply { setPadding(px(4), px(16), 0, px(8)) })
        list.addView(texto("Borrar historial", 13f, ROJO).apply {
            setPadding(px(4), px(8), px(4), px(8))
            setOnClickListener {
                AlertDialog.Builder(this@HistoryActivity).setMessage("¿Borrar todos los viajes guardados?")
                    .setPositiveButton("Borrar") { _, _ -> Store(this@HistoryActivity).clear(); render() }
                    .setNegativeButton("Cancelar", null).show()
            }
        })
    }
}
