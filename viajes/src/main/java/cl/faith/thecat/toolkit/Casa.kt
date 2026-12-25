package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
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
    fun enchufes(c: Context): JSONObject? = p(c).getString("enchufes", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
    fun fotos(c: Context): JSONArray = runCatching { JSONArray(p(c).getString("fotos", "[]")) }.getOrDefault(JSONArray())

    /** Mensaje de la casa por Firebase; true si era de la casa. */
    fun onMessage(c: Context, j: JSONObject): Boolean {
        when (j.optString("t")) {
            "casa_estado" -> { p(c).edit().putString("estado", j.put("recibido", System.currentTimeMillis()).toString()).apply(); return true }
            // 25-dic: informe de la regla de enchufes de la casa cada 10 min (vivo, nube de Tuya, kWh de hoy) → Domótica
            "casa_enchufes" -> { p(c).edit().putString("enchufes", j.put("recibido", System.currentTimeMillis()).toString()).apply(); return true }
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

    /**
     * Orden a la casa desde donde sea (16-dic, modo robo): un archivo vacío en la carpeta del Toolkit en Drive cuyo nombre
     * es la orden firmada; casa/vigilancia.py la lee en ≤ 1 min (20 s con la alarma sonando). Devuelve el error o null.
     */
    fun orden(c: Context, o: String): String? {
        val m = "$o.${System.currentTimeMillis()}"
        val f = java.io.File(c.cacheDir, "orden.txt").apply { writeText("") }
        return CloudSync.uploadNow(c.applicationContext, "casa-orden-$m-${Fcm.sign(m)}.txt", f, "text/plain")
    }

    /** Hilo del servicio: latido cada 2 min, y el aviso de salida. */
    fun start(c: Context) {
        val app = c.applicationContext
        kotlin.concurrent.thread(isDaemon = true, name = "casa") {
            while (true) { latido(app); Thread.sleep(120_000) }
        }
        runCatching { vigilarSalida(app) }.onFailure { Events.init(app); Events.add("casa: sin aviso de salida (${it.message})") }
    }

    /**
     * Aviso de salida (17-dic, el usuario: "la vigilancia era cuando no estoy"). Antes la casa se armaba tras 15 min sin
     * latido, pero el Moto dormido (de noche, en la mañana) deja de mandarlos y la cámara se armaba contigo en casa. Ahora:
     * si se pierde el wifi de la casa (el de la red del teléfono de la casa) y a los 3 min sigue sin volver y la última
     * ubicación está a más de 200 m de donde estaba conectado, se manda la orden "fuera" por Drive. Al volver al wifi de la
     * casa, latido al tiro (eso la desarma).
     */
    private val h = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var redCasa: android.net.Network? = null
    private fun vigilarSalida(app: Context) {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val req = android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build()
        val revisar = object : Runnable {
            override fun run() {
                if (redCasa != null) return
                val l = ultimaUbic(app); val pr = p(app)
                val lat = pr.getFloat("casa_lat", 0f).toDouble(); val lon = pr.getFloat("casa_lon", 0f).toDouble()
                val lejos = l == null || lat == 0.0 || run { val r = FloatArray(1); android.location.Location.distanceBetween(lat, lon, l.latitude, l.longitude, r); r[0] > 200 }
                if (!lejos) { h.postDelayed(this, 180_000); return }      // cerca (se cortó el wifi en casa): se vuelve a mirar
                kotlin.concurrent.thread {
                    val err = orden(app, "fuera")
                    Events.init(app); Events.add("casa: aviso de salida ${err?.let { "falló ($it)" } ?: "enviado"}")
                    if (err != null) h.postDelayed(this, 120_000)
                }
            }
        }
        cm.registerNetworkCallback(req, object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(n: android.net.Network, lp: android.net.LinkProperties) {
                val ip = estado(app)?.optString("ip")?.substringBeforeLast('.') ?: return
                if (lp.linkAddresses.any { it.address.hostAddress?.substringBeforeLast('.') == ip }) {
                    val nueva = redCasa != n
                    redCasa = n; h.removeCallbacks(revisar)
                    ultimaUbic(app)?.let { p(app).edit().putFloat("casa_lat", it.latitude.toFloat()).putFloat("casa_lon", it.longitude.toFloat()).apply() }
                    if (nueva) kotlin.concurrent.thread { latido(app) }
                }
            }
            override fun onLost(n: android.net.Network) {
                if (n != redCasa) return
                redCasa = null; h.removeCallbacks(revisar); h.postDelayed(revisar, 180_000)
            }
        })
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun ultimaUbic(c: Context): android.location.Location? = runCatching {
        val lm = c.getSystemService(android.location.LocationManager::class.java)
        listOf("fused", "gps", "network", "passive").mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
    }.getOrNull()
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

    // ---- práctica de la clave de silbidos (16-dic, pedido del usuario): el mismo detector que la casa, sin alarma.
    // La clave se escribe cada vez; 17-dic: al guardarla queda además una copia cifrada tras la huella (ClaveSilbidos).
    @Volatile private var escuchando = false
    private var tts: android.speech.tts.TextToSpeech? = null

    override fun onPause() { super.onPause(); escuchando = false }
    override fun onDestroy() { super.onDestroy(); tts?.shutdown(); tts = null }

    private fun probarClave() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 7); return
        }
        val ed = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Tu clave (no se guarda)" }
        AlertDialog.Builder(this).setTitle("Probar clave").setView(ed)
            .setMessage("Escribe tu clave y silba los 6 tonos separados. Si coincide, dice OK.")
            .setPositiveButton("Escuchar") { _, _ ->
                val k = ed.text.toString()
                if (k.length == 6 && k.all { it == '0' || it == '1' } && k.toSet().size == 2) escuchar(k)
                else Toast.makeText(this, "Tienen que ser 6 de 0 y 1, con los dos", Toast.LENGTH_LONG).show()
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun escuchar(clave: String) {
        if (tts == null) tts = android.speech.tts.TextToSpeech(this) { if (it == 0) tts?.language = Locale("es", "CL") }
        val tv = TextView(this).apply { textSize = 22f; setPadding(48, 48, 48, 48); text = "Silba…" }
        val dlg = AlertDialog.Builder(this).setTitle("Escuchando").setView(tv).setNegativeButton("Parar", null)
            .setOnDismissListener { escuchando = false }.show()
        escuchando = true
        kotlin.concurrent.thread(name = "silbidos") {
            val min = android.media.AudioRecord.getMinBufferSize(Silbido.SR, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
            val rec = runCatching { android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC, Silbido.SR,
                android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192)) }.getOrNull()
            if (rec == null || rec.state != android.media.AudioRecord.STATE_INITIALIZED) { runOnUiThread { tv.text = "No pude abrir el micrófono" }; return@thread }
            val sil = Silbido(); val pcm = ShortArray(2048)
            val fin = System.currentTimeMillis() + 120_000
            var n = -1
            rec.startRecording()
            try {
                while (escuchando && System.currentTimeMillis() < fin) {
                    val r = rec.read(pcm, 0, pcm.size); if (r <= 0) continue
                    sil.agregar(pcm, r)
                    if (sil.codigo() == clave) {
                        runOnUiThread { tv.text = "OK ✅"; tts?.speak("OK", android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "ok") }
                        return@thread
                    }
                    // una pausa de ~1,5 s después de 6 tonos o más: intento fallido, empieza de nuevo
                    if (sil.notas.size >= 6 && sil.silencio > 45) {
                        val oi = sil.codigo()
                        runOnUiThread { tv.text = if (oi == null) "No distinguí alto de bajo. Silba de nuevo." else "No coincide (oí $oi). Silba de nuevo." }
                        sil.reiniciar(); n = 0
                    } else if (sil.notas.size != n && sil.notas.isNotEmpty()) {
                        n = sil.notas.size; runOnUiThread { tv.text = "Tonos: $n de 6" }
                    }
                }
                if (escuchando) runOnUiThread { tv.text = "Se acabó el tiempo" }
            } finally { runCatching { rec.stop() }; rec.release() }
        }
        dlg.setCanceledOnTouchOutside(false)
    }

    private fun render() {
        list.removeAllViews()
        val e = Casa.estado(this)
        // batería del teléfono de la casa (informa al cambiar de tramo de 10 % o al enchufarse/desenchufarse)
        val bat = e?.optInt("bateria", -1) ?: -1
        val icono = when { bat < 0 -> ""; e?.optBoolean("enchufado", true) == true -> "   ⚡ $bat %"; bat < 20 -> "   🪫 $bat %"; else -> "   🔋 $bat %" }
        list.addView(TextView(this).apply { textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD); text = "🏠 Casa$icono" })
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
        // Modo robo (16-dic)
        list.addView(TextView(this).apply { textSize = 16f; setPadding(0, 24, 0, 8); setTypeface(typeface, android.graphics.Typeface.BOLD); text = "🚨 Alarma de robo" })
        list.addView(TextView(this).apply { textSize = 12f; alpha = 0.6f
            text = "Suena sola si se llevan el teléfono mientras no estás. Desde aquí: activarla o apagarla (llega en ~1 min, por Drive)." })
        fun enviar(o: String, ok: String) {
            Toast.makeText(this, "Enviando…", Toast.LENGTH_SHORT).show()
            kotlin.concurrent.thread {
                val err = Casa.orden(this, o)
                runOnUiThread { Toast.makeText(this, err?.let { "No se pudo: $it" } ?: ok, Toast.LENGTH_LONG).show() }
            }
        }
        // Videollamada con la casa (17-dic): Jitsi en una sala fija de nombre secreto; la casa entra sola y lo pone en la tele
        list.addView(TextView(this).apply { textSize = 16f; setPadding(0, 24, 0, 8); setTypeface(typeface, android.graphics.Typeface.BOLD); text = "📞 Videollamada" })
        list.addView(Button(this).apply { text = "📞 Llamar a la casa"; isAllCaps = false
            setOnClickListener {
                enviar("llamar", "Llamando: la casa entra en ~1 min y te ve en la tele")
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://meet.jit.si/thecat-" + Fcm.sign("sala").take(16))))
            } })
        list.addView(Button(this).apply { text = "Colgar en la casa"; isAllCaps = false; setOnClickListener { enviar("colgar", "Orden enviada: colgar") } })
        list.addView(Button(this).apply { text = "Activar alarma"; isAllCaps = false
            setOnClickListener { AlertDialog.Builder(context).setMessage("¿Hacer sonar la alarma de robo en el teléfono de la casa?")
                .setPositiveButton("Activar") { _, _ -> enviar("robo1", "Orden enviada: alarma") }.setNegativeButton("No", null).show() } })
        list.addView(Button(this).apply { text = "Apagar alarma"; isAllCaps = false; setOnClickListener { enviar("robo0", "Orden enviada: apagar") } })
        list.addView(Button(this).apply { text = "Clave de silbidos…"; isAllCaps = false
            setOnClickListener {
                val ed = EditText(context).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "6 dígitos de 0 y 1 (1 = alto)" }
                AlertDialog.Builder(context).setTitle("Clave de silbidos").setView(ed)
                    .setMessage("Silbas 6 tonos, separados: alto = 1, bajo = 0. Debe tener de los dos. Con ella se apaga la alarma frente al teléfono.")
                    .setPositiveButton("Guardar") { _, _ ->
                        val k = ed.text.toString()
                        if (k.length == 6 && k.all { it == '0' || it == '1' } && k.toSet().size == 2) {
                            enviar("clave$k", "Clave enviada")
                            // 17-dic (pedido del usuario: la olvida): copia en este teléfono, cifrada y tras la huella
                            if (ClaveSilbidos.disponible()) ClaveSilbidos.conHuella(this@CasaActivity, "Guardar la clave en este teléfono",
                                { ClaveSilbidos.guardar(this@CasaActivity, k); Toast.makeText(this@CasaActivity, "Copia guardada: la ves con tu huella", Toast.LENGTH_LONG).show(); render() },
                                { Toast.makeText(this@CasaActivity, "La casa la recibió, pero no guardé la copia: $it", Toast.LENGTH_LONG).show() })
                        } else Toast.makeText(context, "Tienen que ser 6 de 0 y 1, con los dos", Toast.LENGTH_LONG).show()
                    }.setNegativeButton("Cancelar", null).show()
            } })
        if (ClaveSilbidos.guardada(this)) list.addView(Button(this).apply { text = "👁 Ver mi clave de silbidos (huella)"; isAllCaps = false
            setOnClickListener { ClaveSilbidos.conHuella(this@CasaActivity, "Ver la clave de silbidos", {
                val k = ClaveSilbidos.leer(this@CasaActivity) ?: ""
                val tonos = k.map { if (it == '1') "alto" else "bajo" }.joinToString(" · ")
                AlertDialog.Builder(this@CasaActivity).setTitle("Tu clave de silbidos")
                    .setMessage("${k.toList().joinToString("  ")}\n\n$tonos").setPositiveButton("Listo", null).show()
            }, { Toast.makeText(this@CasaActivity, "No se pudo: $it", Toast.LENGTH_LONG).show() }) } })
        list.addView(Button(this).apply { text = "Probar clave aquí (solo dice OK)…"; isAllCaps = false; setOnClickListener { probarClave() } })
        val f = Casa.fotos(this)
        list.addView(TextView(this).apply { textSize = 16f; setPadding(0, 24, 0, 8); setTypeface(typeface, android.graphics.Typeface.BOLD)
            text = if (f.length() == 0) "Sin fotos todavía" else "Últimas fotos (mantén presionada una para quitarla)" })
        if (f.length() > 0) list.addView(Button(this).apply { text = "🗑 Borrar la lista de fotos"; isAllCaps = false
            setOnClickListener { AlertDialog.Builder(context).setMessage("¿Borrar la lista de fotos de este teléfono? (las de Drive se borran en Drive)")
                .setPositiveButton("Borrar") { _, _ -> getSharedPreferences("casa", 0).edit().remove("fotos").apply(); render() }
                .setNegativeButton("No", null).show() } })
        val dia = SimpleDateFormat("EEE dd-MM", Locale("es"))
        for (i in f.length() - 1 downTo maxOf(0, f.length() - 30)) {
            val o = f.getJSONObject(i)
            list.addView(Button(this).apply {
                isAllCaps = false; textAlignment = android.view.View.TEXT_ALIGNMENT_VIEW_START
                text = (if (o.optBoolean("mov")) "🚶 " else "📷 ") + dia.format(Date(o.optLong("ts"))) + " " + o.optString("hora")
                setOnClickListener { FotoActivity.abrir(this@CasaActivity, o.optString("url")) }
                // 17-dic (pedido del usuario): mantener presionado borra esa foto de la lista (la de Drive queda)
                setOnLongClickListener {
                    AlertDialog.Builder(context).setMessage("¿Quitar la foto de las " + o.optString("hora") + " de la lista? (en Drive queda)")
                        .setPositiveButton("Quitar") { _, _ ->
                            val a = Casa.fotos(this@CasaActivity); val r = JSONArray()
                            for (k in 0 until a.length()) a.getJSONObject(k).let { x -> if (!(x.optString("url") == o.optString("url") && x.optLong("ts") == o.optLong("ts"))) r.put(x) }
                            getSharedPreferences("casa", 0).edit().putString("fotos", r.toString()).apply()
                            FotoActivity.idDe(o.optString("url"))?.let { java.io.File(cacheDir, "foto_$it.jpg").delete() }
                            render()
                        }.setNegativeButton("No", null).show(); true
                }
            })
        }
    }
}
