package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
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
import kotlin.concurrent.thread

/** ☰ → Vigilancia del auto: órdenes al teléfono cámara (modo robo, fotos, ubicación, audio) y el historial de avisos. */
class VigilanciaActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        setContentView(ScrollView(this).apply { addView(list) })
    }

    override fun onResume() { super.onResume(); render() }

    private fun send(cmd: String, extra: JSONObject = JSONObject(), done: String) = thread {
        val r = runCatching { Vigilancia.command(cmd, extra) }
        runOnUiThread { Toast.makeText(this, r.exceptionOrNull()?.let { "No se pudo: ${it.message}" } ?: done, Toast.LENGTH_LONG).show() }
    }

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply { textSize = 22f; setTypeface(typeface, Typeface.BOLD); text = "Vigilancia del auto" })
        if (!Fcm.configured) {
            list.addView(TextView(this).apply { textSize = 15f; text = "\nFalta configurar Firebase (ver instrucciones). Sin eso no llegan los avisos." })
            return
        }
        list.addView(TextView(this).apply {
            textSize = 14f; alpha = 0.8f
            text = "El teléfono del auto avisa si suena la alarma. Con el modo robo manda ubicación, fotos de ambas cámaras y audio cada pocos minutos.\n"
        })
        CarPhoneWatch.lastSeen(this)?.let { b ->
            val min = (System.currentTimeMillis() - b.optLong("ts")) / 60_000
            list.addView(TextView(this).apply {
                textSize = 14f
                text = "Visto por Bluetooth hace $min min · batería ${b.optInt("bateria")} %" +
                    (if (b.optBoolean("cargando")) " (cargando)" else "") +
                    (if (b.optBoolean("calibrada")) " · alarma calibrada" else " · alarma SIN calibrar") +
                    (if (b.optBoolean("robo")) " · MODO ROBO" else "") + "\n"
            })
        }
        fun btn(label: String, f: () -> Unit) = list.addView(Button(this).apply { text = label; isAllCaps = false; setOnClickListener { f() } })
        btn("🔔 Probar aviso (ida y vuelta)") { send("prueba", done = "Enviado. En unos segundos debería sonar la prueba.") }
        btn("🚨 Activar modo robo") { send("robo", JSONObject().put("on", true), "Modo robo activado: irán llegando ubicación y fotos.") }
        btn("Desactivar modo robo") { send("robo", JSONObject().put("on", false), "Modo robo desactivado.") }
        btn("📷 Fotos ahora (ambas cámaras)") { send("fotos", done = "Pedido. Llegan en un minuto aprox.") }
        btn("📍 Ubicación ahora") { send("ubicacion", done = "Pedido.") }
        btn("🎙 Grabar audio 30 s") { send("audio", done = "Pedido. Llega en un minuto aprox.") }
        btn("Estado del teléfono del auto") { send("estado", done = "Pedido.") }

        list.addView(TextView(this).apply { textSize = 17f; setTypeface(typeface, Typeface.BOLD); text = "\nÚltimos avisos" })
        val h = Vigilancia.history(this)
        if (h.length() == 0) list.addView(TextView(this).apply { text = "Todavía no hay avisos." })
        val fmt = SimpleDateFormat("EEE d MMM HH:mm", Locale("es", "CL"))
        for (i in h.length() - 1 downTo 0) {
            val j = h.optJSONObject(i) ?: continue
            val (text, links) = Vigilancia.split(j)
            list.addView(TextView(this).apply {
                textSize = 14f; setPadding(0, 14, 0, 2)
                this.text = fmt.format(Date(j.optLong("ts"))) + " · " + j.optString("t") + (if (text.isNotEmpty()) "\n$text" else "")
            })
            // Enlaces abreviados: "📷 Tablero · 📷 Conductor · 🎙 Audio · 📍 Mapa", cada uno se toca
            if (links.isNotEmpty()) list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                for ((name, url) in links) addView(TextView(context).apply {
                    this.text = name; textSize = 14f; setPadding(0, 4, 28, 10)
                    setTextColor(android.graphics.Color.rgb(90, 160, 255))
                    setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                })
            })
        }
    }
}
