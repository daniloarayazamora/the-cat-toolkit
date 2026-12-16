package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Cat Casa (16-dic, pedido del usuario): el teléfono de la casa vigila con su cámara (casa/vigilancia.py + app
 * casacam). Este lado:
 * - manda un latido firmado por la red local cada ~2 min (UDP 8090, formato de [Fcm.pack]): así la casa sabe que estás
 *   y en qué modo la quieres (auto: vigila cuando no estás; siempre; apagado). Fuera de casa no llega, y eso es la señal.
 * - guarda lo que la casa informa por Firebase: "casa_estado" (sin notificación), "casa_foto" y "casa_mov" (con aviso).
 */
object Casa {
    const val PUERTO = 8090
    private fun p(c: Context) = c.getSharedPreferences("casa", 0)

    fun modo(c: Context) = p(c).getString("modo", "auto")!!
    fun setModo(c: Context, m: String) { p(c).edit().putString("modo", m).apply(); kotlin.concurrent.thread { latido(c) } }
    fun estado(c: Context): JSONObject? = p(c).getString("estado", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
    fun fotos(c: Context): JSONArray = runCatching { JSONArray(p(c).getString("fotos", "[]")) }.getOrDefault(JSONArray())

    /** Mensaje de la casa por Firebase; true si era de la casa. */
    fun onMessage(c: Context, j: JSONObject): Boolean {
        when (j.optString("t")) {
            "casa_estado" -> { p(c).edit().putString("estado", j.put("recibido", System.currentTimeMillis()).toString()).apply(); return true }
            "casa_foto", "casa_mov" -> {
                val a = fotos(c); a.put(JSONObject().put("url", j.optString("url")).put("hora", j.optString("hora_txt"))
                    .put("ts", j.optLong("ts")).put("mov", j.optString("t") == "casa_mov"))
                val keep = JSONArray(); for (i in maxOf(0, a.length() - 60) until a.length()) keep.put(a.get(i))
                p(c).edit().putString("fotos", keep.toString()).apply()
                return j.optString("t") == "casa_foto"   // casa_mov sigue al aviso normal (notificación)
            }
        }
        return false
    }

    /** Latido a la casa (solo llega si estamos en su red). */
    fun latido(c: Context) {
        val ip = estado(c)?.optString("ip")?.takeIf { it.isNotEmpty() } ?: return
        runCatching {
            val m = Fcm.pack("latido", JSONObject().put("modo", modo(c)))
            val b = JSONObject().put("m", m["m"]).put("s", m["s"]).toString().toByteArray()
            DatagramSocket().use { it.send(DatagramPacket(b, b.size, InetAddress.getByName(ip), PUERTO)) }
        }
    }

    /** Hilo del servicio: latido cada 2 min. */
    fun start(c: Context) {
        val app = c.applicationContext
        kotlin.concurrent.thread(isDaemon = true, name = "casa") {
            while (true) { latido(app); Thread.sleep(120_000) }
        }
    }
}

/** ☰ → Casa: modo de vigilancia, estado del teléfono de la casa y las últimas fotos. */
class CasaActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val scroll = ScrollView(this).apply { addView(list) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val s = insets.getInsets(android.view.WindowInsets.Type.systemBars()); v.setPadding(s.left, s.top, s.right, s.bottom)
            }
            insets
        }
        setContentView(scroll)
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply { textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD); text = "🏠 Casa" })
        val e = Casa.estado(this)
        val hora = SimpleDateFormat("dd-MM HH:mm", Locale.getDefault())
        list.addView(TextView(this).apply {
            textSize = 15f; setPadding(0, 16, 0, 16)
            text = if (e == null) "Aún no hay noticias del teléfono de la casa." else buildString {
                append(if (e.optBoolean("armado")) "● Vigilando" else "○ Sin vigilar")
                append(if (e.optBoolean("en_casa")) " · te ve en casa" else " · no estás en casa")
                if (!e.optBoolean("camara_ok", true)) append("\n⚠ La cámara no responde")
                e.optLong("ultimo_mov").takeIf { it > 0 }?.let { append("\nÚltimo movimiento: ${hora.format(Date(it))}") }
                append("\nInforme del ${hora.format(Date(e.optLong("recibido")))}")
            }
        })
        list.addView(TextView(this).apply { textSize = 14f; alpha = 0.7f; text = "Vigilar:" })
        val modos = listOf("auto" to "Automático: cuando no estés en casa", "siempre" to "Siempre", "apagado" to "Apagado")
        list.addView(RadioGroup(this).apply {
            modos.forEachIndexed { i, (k, t) -> addView(RadioButton(context).apply { id = 100 + i; text = t; isChecked = Casa.modo(context) == k }) }
            setOnCheckedChangeListener { _, id -> Casa.setModo(context, modos[id - 100].first) }
        })
        list.addView(TextView(this).apply {
            textSize = 12f; alpha = 0.6f
            text = "El modo se le pasa al teléfono de la casa por la red de la casa: si cambias fuera, se aplica al volver."
        })
        e?.optString("carpeta")?.takeIf { it.startsWith("http") }?.let { url ->
            list.addView(Button(this).apply { text = "Abrir carpeta en Drive"; isAllCaps = false
                setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } })
        }
        val f = Casa.fotos(this)
        list.addView(TextView(this).apply { textSize = 16f; setPadding(0, 24, 0, 8); setTypeface(typeface, android.graphics.Typeface.BOLD)
            text = if (f.length() == 0) "Sin fotos todavía" else "Últimas fotos" })
        val dia = SimpleDateFormat("EEE dd-MM", Locale("es"))
        for (i in f.length() - 1 downTo maxOf(0, f.length() - 30)) {
            val o = f.getJSONObject(i)
            list.addView(Button(this).apply {
                isAllCaps = false; textAlignment = android.view.View.TEXT_ALIGNMENT_VIEW_START
                text = (if (o.optBoolean("mov")) "🚶 " else "📷 ") + dia.format(Date(o.optLong("ts"))) + " " + o.optString("hora")
                setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(o.optString("url")))) }
            })
        }
    }
}
