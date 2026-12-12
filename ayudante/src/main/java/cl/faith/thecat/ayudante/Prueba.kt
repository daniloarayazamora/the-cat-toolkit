package cl.faith.thecat.ayudante

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import kotlin.math.asin
import kotlin.math.sqrt

/**
 * Modo prueba para instalar la cámara: cada ~2 s saca una foto, busca el tablero, ajusta la exposición sobre él,
 * intenta leer los números (reconocimiento de texto en el teléfono, sin internet) y dice qué corregir:
 * encuadre, tamaño, foco, luz y ángulo. Guarda las fotos en files/prueba/<hora>/ para calibrar después.
 */
class Prueba(
    private val ctx: Context,
    private val cam: Cam,
    private val log: (String) -> Unit,
    private val takePhoto: () -> ByteArray?,
) : SensorEventListener {
    @Volatile var active = false; private set
    /** Líneas para la pantalla: primero qué corregir, después lo leído. */
    @Volatile var text = "Modo prueba: empezando…"; private set
    /** Lo que se está leyendo (recorte del tablero), para mostrarlo en un rincón. */
    @Volatile var crop: Bitmap? = null; private set
    /** La corrección más importante del momento (para decirla en voz alta si cambia). */
    @Volatile var mainFix: String? = null; private set
    /** Resumen corto para decir en voz alta (modo verboso). */
    @Volatile var spoken: String? = null; private set

    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val grav = FloatArray(3)
    private var gen = 0
    private val ocr by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    fun start() {
        if (active) return
        active = true; Exposicion.prueba = true; val g = ++gen
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        val dir = File(ctx.getExternalFilesDir(null), "prueba/" +
            java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())).apply { mkdirs() }
        log("prueba: empezando, fotos en ${dir.name}")
        Thread {
            var n = 0
            while (active && g == gen) {
                runCatching { step(dir, n++) }.onFailure { text = "Error en la prueba: $it"; log("prueba: $it") }
                Thread.sleep(1_500)
            }
        }.apply { isDaemon = true; name = "prueba" }.start()
    }

    fun stop() { active = false; Exposicion.prueba = false; sm.unregisterListener(this); crop = null; mainFix = null; spoken = null; hist.clear(); batSent = null; batSentAt = 0L; log("prueba: terminada") }

    override fun onSensorChanged(e: SensorEvent) { for (i in 0..2) grav[i] = grav[i] * 0.9f + e.values[i] * 0.1f; Encuadre.gravity(e.values[0], e.values[1], e.values[2]) }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /** Grados que la cámara (la de atrás) mira hacia abajo respecto del horizonte. */
    private fun downAngle(): Double {
        val m = sqrt((grav[0] * grav[0] + grav[1] * grav[1] + grav[2] * grav[2]).toDouble())
        return if (m < 1) Double.NaN else Math.toDegrees(asin((grav[2] / m).coerceIn(-1.0, 1.0)))
    }

    private var lastGiro = ""
    private var textZone: Tablero.Zona? = null
    private var textZoneAt = 0L

    private fun step(dir: File, n: Int) {
        val jpg = takePhoto() ?: run { text = "⚠ La cámara no responde. Cierra y abre la app, o reinicia el teléfono."; mainFix = null; return }
        val t = System.currentTimeMillis()
        if (n % 3 == 0) File(dir, "completa_$t.jpg").writeBytes(jpg)
        val fixes = mutableListOf<String>()
        val read = mutableListOf<String>()
        val ang = downAngle()
        if (Giro.label != lastGiro) { lastGiro = Giro.label; File(dir, "giro.txt").appendText("$t ${Giro.turn} ${Giro.label}\n") }
        // De día el tablero no se distingue por color: se ubica por sus textos y esa zona se sigue usando (y agrandando
        // con lo que se lee en el recorte) mientras siga leyéndose
        // 7-dic: con el encuadre bloqueado no se busca nada ([Encuadre]); solo si se movió el teléfono o no se lee hace rato
        // se busca (cada 4 fotos, alternando con el bloqueo), y si no aparece se sigue con el bloqueo
        val lock = Encuadre.zona
        val why = Encuadre.suspect()
        fun locked(r: RectF) = Tablero.Zona(RectF(r), r.width() * r.height(), 0, 0f, true, Giro.toUpright(r))
        // 12-dic: con zona fijada a mano (y el teléfono quieto) solo vale lo que cae en ella; si no, se sigue con el bloqueo
        // (el verboso dijo "autonomía 14 km" leído en otra pantalla)
        val pin = Encuadre.pin(ctx)
        fun okPin(c: Tablero.Zona?) = c?.takeIf { pin == null || Encuadre.overlaps(pin, it.r) }
        val z = if (lock != null && (why == null || n % 4 != 0)) locked(lock)
            else okPin(Tablero.find(jpg).firstOrNull()) ?: okPin(textZone?.takeIf { t - textZoneAt < 30_000 }) ?: okPin(Tablero.byText(jpg))
                ?: lock?.let { locked(it) } ?: pin?.let { locked(it) }
        if (z == null) {
            Exposicion.update(cam, android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888), false)?.let { log("prueba: $it") }
            crop = null
            Vision.saw(false, false)
            fixes += if (Tablero.lastMean < 60) "No veo ninguna pantalla encendida: enciende el auto (o apunta al volante)."
                     else "No distingo el tablero (mucha luz): apunta al hueco del volante; de día sirve sombra."
        } else {
            val r = z.r
            val u = z.u   // en la foto enderezada: izquierda, derecha, arriba y abajo como los ve el conductor
            // Encuadre: centrado, entero y de buen tamaño
            val cx = u.centerX() - 0.5f; val cy = u.centerY() - 0.5f
            if (u.left < 0.02f || u.right > 0.98f || u.top < 0.02f || u.bottom > 0.98f) fixes += "El tablero se corta en el borde de la imagen: céntralo."
            else if (kotlin.math.abs(cx) > 0.2f || kotlin.math.abs(cy) > 0.2f)
                fixes += "Tablero hacia " + (if (kotlin.math.abs(cx) >= kotlin.math.abs(cy)) (if (cx > 0) "la derecha" else "la izquierda")
                         else (if (cy > 0) "abajo" else "arriba")) + " de la imagen: gira la cámara para centrarlo."
            if (u.width() > 0.85f) fixes += "Muy cerca: el tablero llena toda la imagen. Aleja la cámara (más de 15 cm) para que se vea entero con borde."
            if (u.width() < 0.10f) fixes += "El tablero se ve chico (${(u.width() * 100).toInt()} % del ancho): acerca la cámara o apúntala más directo."
            // Medir la luz sobre el tablero (si se movió harto)
            val cur = cam.zone
            if (cur == null || kotlin.math.abs(cur.centerX() - r.centerX()) > 0.05f || kotlin.math.abs(cur.centerY() - r.centerY()) > 0.05f ||
                kotlin.math.abs(cur.width() - r.width()) > 0.05f) cam.setZone(RectF(r))
            // Recorte a resolución completa
            val dec = BitmapRegionDecoder.newInstance(jpg, 0, jpg.size, false)
            val W = dec.width; val H = dec.height
            val m = Tablero.margin(r, 0.15f)
            val rect = Rect((m.left * W).toInt(), (m.top * H).toInt(), (m.right * W).toInt(), (m.bottom * H).toInt())
            val ss = if (rect.width() > 2400) 2 else 1
            var bmp = dec.decodeRegion(rect, BitmapFactory.Options().apply { inSampleSize = ss }); dec.recycle()
            File(dir, "tablero_$t.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            // Luz y nitidez del recorte
            val (sat, mean, sharp) = stats(bmp)
            Exposicion.update(cam, bmp, z.seguro)?.let { log("prueba: $it") }
            if (sharp < 25) fixes += "Imagen borrosa: si está a menos de 15 cm no alcanza a enfocar (aléjala); si no, afirma el soporte."
            // Leer el texto (si no sale nada, prueba dado vuelta por si el teléfono quedó invertido)
            val cw = bmp.width; val ch = bmp.height
            var o = Vision.ocr(bmp)
            var fromCrop = true; var flipped = false
            if (!Vision.isDashboard(o.lines)) {
                val rot = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(180f) }, true)
                val o2 = Vision.ocr(rot)
                if (Vision.isDashboard(o2.lines)) { o = o2; bmp = rot; flipped = true; fixes += "El teléfono parece estar dado vuelta (lo leo girado)." }
            }
            var words = o.lines
            // Si el recorte no se lee, probar la foto entera (por si eligió solo un pedazo del tablero). Con zona fijada no:
            // en la foto entera también están la multimedia y el Moto, y sus números se colaban como del tablero (12-dic)
            if (!Vision.isDashboard(words) && pin == null) {
                val full = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = 2 })
                val (o3, rotated) = Vision.ocrEitherWay(full)
                if (Vision.isDashboard(o3.lines)) {
                    o = o3; words = o3.lines; bmp = full; fromCrop = false; flipped = rotated
                    fixes += "Leo la foto entera, pero no reconozco bien el borde del tablero" + if (rotated) " (y está dado vuelta)." else "."
                } else full.recycle()
            }
            crop = Giro.upright(bmp)
            if (Vision.isDashboard(words)) { Tablero.upsideDown = flipped; if (fromCrop) Tablero.lastGood = RectF(r) }
            if (z.texto) {
                if (Vision.isDashboard(words) && fromCrop) {
                    // La zona pasa a ser la que abarca todos los textos leídos en el recorte
                    // (el recorte tiene 15 % de margen: si había textos cortados, la próxima foto los ve enteros)
                    val b = Tablero.textBox(o.words, cw, ch, (Giro.turn + if (flipped) 180 else 0) % 360)
                    val all = if (b == null) RectF(r) else RectF(m.left + b.left * m.width(), m.top + b.top * m.height(), m.left + b.right * m.width(), m.top + b.bottom * m.height())
                    val g = Giro.toSensor(Tablero.margin(Giro.toUpright(all), 0.1f))
                    textZone = Tablero.Zona(g, g.width() * g.height(), 0, 0f, true, Giro.toUpright(g), texto = true); textZoneAt = t
                } else if (!Vision.isDashboard(words)) textZone = null
            }
            Vision.saw(true, Vision.isDashboard(words))
            if (Vision.isDashboard(words) && fromCrop) Encuadre.read(ctx, r)
            val all = words.joinToString(" ")
            val raw = Vision.parse(o.words)
            val d = steady(raw)
            if (Vision.isDashboard(words) && Vision.lastFlipped) Tablero.upsideDown = !flipped   // leído de cabeza sin girar la imagen
            lastDash = d
            if (Vision.isDashboard(words)) share(raw, d, t)
            crop?.let { Anillo.registrar(dir, t, it, o.words, d) }
            SocCheck.last(ctx)?.takeIf { t - it.second < 5_000 }?.let { v -> crop?.let { Plantillas.guardar(ctx, it, o.words, v.first, t) } }
            // 12-dic: la voz dice el % confirmado, el mismo que va a la barrita del Moto; antes decía el más repetido de las
            // últimas lecturas aunque la validación lo hubiera descartado (se oía un % que no llegaba a la barrita)
            val okBat = SocCheck.last(ctx)?.takeIf { t - it.second < 5 * 60_000L }?.first
            if (okBat != null) read += "Batería $okBat %" else if (d.bat != null) read += "Batería por confirmar"
            d.rangeKm?.let { read += "Autonomía $it km" }
            d.speed?.let { read += "$it km/h" }
            d.odo?.let { read += "ODO $it km" }
            d.minutes?.let { read += "llena en $it min" }
            d.cruise?.let { read += if (it == Vision.CRUCERO_SIN_VEL) "crucero sin velocidad" else "crucero $it" }
            if (read.isEmpty() && words.isNotEmpty()) read += "Texto: " + all.take(70)
            if (words.none { it.any(Char::isDigit) }) fixes += "Todavía no alcanzo a leer números (puede ser foco, luz o tamaño)."
            File(dir, "lectura.csv").appendText("$t,${String.format(java.util.Locale.US, "%.1f", ang)},${cam.ev},${"%.3f".format(java.util.Locale.US, sat)},${sharp.toInt()},\"${all.replace("\"", "'")}\"\n")
        }
        // Solo si en esta foto tampoco se leyó (7-dic: decía "leo el tablero, pero no leo el tablero hace 18746 s")
        if (lock != null && why != null && Encuadre.sinceRead() > 45_000 && read.all { it.startsWith("Texto") })
            fixes += "No leo el tablero ${Encuadre.hace()}" + (if (why.startsWith("no leo")) "" else " ($why)") + ": lo estoy buscando."
        if (!ang.isNaN() && (ang < 5 || ang > 80)) fixes += "La cámara mira ${ang.toInt()}° hacia abajo: así no debería ver el tablero."
        mainFix = fixes.firstOrNull()
        spoken = when {
            z == null -> fixes.firstOrNull()?.substringBefore(':')
            read.isNotEmpty() -> "Veo el tablero. " + read.filter { !it.startsWith("Texto") && !it.startsWith("ODO") }.joinToString(". ")
                .replace(" %", " por ciento").replace(" km/h", " kilómetros por hora").replace(" km", " kilómetros")
                .replace(" min", " minutos").ifEmpty { "Leo letras, pero no números" }
            else -> "Veo el tablero, pero " + (fixes.firstOrNull()?.substringBefore(':')?.replaceFirstChar { it.lowercase() } ?: "no leo nada")
        }
        val lines = mutableListOf<String>()
        lines += "MODO PRUEBA  (toca \"Terminar prueba\" para salir)"
        lines += if (fixes.isEmpty()) "✔ Todo bien: no hay nada que corregir." else fixes.joinToString("\n") { "⚠ $it" }
        lines += if (read.isEmpty()) "Leo: (nada todavía)" else "Leo: " + read.joinToString("  ·  ")
        lines += "Teléfono ${Giro.label}   ·   Ángulo: " + (if (ang.isNaN()) "?" else "${ang.toInt()}° hacia abajo") + "   ·   Exposición " + (if (Exposicion.active) String.format(java.util.Locale.US, "%.1f ms ISO %d", Exposicion.expMs, Exposicion.iso) else "auto EV ${cam.ev}") + "   ·   " +
            (if (cam.frozen) "foco congelado" + (cam.frozenD?.let { String.format(java.util.Locale.US, " %.2f m", 1 / it) } ?: "") else "autofoco") + "   ·   foto ${n + 1}"
        text = lines.joinToString("\n")
    }

    /**
     * Lo leído en modo prueba o verboso también va al Moto (5-dic: el verboso decía la batería y la velocidad, pero la
     * barrita del Moto mostraba "--" y no llegaba a ABRP, porque solo el grabador las mandaba). Mismas reglas que el
     * grabador: velocidad tal cual; batería solo de la fila del ODO (con el ODO o la autonomía), cuando cambia y a lo más cada 30 s; "--" = bajo 10 %.
     */
    @Volatile var onSpeed: ((Int) -> Unit)? = null
    @Volatile var onBattery: ((Int?, Boolean) -> Unit)? = null
    private var batSent: Int? = null
    private var batSentAt = 0L

    private fun share(raw: Vision.Dash, d: Vision.Dash, t: Long) {
        raw.speed?.let { v -> runCatching { onSpeed?.invoke(v) } }
        // Validada igual que en el grabador (7-dic, [SocCheck]); con la lectura de esta foto, no la más repetida
        val bat = if (raw.bat != null && (raw.odo != null || raw.rangeKm != null)) SocCheck.offer(ctx, raw.bat, raw.rangeKm, t) { log("prueba: $it") } else null
        if (bat != null && bat != batSent && t - batSentAt > 30_000) {
            batSent = bat; batSentAt = t; runCatching { onBattery?.invoke(bat, false) }
        } else if (bat == null && raw.lowBat && batSent != -1 && t - batSentAt > 30_000) {
            batSent = -1; batSentAt = t; runCatching { onBattery?.invoke(null, true) }
        }
    }

    /** Última lectura del tablero (estabilizada). */
    @Volatile var lastDash: Vision.Dash? = null; private set
    private val hist = mutableMapOf<String, ArrayDeque<Int>>()

    /** Valor más repetido de las últimas 7 lecturas de cada dato (descarta errores sueltos como "SD9%" por 89 %), menos la velocidad. */
    private fun steady(d: Vision.Dash): Vision.Dash {
        fun f(k: String, v: Int?): Int? {
            val q = hist.getOrPut(k) { ArrayDeque() }
            if (v != null) { q.addLast(v); if (q.size > 7) q.removeFirst() }
            if (q.isEmpty()) return null
            return q.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
        }
        // La velocidad va tal cual se leyó ahora: cambia rápido, y el más repetido de 7 lecturas (~17 s) seguía diciendo
        // "0 km/h" varios segundos después de arrancar en un semáforo (2-dic)
        return Vision.Dash(f("bat", d.bat), f("km", d.rangeKm), f("odo", d.odo), d.speed, f("min", d.minutes), d.clock, d.cruise)
    }

    companion object {
    /** Fracción de píxeles quemados, brillo medio y nitidez (variación del laplaciano) de una versión chica. */
    fun stats(b: Bitmap): Triple<Double, Double, Double> {
        val s = Bitmap.createScaledBitmap(b, minOf(400, b.width), (minOf(400, b.width) * b.height / b.width).coerceAtLeast(1), true)
        val w = s.width; val h = s.height
        val px = IntArray(w * h); s.getPixels(px, 0, w, 0, 0, w, h)
        val l = IntArray(w * h) { val c = px[it]; ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10 }
        val sat = l.count { it > 245 }.toDouble() / l.size
        val mean = l.average()
        var sum = 0.0; var sq = 0.0; var k = 0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val v = (4 * l[i] - l[i - 1] - l[i + 1] - l[i - w] - l[i + w]).toDouble()
            sum += v; sq += v * v; k++
        }
        val sharp = if (k == 0) 0.0 else sqrt(sq / k - (sum / k) * (sum / k))
        return Triple(sat, mean, sharp)
    }
}
}
