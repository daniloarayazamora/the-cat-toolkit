package cl.faith.thecat.toolkit

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * ☰ → Calibrar cámara. Se conecta por Wi‑Fi a la red JAC-Cam de la cámara (solo mientras esta pantalla está
 * abierta: al salir, el Moto vuelve solo a su red anterior), muestra la imagen en vivo y dice cómo ubicar la
 * cámara (DashAim): distancia, centrado, giro, ángulo, nitidez y brillo. "Guardar referencia" guarda una foto
 * grande en files/camara/ para armar después la lectura del tablero.
 */
class CamSetupActivity : Activity() {
    private lateinit var view: AimView
    private lateinit var status: TextView
    private lateinit var tips: TextView
    private var network: Network? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var running = true
    @Volatile private var camRotation = 0   // 0 o 180: el tablero es apaisado, una vista vertical no sirve
    private val prefs by lazy { getSharedPreferences("camara", Context.MODE_PRIVATE) }
    /** Indicaciones al revés (pedido del usuario el 27-nov: el módulo cuelga girado de su cable). */
    @Volatile private var invert = true
    /** El firmware ya corrige el espejo del OV5640 (27-nov): aquí solo queda como ajuste manual, apagado. */
    @Volatile private var mirror = false
    /** Mostrar la pantalla del tablero enderezada (rectángulo) en vez de la imagen con el trapecio. */
    @Volatile private var straight = true
    @Volatile private var ae = 0
    @Volatile private var sharpBest = 0.0
    private val smoother = DashAim.Smoother()
    /** Posición fijada (esquinas de la pantalla); vacía = se compara con las metas generales. */
    @Volatile private var locked: List<DashAim.Pt> = emptyList()
    @Volatile private var lastResult: DashAim.Result? = null
    // Lectura del tablero (la misma de "Leer tablero"): para ver si desde esta posición los números se leen bien
    private val recognizer by lazy { com.google.mlkit.vision.text.TextRecognition.getClient(com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val stable = Stabilizer()
    @Volatile private var ocrBusy = false
    private var ocrLastMs = 0L
    @Volatile private var readingText = "Lectura del tablero: esperando imagen…"
    @Volatile private var rawText = ""
    private val active = mutableSetOf<String>()
    /** El autoenfoque del OV5640 necesita cargar su programa la primera vez (af=1: cargar y enfoque continuo). */
    private var afOn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val d = resources.displayMetrics.density
        view = AimView(this)
        status = TextView(this).apply { textSize = 15f; setPadding((12 * d).toInt(), (6 * d).toInt(), 0, 0) }
        tips = TextView(this).apply { setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt()) }
        layout()
        invert = prefs.getBoolean("invert", true)
        camRotation = prefs.getInt("rotation", 0)
        mirror = prefs.getBoolean("mirror_v2", false)
        straight = prefs.getBoolean("straight", true)
        locked = DashAim.cornersFromString(prefs.getString("locked", null))
        view.locked = locked
        connect()
    }

    /**
     * Vertical: imagen arriba y botones abajo. Horizontal: imagen a la izquierda y botones a la derecha
     * (pedido del usuario). Al girar el teléfono no se recrea la pantalla (configChanges): solo se rearma.
     */
    private fun layout() {
        val d = resources.displayMetrics.density
        val land = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        (status.parent as? android.view.ViewGroup)?.removeView(status)
        (tips.parent as? android.view.ViewGroup)?.removeView(tips)
        fun row(vararg b: Pair<String, () -> Unit>) = LinearLayout(this).apply {
            b.forEach { (t, f) -> addView(Button(context).apply { text = t; isAllCaps = false; setOnClickListener { f() } }, LinearLayout.LayoutParams(0, -2, 1f)) }
        }
        // Botones fijos abajo; las indicaciones llenan el espacio que queda y su letra se achica sola si no caben
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(row("Enfocar" to { set(if (afOn) "af=2" else "af=1"); afOn = true; sharpBest = 0.0 }, "Brillo −" to { ae = (ae - 1).coerceAtLeast(-2); set("ae=$ae") },
                "Brillo +" to { ae = (ae + 1).coerceAtMost(2); set("ae=$ae") }))
            addView(row("Dar vuelta (180°)" to { camRotation = (camRotation + 180) % 360; smoother.reset(); save() }, "Espejo" to { mirror = !mirror; smoother.reset(); save() },
                "Enderezar sí/no" to { straight = !straight; save(); toast(if (straight) "Imagen enderezada" else "Imagen original con el trapecio") }))
            addView(row("Invertir indicaciones" to { invert = !invert; save(); toast(if (invert) "Indicaciones invertidas" else "Indicaciones normales") },
                "📷 Guardar referencia" to { saveReference() }))
            addView(row("📌 Fijar posición" to { lockPosition() }, "Soltar posición" to { setLocked(emptyList()); toast("Vuelve a comparar con las metas") }))
        }
        tips.setAutoSizeTextTypeUniformWithConfiguration(11, 22, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(tips, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val m = resources.displayMetrics
        setContentView(LinearLayout(this).apply {
            if (land) {
                orientation = LinearLayout.HORIZONTAL
                setPadding((8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
                addView(view, LinearLayout.LayoutParams(0, -1, 3f))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, (24 * d).toInt(), 0, 0)
                    addView(info, LinearLayout.LayoutParams(-1, 0, 1f))
                    addView(buttons, LinearLayout.LayoutParams(-1, -2))
                }, LinearLayout.LayoutParams(0, -1, 2f))
            } else {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (28 * d).toInt(), 0, (16 * d).toInt())
                addView(view, LinearLayout.LayoutParams(-1, m.widthPixels * 3 / 4))
                addView(info, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(buttons, LinearLayout.LayoutParams(-1, -2))
            }
        })
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        layout()
    }

    private fun save() = prefs.edit().putBoolean("invert", invert).putInt("rotation", camRotation).putBoolean("mirror_v2", mirror).putBoolean("straight", straight).apply()

    // ------------------------------------------------ Wi‑Fi de la cámara (solo para esta pantalla)

    /** Dirección de la cámara: en casa la del router (jac-cam.local), si no la de su red propia JAC-Cam. */
    @Volatile private var host = "192.168.4.1"

    /**
     * En casa la cámara también está en el router: se usa directo, sin cambiar de red. Si no aparece (en el auto),
     * se pide la red propia JAC-Cam solo mientras esta pantalla está abierta.
     */
    private fun connect() {
        status.text = "Buscando la cámara en el Wi‑Fi de la casa…"
        Thread {
            val home = findOnHomeWifi()
            runOnUiThread {
                if (home != null) {
                    host = home; network = null
                    status.text = "Cámara en el Wi‑Fi de la casa ($home)"
                    startLoop()
                } else connectOwnWifi()
            }
        }.start()
    }

    private fun findOnHomeWifi(): String? {
        val candidates = listOfNotNull(
            runCatching { java.net.InetAddress.getByName("jac-cam.local").hostAddress }.getOrNull(),
            prefs.getString("home_ip", null))
        for (ip in candidates.distinct()) if (isCamera(ip)) { prefs.edit().putString("home_ip", ip).apply(); return ip }
        // Barrido de la red de la casa (como el cargador): quien responda /set con "af=" es la cámara
        val cm = getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork ?: return null
        if (cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return null
        val la = cm.getLinkProperties(net)?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address } ?: return null
        val b = la.address.address
        val pool = java.util.concurrent.Executors.newFixedThreadPool(32)
        val found = (1..254).map { i ->
            val ip = "%d.%d.%d.%d".format(b[0].toInt() and 255, b[1].toInt() and 255, b[2].toInt() and 255, i)
            pool.submit<String?> { ip.takeIf { isCamera(it, 600) } }
        }.firstNotNullOfOrNull { runCatching { it.get() }.getOrNull() }
        pool.shutdownNow()
        found?.let { prefs.edit().putString("home_ip", it).apply() }
        return found
    }

    private fun isCamera(ip: String, timeout: Int = 1500) = runCatching {
        val c = URL("http://$ip/set").openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout
        try { c.inputStream.use { String(it.readBytes()) }.startsWith("af=") } finally { c.disconnect() }
    }.getOrDefault(false)

    private fun connectOwnWifi() {
        host = "192.168.4.1"
        status.text = "Conectando a la red JAC-Cam… (si Android pregunta, toca Conectar)"
        val cm = getSystemService(ConnectivityManager::class.java)
        val spec = WifiNetworkSpecifier.Builder().setSsid(SSID).setWpa2Passphrase(PASS).build()
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { network = n; runOnUiThread { status.text = "Conectado a la cámara" }; startLoop() }
            override fun onLost(n: Network) { network = null; runOnUiThread { status.text = "Se perdió la conexión con la cámara" } }
            override fun onUnavailable() { runOnUiThread { status.text = "No se pudo conectar a JAC-Cam: ¿está encendida la cámara (luz naranja)?" } }
        }
        callback = cb
        cm.requestNetwork(req, cb, 60_000)
    }

    private fun get(path: String, timeout: Int = 5000): ByteArray {
        val url = URL("http://$host$path")
        val n = network
        val c = (if (n != null) n.openConnection(url) else url.openConnection()) as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = timeout
        return try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
    }

    private fun set(q: String) = Thread { runCatching { get("/set?$q") } }.start()

    private var loop: Thread? = null
    private fun startLoop() {
        if (loop?.isAlive == true) return
        loop = Thread {
            while (running) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val bytes = get("/jpg")
                    var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("imagen inválida")
                    if (camRotation != 0 || mirror) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height,
                        Matrix().apply { if (mirror) postScale(-1f, 1f); postRotate(camRotation.toFloat()) }, true)
                    val small = Bitmap.createScaledBitmap(bmp, 200, 200 * bmp.height / bmp.width, true)
                    val px = IntArray(small.width * small.height).also { small.getPixels(it, 0, small.width, 0, 0, small.width, small.height) }
                    val raw = DashAim.analyze(px, small.width, small.height, 0.0, invert)
                    if (raw.found && raw.sharpness > sharpBest) sharpBest = raw.sharpness
                    // Mediana de las últimas imágenes + indicaciones con histéresis: no parpadean
                    val m = smoother.push(raw)
                    val ref = locked
                    val r = if (ref.isNotEmpty()) DashAim.adviseLocked(m, ref, sharpBest, active) else DashAim.advise(m, invert, sharpBest, active)
                    lastResult = r
                    val ms = System.currentTimeMillis() - t0
                    val flat = if (r.found) rectify(bmp, r.corners) else null
                    readDash(flat ?: bmp)
                    runOnUiThread { show(bmp, r, ms, if (straight) flat else null) }
                }.onFailure { e -> runOnUiThread { status.text = "Sin imagen: ${e.message}" }; Thread.sleep(1000) }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun show(bmp: Bitmap, r: DashAim.Result, ms: Long, flat: Bitmap?) {
        // Enderezada: solo la pantalla del tablero en rectángulo, sin trapecio ni marco
        view.set(flat ?: bmp, if (flat != null) null else r)
        val j = smoother.jitter()
        val still = j != null && j <= DashAim.MAX_JITTER
        status.text = readingText + "\n" + DashAim.summary(r) + " · ${ms} ms\n" + DashAim.jitterText(j) +
            if (locked.isNotEmpty()) " · 📌 posición fijada (se corrió ${(DashAim.drift(r, locked) * 100).roundToInt()} %)" else ""
        when {
            !r.ok -> { tips.text = r.tips.joinToString("\n") { "• $it" }; tips.setTextColor(Color.rgb(230, 140, 0)) }
            locked.isNotEmpty() -> { tips.text = "✓ Está donde la fijaste. No hay nada que corregir."; tips.setTextColor(Color.rgb(40, 170, 60)) }
            !still -> { tips.text = "✓ Bien ubicada, pero se mueve: afírmala y espera a que diga \"Quieta\"."; tips.setTextColor(Color.rgb(230, 140, 0)) }
            else -> { tips.text = "✓ Bien ubicada y quieta. Toca \"📌 Fijar posición\": desde ahí solo te avisa si se corre."; tips.setTextColor(Color.rgb(40, 170, 60)) }
        }
    }

    /**
     * Endereza la pantalla detectada (trapecio → rectángulo) para que el OCR la lea aunque la cámara la mire
     * desde arriba. [corners] van de 0 a 1 (fracción del ancho y alto); se agranda 4 % para no cortar los bordes.
     */
    private fun rectify(bmp: Bitmap, corners: List<DashAim.Pt>): Bitmap = runCatching {
        if (corners.size != 4) return bmp
        val cx = corners.sumOf { it.x } / 4; val cy = corners.sumOf { it.y } / 4
        val p = corners.map { floatArrayOf(((cx + (it.x - cx) * 1.04) * bmp.width).toFloat(), ((cy + (it.y - cy) * 1.04) * bmp.height).toFloat()) }
        fun len(a: FloatArray, b: FloatArray) = Math.hypot((a[0] - b[0]).toDouble(), (a[1] - b[1]).toDouble()).toFloat()
        val w = maxOf(len(p[0], p[1]), len(p[3], p[2])).toInt().coerceIn(64, 2000)
        val h = maxOf(len(p[0], p[3]), len(p[1], p[2])).toInt().coerceIn(32, 2000)
        val m = Matrix()
        if (!m.setPolyToPoly(p.flatMap { it.toList() }.toFloatArray(), 0,
                floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat()), 0, 4)) return bmp
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawBitmap(bmp, m, Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }.getOrDefault(bmp)

    /** Cada ~0,7 s: OCR de la imagen y DashParser; cada valor se acepta cuando se repite (Stabilizer). */
    private fun readDash(bmp: Bitmap) {
        val now = System.currentTimeMillis()
        if (ocrBusy || now - ocrLastMs < 700) return
        ocrBusy = true; ocrLastMs = now
        recognizer.process(com.google.mlkit.vision.common.InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { res ->
                val lines = res.textBlocks.flatMap { it.lines }.map { TextLine(it.text, it.boundingBox?.height() ?: 0) }
                val d = DashParser.parse(lines)
                fun v(k: String, x: Int?) = stable.push(k, x)
                val soc = v("soc", d.soc); val range = v("range", d.range); val speed = v("speed", d.speed)
                val odo = v("odo", d.odometer); val min = v("min", d.minutesToFull)
                fun f(x: Int?, unit: String) = x?.let { "$it$unit" } ?: "—"
                readingText = "Batería ${f(soc, " %")} · Autonomía ${f(range, " km")} · Velocidad ${f(speed, " km/h")}\n" +
                    "ODO ${f(odo, " km")}" + (min?.let { " · carga: faltan ${it / 60} h ${it % 60} min" } ?: "") +
                    " · ${lines.size} líneas de texto"
                rawText = lines.joinToString(" | ") { it.text }.take(160)
            }
            .addOnCompleteListener { ocrBusy = false }
    }

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_SHORT).show()

    private fun setLocked(c: List<DashAim.Pt>) {
        locked = c; view.locked = c
        prefs.edit().putString("locked", if (c.isEmpty()) null else DashAim.cornersToString(c)).apply()
    }

    /**
     * Fija la posición actual: desde ahí la app ya no compara con las metas, solo avisa si la cámara se corre.
     * Pide que la imagen esté quieta, y guarda también una foto de referencia.
     */
    private fun lockPosition() {
        val r = lastResult
        val j = smoother.jitter()
        when {
            r == null || !r.found -> toast("No veo la pantalla del tablero todavía")
            j == null || j > DashAim.MAX_JITTER -> toast("Espera a que la imagen esté quieta (se mueve ${"%.1f".format((j ?: 1.0) * 100)} %)")
            else -> { setLocked(r.corners); toast("Posición fijada"); saveReference() }
        }
    }

    private fun saveReference() = Thread {
        val msg = runCatching {
            val bytes = get("/foto", 15_000)
            val dir = java.io.File(getExternalFilesDir(null), "camara").apply { mkdirs() }
            val name = "ref_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".jpg"
            java.io.File(dir, name).writeBytes(bytes)
            "Referencia guardada: $name (${bytes.size / 1024} KB)"
        }.getOrElse { "No se pudo guardar: ${it.message}" }
        runOnUiThread { android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show() }
    }.start()

    override fun onDestroy() {
        super.onDestroy()
        running = false
        callback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
    }

    /** Imagen en vivo con la pantalla detectada (verde/naranja) y la zona meta (punteada). */
    class AimView(c: Context) : View(c) {
        private var bmp: Bitmap? = null
        private var r: DashAim.Result? = null
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6f }
        private val target = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.WHITE; pathEffect = DashPathEffect(floatArrayOf(20f, 14f), 0f) }
        /** Posición fijada: se dibuja punteada en vez de la zona meta. */
        var locked: List<DashAim.Pt> = emptyList()
        fun set(b: Bitmap, res: DashAim.Result?) { bmp = b; r = res; plain = res == null; invalidate() }
        private var plain = false
        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.BLACK)
            val b = bmp ?: return
            val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
            val dw = b.width * s; val dh = b.height * s; val ox = (width - dw) / 2; val oy = (height - dh) / 2
            canvas.drawBitmap(b, null, RectF(ox, oy, ox + dw, oy + dh), null)
            if (plain) return
            val lk = locked
            if (lk.size == 4) {
                // Posición fijada
                val q = Path()
                lk.forEachIndexed { i, c -> val x = ox + c.x.toFloat() * dw; val y = oy + c.y.toFloat() * dh; if (i == 0) q.moveTo(x, y) else q.lineTo(x, y) }
                q.close(); canvas.drawPath(q, target)
            } else {
                // Zona meta: 80 % del ancho, centrada
                val tw = dw * 0.8f; val th = tw * 9 / 16
                canvas.drawRect(ox + (dw - tw) / 2, oy + (dh - th) / 2, ox + (dw + tw) / 2, oy + (dh + th) / 2, target)
            }
            val res = r ?: return
            if (!res.found) return
            line.color = if (res.ok) Color.rgb(40, 200, 70) else Color.rgb(255, 150, 0)
            val p = Path()
            res.corners.forEachIndexed { i, c -> val x = ox + c.x.toFloat() * dw; val y = oy + c.y.toFloat() * dh; if (i == 0) p.moveTo(x, y) else p.lineTo(x, y) }
            p.close(); canvas.drawPath(p, line)
        }
    }

    companion object {
        const val SSID = "JAC-Cam"
        const val PASS = BuildConfig.JACCAM_PASS
    }
}
