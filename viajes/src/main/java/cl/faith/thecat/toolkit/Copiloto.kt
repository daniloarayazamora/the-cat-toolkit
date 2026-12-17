package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject

/**
 * Preguntas al copiloto del PC (por el Wi-Fi de la casa, ver [Pc]). 17-dic, pedido del usuario: va en la pantalla
 * principal y la pregunta sigue aunque salgas de la app (la IA del PC puede tardar minutos si estaba apagada): al volver
 * se ve la barra de "pensando" o la respuesta, y si no hay ninguna pantalla mirando, llega una notificación.
 */
object Copiloto {
    var pendiente: String? = null; private set
    var desde = 0L; private set
    private val oyentes = mutableSetOf<() -> Unit>()

    private fun prefs(c: Context) = c.getSharedPreferences("copiloto", 0)
    fun ultima(c: Context): JSONObject? = prefs(c).getString("ultima", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun preguntar(c: Context, texto: String) {
        if (pendiente != null) return
        val app = c.applicationContext
        pendiente = texto; desde = System.currentTimeMillis(); avisar()
        val datos = JSONObject().put("texto", texto)
        Bateria.pct(app)?.let { datos.put("soc", it) }
        Pc.pedir(app, "/pregunta", datos, esperaS = 300) { r ->
            r.put("pregunta", texto).put("hora", System.currentTimeMillis())
            prefs(app).edit().putString("ultima", r.toString()).apply()
            pendiente = null
            if (oyentes.isEmpty()) notificar(app, texto, r.optString("respuesta"))
            avisar()
        }
    }

    private fun avisar() = oyentes.toList().forEach { it() }

    private fun notificar(c: Context, pregunta: String, respuesta: String) = runCatching {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("copiloto") == null)
            nm.createNotificationChannel(NotificationChannel("copiloto", "Respuestas del copiloto", NotificationManager.IMPORTANCE_DEFAULT))
        val abrir = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(4107, android.app.Notification.Builder(c, "copiloto").setSmallIcon(R.drawable.ic_stat_cat)
            .setContentTitle("🐱 $pregunta").setContentText(respuesta)
            .setStyle(android.app.Notification.BigTextStyle().bigText(respuesta))
            .setContentIntent(abrir).setAutoCancel(true).build())
    }

    /** La caja: pregunta (texto o 🎤), barra de "pensando" con el tiempo, respuesta y, si trae plan de carga, "Aplicar". */
    class Caja(private val a: Activity, private val alResponder: ((String) -> Unit)? = null) : LinearLayout(a) {
        private val d = resources.displayMetrics.density
        private val pregunta = EditText(a)
        private val barra = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        private val pensando = TextView(a).apply { textSize = 13f; setTextColor(Color.rgb(170, 178, 189)) }
        private val respuesta = TextView(a).apply { textSize = 16f; setTextColor(Color.WHITE); setPadding(0, (6 * d).toInt(), 0, 0) }
        private val aplicar = Button(a).apply { visibility = View.GONE; isAllCaps = false }
        private val boton = Button(a).apply { text = "Preguntar"; isAllCaps = false }
        private var vistaHora = 0L
        private val oyente: () -> Unit = { post { pintar(true) } }
        private val reloj = object : Runnable { override fun run() { if (Copiloto.pendiente != null) { pintar(false); postDelayed(this, 1000) } } }

        init {
            orientation = VERTICAL; setPadding(0, (12 * d).toInt(), 0, (8 * d).toInt())
            // que el teclado no salte solo al abrir la pantalla: el foco inicial queda en la caja, no en el texto
            isFocusableInTouchMode = true; descendantFocusability = FOCUS_BEFORE_DESCENDANTS
            a.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            addView(TextView(a).apply { text = "🐱 Pregúntale al copiloto (en la casa)"; textSize = 16f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD) })
            val fila = LinearLayout(a).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            pregunta.apply {
                hint = "¿Me alcanza para ir a Santiago y volver?"; setTextColor(Color.WHITE); setHintTextColor(Color.rgb(110, 118, 129)); textSize = 15f
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND; isSingleLine = true
                setOnEditorActionListener { _, _, _ -> enviar(); true }
            }
            fila.addView(pregunta, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            fila.addView(Button(a).apply {
                text = "🎤"
                setOnClickListener {
                    runCatching {
                        a.startActivityForResult(Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "es-CL")
                            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "¿Qué le pregunto al copiloto?"), VOZ)
                    }
                }
            })
            boton.setOnClickListener { enviar() }
            fila.addView(boton)
            addView(fila)
            addView(TextView(a).apply { textSize = 12f; setTextColor(Color.rgb(110, 118, 129)); text = "Empieza con # para una respuesta rápida (Claude, ~2 s); sin #, la IA del PC (~1 min)" })
            addView(barra, LayoutParams(-1, (10 * d).toInt()).apply { topMargin = (4 * d).toInt() })
            addView(pensando); addView(respuesta); addView(aplicar)
            pintar(false)
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); oyentes += oyente; pintar(false); removeCallbacks(reloj); post(reloj) }
        override fun onDetachedFromWindow() { oyentes -= oyente; removeCallbacks(reloj); super.onDetachedFromWindow() }

        /** Llamar desde onActivityResult de la pantalla que la contiene (dictado por voz). */
        fun resultado(requestCode: Int, resultCode: Int, data: Intent?) {
            if (requestCode == VOZ && resultCode == Activity.RESULT_OK)
                data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { pregunta.setText(it); enviar() }
        }

        private fun enviar() {
            val t = pregunta.text.toString().trim(); if (t.isEmpty() || Copiloto.pendiente != null) return
            Copiloto.preguntar(a, t); pregunta.setText(""); removeCallbacks(reloj); post(reloj)
        }

        private fun pintar(llego: Boolean) {
            val p = Copiloto.pendiente
            if (p != null) {
                val s = (System.currentTimeMillis() - Copiloto.desde) / 1000
                barra.visibility = View.VISIBLE; boton.isEnabled = false
                pensando.visibility = View.VISIBLE
                pensando.text = (if (p.startsWith("#")) "Pensando «$p»… %d:%02d" else "Pensando «$p»… %d:%02d (la IA del PC tarda cerca de un minuto)").format(s / 60, s % 60)
                respuesta.visibility = View.GONE; aplicar.visibility = View.GONE
                return
            }
            barra.visibility = View.GONE; pensando.visibility = View.GONE; boton.isEnabled = true
            val u = Copiloto.ultima(a) ?: run { respuesta.visibility = View.GONE; return }
            respuesta.visibility = View.VISIBLE
            respuesta.text = "«${u.optString("pregunta")}»\n${u.optString("respuesta")}"
            if (llego && u.optLong("hora") != vistaHora) alResponder?.invoke(u.optString("respuesta"))
            vistaHora = u.optLong("hora")
            val pl = u.optJSONObject("plan")
            if (pl == null || u.optBoolean("aplicado")) { aplicar.visibility = View.GONE; return }
            val meta = pl.optInt("meta"); val pausa = pl.optInt("pausa_min"); val ini = pl.optString("inicio")
            aplicar.text = "Aplicar: cargar hasta $meta % desde las $ini"; aplicar.visibility = View.VISIBLE
            aplicar.setOnClickListener {
                Charger.setTarget(a, meta)
                if (pausa > 0) ChargePause.start(a, pausa) { err -> a.runOnUiThread { respuesta.append("\n" + (err ?: "Listo: el cargador parte a las $ini y se detiene en $meta %.")) } }
                else respuesta.append("\nListo: carga hasta $meta % desde ahora.")
                Events.init(a); Events.add("plan del copiloto: meta $meta %, empieza $ini")
                prefs(a).edit().putString("ultima", u.put("aplicado", true).toString()).apply()
                aplicar.visibility = View.GONE
            }
        }
    }

    const val VOZ = 41
}
