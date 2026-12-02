package cl.faith.thecat.ayudante

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Grabador del viaje para calibrar (cámara fija en el techo):
 * - Cada [EVERY_MS] una foto; se guarda solo el recorte de la pantalla del tablero (con margen), y cada minuto
 *   la foto completa. El nombre lleva la hora en milisegundos, para cruzarla con el viaje del Moto.
 * - El acelerómetro a ~50 Hz en acel.csv (hora en ms, ax, ay, az en m/s²): sirve para la pendiente.
 * Arranca solo cuando el auto se mueve (vibración en el acelerómetro) y se pausa tras [STILL_MS] quieto.
 * Si encuentra la pantalla del tablero guarda ese recorte; si no (de día puede no distinguirla), el cuadro
 * completo a media resolución. La zona se revisa cada 30 fotos, por si el soporte se movió.
 * Todo queda en files/viajes/AAAAMMDD_HHMMSS/.
 */
class Recorder(
    private val ctx: Context,
    private val cam: Cam,
    private val log: (String) -> Unit,
    private val say: (String) -> Unit,
    /** Saca una foto y devuelve el JPEG completo (bloqueante). */
    private val takePhoto: () -> ByteArray?,
) : SensorEventListener {
    @Volatile var active = false; private set
    @Volatile private var auto = false
    @Volatile private var gen = 0          // cada startAuto tiene su número: un bucle viejo que despierta se retira
    private var dir: File? = null
    private var acc: BufferedWriter? = null
    private var lastFull = 0L
    @Volatile var frames = 0; private set
    /** Último resultado de la búsqueda del tablero: true = lo vio, false = no, null = todavía no se busca. */
    @Volatile var seen: Boolean? = null; private set
    @Volatile var lastPhotoAt = 0L; private set
    private var startedAt = 0L
    private var misses = 0      // revisiones seguidas sin ver el tablero (de noche)
    private val lastSaid = mutableMapOf<String, Long>()

    /** Voz solo para corregir algo, y cada aviso a lo más cada 5 min. */
    private fun correct(key: String, text: String) {
        val now = System.currentTimeMillis()
        if (now - (lastSaid[key] ?: 0L) < 300_000) return
        lastSaid[key] = now; say(text)
    }

    /** Qué hay que corregir ahora (null = nada); lo muestra la pantalla y lo dice la voz. */
    @Volatile var problem: String? = null; private set
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    /** Modo automático: escucha el acelerómetro siempre y graba mientras el auto se mueve. */
    fun startAuto() {
        if (auto) return
        // Uno solo por proceso: si la pantalla se volvió a crear, el grabador anterior se retira
        running?.takeIf { it !== this }?.let { log("grabador: se retira el anterior"); it.stopAuto() }
        running = this
        auto = true
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, 20_000) }
        val g = ++gen
        Thread { loop(g) }.apply { isDaemon = true; name = "grabador" }.start()
        log("grabador automático: graba cuando el auto se mueva")
    }

    fun stopAuto() { auto = false; stop(); sm.unregisterListener(this); if (running === this) running = null }

    @Volatile private var lastMotion = 0L
    private var gAvg = -1.0
    private var samples = 0

    /** Segundo (hora de pared / 1000) en que hubo vibración, uno por casilla: cuenta los segundos con movimiento del último minuto. */
    private val motionSec = LongArray(60)

    /** El auto anda de verdad: vibración en al menos [ANDA_S] de los últimos 60 s (un portazo o subirse no alcanza). */
    private fun sustained(): Boolean {
        val now = System.currentTimeMillis() / 1000
        return motionSec.count { now - it < 60 } >= ANDA_S
    }

    private fun loop(g: Int) {
        while (auto && g == gen) {
            try {
                if (sustained()) Vision.anda()
                val moving = System.currentTimeMillis() - lastMotion < STILL_MS
                if (!active) {
                    if (moving) start() else { Thread.sleep(1_000); continue }
                }
                if (!moving) { stop(); continue }
                val t0 = System.currentTimeMillis()
                val jpg = takePhoto()
                if (jpg != null) {
                    lastPhotoAt = t0
                    if (frames % 30 == 0) {
                        val z = Tablero.findOrRead(jpg)
                        seen = z != null; sure = z?.seguro == true
                        if (z != null) { misses = 0; problem = null; if (moved(z.r)) { cam.setZone(z.r); log("grabador: tablero en $z") } }
                        else if (Tablero.lastMean < 60) {
                            // De noche la pantalla debería verse sí o sí: mal apuntado o tapado. Pero solo se avisa si
                            // parece un viaje de verdad (3 min moviéndose y 3 revisiones seguidas sin verla), no al
                            // mover el teléfono en la casa.
                            misses++
                            if (misses >= 3 && System.currentTimeMillis() - startedAt > 180_000) {
                                problem = "No veo el tablero. Apunta el teléfono hacia la pantalla de la velocidad, por el hueco del volante."
                                correct("tablero", "No veo el tablero. Apunta el teléfono hacia el volante.")
                            }
                        } else { misses = 0; problem = null }   // de día puede no distinguirla: se guarda el cuadro completo
                    }
                    save(jpg, t0)
                    if (frames % 15 == 1) runCatching { look(jpg) }.onFailure { log("grabador: lectura $it") }
                }
                Thread.sleep((EVERY_MS - (System.currentTimeMillis() - t0)).coerceAtLeast(50))
            } catch (e: Exception) { log("grabador: $e"); Thread.sleep(2_000) }
        }
    }

    /** Cada ~15 s intenta leer el tablero (para el indicador "veo bien" del Moto). */
    private fun look(jpg: ByteArray) {
        val z = cam.zone?.let { Tablero.margin(it, 0.15f) }
        val bmp = if (z != null) {
            val dec = android.graphics.BitmapRegionDecoder.newInstance(jpg, 0, jpg.size, false)
            val r = Rect((z.left * dec.width).toInt(), (z.top * dec.height).toInt(), (z.right * dec.width).toInt(), (z.bottom * dec.height).toInt())
            dec.decodeRegion(r, BitmapFactory.Options().apply { inSampleSize = if (r.width() > 2400) 2 else 1 }).also { dec.recycle() }
        } else BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = 2 })
        bmp ?: return
        Exposicion.update(cam, bmp, sure && z != null)?.let { log("grabador: $it") }
        val (o, flipped) = Vision.ocrEitherWay(bmp); bmp.recycle()
        val words = o.lines
        val ok = Vision.isDashboard(words)
        Vision.saw(seen == true || ok, ok)
        if (ok) cam.zone?.let { Tablero.lastGood = android.graphics.RectF(it) }
        if (ok) {
            val d = Vision.parse(o.words)
            if ((d.speed ?: 0) >= 5) Vision.anda()
            // Lo leído queda en el viaje (crucero = velocidad fijada; 0 = activado sin velocidad; vacío = no se vio)
            dir?.let { dd ->
                val f = File(dd, "lecturas.csv")
                runCatching {
                    if (!f.exists()) f.writeText("t_ms,vel_kmh,crucero_kmh,bateria_pct,autonomia_km,odo_km\n")
                    f.appendText(listOf(lastPhotoAt, d.speed, d.cruise, d.bat, d.rangeKm, d.odo).joinToString(",") { it?.toString() ?: "" } + "\n")
                }
            }
            log("grabador: leo el tablero${if (flipped) " (girado)" else ""}: $d")
        }
    }

    @Volatile private var sure = false

    private fun moved(r: android.graphics.RectF): Boolean {
        val z = cam.zone ?: return true
        return kotlin.math.abs(z.centerX() - r.centerX()) > 0.03f || kotlin.math.abs(z.centerY() - r.centerY()) > 0.03f
    }

    /** Empieza ya, como si el auto se moviera (para probar). */
    fun forceStart() { lastMotion = System.currentTimeMillis(); start() }

    @Synchronized fun start() {
        if (active) return
        makeRoom()
        val d = File(ctx.getExternalFilesDir(null), "viajes/" + fmt.format(Date())).apply { mkdirs() }
        dir = d; frames = 0; lastFull = 0; startedAt = System.currentTimeMillis(); misses = 0
        acc = File(d, "acel.csv").bufferedWriter().apply { write("t_ms,ax,ay,az\n") }
        active = true
        log("grabando en ${d.name}")
    }

    /** Se guarda todo; solo si quedan menos de [MIN_FREE] libres se borran los viajes más antiguos. */
    private fun makeRoom() = runCatching {
        val root = File(ctx.getExternalFilesDir(null), "viajes")
        val old = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.toMutableList() ?: return@runCatching
        while (root.usableSpace < MIN_FREE && old.size > 1) { val o = old.removeAt(0); o.deleteRecursively(); log("grabador: poco espacio, borro ${o.name}") }
    }

    @Synchronized fun stop() {
        if (!active) return
        active = false
        runCatching { acc?.close() }; acc = null
        log("grabación terminada: $frames fotos en ${dir?.name}")
        cam.setZone(null)
    }

    private fun save(jpg: ByteArray, t: Long) {
        val d = dir ?: return
        frames++
        if (t - lastFull > 60_000) { File(d, "completa_$t.jpg").writeBytes(jpg); lastFull = t }
        val z = cam.zone?.let { Tablero.margin(it, 0.15f) }
        if (z == null) {
            // Sin pantalla encontrada: el cuadro completo a media resolución
            val half = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return
            File(d, "cuadro_$t.jpg").outputStream().use { half.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            half.recycle(); return
        }
        val bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.size) ?: return
        val r = Rect((z.left * bmp.width).toInt(), (z.top * bmp.height).toInt(), (z.right * bmp.width).toInt(), (z.bottom * bmp.height).toInt())
        val crop = Bitmap.createBitmap(bmp, r.left, r.top, maxOf(1, r.width()), maxOf(1, r.height()))
        File(d, "tablero_$t.jpg").outputStream().use { crop.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        crop.recycle(); bmp.recycle()
    }

    override fun onSensorChanged(e: SensorEvent) {
        // Hora de pared del evento (el sensor usa el reloj desde el encendido)
        val t = System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - e.timestamp) / 1_000_000
        val m = kotlin.math.sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())
        if (gAvg < 0) gAvg = m else gAvg += (m - gAvg) * 0.01
        // los primeros 3 s no cuentan (el sensor recién encendido salta)
        if (++samples > 150 && kotlin.math.abs(m - gAvg) > MOTION) {   // vibración o aceleración: el auto se mueve
            lastMotion = System.currentTimeMillis()
            val sec = t / 1000; motionSec[(sec % 60).toInt()] = sec
        }
        if (active) runCatching { acc?.write("$t,${e.values[0]},${e.values[1]},${e.values[2]}\n") }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    companion object {
        const val EVERY_MS = 1_000L
        const val STILL_MS = 600_000L      // 10 min quieto = estacionado
        const val MOTION = 0.25            // m/s² sobre la gravedad promedio
        const val MIN_FREE = 5L shl 30        // 5 GB
        const val ANDA_S = 30              // segundos con vibración en el último minuto para decir que el auto anda
        @Volatile private var running: Recorder? = null
    }
}
