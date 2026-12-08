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
 * Calibración de la posición del Sidekick sobre el borde de la pantalla de instrumentos (7-dic, pedido del usuario).
 * Se inicia y termina desde el Moto. El usuario va moviendo el teléfono; cada vez que lo deja quieto es una "posición"
 * nueva: se sacan fotos con la cámara normal y (si Android la deja abrir) la gran angular, se evalúa cada una (si se
 * lee el tablero, tamaño de los números, nitidez, reflejos, qué partes quedan cortadas) y se dice en voz alta qué mover:
 * más arriba/abajo, más atrás (hacia el conductor) o más adelante (hacia la pantalla), inclinado más hacia arriba o más hacia abajo. Todo queda en files/calibracion/<hora>/.
 *
 * Geometría supuesta (para los consejos): el teléfono atravesado sobre el borde de arriba de la pantalla, cámara de
 * atrás mirando hacia abajo y hacia la pantalla. Mirar más hacia abajo baja el centro de la vista hacia el borde de abajo
 * de la pantalla (el lejano); correrlo más atrás (hacia el conductor) la ve más de frente y más chica; subirlo la ve entera y más chica.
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
        /** Modo columna: grados de la pantalla al centro de la cámara, y los que quedarían con un lente esquina (90°). */
        val angulo: Double? = null, val resto: Double? = null, val cabe: String = "",
    )
    private val muestras = mutableListOf<Muestra>()
    private var pos = 0
    private var quietoDesde = 0L
    private var dichoPos = -1
    private var dichoConsejo = ""
    private var dichoAt = 0L
    private var mejor = 0

    /**
     * Modo columna (7-dic, pedido del usuario): el teléfono acostado sobre la columna de dirección, cámara mirando hacia
     * arriba. No se busca que lea, sino ver si con un lente esquina (prisma de 90°) y quizás un gran angular de clip
     * quedaría bien: se ubica la pantalla en la foto (al borde, muy de lado), se mide a cuántos grados está del centro
     * de la cámara y cuánto mide, y se calcula si con el prisma cabría en la cámara normal o haría falta el gran angular.
     */
    @Volatile var columna = false; private set

    /**
     * Modo pilar (7-dic, pedido del usuario): el teléfono en el pilar entre la puerta delantera y la trasera, mirando la
     * pantalla de lejos (~1 m) por el lado del conductor. Se busca la pantalla, se lee un recorte a resolución completa
     * y se mide el tamaño de los números, para ver si alcanza así o con un teleobjetivo 2x de clip, y si el conductor la tapa.
     */
    @Volatile var pilar = false; private set
    private var vistaPilar = 0

    fun start(modo: String = "pantalla"): String {
        if (active) return "La calibración ya está andando."
        this.columna = modo == "columna"; this.pilar = modo == "pilar"; vistaPilar = 0
        active = true; val g = ++gen
        muestras.clear(); pos = 0; quietoDesde = 0; dichoPos = -1; dichoConsejo = ""; mejor = 0
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        dir = File(ctx.getExternalFilesDir(null), "calibracion/" + (if (columna) "columna_" else if (pilar) "pilar_" else "") + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())).apply { mkdirs() }
        File(dir, "muestras.csv").writeText("t_ms,posicion,camara,quieto,bajada_grados,giro_grados,foco_m,tablero,vel,bat,power_charge,digito_px,nitidez,reflejo,cortes,nota,consejo,foto\n")
        wideId = findWide(); wideOk = null; wideFails = 0
        mainId = runCatching { ctx.getSystemService(CameraManager::class.java).let { m -> m.cameraIdList.first { m.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } } }.getOrNull()
        if (pilar) {
            File(dir, "pilar.csv").writeText("t_ms,posicion,elevacion_grados,giro_grados,pantalla,segura,ancho_pct,centro_x,centro_y,lee,vel,bat,anillo,digito_px,nitidez,reflejo,nota,consejo,foto\n")
            say("Calibración en el pilar. Siéntate al volante con las manos en el volante, apunta el teléfono a la pantalla y déjalo quieto en cada posición.")
            Thread {
                while (active && g == gen) {
                    runCatching { step(0) }.onFailure { log("calibración pilar: $it") }
                    Thread.sleep(400)
                }
            }.apply { isDaemon = true; name = "posicion" }.start()
            return "Calibración en el pilar empezada: siéntate al volante, apunta a la pantalla y deja quieto el teléfono en cada posición."
        }
        if (columna) {
            File(dir, "columna.csv").writeText("t_ms,posicion,camara,elevacion_grados,giro_grados,pantalla,segura,angulo_grados,tamano_grados,resto_con_prisma,cabe,lado,lee,espejo,nota,consejo,foto\n")
            say("Calibración para la columna. Pon el teléfono con la cámara hacia arriba y déjalo quieto en cada posición. Busco la pantalla al borde de la foto y te digo si un lente esquina serviría.")
            Thread {
                var n = 0
                while (active && g == gen) {
                    runCatching { step(n++) }.onFailure { log("calibración columna: $it") }
                    Thread.sleep(400)
                }
            }.apply { isDaemon = true; name = "posicion" }.start()
            return "Calibración para la columna empezada: cámara hacia arriba, quieto en cada posición; te digo si con lente esquina se vería la pantalla."
        }
        log("calibración de posición: empezando en ${dir!!.name}; gran angular ${wideId ?: "no aparece"}")
        say("Calibración de posición. Pon el teléfono sobre la pantalla y déjalo quieto en cada posición unos segundos.")
        Thread {
            var n = 0
            while (active && g == gen) {
                runCatching { step(n++) }.onFailure { log("calibración: $it") }
                Thread.sleep(400)
            }
        }.apply { isDaemon = true; name = "posicion" }.start()
        return "Calibración de posición empezada: mueve el teléfono y déjalo quieto en cada posición; te digo qué cambiar."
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
        val main = shoot()?.let { if (pilar) pilarFoto(it.jpg, now) else if (columna) columnaFoto(it.jpg, "normal", mainId, now) else analizar(it.jpg, "normal", it.focusD?.takeIf { d -> d > 0 }?.let { d -> 1.0 / d }, now) }
        // En la columna la gran angular es la que más alcanza a ver la pantalla de lado: va en cada posición
        val wide = if (pilar) null else if (columna) { if (wideId != null && wideOk != false && still()) wideShot()?.let { (jpg, _) -> columnaFoto(jpg, "gran_angular", wideId, System.currentTimeMillis()) } else null }
                   else if (wideId != null && wideOk != false && n % 2 == 1 && still()) wideShot()?.let { (jpg, f) -> analizar(jpg, "gran_angular", f, System.currentTimeMillis()) } else null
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
        !lee && p >= 0.15f -> "Tu cabeza o tu cuerpo tapan el tablero: ${(p * 100).toInt()} por ciento de la vista. Mueve el teléfono o inclínate hacia el otro lado y vuelve a probar."
        lee && p >= 0.30f -> "Leo el tablero, pero tu cabeza tapa buena parte de la vista; al moverte podría taparlo."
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
                !bajada.isNaN() && bajada < 20 -> "No encuentro el tablero: inclínalo más hacia abajo."
                !bajada.isNaN() && bajada > 80 -> "No encuentro el tablero: está mirando derecho al suelo, inclínalo más hacia arriba."
                else -> "No encuentro el tablero: córrelo un poco más atrás, hacia ti, o súbelo."
            }
            ("arriba" in duro && "abajo" in duro) || ("izquierda" in duro && "derecha" in duro) ->
                "Muy cerca, el tablero no cabe: súbelo o córrelo más atrás, hacia ti."
            camara == "normal" && nit < 25 && (focoM == null || focoM < 0.13) ->
                "Borroso: la cámara normal no enfoca a menos de 10 centímetros. Súbelo un poco."
            "abajo" in duro || "abajo?" in cortes -> "Se corta la parte de abajo del tablero: inclínalo más hacia abajo."
            "arriba" in duro -> "Se corta la parte de arriba: inclínalo más hacia arriba."
            "derecha" in duro || "derecha?" in cortes -> "Se corta el lado del anillo: córrelo hacia la derecha."
            "izquierda" in duro -> "Se corta el lado izquierdo: córrelo hacia la izquierda."
            refl > 0.02 -> "Hay reflejo sobre la pantalla: inclínalo un poco hacia arriba o hacia abajo."
            px in 1..29 -> "Los números se ven chicos: córrelo más adelante, hacia la pantalla, o bájalo un poco."
            nit < 25 -> "Algo borroso: afírmalo bien."
            tablero && d.speed != null && d.bat != null -> "Buena posición, leo todo. Déjalo así unos segundos."
            tablero -> "Veo el tablero pero no leo todos los números: córrelo un poco más atrás, hacia ti."
            else -> "Veo algo, pero no lo reconozco como el tablero."
        }
    }

    private var mainId: String? = null

    /** Distancia focal y tamaño del sensor (mm) de una cámara. */
    private fun geo(id: String?): Triple<Double, Double, Double>? = runCatching {
        val c = ctx.getSystemService(CameraManager::class.java).getCameraCharacteristics(id!!)
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!!.min().toDouble()
        val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
        Triple(f, s.width.toDouble(), s.height.toDouble())
    }.getOrNull()

    private fun deg(r: Double) = Math.toDegrees(r)

    /** Modo columna: dónde está la pantalla en la foto y si con un prisma de 90° quedaría dentro de la cámara normal. */
    private fun columnaFoto(jpg: ByteArray, camara: String, id: String?, t: Long): Muestra {
        val foto = "p${"%02d".format(pos)}_${camara}_$t.jpg"
        dir?.let { File(it, foto).writeBytes(jpg) }
        val zs = Tablero.find(jpg)
        val z = zs.firstOrNull { it.seguro } ?: zs.firstOrNull()
        // ¿Se lee? (derecho, de cabeza o en espejo: con el lente esquina puesto la imagen sale en espejo)
        val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = 2 })
        var o = leer(bmp).first
        var espejo = false
        if (!Vision.isDashboard(o.lines)) {
            val m = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { preScale(-1f, 1f) }, true)
            val o2 = leer(m).first; m.recycle()
            if (Vision.isDashboard(o2.lines)) { o = o2; espejo = true }
        }
        bmp.recycle()
        val lee = Vision.isDashboard(o.lines)
        val d = Vision.parse(o.words)
        val elev = -bajada()
        val g = geo(id); val gm = geo(mainId)
        var ang: Double? = null; var tam = 0.0; var resto: Double? = null; var cabe = ""; var lado = ""; var pct = 0
        if (z != null && g != null && gm != null) {
            val (f, sw, sh) = g
            val tx = (z.r.centerX() - 0.5) * sw / f; val ty = (z.r.centerY() - 0.5) * sh / f
            ang = deg(kotlin.math.atan(kotlin.math.hypot(tx, ty)))
            tam = maxOf(deg(kotlin.math.atan((z.r.right - 0.5) * sw / f) - kotlin.math.atan((z.r.left - 0.5) * sw / f)),
                        deg(kotlin.math.atan((z.r.bottom - 0.5) * sh / f) - kotlin.math.atan((z.r.top - 0.5) * sh / f)))
            val ux = z.u.centerX() - 0.5f; val uy = z.u.centerY() - 0.5f
            lado = if (abs(ux) > abs(uy)) (if (ux > 0) "derecha" else "izquierda") else (if (uy > 0) "abajo" else "arriba")
            // Con el prisma el eje de la cámara normal gira 90° hacia la pantalla
            val (fm, swm, shm) = gm
            val medio = deg(kotlin.math.atan(minOf(swm, shm) / 2 / fm))            // medio campo de la cámara normal (lado corto)
            val medioClip = deg(kotlin.math.atan(kotlin.math.tan(Math.toRadians(medio)) / 0.6))   // con gran angular de clip 0,6x
            val r = 90 - ang; resto = r
            val ocupa = abs(r) + tam / 2
            cabe = when { ocupa <= medio * 0.9 -> "normal"; ocupa <= medioClip * 0.9 -> "clip"; else -> "no" }
            pct = (100 * tam / (2 * deg(kotlin.math.atan(maxOf(swm, shm) / 2 / fm)))).toInt().coerceAtMost(100)
        }
        val nota = when {
            espejo && lee -> 90 + (if (d.speed != null) 5 else 0) + (if (d.bat != null) 5 else 0)
            z == null -> if (lee) 20 else 0
            else -> (if (z.seguro) 30 else 10) + when (cabe) { "normal" -> 50; "clip" -> 30; else -> 0 } + minOf(tam, 40.0).toInt() / 2
        }.coerceIn(0, 100)
        val consejo = when {
            espejo && lee -> "Leo el tablero a través del lente esquina" + (d.speed?.let { ", $it kilómetros por hora" } ?: "") + (d.bat?.let { ", batería $it por ciento" } ?: "") + "."
            z == null && elev > 70 -> "No veo la pantalla: la cámara mira casi derecho al techo. Inclínalo un poco hacia la pantalla para que aparezca al borde de la foto."
            z == null -> "No veo la pantalla: muévelo o gíralo hasta que aparezca al borde de la gran angular."
            else -> {
                val a = ang!!.toInt(); val r = resto!!.toInt()
                val ini = "Pantalla a $a grados del centro, hacia $lado de la foto" + (if (!z.seguro) ", no estoy seguro de que sea ella" else "") + ". "
                ini + when {
                    cabe == "normal" -> "Con lente esquina quedaría a ${abs(r)} grados del centro: cabe con la cámara normal, ocupando un $pct por ciento del ancho."
                    cabe == "clip" -> "Con lente esquina quedaría a ${abs(r)} grados: cabe solo agregando un gran angular de clip."
                    r > 0 -> "Con lente esquina no alcanza a quedar dentro: inclínalo unos $r grados hacia la pantalla."
                    else -> "Con lente esquina se pasaría ${-r} grados: inclínalo para que la cámara mire más hacia arriba."
                }
            }
        }
        val m = Muestra(t, pos, camara, true, -elev, giro(), null, lee, d.speed, d.bat, false, 0, 0.0, 0.0, emptySet(), nota, consejo, foto,
            angulo = ang, resto = resto, cabe = cabe)
        synchronized(muestras) { muestras += m }
        dir?.let { f ->
            fun x(v: Double?) = v?.let { String.format(Locale.US, "%.1f", it) } ?: ""
            File(f, "columna.csv").appendText(listOf(t, pos, camara, x(elev), x(giro()), if (z != null) 1 else 0, if (z?.seguro == true) 1 else 0,
                x(ang), x(tam), x(resto), cabe, lado, if (lee) 1 else 0, if (espejo) 1 else 0, nota, "\"$consejo\"", foto).joinToString(",") + "\n")
        }
        log("calibración columna: $camara ${z ?: "sin pantalla"} → $consejo")
        return m
    }

    /** Modo pilar: la pantalla vista de lejos; se lee un recorte a resolución completa y se miden los números. */
    private fun pilarFoto(jpg: ByteArray, t: Long): Muestra {
        val foto = "p${"%02d".format(pos)}_normal_$t.jpg"
        dir?.let { File(it, foto).writeBytes(jpg) }
        val zs = Tablero.find(jpg)
        val z = zs.firstOrNull { it.seguro } ?: zs.firstOrNull()
        z?.let { runCatching { meter(it.r) } }
        var o = Vision.Ocr(emptyList(), emptyList()); var ss = 1
        var nit = 0.0; var refl = 0.0
        if (z != null) {
            val dec = android.graphics.BitmapRegionDecoder.newInstance(jpg, 0, jpg.size, false)!!
            val m = Tablero.margin(z.r, 0.15f)
            val rect = Rect((m.left * dec.width).toInt(), (m.top * dec.height).toInt(), (m.right * dec.width).toInt(), (m.bottom * dec.height).toInt())
            ss = if (rect.width() > 2400 || rect.height() > 2400) 2 else 1
            val crop = dec.decodeRegion(rect, BitmapFactory.Options().apply { inSampleSize = ss }); dec.recycle()
            o = leer(crop).first
            val (sat, _, sharp) = Prueba.stats(crop); nit = sharp; refl = sat
            dir?.let { f -> File(f, foto.replace(".jpg", "_recorte.jpg")).outputStream().use { crop.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
            crop.recycle()
        } else {
            val b = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = 2 }); ss = 2
            o = leer(b).first; b.recycle()
        }
        val lee = Vision.isDashboard(o.lines)
        val d = Vision.parse(o.words)
        val anillo = o.words.any { Regex("^P[o0]wer", RegexOption.IGNORE_CASE).containsMatchIn(it.t) }
        val px = o.words.filter { it.t.count(Char::isDigit) >= 2 }.maxOfOrNull { it.r.height() }?.times(ss) ?: 0
        val ancho = z?.u?.width() ?: 0f
        val cx = (z?.u?.centerX() ?: 0.5f) - 0.5f; val cy = (z?.u?.centerY() ?: 0.5f) - 0.5f
        if (z != null) vistaPilar = pos
        val nota = (
            (if (z != null) 20 else 0) + (if (lee) 15 else 0) + (if (d.speed != null) 15 else 0) + (if (d.bat != null) 15 else 0) + (if (anillo) 5 else 0) +
            minOf(px, 60) * 20 / 60 + (if (nit >= 25) 10 else 0) - (if (refl > 0.02) 10 else 0)
        ).coerceIn(0, 100)
        val tele = if (ancho in 0.01f..0.42f) " Con un teleobjetivo 2x de clip los números medirían ${px * 2} píxeles y la pantalla seguiría cabiendo." else ""
        val per = persona(jpg, z?.r)
        val consejo = tapa(per, lee && d.speed != null) ?: when {
            z == null && !lee -> "No encuentro la pantalla: ábrelo o ciérralo hasta apuntar al volante; si ya apunta, tu cabeza o tu brazo la están tapando: ponlo más arriba o más abajo."
            // Mismas palabras que el diagrama del pilar: abrir = la cámara gira hacia el centro del auto (a la derecha en la
            // foto), cerrar = hacia la puerta; inclinar = la cámara mira más alto o más bajo; más arriba/abajo = moverlo por el pilar
            abs(cx) > 0.3f || abs(cy) > 0.3f -> "La pantalla está muy " + (if (abs(cx) >= abs(cy)) (if (cx > 0) "a la derecha: ábrelo, gira la cámara hacia el centro del auto." else "a la izquierda: ciérralo, gira la cámara hacia la puerta.")
                else (if (cy > 0) "abajo: inclínalo hacia abajo." else "arriba: inclínalo hacia arriba."))
            refl > 0.02 -> "Hay reflejo sobre la pantalla: ponlo un poco más arriba o más abajo en el pilar."
            nit < 25 -> "Borroso: afírmalo bien, desde lejos cualquier movimiento se nota."
            lee && d.speed != null && d.bat != null -> "Leo todo: " + "${d.speed} kilómetros por hora, batería ${d.bat} por ciento. Números de $px píxeles." + (if (px < 40) tele else "")
            lee -> "Veo el tablero pero no leo todos los números; miden $px píxeles." + tele
            ancho < 0.06f -> "La pantalla se ve muy chica, ${(ancho * 100).toInt()} por ciento del ancho: está muy lejos o muy de lado." + tele
            else -> "Veo la pantalla pero no leo los números, miden unos $px píxeles." + tele
        }
        val m = Muestra(t, pos, "normal", true, bajada(), giro(), null, lee, d.speed, d.bat, anillo, px, nit, refl, emptySet(), nota, consejo, foto)
        synchronized(muestras) { muestras += m }
        dir?.let { f ->
            fun x(v: Double?) = v?.let { String.format(Locale.US, "%.2f", it) } ?: ""
            File(f, "pilar.csv").appendText(listOf(t, pos, x(-bajada()), x(giro()), if (z != null) 1 else 0, if (z?.seguro == true) 1 else 0,
                (ancho * 100).toInt(), x(cx.toDouble()), x(cy.toDouble()), if (lee) 1 else 0, d.speed ?: "", d.bat ?: "", if (anillo) 1 else 0, px,
                nit.toInt(), String.format(Locale.US, "%.3f", refl), nota, "\"$consejo\"", foto).joinToString(",") + "\n")
        }
        log("calibración pilar: ${z ?: "sin pantalla"}" + (per?.let { " · persona ${(it * 100).toInt()} %" } ?: "") + " → $consejo")
        return m
    }

    private fun resumenPilar(): String {
        val ms = synchronized(muestras) { muestras.toList() }
        val porPos = ms.groupBy { it.pos }
        if (porPos.isEmpty()) return "Calibración del pilar terminada sin posiciones medidas (el teléfono no quedó quieto o no hubo fotos)."
        val best = ms.maxBy { it.nota }
        val sb = StringBuilder("Pilar: ${porPos.size} posiciones. ")
        sb.append(when {
            best.vel != null && best.bat != null -> "Desde el pilar sí lee: mejor la posición ${best.pos} (nota ${best.nota}, números de ${best.digitoPx} px).\n"
            ms.any { it.tablero } -> "Ve el tablero pero no lee todo; con un teleobjetivo 2x de clip los números quedarían al doble (${best.digitoPx * 2} px).\n"
            else -> "No logré leer desde el pilar en estas posiciones.\n"
        })
        for ((p, l) in porPos.entries.sortedByDescending { e -> e.value.maxOf { it.nota } }.take(5)) {
            val b = l.maxBy { it.nota }
            val leidas = l.count { it.vel != null || it.bat != null }
            sb.append("· Posición $p: nota ${b.nota}, números de ${b.digitoPx} px, leyó en $leidas de ${l.size} fotos" +
                (if (b.vel != null || b.bat != null) " (" + listOfNotNull(b.vel?.let { "$it km/h" }, b.bat?.let { "$it %" }).joinToString(", ") + ")" else "") + ".\n")
        }
        sb.append("Fotos y datos en el Sidekick: calibracion/${dir?.name}.")
        return sb.toString()
    }

    private fun resumenColumna(): String {
        val ms = synchronized(muestras) { muestras.toList() }
        val porPos = ms.groupBy { it.pos }
        if (porPos.isEmpty()) return "Calibración de columna terminada sin posiciones medidas (el teléfono no quedó quieto o no hubo fotos)."
        val sb = StringBuilder()
        val best = ms.maxBy { it.nota }
        val conPantalla = ms.filter { it.angulo != null }
        sb.append("Columna: ${porPos.size} posiciones. ")
        sb.append(when {
            ms.any { it.nota >= 90 } -> "Con el lente esquina puesto ya lee el tablero (posición ${best.pos}).\n"
            conPantalla.isEmpty() -> "En ninguna vi la pantalla: no puedo decir si un lente esquina serviría (prueba con el teléfono un poco inclinado hacia ella).\n"
            conPantalla.any { it.cabe == "normal" } -> "Sí: con un lente esquina sobre la cámara normal la pantalla cabría (mejor la posición ${best.pos}).\n"
            conPantalla.any { it.cabe == "clip" } -> "Con lente esquina más un gran angular de clip la pantalla cabría (mejor la posición ${best.pos}).\n"
            else -> "Ni con lente esquina y gran angular de clip la pantalla cabría en estas posiciones.\n"
        })
        if (wideOk == false) sb.append("La gran angular no se pudo abrir: solo se probó la normal.\n")
        for ((p, l) in porPos.entries.sortedByDescending { e -> e.value.maxOf { it.nota } }.take(5)) {
            val b = l.maxBy { it.nota }
            sb.append("· Posición $p (${(-b.bajada).toInt()}° sobre el horizonte), ${if (b.camara == "gran_angular") "gran angular" else "normal"}: " +
                (b.angulo?.let { a -> "pantalla a ${a.toInt()}°, con prisma a ${abs(b.resto!!).toInt()}°, " + when (b.cabe) { "normal" -> "cabe"; "clip" -> "cabe con gran angular de clip"; else -> "no cabe" } } ?: "no vi la pantalla") + ".\n")
        }
        sb.append("Fotos y datos en el Sidekick: calibracion/${dir?.name}.")
        return sb.toString()
    }

    private fun resumen(): String {
        if (columna) return resumenColumna()
        if (pilar) return resumenPilar()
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
