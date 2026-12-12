package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Resumen del día animado (8-dic, pedido del usuario: "un video de alguien que me habla con ayudas visuales"): no es un
 * video sino una escena dibujada aquí con los datos del guion del copiloto del PC; la voz es la del teléfono (se genera
 * al reproducir). Personaje a elección: el gato del ícono, una barra de luces que barre de lado a lado, o el gato con
 * visor (los ojos son la barra de luces).
 */
class ResumenActivity : Activity(), TextToSpeech.OnInitListener {
    companion object { const val EXTRA_CLAVE = "clave" }

    private var tts: TextToSpeech? = null
    private var ttsListo = false
    private var guion: JSONObject? = null
    private var dias: List<java.io.File> = emptyList()
    private var idx = 0
    private var tipo = "dia"
    private lateinit var pestanas: LinearLayout
    private var escena = 0
    private var reproduciendo = false
    private lateinit var titulo: TextView
    private lateinit var sub: TextView
    private lateinit var subtitulo: TextView
    private lateinit var detalle: TextView
    private lateinit var personaje: PersonajeView
    private lateinit var dibujo: EscenaView
    private lateinit var pausa: Button
    private lateinit var opciones: LinearLayout

    // 12-dic: es singleTop; si llega otro resumen (notificación) con esta pantalla abierta, se rearma con el nuevo
    override fun onNewIntent(i: android.content.Intent) {
        super.onNewIntent(i)
        if (i.getStringExtra(EXTRA_CLAVE) != null && i.getStringExtra(EXTRA_CLAVE) != intent.getStringExtra(EXTRA_CLAVE)) { setIntent(i); recreate() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val raiz = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad); setBackgroundColor(Color.rgb(14, 17, 22)) }
        val scroll = ScrollView(this).apply { addView(raiz); isFillViewport = true; setBackgroundColor(Color.rgb(14, 17, 22)) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            }
            insets
        }
        // Encabezado: ‹ día · título · día ›
        val cab = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun flecha(t: String, delta: Int) = Button(this).apply {
            text = t; textSize = 20f; setOnClickListener { cambiarDia(delta) }
            layoutParams = LinearLayout.LayoutParams((48 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        titulo = TextView(this).apply { textSize = 21f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        cab.addView(flecha("‹", +1))
        cab.addView(titulo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        cab.addView(flecha("›", -1))
        // Pestañas: Viaje · Día · Semana · Mes · Año
        pestanas = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        raiz.addView(pestanas)
        raiz.addView(cab)
        sub = TextView(this).apply { textSize = 14f; setTextColor(Color.rgb(170, 178, 189)); gravity = Gravity.CENTER }
        raiz.addView(sub)
        personaje = PersonajeView(this).apply { tipo = Resumen.personaje(this@ResumenActivity) }
        raiz.addView(personaje, LinearLayout.LayoutParams.MATCH_PARENT, (150 * d).toInt())
        dibujo = EscenaView(this)
        raiz.addView(dibujo, LinearLayout.LayoutParams.MATCH_PARENT, (290 * d).toInt())
        subtitulo = TextView(this).apply {
            textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
            minHeight = (110 * d).toInt()
        }
        raiz.addView(subtitulo)
        val botones = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        pausa = Button(this).apply { text = "▶ Reproducir"; setOnClickListener { if (reproduciendo) pausar() else reproducir(escena) } }
        botones.addView(pausa)
        botones.addView(Button(this).apply { text = "↺ Inicio"; setOnClickListener { reproducir(0) } })
        // 9-dic: video MP4 para compartir. Lo graba el PC de la casa (solo tu edición y con el PC conocido); avisa al terminar
        if (!Edition.amigos && Pc.conocido(this)) botones.addView(Button(this).apply {
            text = "🎬 Video"
            setOnClickListener {
                val k = dias.getOrNull(idx)?.nameWithoutExtension ?: return@setOnClickListener
                java.io.File(getExternalFilesDir(null) ?: filesDir, "videos").mkdirs()   // la carpeta la crea la app (si la crea adb, la app no puede leerla)
                subtitulo.text = "Pidiéndole el video al PC…"
                Pc.pedir(this@ResumenActivity, "/video", org.json.JSONObject().put("clave", k).put("personaje", Resumen.personaje(this@ResumenActivity))) { r ->
                    subtitulo.text = r.optString("respuesta")
                }
            }
        })
        raiz.addView(botones)
        // 9-dic: los de la tele en su propia fila (en una sola no cabían: "Catálogo" salía en vertical)
        val botonesTele = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        // 11-dic: el ícono de Transmitir elige la tele (busca las de la casa); los botones 📺 usan la elegida
        lateinit var enTele: Button
        val icono = IconoCast(this) { Teles.elegida(this) != null }
        fun rotular() { enTele.text = "📺 En " + (Teles.elegida(this)?.let { if (it.length > 14) it.take(13) + "…" else it } ?: "la tele"); icono.invalidate() }
        fun mostrarEnTele() {
            val k = dias.getOrNull(idx)?.nameWithoutExtension ?: return
            pausar(); subtitulo.text = "Abriéndolo en ${Teles.elegida(this) ?: "la tele"}…"
            Tele.mostrar(this@ResumenActivity, k) { r -> subtitulo.text = r }
        }
        icono.setOnClickListener { Teles.dialogo(this) { n -> rotular(); if (n != null) mostrarEnTele() } }
        botonesTele.addView(icono)
        enTele = Button(this).apply {
            setOnClickListener { if (Teles.elegida(this@ResumenActivity) == null) Teles.dialogo(this@ResumenActivity) { n -> rotular(); if (n != null) mostrarEnTele() } else mostrarEnTele() }
        }
        botonesTele.addView(enTele)
        rotular()
        botonesTele.addView(Button(this).apply {
            text = "📺 Catálogo"
            setOnClickListener { pausar(); subtitulo.text = "Abriendo el catálogo en la tele…"; Tele.mostrar(this@ResumenActivity, null) { r -> subtitulo.text = r } }
        })
        raiz.addView(botonesTele)
        // 9-dic: lo que no se narra (el resumen dura lo que un viaje promedio) queda escrito aquí
        detalle = TextView(this).apply {
            textSize = 14f; setTextColor(Color.rgb(200, 206, 214)); setPadding((4 * d).toInt(), (12 * d).toInt(), (4 * d).toInt(), 0)
            visibility = View.GONE
        }
        raiz.addView(detalle)
        raiz.addView(preguntas())
        opciones = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, (14 * d).toInt(), 0, 0) }
        raiz.addView(opciones)
        setContentView(scroll)
        val pedida = intent.getStringExtra(EXTRA_CLAVE)
        tipo = pedida?.substringBefore("_") ?: (listOf("dia", "viaje", "semana", "mes", "anio").firstOrNull { Resumen.guiones(this, it).isNotEmpty() } ?: "dia")
        elegirTipo(tipo, pedida)
        armarOpciones()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) { subtitulo.text = "No hay voz disponible en el teléfono."; return }
        // Voz en español sí o sí (8-dic: sonaba en inglés): una voz instalada de español, ojalá latinoamericana
        val prefer = listOf("es-CL", "es-US", "es-MX", "es-419", "es-AR", "es-CO", "es-ES")
        val voces = runCatching { t.voices }.getOrNull().orEmpty()
            .filter { it.locale.language == "es" && !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
        val voz = voces.sortedWith(compareBy({ it.isNetworkConnectionRequired }, { prefer.indexOf(it.locale.toLanguageTag()).let { i -> if (i < 0) 99 else i } }, { -it.quality })).firstOrNull()
        if (voz != null) t.voice = voz
        else prefer.firstOrNull { t.setLanguage(Locale.forLanguageTag(it)) >= TextToSpeech.LANG_AVAILABLE }
        Events.init(this); Events.add("resumen: voz ${t.voice?.name ?: "?"} (${t.voice?.locale?.toLanguageTag() ?: "?"}), ${voces.size} voces de español")
        if (t.voice?.locale?.language != "es") subtitulo.text = "El teléfono no tiene voz en español instalada: Ajustes → Sistema → Idiomas → Salida de texto a voz → Instalar datos de voz → Español."
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) { runOnUiThread { mostrar(id.removePrefix("e").toInt()); personaje.hablando = true } }
            override fun onRangeStart(id: String, start: Int, end: Int, frame: Int) { personaje.palabra() }
            override fun onDone(id: String) {
                runOnUiThread {
                    personaje.hablando = false
                    if (id.removePrefix("e").toInt() >= escenas().length() - 1) { reproduciendo = false; pausa.text = "▶ Reproducir"; escena = 0 }
                }
            }
            @Deprecated("API vieja") override fun onError(id: String) { runOnUiThread { personaje.hablando = false } }
        })
        ttsListo = true
        if (guion != null) reproducir(0)
    }

    private fun escenas(): JSONArray = guion?.optJSONArray("escenas") ?: JSONArray()

    private fun cargar() {
        guion = dias.getOrNull(idx)?.let { Resumen.leer(it) }
        val g = guion
        if (g == null) {
            titulo.text = "Resumen del día"
            sub.text = ""
            subtitulo.text = "Todavía no hay resúmenes ${Resumen.nombreTipo(tipo + "_")}. El copiloto del PC los prepara cuando el Moto está en la casa con la depuración inalámbrica activada."
            dibujo.guion = null
            detalle.visibility = View.GONE
            return
        }
        titulo.text = g.optString("titulo")
        sub.text = g.optString("resumen").removePrefix("1 viaje · ")
        val det = g.optJSONArray("detalle")
        if (det != null && det.length() > 0) {
            detalle.text = "Además (sin narrar):\n" + (0 until det.length()).joinToString("\n") { "• " + det.optString(it) }
            detalle.visibility = View.VISIBLE
        } else detalle.visibility = View.GONE
        dibujo.guion = g
        mostrar(0)
    }

    private fun elegirTipo(t: String, clave: String? = null) {
        if (::pestanas.isInitialized && reproduciendo) pausar()
        tipo = t
        dias = Resumen.guiones(this, t)
        idx = clave?.let { k -> dias.indexOfFirst { it.nameWithoutExtension == k } }?.takeIf { it >= 0 } ?: 0
        pestanas.removeAllViews()
        listOf("viaje" to "Viaje", "dia" to "Día", "semana" to "Semana", "mes" to "Mes", "anio" to "Año").forEach { (k, n) ->
            pestanas.addView(Button(this).apply {
                text = n; textSize = 12f; isAllCaps = false
                alpha = if (k == tipo) 1f else 0.55f
                if (k == tipo) setTypeface(typeface, Typeface.BOLD)
                setOnClickListener { elegirTipo(k) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        escena = 0; cargar()
        if (ttsListo && guion != null && clave == null) reproducir(0)
    }

    private fun cambiarDia(delta: Int) {
        val n = idx + delta
        if (n !in dias.indices) return
        pausar(); idx = n; escena = 0; cargar()
    }

    /** Lo que se lee en voz alta: los montos en pesos ("$28.875" se leía como dólares). En pantalla queda igual. */
    private fun paraVoz(t: String) = Regex("""\$\s?(\d{1,3}(?:[.\s]\d{3})+|\d+)""").replace(t) { it.groupValues[1].replace(".", "").replace(" ", "") + " pesos" }

    private fun mostrar(i: Int) {
        escena = i
        dias.getOrNull(idx)?.let { Resumen.marcarVisto(this, it.nameWithoutExtension) }
        val e = escenas().optJSONObject(i) ?: return
        subtitulo.text = e.optString("texto")
        dibujo.texto = e.optString("texto")
        dibujo.empezar(e.optString("visual"), e.optString("texto").length * 65L + 600L)
    }

    private fun reproducir(desde: Int) {
        val t = tts ?: return
        if (!ttsListo || guion == null) return
        t.stop()
        val es = escenas()
        for (i in desde until es.length())
            t.speak(paraVoz(es.getJSONObject(i).optString("texto")), if (i == desde) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "e$i")
        reproduciendo = true; pausa.text = "⏸ Pausa"
    }

    private fun pausar() {
        tts?.stop(); reproduciendo = false; personaje.hablando = false; pausa.text = "▶ Seguir"
    }

    override fun onPause() { super.onPause(); if (reproduciendo) pausar() }
    override fun onDestroy() { tts?.shutdown(); super.onDestroy() }

    // ------------------------------------------------------------ pregúntale al copiloto (PC, por el Wi-Fi de la casa)

    private lateinit var pregunta: android.widget.EditText
    private lateinit var respuesta: TextView
    private lateinit var aplicar: Button

    private fun preguntas(): View {
        val d = resources.displayMetrics.density
        val caja = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, (16 * d).toInt(), 0, 0) }
        caja.addView(TextView(this).apply { text = "Pregúntale al copiloto (en la casa)"; textSize = 15f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD) })
        val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        pregunta = android.widget.EditText(this).apply {
            hint = "¿Me alcanza para ir a Santiago y volver?"; setTextColor(Color.WHITE); setHintTextColor(Color.rgb(110, 118, 129)); textSize = 15f
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND; isSingleLine = true
            setOnEditorActionListener { _, _, _ -> preguntar(); true }
        }
        fila.addView(pregunta, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        fila.addView(Button(this).apply {
            text = "🎤"
            setOnClickListener {
                runCatching {
                    startActivityForResult(android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "es-CL")
                        .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "¿Qué le pregunto al copiloto?"), 41)
                }
            }
        })
        fila.addView(Button(this).apply { text = "Preguntar"; setOnClickListener { preguntar() } })
        caja.addView(fila)
        caja.addView(TextView(this).apply {
            textSize = 12f; setTextColor(Color.rgb(110, 118, 129))
            text = "Ejemplos: «mañana salgo a las 9 a Santiago» · «¿cuánto gasté en luz este mes?» · «¿cómo voy frenando?»"
        })
        respuesta = TextView(this).apply { textSize = 16f; setTextColor(Color.WHITE); setPadding(0, (8 * d).toInt(), 0, 0) }
        caja.addView(respuesta)
        aplicar = Button(this).apply { visibility = View.GONE; isAllCaps = false }
        caja.addView(aplicar)
        return caja
    }

    @Deprecated("API de Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 41 && resultCode == RESULT_OK) {
            data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { pregunta.setText(it); preguntar() }
        }
    }

    private fun preguntar() {
        val t = pregunta.text.toString().trim(); if (t.isEmpty()) return
        if (reproduciendo) pausar()
        respuesta.text = "Pensando… (la IA del PC se demora hasta un par de minutos)"; aplicar.visibility = View.GONE
        val datos = JSONObject().put("texto", t)
        Bateria.pct(this)?.let { datos.put("soc", it) }
        Pc.pedir(this, "/pregunta", datos, esperaS = 300) { r ->
            val txt = r.optString("respuesta")
            respuesta.text = txt
            tts?.speak(paraVoz(txt), TextToSpeech.QUEUE_FLUSH, null, "respuesta")
            r.optJSONObject("plan")?.let { pl ->
                val meta = pl.optInt("meta"); val pausa = pl.optInt("pausa_min"); val ini = pl.optString("inicio")
                aplicar.text = "Aplicar: cargar hasta $meta % desde las $ini"
                aplicar.visibility = View.VISIBLE
                aplicar.setOnClickListener {
                    Charger.setTarget(this, meta)
                    if (pausa > 0) ChargePause.start(this, pausa) { err -> runOnUiThread { respuesta.text = err ?: "Listo: el cargador parte a las $ini y se detiene en $meta %." } }
                    else respuesta.text = "Listo: carga hasta $meta % desde ahora."
                    Events.init(this); Events.add("plan del copiloto: meta $meta %, empieza $ini")
                    aplicar.visibility = View.GONE
                }
            }
        }
    }

    // ------------------------------------------------------------ opciones (en esta pantalla, no en el menú)

    private fun armarOpciones() {
        opciones.removeAllViews()
        val gris = Color.rgb(170, 178, 189)
        fun fila(etq: String, vararg b: Pair<String, Boolean>, accion: (Int) -> Unit) {
            opciones.addView(TextView(this).apply { text = etq; textSize = 14f; setTextColor(gris); setPadding(0, 12, 0, 0) })
            val f = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            b.forEachIndexed { i, (t, sel) ->
                f.addView(Button(this).apply {
                    text = if (sel) "● $t" else t; textSize = 13f; isAllCaps = false
                    setOnClickListener { accion(i) }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            opciones.addView(f)
        }
        val p = Resumen.prefs(this)
        val tipo = Resumen.personaje(this)
        fila("Personaje", "Gato" to (tipo == "gato"), "Luces" to (tipo == "luces"), "Gato con visor" to (tipo == "visor")) { i ->
            val t = listOf("gato", "luces", "visor")[i]
            p.edit().putString("personaje", t).apply(); personaje.tipo = t; armarOpciones()
        }
        val h = Resumen.hora(this)
        val hhmm = "%02d:%02d".format(h / 60, h % 60)
        fila("Aviso del resumen del día (si estás manejando, espera a que termines)",
            "A las $hhmm" to Resumen.avisar(this), "Lo voy a buscar" to !Resumen.avisar(this)) { i ->
            if (i == 0) TimePickerDialog(this, { _, hh, mm ->
                p.edit().putBoolean("avisar", true).putInt("hora", hh * 60 + mm).apply()
                Resumen.programar(this, null); armarOpciones()
            }, h / 60, h % 60, true).show()
            else { p.edit().putBoolean("avisar", false).apply(); Resumen.programar(this, null); armarOpciones() }
        }
    }
}

/** El que habla: el gato del ícono, la barra de luces o el gato con visor. */
class PersonajeView(c: Context) : View(c) {
    var tipo = "visor"
        set(v) { field = v; invalidate() }
    var hablando = false
    private var nivel = 0f
    private var objetivo = 0f
    private var ultimaPalabra = 0L
    private var parpadeo = 0L
    private val pa = Paint(Paint.ANTI_ALIAS_FLAG)
    private val t0 = System.currentTimeMillis()

    fun palabra() { objetivo = 1f; ultimaPalabra = System.currentTimeMillis() }

    override fun onDraw(cv: Canvas) {
        val ahora = System.currentTimeMillis()
        val t = (ahora - t0) / 1000f
        // Boca/brillo: salta con cada palabra; si la voz no informa palabras, oscila mientras habla
        if (hablando && ahora - ultimaPalabra > 450) objetivo = max(objetivo, 0.35f + 0.35f * abs(sin(t * 11f)))
        nivel += (objetivo - nivel) * 0.45f
        objetivo *= 0.86f
        if (!hablando) objetivo = 0f
        if (parpadeo == 0L || ahora > parpadeo + 4200 + (t0 % 1700)) parpadeo = ahora
        val ojos = ((ahora - parpadeo) / 90f).let { if (it < 1f) 1f - it else if (it < 2f) it - 1f else 1f }.coerceIn(0.08f, 1f)
        when (tipo) {
            "luces" -> luces(cv, t)
            else -> gato(cv, t, ojos, tipo == "visor")
        }
        postInvalidateOnAnimation()
    }

    /** Barrido de luces rojas de lado a lado; más rápido y brillante al hablar. */
    private fun barrido(cv: Canvas, r: RectF, n: Int, t: Float) {
        pa.style = Paint.Style.FILL
        pa.color = Color.rgb(12, 12, 14)
        cv.drawRoundRect(r, r.height() / 3, r.height() / 3, pa)
        val vel = if (hablando) 3.4f else 1.9f
        val pos = (sin(t * vel) + 1f) / 2f * (n - 1)
        val dir = cos(t * vel)                                 // hacia dónde va: la estela queda atrás
        val gap = r.width() * 0.012f
        val w = (r.width() - gap * (n + 1)) / n
        val brillo = if (hablando) 0.55f + 0.45f * nivel else 0.45f
        for (j in 0 until n) {
            val dist = j - pos
            val atras = if (dir > 0) -dist else dist
            val k = when {
                abs(dist) < 0.6f -> 1f
                atras > 0 -> max(0f, 1f - atras / 3.2f) * 0.7f
                else -> max(0f, 1f - abs(dist) / 0.9f) * 0.5f
            } * brillo
            val x = r.left + gap + j * (w + gap)
            pa.color = Color.argb(255, (40 + 215 * k).toInt(), (8 + 30 * k * k).toInt(), (6 + 20 * k * k).toInt())
            cv.drawRoundRect(x, r.top + r.height() * 0.22f, x + w, r.bottom - r.height() * 0.22f, w / 4, w / 4, pa)
        }
    }

    private fun luces(cv: Canvas, t: Float) {
        val w = width.toFloat(); val h = height.toFloat()
        val bw = min(w * 0.9f, h * 3.4f); val bh = bw / 5.5f
        barrido(cv, RectF((w - bw) / 2, (h - bh) / 2, (w + bw) / 2, (h + bh) / 2), 10, t)
    }

    /** El gato del ícono (mismas proporciones, viewport 24×24), con boca y parpadeo. */
    private fun gato(cv: Canvas, t: Float, ojos: Float, visor: Boolean) {
        val s = min(width.toFloat(), height.toFloat()) / 24f
        cv.save()
        cv.translate(width / 2f - 12 * s, height / 2f - 12 * s + sin(t * 2.2f) * 0.25f * s * (if (hablando) 1.6f else 1f))
        cv.scale(s, s)
        pa.style = Paint.Style.FILL
        pa.color = Color.rgb(0xE8, 0x71, 0x0A); cv.drawCircle(12f, 12f, 10f, pa)
        pa.color = Color.rgb(0x22, 0x22, 0x22)
        cv.drawPath(Path().apply { moveTo(6.2f, 11.5f); lineTo(6.6f, 5.2f); lineTo(10.6f, 8.4f); close()
            moveTo(17.8f, 11.5f); lineTo(17.4f, 5.2f); lineTo(13.4f, 8.4f); close() }, pa)
        cv.drawOval(5.8f, 8f, 18.2f, 19.2f, pa)
        pa.color = Color.rgb(0xF4, 0xA2, 0x59)
        cv.drawPath(Path().apply { moveTo(7.3f, 9.6f); lineTo(7.5f, 6.8f); lineTo(9.3f, 8.3f); close()
            moveTo(16.7f, 9.6f); lineTo(16.5f, 6.8f); lineTo(14.7f, 8.3f); close() }, pa)
        if (visor) {
            cv.restore()
            // El visor se dibuja en píxeles (la barra necesita detalle)
            val cx = width / 2f; val cy = height / 2f - 12 * s + 12.9f * s
            barrido(cv, RectF(cx - 4.6f * s, cy - 1.25f * s, cx + 4.6f * s, cy + 1.25f * s), 8, t)
            cv.save()
            cv.translate(width / 2f - 12 * s, height / 2f - 12 * s + sin(t * 2.2f) * 0.25f * s * (if (hablando) 1.6f else 1f))
            cv.scale(s, s)
        } else {
            val mira = sin(t * 0.7f) * 0.15f
            for (x in floatArrayOf(9.6f, 14.4f)) {
                pa.color = Color.rgb(0xFF, 0xD5, 0x4F)
                cv.drawOval(x - 1f, 12.9f - 1.3f * ojos, x + 1f, 12.9f + 1.3f * ojos, pa)
                pa.color = Color.rgb(0x22, 0x22, 0x22)
                if (ojos > 0.3f) cv.drawOval(x + mira - 0.22f, 12.9f - 1f * ojos, x + mira + 0.22f, 12.9f + 1f * ojos, pa)
            }
        }
        pa.color = Color.rgb(0xF4, 0x8F, 0xB1)
        cv.drawPath(Path().apply { moveTo(11.3f, 15.2f); lineTo(12.7f, 15.2f); lineTo(12f, 16f); close() }, pa)
        // Boca: abierta según el nivel de la voz
        if (nivel > 0.06f) {
            pa.color = Color.rgb(0x8E, 0x24, 0x2E)
            cv.drawOval(12f - 0.55f - 0.3f * nivel, 16.25f, 12f + 0.55f + 0.3f * nivel, 16.45f + 1.25f * nivel, pa)
        }
        pa.style = Paint.Style.STROKE; pa.strokeCap = Paint.Cap.ROUND
        pa.color = Color.WHITE; pa.strokeWidth = 0.3f
        cv.drawLine(8.2f, 15.6f, 4.6f, 15f, pa); cv.drawLine(8.2f, 16.4f, 4.8f, 16.9f, pa)
        cv.drawLine(15.8f, 15.6f, 19.4f, 15f, pa); cv.drawLine(15.8f, 16.4f, 19.2f, 16.9f, pa)
        if (nivel <= 0.06f) {
            pa.color = Color.rgb(0x99, 0x99, 0x99); pa.strokeWidth = 0.22f
            cv.drawArc(11.2f, 15.6f, 12f, 16.6f, 20f, 140f, false, pa); cv.drawArc(12f, 15.6f, 12.8f, 16.6f, 20f, 140f, false, pa)
        }
        pa.style = Paint.Style.FILL
        cv.restore()
    }
}

/** Las ayudas visuales: título, mapa del día, batería y el momento a mejorar (mapa de cerca + curva de velocidad). */
class EscenaView(c: Context) : View(c) {
    var guion: JSONObject? = null
        set(v) { field = v; fondos.clear(); visual = "titulo"; inicio = System.currentTimeMillis(); invalidate() }
    private var visual = "titulo"
    private var inicio = 0L
    private var dur = 4000L
    private val pa = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = c.resources.displayMetrics.density
    private val naranjo = Color.rgb(0xE8, 0x71, 0x0A)
    private val gris = Color.rgb(170, 178, 189)

    /** Frase de la escena (para partir subida y bajada, como en la tele). */
    var texto = ""
    fun empezar(v: String, duracion: Long) { visual = v; inicio = System.currentTimeMillis(); dur = duracion; invalidate() }

    private fun ease(x: Float) = (1 - cos(PI * x.coerceIn(0f, 1f)).toFloat()) / 2

    override fun onDraw(cv: Canvas) {
        val g = guion ?: return
        val p = ((System.currentTimeMillis() - inicio).toFloat() / dur).coerceIn(0f, 1f)
        pa.color = Color.rgb(22, 27, 34); pa.style = Paint.Style.FILL
        cv.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 14 * d, 14 * d, pa)
        when (visual) {
            "mapa" -> mapa(cv, g, RectF(0f, 0f, width.toFloat(), height.toFloat()), p, "mapa")
            "bateria" -> bateria(cv, g, p)
            "foco" -> foco(cv, g, p)
            "intro" -> intro(cv, g, p)
            "tendencia" -> tendencia(cv, g, p)
            "cuestas", "subida", "bajada" -> {
                // 10-dic: la frase nombra la subida y la bajada con sus grados → dos animaciones, en ese orden
                val c = g.optJSONObject("cuestas")
                val t = texto.lowercase()
                val iS = Regex("subida|sub[ií]|trep|cuesta arriba").find(t)?.range?.first ?: -1
                val iB = Regex("bajada|baj[aó]|descen|cuesta abajo").find(t)?.range?.first ?: -1
                if (iS >= 0 && iB >= 0 && c?.has("subida") == true && c.has("bajada") && t.count { it == '°' } >= 2) {
                    val corte = (maxOf(iS, iB).toFloat() / t.length.coerceAtLeast(1)).coerceIn(0.3f, 0.7f)
                    val (a, b) = if (iS < iB) "subida" to "bajada" else "bajada" to "subida"
                    if (p < corte) cuestas(cv, g, p / corte, a) else cuestas(cv, g, (p - corte) / (1 - corte), b)
                } else cuestas(cv, g, p, if (visual == "cuestas") (if (c?.has("subida") == true) "subida" else "bajada") else visual)
            }
            "costo" -> costo(cv, g, p)
            "esquinas" -> esquinas(cv, g, p)
            "salud" -> salud(cv, g, p)
            "record" -> record(cv, g, p)
            "cierre" -> cierre(cv, g, p)
            else -> tituloEscena(cv, g, p)
        }
        if (p < 1f || visual in setOf("foco", "mapa", "intro", "esquinas", "record", "cuestas", "subida", "bajada")) postInvalidateOnAnimation()
    }

    private fun texto(cv: Canvas, s: String, x: Float, y: Float, sp: Float, color: Int, bold: Boolean = false, align: Paint.Align = Paint.Align.CENTER) {
        pa.style = Paint.Style.FILL; pa.color = color; pa.textSize = sp * d; pa.textAlign = align
        pa.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val m = 8 * d; val w = width.toFloat()
        val cabe = when (align) { Paint.Align.LEFT -> w - x - m; Paint.Align.RIGHT -> x - m; else -> 2 * min(x, w - x) - 2 * m }
        val ancho = pa.measureText(s)
        if (ancho > cabe && cabe > 0) pa.textSize = max(9 * d, pa.textSize * cabe / ancho)    // que no se salga del dibujo
        cv.drawText(s, x, y, pa)
    }

    /** Entrada: camino de noche que avanza y el título escribiéndose (8-dic: partida y salida, no siempre iguales). */
    private fun intro(cv: Canvas, g: JSONObject, p: Float) {
        val t = (System.currentTimeMillis() % 100_000) / 1000f
        val w = width.toFloat(); val h = height.toFloat(); val hz = h * 0.5f
        cv.save(); cv.clipRect(0f, 0f, w, h)
        pa.style = Paint.Style.FILL
        pa.shader = android.graphics.LinearGradient(0f, 0f, 0f, hz, Color.rgb(5, 7, 12), Color.rgb(27, 36, 51), android.graphics.Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, w, hz, pa); pa.shader = null
        pa.color = Color.rgb(11, 13, 16); cv.drawRect(0f, hz, w, h, pa)
        for (k in 0 until 30) { pa.color = Color.argb((80 + 70 * sin(t * 2 + k)).toInt(), 255, 255, 255); cv.drawCircle((k * 137.5f) % w, (k * 61.3f) % (hz * 0.8f), 1.2f * d, pa) }
        pa.color = Color.rgb(30, 34, 40)
        cv.drawPath(Path().apply { moveTo(w / 2 - 6 * d, hz); lineTo(w / 2 + 6 * d, hz); lineTo(w * 0.95f, h); lineTo(w * 0.05f, h); close() }, pa)
        for (i in 0 until 12) {
            val z = ((i / 12f) + t * 0.45f) % 1f; val z2 = min(1f, z + 0.035f)
            val y1 = hz + (h - hz) * z * z; val y2 = hz + (h - hz) * z2 * z2
            val w1 = (1 + 6 * z * z) * d; val w2 = (1 + 6 * z2 * z2) * d
            pa.color = Color.argb((64 + 191 * z).toInt(), 250, 200, 60)
            cv.drawPath(Path().apply { moveTo(w / 2 - w1 / 2, y1); lineTo(w / 2 + w1 / 2, y1); lineTo(w / 2 + w2 / 2, y2); lineTo(w / 2 - w2 / 2, y2); close() }, pa)
        }
        // El título ya está arriba en la pantalla: aquí se escriben las cifras (8-dic: el título salía dos veces)
        val tit = g.optString("resumen").removePrefix("1 viaje · ")
        texto(cv, tit.substring(0, (ease(min(1f, p * 2.2f)) * tit.length).toInt()), w / 2, h * 0.26f, 20f, Color.WHITE, true)
        cv.restore()
    }

    /** Salida: las cifras del día en tarjetas y la despedida, que quedan en pantalla. */
    private fun cierre(cv: Canvas, g: JSONObject, p: Float) {
        val mins = g.optInt("minutos")
        val fichas = mutableListOf("${Math.round(g.optDouble("km", 0.0))} km" to "recorridos",
            (if (mins >= 60) "${mins / 60} h ${mins % 60} min" else "$mins min") to "al volante")
        if (!g.isNull("regen_kwh") && g.has("regen_kwh")) fichas.add("♻ ${fmt(g.optDouble("regen_kwh"))} kWh" to "recuperados")
        else g.optJSONObject("bateria")?.let { fichas.add("${it.optInt("gasto")} %" to "de batería") }
        val ev = g.optInt("eventos_n"); if (!g.optBoolean("breve")) fichas.add("$ev" to if (ev == 1) "evento brusco" else "eventos bruscos")
        val w = width.toFloat(); val h = height.toFloat()
        val fw = w * 0.42f; val fh = h * 0.2f; val gx = w * 0.05f; val x0 = (w - 2 * fw - gx) / 2; val y0 = h * 0.08f
        val apaga = 1f                                   // la despedida queda en pantalla (8-dic)
        fichas.forEachIndexed { i, (v, e) ->
            val q = ease((p - i * 0.1f) / 0.15f); if (q <= 0f) return@forEachIndexed
            val fx = x0 + (i % 2) * (fw + gx); val fy = y0 + (i / 2) * (fh + h * 0.05f) + (1 - q) * 14 * d
            val a = (255 * apaga * q).toInt()
            pa.style = Paint.Style.FILL; pa.color = Color.argb(a, 34, 42, 53); cv.drawRoundRect(fx, fy, fx + fw, fy + fh, 10 * d, 10 * d, pa)
            texto(cv, v, fx + fw / 2, fy + fh * 0.55f, 20f, Color.argb(a, 255, 255, 255), true)
            texto(cv, e, fx + fw / 2, fy + fh * 0.85f, 11f, Color.argb(a, 170, 178, 189))
        }
        if (p > 0.5f) {
            val a = (255 * apaga * ease((p - 0.5f) * 3)).toInt()
            texto(cv, "Hasta la próxima", w / 2, h * 0.82f, 22f, Color.argb(a, 0xE8, 0x71, 0x0A), true)
            texto(cv, "The Cat", w / 2, h * 0.91f, 12f, Color.argb(a, 170, 178, 189))
        }
    }

    /** Tendencia: barras de km por día/semana/mes y fichas antes → ahora (frenadas cada 100 km, regeneración, consumo). */
    private fun tendencia(cv: Canvas, g: JSONObject, p: Float) {
        val t = g.optJSONObject("tendencia") ?: return
        val km = t.optJSONArray("km") ?: return; val et = t.optJSONArray("etiquetas")
        val w = width.toFloat(); val h = height.toFloat()
        val r = RectF(14 * d, 14 * d, w - 14 * d, h * 0.56f)
        var mx = 1.0; for (i in 0 until km.length()) mx = max(mx, km.optDouble(i))
        val n = km.length(); val bw = r.width() / n
        for (i in 0 until n) {
            val q = ease((p * 1.6f - i.toFloat() / n) * 3)
            val bh = (km.optDouble(i) / mx * (r.height() - 16 * d) * q).toFloat()
            pa.style = Paint.Style.FILL; pa.color = Anillo.AZUL
            cv.drawRoundRect(r.left + i * bw + bw * 0.15f, r.bottom - 14 * d - bh, r.left + (i + 1) * bw - bw * 0.15f, r.bottom - 14 * d, 3 * d, 3 * d, pa)
            et?.optString(i)?.takeIf { it.isNotEmpty() }?.let { texto(cv, it, r.left + (i + 0.5f) * bw, r.bottom, 10f, gris) }
        }
        texto(cv, "km", r.left, r.top + 8 * d, 10f, gris, align = Paint.Align.LEFT)
        val act = t.optJSONObject("act"); val ant = t.optJSONObject("ant")
        val fichas = listOf(Triple("frenadas100", "frenadas bruscas / 100 km", true), Triple("regen_kwh100", "kWh recuperados / 100 km", false), Triple("kwh100", "kWh / 100 km", true))
            .filter { act != null && !act.isNull(it.first) && act.has(it.first) }
        val fw = (w - 16 * d * (fichas.size + 1)) / max(1, fichas.size)
        fichas.forEachIndexed { i, (k, nom, menosEsMejor) ->
            val q = ease((p - 0.35f - i * 0.12f) * 4); if (q <= 0f) return@forEachIndexed
            val fx = 16 * d + i * (fw + 16 * d); val fy = h * 0.64f
            val a = act!!.optDouble(k); val b = ant?.takeIf { it.has(k) && !it.isNull(k) }?.optDouble(k)
            val mejor = b != null && (if (menosEsMejor) a < b else a > b)
            pa.color = Color.argb((255 * q).toInt(), 34, 42, 53); cv.drawRoundRect(fx, fy, fx + fw, fy + h * 0.3f, 10 * d, 10 * d, pa)
            val col = if (b == null) Color.WHITE else if (mejor) Anillo.VERDE else Color.rgb(250, 190, 50)
            texto(cv, (if (b != null) "${fmt(b)} → " else "") + fmt(a) + (if (b == null) "" else if (mejor) " ✓" else ""), fx + fw / 2, fy + h * 0.14f, 15f, col, true)
            texto(cv, nom, fx + fw / 2, fy + h * 0.24f, 9.5f, gris)
        }
    }
    private fun fmt(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else String.format(Locale("es", "CL"), "%.1f", v)

    /** Costo: luz cargada frente a la bencina que habría gastado un auto parecido. */
    private fun costo(cv: Canvas, g: JSONObject, p: Float) {
        val c = g.optJSONObject("costo") ?: return
        val w = width.toFloat(); val h = height.toFloat()
        val luz = c.optDouble("pesos"); val ben = c.optDouble("bencina"); val mx = max(luz, ben).coerceAtLeast(1.0)
        val q = ease(p * 1.8f)
        fun barra(y: Float, v: Double, col: Int, et: String) {
            pa.style = Paint.Style.FILL; pa.color = Color.argb(45, 128, 128, 128); cv.drawRoundRect(20 * d, y, w - 20 * d, y + 30 * d, 8 * d, 8 * d, pa)
            pa.color = col; cv.drawRoundRect(20 * d, y, 20 * d + ((w - 40 * d) * (v / mx) * q).toFloat().coerceAtLeast(16 * d), y + 30 * d, 8 * d, 8 * d, pa)
            texto(cv, et, 24 * d, y - 6 * d, 12f, Color.WHITE, false, Paint.Align.LEFT)
            texto(cv, Finance.pesos((v * q).toLong()), w - 24 * d, y + 21 * d, 14f, Color.WHITE, true, Paint.Align.RIGHT)
        }
        barra(h * 0.16f, luz, Anillo.VERDE, "⚡ Luz: ${fmt(c.optDouble("kwh"))} kWh")
        barra(h * 0.42f, ben, Color.rgb(230, 120, 60), "⛽ Bencina: ${fmt(c.optDouble("litros"))} litros")
        if (p > 0.5f) {
            val a = (255 * ease((p - 0.5f) * 3)).toInt()
            texto(cv, "Ahorro ${Finance.pesos(c.optLong("ahorro"))}", w / 2, h * 0.76f, 24f, Color.argb(a, 67, 196, 99), true)
            texto(cv, (if (c.optBoolean("supuesto")) "tarifa supuesta: " else "") + "${Finance.pesos(c.optLong("tarifa"))}/kWh · bencina ${Finance.pesos(c.optLong("precio_bencina"))}/l a ${c.optInt("km_por_litro")} km/l",
                w / 2, h * 0.88f, 10f, Color.argb(a, 170, 178, 189))
        }
    }

    /** Esquinas donde más se repiten las frenadas bruscas, numeradas sobre el mapa. */
    private fun esquinas(cv: Canvas, g: JSONObject, p: Float) {
        val es = g.optJSONArray("esquinas") ?: return
        val proy = mapa(cv, g, RectF(0f, 0f, width.toFloat(), height.toFloat()), 1f, "mapa") ?: return
        for (i in 0 until es.length()) {
            val e = es.getJSONObject(i); val q = ease((p * 1.5f - i * 0.25f) * 3); if (q <= 0f) continue
            val (x, y) = proy(e.optDouble("lat"), e.optDouble("lon"))
            pa.style = Paint.Style.FILL; pa.color = Color.WHITE; cv.drawCircle(x, y, (13 * q + 2) * d, pa)
            pa.color = Color.rgb(230, 70, 60); cv.drawCircle(x, y, 13 * q * d, pa)
            texto(cv, "${i + 1}", x, y + 5 * d, 14f, Color.WHITE, true)
            if (q >= 1f) texto(cv, "${e.optString("lugar").substringBefore(",")} · ${e.optInt("n")}×", x + 17 * d, y + 5 * d, 12f, Color.WHITE, true, Paint.Align.LEFT)
        }
    }

    /** Salud de la batería: capacidad estimada en cada carga completa, frente a la de fábrica. */
    private fun salud(cv: Canvas, g: JSONObject, p: Float) {
        val sa = g.optJSONObject("salud") ?: return; val serie = sa.optJSONArray("serie") ?: return
        if (serie.length() == 0) return
        val nom = sa.optDouble("nominal", 30.0)
        val w = width.toFloat(); val h = height.toFloat(); val r = RectF(40 * d, 30 * d, w - 16 * d, h * 0.72f)
        val lo = nom * 0.85; val hi = nom * 1.03
        val t0 = serie.getJSONArray(0).getDouble(0); val t1 = max(t0 + 1, serie.getJSONArray(serie.length() - 1).getDouble(0))
        fun X(t: Double) = (r.left + (t - t0) / (t1 - t0) * r.width()).toFloat()
        fun Y(v: Double) = (r.bottom - (v - lo) / (hi - lo) * r.height()).toFloat()
        pa.style = Paint.Style.STROKE; pa.strokeWidth = 2 * d; pa.color = Color.WHITE; pa.pathEffect = DashPathEffect(floatArrayOf(8 * d, 6 * d), 0f)
        cv.drawLine(r.left, Y(nom), r.right, Y(nom), pa); pa.pathEffect = null
        texto(cv, "de fábrica ${fmt(nom)} kWh", r.right, Y(nom) - 6 * d, 11f, gris, align = Paint.Align.RIGHT)
        val hasta = (serie.length() * ease(p * 1.5f)).toInt()
        pa.color = Anillo.VERDE; pa.strokeWidth = 4 * d
        for (i in 1 until hasta) { val a = serie.getJSONArray(i - 1); val b = serie.getJSONArray(i); cv.drawLine(X(a.getDouble(0)), Y(a.getDouble(1)), X(b.getDouble(0)), Y(b.getDouble(1)), pa) }
        pa.style = Paint.Style.FILL
        for (i in 0 until hasta) { val a = serie.getJSONArray(i); cv.drawCircle(X(a.getDouble(0)), Y(a.getDouble(1)), 5 * d, pa) }
        val ult = serie.getJSONArray(serie.length() - 1).getDouble(1)
        if (p > 0.5f) texto(cv, "${fmt(ult)} kWh  (${Math.round(ult / nom * 100)} %)", w / 2, h * 0.88f, 22f, Color.WHITE, true)
    }

    /** Récord: el viaje más largo del periodo, dibujándose. */
    private fun record(cv: Canvas, g: JSONObject, p: Float) {
        val r = g.optJSONObject("record") ?: return
        val copia = JSONObject().put("rutas", JSONArray().put(r.optJSONArray("ruta") ?: JSONArray())).put("lugares", JSONArray().put(JSONArray().put(r.optString("desde")).put(r.optString("hasta"))))
            .put("fondos", g.optJSONObject("fondos") ?: JSONObject())
        mapa(cv, copia, RectF(0f, 0f, width.toFloat(), height * 0.8f), p, "mapa")
        texto(cv, "🏆 ${fmt(r.optDouble("km"))} km · ${r.optString("fecha").substringBefore(" ", r.optString("fecha"))}", width / 2f, height * 0.92f, 18f, Color.WHITE, true)
    }

    /** Cuestas (8-dic, Valparaíso): acercamiento a la subida más empinada o a la bajada más brava, con su perfil de altura
     *  y un auto que la recorre; los grados en grande. */
    private fun cuestas(cv: Canvas, g: JSONObject, p: Float, cual: String) {
        val c = g.optJSONObject("cuestas") ?: return; val todo = c.optJSONArray("perfil") ?: return
        val t = c.optJSONObject(cual) ?: return
        val sube = cual == "subida"; val col = if (sube) Color.rgb(250, 150, 40) else Color.rgb(80, 210, 240)
        val km0 = t.optDouble("km0"); val km1 = t.optDouble("km1"); val largo = km1 - km0
        val zoom = t.optJSONArray("zoom")
        val pf = if (zoom != null && zoom.length() > 3) (0 until zoom.length()).map { zoom.getJSONArray(it) }
                 else (0 until todo.length()).map { todo.getJSONArray(it) }.filter { it.getDouble(0) in max(0.0, km0 - max(0.4, largo * 1.5))..(km1 + max(0.4, largo * 1.5)) }
        if (pf.size < 3) return
        // 10-dic: perfil alisado (es un concepto): sin puntas ni quiebres bajo el auto
        val sv = suavizar(pf.map { it.getDouble(0) to it.getDouble(1) })
        val k0 = sv.first().first; val k1 = sv.last().first
        val mn = sv.minOf { it.second }; val esc = max(sv.maxOf { it.second } - mn, 40.0)
        val w = width.toFloat(); val h = height.toFloat(); val r = RectF(16 * d, 62 * d, w - 16 * d, h * 0.64f)
        fun X(k: Double) = (r.left + (k - k0) / (k1 - k0) * r.width()).toFloat()
        fun Y(m: Double) = (r.bottom - (m - mn) / esc * r.height()).toFloat()
        fun P(k: Double): Pair<Float, Float> { val kk = k.coerceIn(k0, k1); return X(kk) to Y(enKm(sv, kk)) }
        texto(cv, if (sube) "La subida más empinada" else "La bajada más brava", w / 2, 28 * d, 17f, col, true)
        val area = Path().apply { moveTo(X(k0), r.bottom); sv.forEach { lineTo(X(it.first), Y(it.second)) }; lineTo(X(k1), r.bottom); close() }
        pa.style = Paint.Style.FILL
        pa.shader = android.graphics.LinearGradient(0f, r.top, 0f, r.bottom, Color.argb(140, 30, 136, 229), Color.argb(15, 30, 136, 229), android.graphics.Shader.TileMode.CLAMP)
        cv.drawPath(area, pa); pa.shader = null
        // el tramo avanza en forma continua (la punta no salta de punto en punto)
        val kf = km0 + largo * ease(min(1f, 0.05f + p * 1.4f)); val a0 = P(km0); val fr = P(kf)
        val path = Path().apply { moveTo(a0.first, a0.second); sv.filter { it.first > km0 && it.first < kf }.forEach { lineTo(X(it.first), Y(it.second)) }; lineTo(fr.first, fr.second) }
        pa.style = Paint.Style.STROKE; pa.strokeWidth = 6 * d; pa.strokeCap = Paint.Cap.ROUND; pa.strokeJoin = Paint.Join.ROUND; pa.color = col
        cv.drawPath(path, pa); pa.style = Paint.Style.FILL
        // el auto apoya las dos ruedas en la curva: la delantera en la punta, la trasera a una distancia entre ejes
        val L = 42 * d; val ejes = 0.654f * L; val paso = (k1 - k0) / 600; var kr = kf; var tr = fr
        while (kr > k0) { kr -= paso; tr = P(kr); if (hypot(fr.first - tr.first, fr.second - tr.second) >= ejes) break }
        var ang = atan2(fr.second - tr.second, fr.first - tr.first)
        if (hypot(fr.first - tr.first, fr.second - tr.second) < ejes * 0.5f) { val fa = P(kf + paso * 20); ang = atan2(fa.second - fr.second, fa.first - fr.first) }
        cv.save(); cv.translate(fr.first, fr.second); cv.rotate(Math.toDegrees(ang.toDouble()).toFloat()); cv.translate(-L * 0.327f, 0f); autito(cv, L, 3 * d); cv.restore()
        texto(cv, "${fmt(t.optDouble("grados"))}°", w / 2, h * 0.8f, 38f, col, true)
        texto(cv, "${t.optInt("largo_m")} m · ${t.optInt("desnivel_m")} m de desnivel · ${t.optString("lugar").substringBefore(",")} · ${t.optString("hora")}", w / 2, h * 0.92f, 12f, gris)
    }

    /** Alisa un perfil (km, m) con una media gaussiana (ventana según la cantidad de puntos); conserva los km. */
    private fun suavizar(pf: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val n = pf.size; val hw = max(2, Math.round(n / 25f))
        return pf.indices.map { i ->
            var sm = 0.0; var sw = 0.0
            for (j in max(0, i - 2 * hw)..min(n - 1, i + 2 * hw)) { val wt = Math.exp(-Math.pow((j - i).toDouble() / hw, 2.0)); sm += wt * pf[j].second; sw += wt }
            pf[i].first to sm / sw
        }
    }

    /** Altura interpolada del perfil en el km k. */
    private fun enKm(pf: List<Pair<Double, Double>>, k: Double): Double {
        for (i in 1 until pf.size) if (pf[i].first >= k) { val a = pf[i - 1]; val b = pf[i]; val f = if (b.first > a.first) (k - a.first) / (b.first - a.first) else 0.0; return a.second + (b.second - a.second) * f }
        return pf.last().second
    }

    /** Autito propio: The Cat (JAC e-JS1 crema con techo, pilares y cola negros), de perfil, con la silueta medida sobre
     *  una foto del propio auto; igual que en la tele (assets/tele/index.html, autito). Mira hacia +x (hacia donde avanza). */
    private fun autito(cv: Canvas, u: Float, medio: Float) {
        val base = -medio * 0.15f; val r = 0.085f * u
        fun Y(h: Float) = base - h * u
        fun poli(col: Int, vararg p: Float) {
            pa.color = col; pa.style = Paint.Style.FILL
            cv.drawPath(Path().apply { moveTo(p[0] * u, Y(p[1])); var i = 2; while (i < p.size) { lineTo(p[i] * u, Y(p[i + 1])); i += 2 }; close() }, pa)
        }
        poli(Color.rgb(239, 233, 218), -0.48f, 0.035f, -0.497f, 0.112f, -0.47f, 0.2f, -0.465f, 0.26f, 0.29f, 0.266f, 0.474f, 0.224f, 0.5f, 0.145f, 0.49f, 0.046f, 0.46f, 0.035f)
        poli(Color.rgb(22, 22, 22), 0.3f, 0.262f, 0.112f, 0.4f, -0.368f, 0.4f, -0.4f, 0.385f, -0.457f, 0.27f, -0.466f, 0.19f, -0.43f, 0.19f, -0.43f, 0.244f, 0.214f, 0.236f)
        poli(Color.rgb(52, 68, 80), 0.214f, 0.25f, 0.06f, 0.375f, -0.06f, 0.375f, -0.06f, 0.25f)
        poli(Color.rgb(52, 68, 80), -0.11f, 0.375f, -0.32f, 0.375f, -0.32f, 0.255f, -0.11f, 0.252f)
        poli(Color.rgb(205, 199, 184), -0.069f, 0.05f, -0.065f, 0.05f, -0.065f, 0.236f, -0.069f, 0.236f)
        poli(Color.rgb(205, 199, 184), 0.02f, 0.195f, -0.035f, 0.195f, -0.035f, 0.207f, 0.02f, 0.207f)
        poli(Color.rgb(205, 199, 184), -0.26f, 0.205f, -0.315f, 0.205f, -0.315f, 0.217f, -0.26f, 0.217f)
        poli(Color.rgb(205, 199, 184), -0.47f, 0.035f, 0.47f, 0.035f, 0.47f, 0.05f, -0.47f, 0.05f)
        poli(Color.rgb(255, 243, 176), 0.475f, 0.222f, 0.4f, 0.232f, 0.4f, 0.222f, 0.478f, 0.212f)
        poli(Color.rgb(216, 50, 42), -0.466f, 0.2f, -0.445f, 0.2f, -0.445f, 0.245f, -0.462f, 0.245f)
        poli(Color.rgb(22, 22, 22), -0.03f, 0.4f, -0.01f, 0.4f, -0.01f, 0.42f, -0.03f, 0.42f)
        poli(Color.rgb(22, 22, 22), -0.3f, 0.4f, -0.28f, 0.4f, -0.28f, 0.42f, -0.3f, 0.42f)
        for (cx in listOf(-0.327f * u, 0.327f * u)) {                                    // pasos de rueda y ruedas, tocando la línea
            pa.style = Paint.Style.FILL
            pa.color = Color.rgb(42, 42, 42); cv.drawCircle(cx, base - r, r * 1.15f, pa)
            pa.color = Color.rgb(21, 21, 21); cv.drawCircle(cx, base - r, r, pa)
            pa.color = Color.rgb(44, 47, 51); cv.drawCircle(cx, base - r, r * 0.66f, pa)
            pa.color = Color.rgb(176, 182, 188); pa.strokeWidth = max(1f, r * 0.14f)
            for (k in 0 until 5) { val a = k * 2 * Math.PI / 5; cv.drawLine(cx, base - r, cx + (Math.cos(a) * r * 0.62).toFloat(), base - r + (Math.sin(a) * r * 0.62).toFloat(), pa) }
            cv.drawCircle(cx, base - r, r * 0.16f, pa)
        }
    }

    private fun tituloEscena(cv: Canvas, g: JSONObject, p: Float) {
        val a = (ease(p * 3) * 255).toInt()
        texto(cv, g.optString("resumen").removePrefix("1 viaje · "), width / 2f, height * 0.42f, 20f, Color.argb(a, 255, 255, 255), true)
        texto(cv, "▶ Toca para ver", width / 2f, height * 0.58f, 15f, Color.argb(a, 232, 113, 10))
    }

    private val fondos = HashMap<String, android.graphics.Bitmap?>()
    private fun fondo(g: JSONObject, cual: String): Pair<android.graphics.Bitmap, JSONArray>? {
        val f = g.optJSONObject("fondos")?.optJSONObject(cual) ?: return null
        val archivo = f.optString("archivo")
        val bmp = fondos.getOrPut(archivo) {
            runCatching { android.graphics.BitmapFactory.decodeFile(java.io.File(Resumen.carpeta(context), archivo).path) }.getOrNull()
        } ?: return null
        return bmp to (f.optJSONArray("caja") ?: return null)
    }

    private fun mercY(lat: Double) = Math.log(Math.tan(PI / 4 + Math.toRadians(lat) / 2))

    /**
     * Mapa (Mercator, igual que las calles de fondo que prepara el PC): [cual] = "mapa" (el día, la ruta dibujándose y
     * los eventos apareciendo donde ocurrieron) o "foco" (de cerca el momento a mejorar). Devuelve la proyección usada.
     */
    private fun mapa(cv: Canvas, g: JSONObject, r: RectF, p: Float, cual: String): ((Double, Double) -> Pair<Float, Float>)? {
        val rutas = g.optJSONArray("rutas") ?: return null
        var la0 = 90.0; var la1 = -90.0; var lo0 = 180.0; var lo1 = -180.0; var total = 0
        for (i in 0 until rutas.length()) { val ru = rutas.getJSONArray(i); total += ru.length()
            for (j in 0 until ru.length()) { val q = ru.getJSONArray(j); la0 = min(la0, q.getDouble(0)); la1 = max(la1, q.getDouble(0)); lo0 = min(lo0, q.getDouble(1)); lo1 = max(lo1, q.getDouble(1)) } }
        if (total < 2) return null
        val fo = fondo(g, cual)
        val foco = g.optJSONObject("foco")
        if (fo != null) { la0 = fo.second.getDouble(0); lo0 = fo.second.getDouble(1); la1 = fo.second.getDouble(2); lo1 = fo.second.getDouble(3) }
        else if (cual == "foco" && foco != null) { val c = 0.004; la0 = foco.optDouble("lat") - c; la1 = foco.optDouble("lat") + c; lo0 = foco.optDouble("lon") - c; lo1 = foco.optDouble("lon") + c }
        // Caja de la imagen dentro de r (con calles: la imagen llena la vista; sin calles: con margen)
        val m = if (fo != null) 0f else 18 * d
        val wx = Math.toRadians(lo1 - lo0); val hy = mercY(la1) - mercY(la0)
        val esc = min((r.width() - 2 * m) / wx.coerceAtLeast(1e-9), (r.height() - 2 * m) / hy.coerceAtLeast(1e-9))
        val ox = r.centerX() - (wx * esc / 2).toFloat(); val oy = r.centerY() - (hy * esc / 2).toFloat()
        val proy = { la: Double, lo: Double -> Pair((ox + Math.toRadians(lo - lo0) * esc).toFloat(), (oy + (mercY(la1) - mercY(la)) * esc).toFloat()) }
        cv.save(); cv.clipRect(r)
        if (fo != null) {
            pa.alpha = (255 * ease(min(1f, p * 4 + if (cual == "foco") 1f else 0f))).toInt()
            cv.drawBitmap(fo.first, null, RectF(ox, oy, ox + (wx * esc).toFloat(), oy + (hy * esc).toFloat()), pa)
            pa.alpha = 255
        }
        pa.style = Paint.Style.STROKE; pa.strokeCap = Paint.Cap.ROUND; pa.strokeJoin = Paint.Join.ROUND
        val dibujar = if (cual == "foco") total else (ease(min(1f, p * 1.4f)) * total).toInt()
        var n = 0
        var punta: Pair<Float, Float>? = null
        for (i in 0 until rutas.length()) {
            val ru = rutas.getJSONArray(i); val path = Path()
            for (j in 0 until ru.length()) {
                if (n++ > dibujar) break
                val xy = proy(ru.getJSONArray(j).getDouble(0), ru.getJSONArray(j).getDouble(1))
                if (j == 0) path.moveTo(xy.first, xy.second) else path.lineTo(xy.first, xy.second)
                punta = xy
            }
            pa.color = Anillo.AZUL; pa.strokeWidth = (if (cual == "foco") 6 else 4) * d; pa.alpha = if (cual == "foco") 170 else 255
            cv.drawPath(path, pa)
        }
        pa.alpha = 255; pa.style = Paint.Style.FILL
        if (cual == "mapa") {
            // El auto (punto naranjo) va dibujando el recorrido
            if (dibujar < total) punta?.let { (x, y) -> pa.color = Color.WHITE; cv.drawCircle(x, y, 7 * d, pa); pa.color = naranjo; cv.drawCircle(x, y, 5 * d, pa) }
            val r0 = rutas.getJSONArray(0).getJSONArray(0)
            val (x0, y0) = proy(r0.getDouble(0), r0.getDouble(1))
            pa.color = Anillo.VERDE; cv.drawCircle(x0, y0, 6 * d, pa)
            val lug = g.optJSONArray("lugares")
            lug?.optJSONArray(0)?.optString(0)?.let { texto(cv, it.substringBefore(","), x0, y0 - 10 * d, 12f, Color.WHITE, true) }
            // Eventos: aparecen cuando el auto pasa por ahí (orden del recorrido ≈ orden de la hora)
            val ev = g.optJSONArray("eventos")
            if (ev != null) for (k in 0 until ev.length()) {
                val e = ev.getJSONObject(k)
                val aparece = (k + 1f) / (ev.length() + 1f)
                val q = ((min(1f, p * 1.4f) - aparece) / 0.08f).coerceIn(0f, 1f)
                if (q <= 0f) continue
                val (x, y) = proy(e.optDouble("lat"), e.optDouble("lon"))
                val col = if (e.optString("tipo") == "frenada") Color.rgb(230, 70, 60) else Color.rgb(250, 190, 50)
                val rad = (4 + 5 * q + 3 * sin(q * PI.toFloat())) * d
                pa.color = Color.WHITE; cv.drawCircle(x, y, rad + 2 * d, pa); pa.color = col; cv.drawCircle(x, y, rad, pa)
                if (q >= 1f) texto(cv, e.optString("hora"), x + 10 * d, y + 4 * d, 11f, Color.WHITE, true, Paint.Align.LEFT)
            }
            if (dibujar >= total) {
                val ul = rutas.getJSONArray(rutas.length() - 1); val q = ul.getJSONArray(ul.length() - 1)
                val (x1, y1) = proy(q.getDouble(0), q.getDouble(1))
                pa.color = naranjo; cv.drawCircle(x1, y1, 6 * d, pa)
                val fin = lug?.optJSONArray(lug.length() - 1)?.optString(1)
                if (fin != null && abs(x1 - x0) + abs(y1 - y0) > 40 * d) texto(cv, fin.substringBefore(","), x1, y1 + 20 * d, 12f, Color.WHITE, true)
            }
        }
        cv.restore()
        return proy
    }

    private fun bateria(cv: Canvas, g: JSONObject, p: Float) {
        val b = g.optJSONObject("bateria") ?: return
        val desde = if (b.isNull("desde")) null else b.optDouble("desde")
        val hasta = if (b.isNull("hasta")) null else b.optDouble("hasta")
        val w = width * 0.62f; val h = height * 0.26f; val x = (width - w) / 2; val y = height * 0.12f
        pa.style = Paint.Style.STROKE; pa.strokeWidth = 3 * d; pa.color = Color.WHITE
        cv.drawRoundRect(x, y, x + w, y + h, 8 * d, 8 * d, pa)
        pa.style = Paint.Style.FILL; cv.drawRoundRect(x + w, y + h * 0.3f, x + w + 8 * d, y + h * 0.7f, 2 * d, 2 * d, pa)
        val v = if (desde != null && hasta != null) desde + (hasta - desde) * ease(p) else 100 - b.optDouble("gasto", 0.0) * ease(p)
        pa.color = when { v > 50 -> Anillo.VERDE; v > 20 -> Color.rgb(250, 200, 60); else -> Color.rgb(230, 70, 60) }
        cv.drawRoundRect(x + 5 * d, y + 5 * d, x + 5 * d + (w - 10 * d) * (v / 100).toFloat(), y + h - 5 * d, 5 * d, 5 * d, pa)
        texto(cv, "${v.toInt()} %", width / 2f, y + h / 2 + 9 * d, 26f, Color.WHITE, true)
        val linea = if (desde != null && hasta != null) "${desde.toInt()} % → ${hasta.toInt()} %" else "Gastaste ${b.optInt("gasto")} %"
        texto(cv, linea, width / 2f, y + h + 28 * d, 16f, gris)
        // 10-dic: lo recuperado en kWh (estimado), no el % del tiempo con el anillo en verde
        if (b.has("regen_kwh") && !b.isNull("regen_kwh")) {
            val yy = height * 0.74f
            texto(cv, "♻ Recuperaste ${fmt(b.optDouble("regen_kwh") * ease(p))} kWh", width / 2f, yy, 20f, Anillo.VERDE, true)
            texto(cv, "frenando y en bajadas (estimado)", width / 2f, yy + 22 * d, 12f, gris)
        }
    }

    /** El momento a mejorar: de cerca en el mapa (punto que late) y la curva de velocidad, con la versión suave. */
    private fun foco(cv: Canvas, g: JSONObject, p: Float) {
        val f = g.optJSONObject("foco") ?: return tituloEscena(cv, g, p)
        val tipo = f.optString("tipo")
        val arriba = RectF(0f, 0f, width.toFloat(), height * 0.42f)
        if (f.has("lat") && !f.isNull("lat")) {
            val proy = mapa(cv, g, arriba, 1f, "foco")
            proy?.invoke(f.optDouble("lat"), f.optDouble("lon"))?.let { (x, y) ->
                val lat = ((System.currentTimeMillis() % 1200) / 1200f)
                pa.style = Paint.Style.STROKE; pa.strokeWidth = 3 * d; pa.color = Color.argb((255 * (1 - lat)).toInt(), 230, 70, 60)
                cv.drawCircle(x, y, (8 + 22 * lat) * d, pa)
                pa.style = Paint.Style.FILL; pa.color = Color.rgb(230, 70, 60); cv.drawCircle(x, y, 7 * d, pa)
            }
        }
        texto(cv, "${f.optString("hora")} · ${f.optString("lugar").substringBefore(",")}", 12 * d, arriba.bottom - 8 * d, 13f, Color.WHITE, true, Paint.Align.LEFT)
        val curva = f.optJSONArray("curva") ?: return
        if (curva.length() < 3) return
        val r = RectF(34 * d, height * 0.5f, width - 12 * d, height - 34 * d)
        val s0 = curva.getJSONArray(0).getDouble(0); val s1 = curva.getJSONArray(curva.length() - 1).getDouble(0)
        var vmax = 0.0
        for (i in 0 until curva.length()) vmax = max(vmax, curva.getJSONArray(i).getDouble(1))
        f.optJSONArray("limite")?.let { for (i in 0 until it.length()) vmax = max(vmax, it.getJSONArray(i).getDouble(1)) }
        vmax = (vmax / 10 + 1).toInt() * 10.0
        fun X(s: Double) = (r.left + (s - s0) / (s1 - s0).coerceAtLeast(1.0) * r.width()).toFloat()
        fun Y(v: Double) = (r.bottom - v / vmax * r.height()).toFloat()
        // Ejes
        pa.style = Paint.Style.STROKE; pa.strokeWidth = 1 * d; pa.color = Color.argb(80, 170, 178, 189)
        cv.drawLine(r.left, r.bottom, r.right, r.bottom, pa)
        for (v in 0..vmax.toInt() step 20) { cv.drawLine(r.left, Y(v.toDouble()), r.right, Y(v.toDouble()), pa) }
        for (v in 0..vmax.toInt() step 20) texto(cv, "$v", r.left - 6 * d, Y(v.toDouble()) + 4 * d, 10f, gris, align = Paint.Align.RIGHT)
        texto(cv, "km/h", r.left, r.top - 6 * d, 10f, gris, align = Paint.Align.RIGHT)
        // Límite (exceso)
        f.optJSONArray("limite")?.let { li ->
            if (li.length() > 1) {
                val path = Path()
                for (i in 0 until li.length()) { val q = li.getJSONArray(i); if (i == 0) path.moveTo(X(q.getDouble(0)), Y(q.getDouble(1))) else path.lineTo(X(q.getDouble(0)), Y(q.getDouble(1))) }
                pa.color = Color.WHITE; pa.strokeWidth = 2 * d; pa.pathEffect = DashPathEffect(floatArrayOf(8 * d, 6 * d), 0f)
                cv.drawPath(path, pa); pa.pathEffect = null
            }
        }
        fun limEn(s: Double): Double? {
            val li = f.optJSONArray("limite") ?: return null
            var best: JSONArray? = null
            for (i in 0 until li.length()) { val q = li.getJSONArray(i); if (best == null || abs(q.getDouble(0) - s) < abs(best.getDouble(0) - s)) best = q }
            return best?.getDouble(1)
        }
        // La curva real, dibujándose; el tramo brusco (o sobre el límite) en rojo
        val hasta = s0 + (s1 - s0) * ease(min(1f, p * 1.6f))
        pa.strokeWidth = 4 * d; pa.strokeCap = Paint.Cap.ROUND
        for (i in 1 until curva.length()) {
            val a = curva.getJSONArray(i - 1); val b = curva.getJSONArray(i)
            if (b.getDouble(0) > hasta) break
            val brusco = (tipo == "frenada" || tipo == "aceleracion") && b.getDouble(0) in -2.0..0.0
            val sobre = tipo == "exceso" && limEn(b.getDouble(0))?.let { b.getDouble(1) >= it + 10 } == true
            pa.color = if (brusco || sobre) Color.rgb(230, 70, 60) else Anillo.AZUL
            pa.strokeWidth = (if (brusco) 6 else 4) * d
            cv.drawLine(X(a.getDouble(0)), Y(a.getDouble(1)), X(b.getDouble(0)), Y(b.getDouble(1)), pa)
        }
        // La versión suave (después de mostrar la real)
        if (p > 0.6f && (tipo == "frenada" || tipo == "aceleracion")) {
            fun vEn(s: Double): Double { var best = curva.getJSONArray(0); for (i in 0 until curva.length()) if (abs(curva.getJSONArray(i).getDouble(0) - s) < abs(best.getDouble(0) - s)) best = curva.getJSONArray(i); return best.getDouble(1) }
            val ini = if (tipo == "frenada") -10.0 else -2.0
            val fin = if (tipo == "frenada") 0.0 else min(s1, 8.0)
            val va = vEn(ini); val vb = if (tipo == "frenada") f.optDouble("a") else vEn(fin)
            val k = ease((p - 0.6f) / 0.3f)
            pa.color = Anillo.VERDE; pa.strokeWidth = 3 * d; pa.pathEffect = DashPathEffect(floatArrayOf(7 * d, 5 * d), 0f)
            val sFin = ini + (fin - ini) * k
            cv.drawLine(X(ini), Y(va), X(sFin), Y(va + (vb - va) * (sFin - ini) / (fin - ini)), pa); pa.pathEffect = null
            texto(cv, if (tipo == "frenada") "soltando antes: suave" else "acelerando parejo", X(ini), Y(va) - 10 * d, 12f, Anillo.VERDE, true, Paint.Align.LEFT)
        }
        val etiqueta = when (tipo) {
            "frenada" -> "${f.optInt("de")} → ${f.optInt("a")} km/h en 2 s"
            "aceleracion" -> "${f.optInt("de")} → ${f.optInt("a")} km/h en 2 s"
            "exceso" -> "${f.optInt("de")} km/h sobre el límite"
            else -> ""
        }
        texto(cv, etiqueta, r.right, r.top - 6 * d, 13f, Color.rgb(230, 70, 60), true, Paint.Align.RIGHT)
    }
}
