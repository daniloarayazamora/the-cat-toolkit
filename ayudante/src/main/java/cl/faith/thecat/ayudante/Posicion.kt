package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Calibración del Sidekick en su soporte (7-dic; 8-dic: el usuario pidió dejar solo esta, sin las de pantalla, columna y
 * pilar). Se inicia y termina desde el Moto. El usuario va moviendo el teléfono en el soporte; cada vez que lo deja
 * quieto es una "posición" nueva: se sacan fotos con la cámara normal y (si Android la deja abrir) la gran angular, se
 * evalúa cada una (si la cabeza del conductor tapa, si se lee el tablero, tamaño de los números, nitidez, reflejos, qué
 * partes quedan cortadas) y se dice en voz alta qué cambiar, en palabras de la cámara: apuntarla más arriba/abajo, girarla
 * a la derecha/izquierda, acercarla o alejarla. Todo queda en files/calibracion/<hora>/.
 */
class Posicion(
    private val ctx: Context,
    private val log: (String) -> Unit,
    /** Foto con la cámara normal (la que usa siempre el Sidekick), con su distancia de foco. */
    private val shoot: () -> Cam.Shot?,
    /** Soltar (true) o recuperar (false) la cámara normal, para abrir la gran angular. */
    private val release: (Boolean) -> Unit,
    private val say: (String) -> Unit,
    /** Ajustar la medición de luz a la zona del tablero (fracciones del sensor). */
    private val meter: (android.graphics.RectF) -> Unit,
) : SensorEventListener {
    @Volatile var active = false; private set
    private var gen = 0
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val grav = FloatArray(3)
    private val hist = ArrayDeque<Pair<Long, FloatArray>>()
    private var dir: File? = null
    private var wideId: String? = null
    @Volatile private var wideOk: Boolean? = null
    private var wideFails = 0

    class Muestra(
        val t: Long, val pos: Int, val camara: String, val quieto: Boolean, val bajada: Double, val giro: Double,
        val focoM: Double?, val tablero: Boolean, val vel: Int?, val bat: Int?, val anillo: Boolean, val digitoPx: Int,
        val nitidez: Double, val reflejo: Double, val cortes: Set<String>, val nota: Int, val consejo: String, val foto: String,
    )
    private val muestras = mutableListOf<Muestra>()
    private var pos = 0
    private var quietoDesde = 0L
    private var dichoPos = -1
    private var dichoConsejo = ""
    private var dichoAt = 0L
    private var mejor = 0

    fun start(): String {
        if (active) return "La calibración ya está andando."
        active = true; val g = ++gen
        muestras.clear(); pos = 0; quietoDesde = 0; dichoPos = -1; dichoConsejo = ""; mejor = 0
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        dir = File(ctx.getExternalFilesDir(null), "calibracion/soporte_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())).apply { mkdirs() }
        File(dir, "muestras.csv").writeText("t_ms,posicion,camara,quieto,bajada_grados,giro_grados,foco_m,tablero,vel,bat,power_charge,digito_px,nitidez,reflejo,cortes,nota,consejo,foto\n")
        wideId = findWide(); wideOk = null; wideFails = 0
        log("calibración de posición: empezando en ${dir!!.name}; gran angular ${wideId ?: "no aparece"}")
        say("Calibración en el soporte. Siéntate como cuando manejas, mueve el teléfono en el soporte y déjalo quieto unos segundos en cada posición.")
        Thread {
            var n = 0
            while (active && g == gen) {
                runCatching { step(n++) }.onFailure { log("calibración: $it") }
                Thread.sleep(400)
            }
        }.apply { isDaemon = true; name = "posicion" }.start()
        return "Calibración en el soporte empezada: siéntate como al manejar, mueve el teléfono y déjalo quieto en cada posición; te digo qué cambiar."
    }

    fun stop(): String {
        if (!active) return "No había una calibración andando."
        active = false; sm.unregisterListener(this)
        val r = resumen()
        dir?.let { File(it, "resumen.txt").writeText(r) }
        log("calibración terminada: $r")
        say(r.lineSequence().take(2).joinToString(". "))
        return r
    }

    override fun onSensorChanged(e: SensorEvent) {
        for (i in 0..2) grav[i] = grav[i] * 0.8f + e.values[i] * 0.2f
        val now = System.currentTimeMillis()
        synchronized(hist) {
            hist.addLast(now to grav.clone())
            while (hist.isNotEmpty() && now - hist.first().first > 1_500) hist.removeFirst()
        }
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /** Quieto: la gravedad casi no cambió en el último segundo y medio. */
    private fun still(): Boolean = synchronized(hist) {
        if (hist.size < 5) return false
        val a = hist.first().second
        hist.all { (_, b) -> abs(b[0] - a[0]) + abs(b[1] - a[1]) + abs(b[2] - a[2]) < 0.35f }
    }
    /** Grados que la cámara de atrás mira hacia abajo respecto del horizonte (90 = derecho hacia abajo). */
    private fun bajada(): Double {
        val m = sqrt((grav[0] * grav[0] + grav[1] * grav[1] + grav[2] * grav[2]).toDouble())
        return if (m < 1) Double.NaN else Math.toDegrees(asin((grav[2] / m).coerceIn(-1.0, 1.0)))
    }
    /** Giro del teléfono en su plano (cuánto se ladea de lado). */
    private fun giro(): Double = Math.toDegrees(atan2(grav[0].toDouble(), grav[1].toDouble()))

    private fun step(n: Int) {
        val q = still()
        val now = System.currentTimeMillis()
        if (!q) { quietoDesde = 0; Thread.sleep(300); return }
        if (quietoDesde == 0L) { quietoDesde = now; pos++; log("calibración: posición $pos (${bajada().toInt()}° hacia abajo)") }
        // Cámara normal siempre; gran angular una de cada dos (cuesta soltar y volver a abrir la normal)
        val main = shoot()?.let { analizar(it.jpg, "normal", it.focusD?.takeIf { d -> d > 0 }?.let { d -> 1.0 / d }, now) }
        val wide = if (wideId != null && wideOk != false && n % 2 == 1 && still()) wideShot()?.let { (jpg, f) -> analizar(jpg, "gran_angular", f, System.currentTimeMillis()) } else null
        if (!still()) return   // se movió mientras sacaba: esa muestra no cuenta para los consejos
        val best = listOfNotNull(main, wide).maxByOrNull { it.nota } ?: return
        // Consejo: al llegar a una posición, y después solo si cambia (a lo más cada 8 s)
        val now2 = System.currentTimeMillis()
        if (dichoPos != pos || (best.consejo != dichoConsejo && now2 - dichoAt > 8_000)) {
            val nueva = best.nota > mejor
            val camTxt = if (best.camara == "gran_angular") " con gran angular" else ""
            val frase = if (dichoPos != pos) "Posición $pos, nota ${best.nota}$camTxt" + (if (nueva && pos > 1) ", la mejor hasta ahora" else "") + ". ${best.consejo}"
                        else best.consejo
            say(frase); dichoPos = pos; dichoConsejo = best.consejo; dichoAt = now2
            if (nueva) mejor = best.nota
        }
    }

    /** Evalúa una foto: lee el tablero en la foto entera (enderezada) y mira tamaño, nitidez, reflejos y cortes. */
    private fun rot(b: Bitmap, g: Float) = Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(g) }, true)

    /**
     * 8-dic (pedido del usuario: "estoy tapando todo el tablero con la cabeza, me lo pudiste decir antes"): qué parte de
     * la foto es persona (cabeza, pelo, hombro, brazo), con el detector de personas de ML Kit ([Cabeza]). Si se conoce la
     * zona de la pantalla (fracciones de la foto), qué parte de esa zona. null si el detector falló.
     */
    private fun persona(jpg: ByteArray, zona: android.graphics.RectF? = null): Float? = runCatching {
        val b = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = 8 })
        val m = Cabeza.mask(b); b.recycle()
        m?.let { if (zona != null) maxOf(it.fraction(zona), it.fraction() * 0.8f) else it.fraction() }
    }.getOrNull()

    /** Frase cuando la persona tapa la vista; null si no tapa. [lee]: igual se alcanza a leer el tablero. */
    private fun tapa(p: Float?, lee: Boolean): String? = when {
        p == null -> null
        !lee && p >= 0.15f -> "¡Saca la cabezota! Tapa el tablero, ${(p * 100).toInt()} por ciento de la vista. Siéntate como al manejar y mueve el teléfono hasta que no te vea."
        lee && p >= 0.30f -> "Leo el tablero, pero ojo con la cabezota: tapa buena parte de la vista y al moverte lo taparía."
        else -> null
    }

    /**
     * Lee probando las cuatro orientaciones: en las fotos del 7-dic (teléfono acostado sobre la pantalla y en el pilar) el
     * texto salía de lado y no se leía nada aunque se veía clarito. Devuelve la lectura, el giro previo (0 o 90) y si
     * además se leyó dado vuelta (180).
     */
    private fun leer(b: Bitmap): Triple<Vision.Ocr, Int, Boolean> {
        val (o, f) = Vision.ocrEitherWay(b)
        if (Vision.isDashboard(o.lines)) return Triple(o, 0, f)
        val r = rot(b, 90f); val (o2, f2) = Vision.ocrEitherWay(r); r.recycle()
        return if (Vision.isDashboard(o2.lines)) Triple(o2, 90, f2) else Triple(o, 0, f)
    }

    private fun analizar(jpg: ByteArray, camara: String, focoM: Double?, t: Long): Muestra {
        val foto = "p${"%02d".format(pos)}_${camara}_$t.jpg"
        dir?.let { File(it, foto).writeBytes(jpg) }
        if (camara == "normal") Tablero.find(jpg).firstOrNull()?.let { runCatching { meter(it.r) } }
        val ss = 2
        val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = ss })
        val (o, pre, girada) = leer(bmp)
        val tablero = Vision.isDashboard(o.lines)
        val d = Vision.parse(o.words)
        val clave = o.words.filter { Regex("""km|ODO|O[D0]O|Power|Charg|\d""", RegexOption.IGNORE_CASE).containsMatchIn(it.t) }
        val caja = clave.takeIf { it.isNotEmpty() }?.let { ws -> Rect(ws.minOf { it.r.left }, ws.minOf { it.r.top }, ws.maxOf { it.r.right }, ws.maxOf { it.r.bottom }) }
        val digitoPx = o.words.filter { it.t.count(Char::isDigit) >= 2 }.maxOfOrNull { it.r.height() }?.times(ss) ?: 0
        val anillo = o.words.any { Regex("^P[o0]wer", RegexOption.IGNORE_CASE).containsMatchIn(it.t) } && o.words.any { Regex("^Charg", RegexOption.IGNORE_CASE).containsMatchIn(it.t) }
        val cortes = mutableSetOf<String>()
        var nit = 0.0; var refl = 0.0
        // Las cajas del OCR están en la imagen enderezada (y girada 180° si así se leyó): el recorte se saca de la misma
        val base = if (pre == 0) bmp else rot(bmp, pre.toFloat())
        val up = Giro.upright(base).let { u -> if (!girada) u else rot(u, 180f).also { if (u !== base) u.recycle() } }
        val uw = up.width; val uh = up.height
        if (caja != null) {
            val mx = (uw * 0.03).toInt(); val my = (uh * 0.03).toInt()
            if (caja.top < my) cortes += "arriba"
            if (caja.bottom > uh - my) cortes += "abajo"
            if (caja.left < mx) cortes += "izquierda"
            if (caja.right > uw - mx) cortes += "derecha"
            // Lo que falta del tablero también dice qué quedó fuera: la fila del ODO va abajo, el anillo a la derecha
            if (tablero && d.odo == null && d.bat == null && "abajo" !in cortes && clave.size >= 2) cortes += "abajo?"
            if (tablero && !anillo && "derecha" !in cortes && clave.size >= 2) cortes += "derecha?"
            val r = Rect(caja).apply { inset(-caja.width() / 10, -caja.height() / 10); intersect(0, 0, up.width, up.height) }
            if (r.width() > 8 && r.height() > 8) runCatching {
                val c = Bitmap.createBitmap(up, r.left, r.top, r.width(), r.height())
                val (sat, _, sharp) = Prueba.stats(c); nit = sharp; refl = sat; c.recycle()
            }
        } else { val (sat, _, sharp) = Prueba.stats(up); nit = sharp; refl = sat }
        if (up !== bmp) up.recycle(); bmp.recycle()
        val nota = (
            (if (tablero) 20 else 0) + (if (d.speed != null) 15 else 0) + (if (d.bat != null) 15 else 0) + (if (anillo) 10 else 0) +
            (minOf(digitoPx, 60) * 30 / 60) + (if (nit >= 25) 10 else 0) -
            cortes.count { !it.endsWith("?") } * 10 - cortes.count { it.endsWith("?") } * 5 - (if (refl > 0.02) 10 else 0)
        ).coerceIn(0, 100)
        val ba = bajada()
        val per = persona(jpg)
        val consejo = tapa(per, tablero && d.speed != null) ?: consejo(camara, tablero, caja != null, cortes, digitoPx, nit, refl, focoM, ba, d)
        if (per != null && per >= 0.15f) log("calibración: persona en ${(per * 100).toInt()} % de la foto")
        val m = Muestra(t, pos, camara, true, ba, giro(), focoM, tablero, d.speed, d.bat, anillo, digitoPx, nit, refl, cortes, nota, consejo, foto)
        synchronized(muestras) { muestras += m }
        dir?.let { f ->
            fun x(v: Double?) = v?.let { String.format(Locale.US, "%.2f", it) } ?: ""
            File(f, "muestras.csv").appendText(listOf(t, pos, camara, 1, x(ba), x(giro()), x(focoM), if (tablero) 1 else 0, d.speed ?: "", d.bat ?: "",
                if (anillo) 1 else 0, digitoPx, nit.toInt(), String.format(Locale.US, "%.3f", refl), cortes.joinToString("+"), nota,
                "\"$consejo\"", foto).joinToString(",") + "\n")
        }
        return m
    }

    private fun consejo(camara: String, tablero: Boolean, algo: Boolean, cortes: Set<String>, px: Int, nit: Double, refl: Double,
                        focoM: Double?, bajada: Double, d: Vision.Dash): String {
        val duro = cortes.filter { !it.endsWith("?") }.toSet()
        return when {
            !algo && !tablero -> when {
                !bajada.isNaN() && bajada < -60 -> "No encuentro el tablero: la cámara mira al techo, apúntala más hacia abajo."
                !bajada.isNaN() && bajada > 80 -> "No encuentro el tablero: la cámara mira al suelo, apúntala más hacia arriba."
                else -> "No encuentro el tablero: apunta la cámara a la pantalla de la velocidad."
            }
            ("arriba" in duro && "abajo" in duro) || ("izquierda" in duro && "derecha" in duro) ->
                "Muy cerca, el tablero no cabe: aléjalo un poco."
            camara == "normal" && nit < 25 && (focoM == null || focoM < 0.13) ->
                "Borroso: la cámara normal no enfoca a menos de 10 centímetros. Aléjalo un poco."
            "abajo" in duro || "abajo?" in cortes -> "Se corta la parte de abajo del tablero: apunta la cámara un poco más abajo."
            "arriba" in duro -> "Se corta la parte de arriba: apunta la cámara un poco más arriba."
            "derecha" in duro || "derecha?" in cortes -> "Se corta el lado del anillo: gira la cámara hacia la derecha."
            "izquierda" in duro -> "Se corta el lado izquierdo: gira la cámara hacia la izquierda."
            refl > 0.02 -> "Hay reflejo sobre la pantalla: inclínalo un poco."
            px in 1..29 -> "Los números se ven chicos: acércalo al tablero."
            nit < 25 -> "Algo borroso: afírmalo bien."
            tablero && d.speed != null && d.bat != null -> "Buena posición, leo todo. Déjalo así unos segundos."
            tablero -> "Veo el tablero pero no leo todos los números: apúntalo más de frente a la pantalla."
            else -> "Veo algo, pero no lo reconozco como el tablero."
        }
    }

    private fun resumen(): String {
        val porPos = synchronized(muestras) { muestras.groupBy { it.pos } }
        if (porPos.isEmpty()) return "Calibración terminada sin posiciones medidas (el teléfono no quedó quieto o no hubo fotos)."
        val filas = porPos.map { (p, ms) ->
            val b = ms.maxBy { it.nota }
            Triple(p, b, ms)
        }.sortedByDescending { it.second.nota }
        val sb = StringBuilder()
        val (p, b, _) = filas.first()
        sb.append("Calibración: ${porPos.size} posiciones. La mejor es la $p, nota ${b.nota}, con la cámara ${if (b.camara == "gran_angular") "gran angular" else "normal"}, ${b.bajada.toInt()} grados hacia abajo.\n")
        if (wideOk == false) sb.append("La gran angular no se pudo abrir (Android no se la da a la app), solo se probó la normal.\n")
        for ((pp, bb, ms) in filas.take(5)) {
            val cams = ms.groupBy { it.camara }.map { (c, l) -> "$c ${l.maxOf { it.nota }}" }.joinToString(", ")
            sb.append("· Posición $pp: ${bb.bajada.toInt()}° hacia abajo, notas $cams; números de ${bb.digitoPx} px" +
                (if (bb.vel != null || bb.bat != null) ", leo" + (bb.vel?.let { " $it km/h" } ?: "") + (bb.bat?.let { " $it %" } ?: "") else "") +
                (if (bb.cortes.isNotEmpty()) ", corta ${bb.cortes.joinToString("/")}" else "") + ".\n")
        }
        sb.append("Fotos y datos en el Sidekick: calibracion/${dir?.name}.")
        return sb.toString()
    }

    // ------------------------------------------------------------ gran angular

    /** Busca la cámara trasera más angular (1,69 mm en el G100); en Motorola no está en la lista pública: se prueban los ids. */
    private fun findWide(): String? {
        val mgr = ctx.getSystemService(CameraManager::class.java)
        val ids = (runCatching { mgr.cameraIdList.toList() }.getOrDefault(emptyList()) + listOf("2", "3", "5", "6", "7")).distinct()
        return ids.mapNotNull { id ->
            runCatching {
                val c = mgr.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) null
                else c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()?.takeIf { it < 2.5f }?.let { id to it }
            }.getOrNull()
        }.minByOrNull { it.second }?.first
    }

    /** Una foto con la gran angular: suelta la normal, abre la otra, enfoca, saca y vuelve. Null si Android no la deja abrir. */
    @SuppressLint("MissingPermission")
    private fun wideShot(): Pair<ByteArray, Double?>? {
        val id = wideId ?: return null
        val mgr = ctx.getSystemService(CameraManager::class.java)
        release(true); Thread.sleep(600)
        val h = Handler(HandlerThread("gran_angular").apply { start() }.looper)
        var dev: CameraDevice? = null
        try {
            val size = mgr.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                .getOutputSizes(ImageFormat.JPEG).maxBy { it.width * it.height }
            val got = ArrayBlockingQueue<ByteArray>(1)
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
            reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.use { val b = it.planes[0].buffer; got.offer(ByteArray(b.remaining()).also { a -> b.get(a) }) } }, h)
            val dummy = Surface(SurfaceTexture(0).apply { setDefaultBufferSize(640, 480) })
            val opened = ArrayBlockingQueue<Any>(1)
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { opened.offer(d) }
                override fun onDisconnected(d: CameraDevice) { d.close(); opened.offer("desconectada") }
                override fun onError(d: CameraDevice, e: Int) { d.close(); opened.offer("error $e") }
            }, h)
            val o = opened.poll(5, TimeUnit.SECONDS)
            dev = o as? CameraDevice ?: throw IllegalStateException("no abre: ${o ?: "sin respuesta"}")
            val ready = ArrayBlockingQueue<CameraCaptureSession>(1)
            @Suppress("DEPRECATION")
            dev.createCaptureSession(listOf(dummy, reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { ready.offer(s) }
                override fun onConfigureFailed(s: CameraCaptureSession) {}
            }, h)
            val s = ready.poll(5, TimeUnit.SECONDS) ?: throw IllegalStateException("no configura")
            var foco: Float? = null
            s.setRepeatingRequest(dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(dummy); set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { foco = res.get(CaptureResult.LENS_FOCUS_DISTANCE) }
            }, h)
            Thread.sleep(1_500)
            s.capture(dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface); set(CaptureRequest.JPEG_QUALITY, 92.toByte())
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build(), null, h)
            val jpg = got.poll(6, TimeUnit.SECONDS) ?: throw IllegalStateException("sin foto")
            wideFails = 0
            if (wideOk != true) { wideOk = true; log("calibración: gran angular ($id) funciona") }
            return jpg to foco?.takeIf { it > 0 }?.let { 1.0 / it }
        } catch (e: Exception) {
            // 7-dic: funcionó 12 veces y a la primera falla se rindió el resto de la calibración; ahora recién tras 3 seguidas
            log("calibración: gran angular $id: $e")
            if (++wideFails >= 3) {
                if (wideOk == null) say("La gran angular no se puede abrir desde la app; sigo solo con la cámara normal.")
                wideOk = false
            }
            return null
        } finally {
            runCatching { dev?.close() }
            h.looper.quitSafely()
            Thread.sleep(300)
            release(false); Thread.sleep(1_200)
        }
    }
}
