package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/**
 * Domótica (25-dic, pedido del usuario): lo que no es la secadora ni el cargador.
 * - Respaldo de la casa: el teléfono de la casa informa cada 10 min ("casa_enchufes", [Casa.onMessage]) que su regla de
 *   enchufes está viva, cómo está la nube de Tuya y los kWh de hoy. Sin informe en 30 min → aviso una vez (el 19-dic la
 *   regla quedó muerta 6 días sin que nadie supiera).
 * - Consumo de hoy de la secadora y la cocina (lo mide la casa, que lee los enchufes siempre).
 * - Tele: prender/apagar por el teléfono de la casa (orden por Drive, ~1 min) y los resúmenes en la tele.
 */
object Domotica {
    private const val MUDO_MS = 30 * 60_000L
    private fun prefs(c: Context) = c.getSharedPreferences("domotica", Context.MODE_PRIVATE)

    /** Cada lectura de los enchufes (30 s): avisa si el respaldo de la casa dejó de informar. Manejando, espera. */
    fun revisar(c: Context, avisar: (String, String) -> Unit) {
        val r = Casa.enchufes(c)?.optLong("recibido") ?: return
        val mudo = System.currentTimeMillis() - r
        val p = prefs(c)
        if (mudo < MUDO_MS) { if (p.getBoolean("avisado_mudo", false)) { p.edit().putBoolean("avisado_mudo", false).apply(); Events.add("respaldo de la casa: volvió a informar") }; return }
        if (p.getBoolean("avisado_mudo", false) || Drive.active) return
        p.edit().putBoolean("avisado_mudo", true).apply()
        Events.add("respaldo de la casa: sin informe hace ${mudo / 60_000L} min")
        avisar("⚠ El respaldo de la casa no responde", "Hace ${mudo / 60_000L} min que el teléfono de la casa no informa: la regla de la " +
            "secadora, la cocina y el cargador puede no estar funcionando. Revisa que tenga corriente y Wi-Fi.")
    }

    private fun hace(ms: Long): String { val m = ms / 60_000L; return if (m < 1) "recién" else if (m < 60) "hace $m min" else "hace ${m / 60} h ${m % 60} min" }

    fun bloque(a: Activity, list: LinearLayout) {
        val d = a.resources.displayMetrics.density
        fun titulo(t: String) = list.addView(TextView(a).apply { textSize = 18f; setTypeface(typeface, Typeface.BOLD); text = t; setPadding(0, (20 * d).toInt(), 0, 0) })
        titulo("🏠 Respaldo de la casa")
        val e = Casa.enchufes(a)
        val now = System.currentTimeMillis()
        list.addView(TextView(a).apply {
            textSize = 15f
            text = if (e == null) "Aún sin informe del teléfono de la casa (llega cada 10 min)." else buildString {
                val r = e.optLong("recibido")
                append(if (now - r < MUDO_MS) "✔ Regla de enchufes funcionando · ${hace(now - r)}" else "⚠ Sin noticias de la casa ${hace(now - r)}")
                append("\n☁ Nube de Tuya: " + when (e.optString("nube")) { "vencida" -> "⚠ vencida (renovar en iot.tuya.com)"; "error" -> "⚠ con error"; else -> "OK" })
                e.optJSONObject("kwh")?.takeIf { e.optString("dia") == java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date()) }?.let { k ->
                    append(String.format(Locale("es", "CL"), "\n⚡ Hoy: secadora %.2f kWh · cocina %.2f kWh", k.optDouble("secadora", 0.0), k.optDouble("cocina", 0.0)))
                }
                // 25-dic: con el PC apagado, la casa hace su trabajo (preguntas, tele, bajar viajes y notas)
                when (e.optString("pc")) {
                    "apagado" -> append("\n🖥 PC apagado ${hace(now - e.optLong("pc_visto"))}: la casa responde las preguntas y baja los viajes")
                    "ok" -> append("\n🖥 PC prendido")
                }
            }
        })
        titulo("📺 Tele")
        fun orden(o: String, ok: String) {
            Toast.makeText(a, "Enviando…", Toast.LENGTH_SHORT).show()
            kotlin.concurrent.thread { val err = Casa.orden(a, o); a.runOnUiThread { Toast.makeText(a, err?.let { "No se pudo: $it" } ?: ok, Toast.LENGTH_LONG).show() } }
        }
        list.addView(LinearLayout(a).apply {
            addView(Button(a).apply { isAllCaps = false; text = "Prender"; setOnClickListener { orden("teleon", "En ~1 min la casa prende la tele") } }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(a).apply { isAllCaps = false; text = "Apagar"; setOnClickListener { orden("teleoff", "En ~1 min la casa apaga la tele") } }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(a).apply { isAllCaps = false; text = "Resúmenes"; setOnClickListener {
                Toast.makeText(a, "Abriendo en la tele…", Toast.LENGTH_SHORT).show()
                Tele.mostrar(a, null) { r -> Toast.makeText(a, r, Toast.LENGTH_LONG).show() }
            } }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }
}
