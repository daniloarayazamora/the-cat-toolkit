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
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Cargas: un renglón por carga (fecha, de qué hora a qué hora, kWh cargados y de qué % a qué %). */
class ChargesActivity : Activity() {
    private lateinit var list: LinearLayout
    private val es = Locale("es", "CL")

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

    override fun onResume() { super.onResume(); render() }

    private fun duration(ms: Long): String {
        val min = (ms / 60_000).toInt()
        return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    }

    private fun pct(j: JSONObject, k: String) = j.opt(k)?.takeIf { it != JSONObject.NULL }?.toString()

    /** Salud de la batería: capacidad estimada en las cargas largas de casa y su tendencia. */
    private fun healthSection() {
        val samples = BatteryHealth(this).all().sortedByDescending { it.tMs }
        list.addView(TextView(this).apply { textSize = 18f; setTypeface(typeface, Typeface.BOLD); text = "Salud de la batería"; setPadding(0, 12, 0, 0) })
        val sum = BatteryHealth.summary(samples)
        list.addView(TextView(this).apply {
            textSize = 15f
            text = if (sum == null) "Aún sin mediciones. Se mide sola en cada carga en casa de al menos ${BatteryHealth.MIN_PCT} % " +
                "con el % de inicio real (indicado o leído con la cámara) y que llegue a lleno o a otra lectura."
            else String.format(es, "Capacidad ≈ %.1f kWh (nominal %.1f) · %d mediciones", sum.first, Charger.BATTERY_KWH, samples.size) +
                (sum.second?.let { String.format(es, "\nCambio desde las primeras: %+.1f %%", it) } ?: "\nTendencia: hace falta al menos un mes de mediciones")
        })
        val day = SimpleDateFormat("d MMM yyyy", es)
        samples.take(8).forEach { m ->
            list.addView(TextView(this).apply {
                textSize = 13f; alpha = 0.75f
                text = String.format(es, "%s · %d→%d %% · %.1f kWh ⇒ %.1f kWh", day.format(Date(m.tMs)), m.fromSoc, m.toSoc, m.kwh, m.capacityKwh)
            })
        }
        list.addView(TextView(this).apply {
            textSize = 12f; alpha = 0.6f; setPadding(0, 4, 0, 20)
            text = "Calculada con eficiencia de carga fija de 90 %: el valor exacto puede errar unos kWh; lo que importa es si baja con los meses."
        })
    }

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Cargas" })
        list.addView(android.widget.Button(this).apply {
            isAllCaps = false; textSize = 16f; text = "➕ Registrar carga a mano"
            setOnClickListener { ManualCharge.show(this@ChargesActivity) { render() } }
        })
        // La salud de la batería se mide con cargas en casa: solo con cargador
        if (Charger.configured(this)) healthSection()
        val all = ChargeLog(this).all()
        if (all.isEmpty()) {
            list.addView(TextView(this).apply {
                textSize = 15f; setPadding(0, 24, 0, 0)
                text = "Todavía no hay cargas.\n\nSe registran solas al cargar en casa (con el cargador configurado) y fuera de casa cuando lees el " +
                    "tablero con la cámara. También puedes registrarlas a mano con el botón de arriba."
            })
            return
        }
        val kwh = all.sumOf { it.optDouble("kwh", 0.0) }
        list.addView(TextView(this).apply {
            textSize = 14f; alpha = 0.8f; setPadding(0, 8, 0, 16)
            text = String.format(es, "%d cargas · %.1f kWh · %s cargando", all.size, kwh,
                duration(all.sumOf { it.optLong("fin") - it.optLong("inicio") }))
        })
        val day = SimpleDateFormat("EEE d MMM", es)
        val hour = SimpleDateFormat("HH:mm", Locale.US)
        for (c in all) {
            val start = c.optLong("inicio"); val end = c.optLong("fin")
            val open = c.optBoolean("en_curso")
            val sameDay = SimpleDateFormat("yyyyMMdd", Locale.US).let { it.format(Date(start)) == it.format(Date(end)) }
            val outside = c.optString("lugar") == "fuera"
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(8, 20, 8, 20)
                addView(TextView(context).apply {
                    textSize = 17f; setTypeface(typeface, Typeface.BOLD)
                    text = day.format(Date(start)).replaceFirstChar { it.uppercase() } + "  " + hour.format(Date(start)) + " – " +
                        (if (open) "en curso" else (if (sameDay) "" else day.format(Date(end)) + " ") + hour.format(Date(end))) +
                        (if (outside) "  · fuera" else "") + (if (c.optBoolean("parcial")) "  · parcial" else "") +
                        (c.optString("gratis").takeIf { it.isNotEmpty() }?.let { "  · gratis" } ?: "")
                })
                val a = pct(c, "pct_inicio"); val b = pct(c, "pct_fin")
                addView(TextView(context).apply {
                    textSize = 14f; alpha = 0.8f
                    text = String.format(es, "%s · %s%.1f kWh · +%.0f %%", duration(end - start), if (outside) "≈" else "",
                        c.optDouble("kwh"), c.optDouble("pct_cargado")) +
                        (if (a != null && b != null) " · $a % → $b %" else " · sin % del auto") +
                        (c.opt("kw")?.takeIf { it != JSONObject.NULL }?.let { kw ->
                            String.format(es, "\n≈ %.1f kW a la batería", (kw as Number).toDouble()) + when (c.optString("fuente")) {
                                "medida" -> " (medido, ${c.optInt("lecturas")} lecturas)"; "este_cargador" -> " (este cargador)"; "sonda" -> " (medido por la sonda CAN)"; else -> " (según el auto)" }
                        } ?: "")
                })
                Places.latLon(c, "lat", "lon")?.let { (lat, lon) ->
                    addView(TextView(context).apply {
                        textSize = 15f; setTextColor(android.graphics.Color.rgb(90, 160, 255)); setPadding(0, 6, 0, 0)
                        text = "📍 Ver lugar en Maps"
                        setOnClickListener { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(Places.pointUrl(lat, lon)))) }
                    })
                }
            })
        }
        list.addView(Button(this).apply {
            text = "Borrar cargas"; isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@ChargesActivity).setMessage("¿Borrar todas las cargas guardadas?")
                    .setPositiveButton("Borrar") { _, _ -> ChargeLog(this@ChargesActivity).clear(); render() }
                    .setNegativeButton("Cancelar", null).show()
            }
        })
        list.addView(TextView(this).apply {
            textSize = 12f; alpha = 0.7f
            text = "\nEn casa los kWh son los que entregó el cargador. Fuera (≈) se estiman con el % ganado según el tablero."
        })
    }
}
