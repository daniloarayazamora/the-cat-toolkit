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
    /** Ráfaga de [n] fotos ([Cam.shootBurst]); null si la cámara no está. */
    private val takeBurst: (Int) -> Cam.Burst? = { null },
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
        // 9-dic: giroscopio (el auto dobla) y corriente del USB del auto, pistas para [Senales]
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, 50_000) }
        Senales.log = log
        runCatching { ctx.registerReceiver(power, android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_POWER_CONNECTED); addAction(android.content.Intent.ACTION_POWER_DISCONNECTED) }) }
        val g = ++gen
        Thread { loop(g) }.apply { isDaemon = true; name = "grabador" }.start()
        log("grabador automático: graba cuando el auto se mueva")
    }

    /**
     * Viaje a mano (botón ▶/⏹ del Moto): graba aunque no sienta movimiento, hasta ⏹ o 15 min sin movimiento.
     * Al terminar se manda la última batería leída, como en un viaje normal.
     */
    @Volatile var manualOn = false; private set
    fun manual(on: Boolean) {
        manualOn = on
        if (on) { lastMotion = System.currentTimeMillis(); if (auto) start() } else stop()
        log("grabador: viaje ${if (on) "empezado" else "terminado"} a mano")
    }

    /** Velocidad leída en el tablero (para la barrita del Moto: así se ve si está leyendo). */
    @Volatile var onSpeed: ((Int) -> Unit)? = null
    /** Marcha (P/R/N/D) y crucero (km/h; 0 = puesto sin número) leídos en el tablero (12-dic). */
    @Volatile var onGearCruise: ((Char?, Int?) -> Unit)? = null

    fun stopAuto() {
        auto = false; stop(); sm.unregisterListener(this); if (running === this) running = null; Vision.quieto()
        runCatching { ctx.unregisterReceiver(power) }; runCatching { gps.ensure(false) }
    }

    /** Pistas de viaje del Sidekick ([Senales]): GPS, antena celular y corriente del auto. */
    private val gps = Senales.Gps(ctx, log)
    private val celda = Senales.Celda(ctx)
    /** Hasta cuándo dejar el GPS encendido (10 min después de la última pista). */
    private var gpsUntil = 0L
    /** El Moto está conectado por Bluetooth (lo pone MainActivity). */
    @Volatile var motoNear: (() -> Boolean)? = null
    private val power = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: android.content.Intent) {
            if (i.action == android.content.Intent.ACTION_POWER_CONNECTED) { log("señales: le llegó corriente"); Senales.mark(Senales.S.CORRIENTE) }
        }
    }

    /** Pista que manda el Moto ("maneja": su GPS o Android Auto dicen que va manejando). */
    fun senal(arg: String) {
        if (arg == "maneja") { Senales.mark(Senales.S.MOTO_MANEJA, "GPS o Android Auto del Moto"); log("señales: el Moto dice que va manejando") }
    }

    /** Cada vuelta del grabador: junta las pistas y decide si el auto anda (y si el GPS hace falta). */
    private fun pistas(): Boolean {
        val now = System.currentTimeMillis()
        if (sustained() && mountedNow()) Senales.mark(Senales.S.VIBRA)
        if (motoNear?.invoke() == true) Senales.mark(Senales.S.MOTO)
        runCatching { celda.revisar(now) }
        val anda = Senales.anda(now)
        if (anda) { Vision.anda(); lastMotion = now }
        // GPS: con cualquier pista (o grabando) y 10 min más
        if (active || anda || now - lastMotion < 120_000L || Senales.vigente(Senales.S.CORRIENTE, now) || Senales.vigente(Senales.S.MOTO, now) ||
            Senales.vigente(Senales.S.TABLERO_ENC, now)) gpsUntil = now + 10 * 60_000L
        val want = now < gpsUntil
        if (want != gps.on) android.os.Handler(android.os.Looper.getMainLooper()).post { runCatching { gps.ensure(want) } }
        return anda
    }

    @Volatile private var lastMotion = 0L
    /** Última vez que el teléfono sintió movimiento (para el modo estacionado). */
    val lastMotionAt get() = lastMotion
    private var gAvg = -1.0
    private var samples = 0

    /** Segundo (hora de pared / 1000) en que hubo vibración, uno por casilla: cuenta los segundos con movimiento del último minuto. */
    private val motionSec = LongArray(60)

    /** Dirección de la gravedad promedio de cada segundo (para notar que alguien tomó el teléfono). */
    private val gravSec = Array(60) { DoubleArray(4) }   // x, y, z, segundo
    private var curSec = 0L
    private val curSum = DoubleArray(4)

    /**
     * El auto anda de verdad: vibración en al menos [ANDA_S] de los últimos 60 s (un portazo o subirse no alcanza) y el
     * teléfono quieto en el soporte: si la gravedad de algún segundo se aparta más de [TOMADO_DEG] del promedio, lo
     * están moviendo con la mano (2-dic: sacarlo del soporte empezó un viaje falso).
     */
    private fun sustained(): Boolean {
        val now = System.currentTimeMillis() / 1000
        if (System.currentTimeMillis() - zeroAt < 30_000) return false   // el tablero dice 0 km/h: detenido (estacionándose vibra igual)
        if (motionSec.count { now - it < 60 } < ANDA_S) return false
        val g = gravSec.filter { now - it[3] < 60 }
        if (g.size < 20) return false
        // Contra la posición en el soporte (la de la última vez que leyó el tablero); sin ella, contra el promedio del minuto
        val ref = mountGrav ?: doubleArrayOf(g.sumOf { it[0] } / g.size, g.sumOf { it[1] } / g.size, g.sumOf { it[2] } / g.size)
        val lim = if (mountGrav != null) SOPORTE_DEG else TOMADO_DEG
        return g.all { angle(it, ref) < lim }
    }

    private fun angle(a: DoubleArray, b: DoubleArray): Double {
        val na = kotlin.math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]); val nb = kotlin.math.sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
        if (na < 1e-6 || nb < 1e-6) return 180.0
        return Math.toDegrees(kotlin.math.acos(((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / (na * nb)).coerceIn(-1.0, 1.0)))
    }

    /** Gravedad con el teléfono en el soporte: la de cuando leyó el tablero (seguro estaba puesto). Queda guardada. */
    @Volatile private var mountGrav: DoubleArray? = ctx.getSharedPreferences("camara", 0).getString("grav_soporte", null)
        ?.split(',')?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 3 }?.toDoubleArray()

    private fun rememberMount() {
        val now = System.currentTimeMillis() / 1000
        val g = gravSec.filter { (now - it[3]) in 1.0..5.0 }
        if (g.size < 3) return
        val m = doubleArrayOf(g.sumOf { it[0] } / g.size, g.sumOf { it[1] } / g.size, g.sumOf { it[2] } / g.size)
        mountGrav = m
        ctx.getSharedPreferences("camara", 0).edit().putString("grav_soporte", m.joinToString(",")).apply()
    }

    private fun loop(g: Int) {
        while (auto && g == gen) {
            try {
                // "El auto anda" solo si está en el soporte y vio el tablero hace poco (3-dic: en una micro, en el
                // bolsillo, la vibración bastaba y el Moto empezaba un viaje)
                // 9-dic: todas las pistas juntas ([Senales]); antes solo vibración + tablero visto hace poco
                val anda = pistas()
                if (manualOn && System.currentTimeMillis() - lastMotion > 15 * 60_000L) { manualOn = false; log("grabador: viaje a mano terminado (15 min sin movimiento)") }
                val moving = manualOn || System.currentTimeMillis() - lastMotion < STILL_MS
                if (!active) {
                    // 7-dic: después de un viaje falso, una vibración suelta ya no basta: hace falta que el auto ande
                    // de verdad (vibración sostenida en el soporte) o el viaje a mano
                    val ok = anda || (moving && (manualOn || System.currentTimeMillis() >= quietUntil || sustained()))
                    if (ok) start() else { Thread.sleep(1_000); continue }
                }
                if (!moving) { stop(); continue }
                if (falseTrip()) continue
                val t0 = System.currentTimeMillis()
                // 7-dic: con el tablero bloqueado, ráfaga de 3 (ver [Rafaga]); buscándolo, una sola foto
                val burst = if (cam.zone != null && Encuadre.zona != null && Encuadre.suspect() == null)
                    runCatching { takeBurst(BURST) }.getOrNull() else null
                val jpg = burst?.jpgs?.firstOrNull() ?: takePhoto()
                if (jpg != null) {
                    lastPhotoAt = t0
                    // Encuadre bloqueado (7-dic, [Encuadre]): mientras sirva no se busca nada; solo si el teléfono se movió o
                    // no se lee hace rato se busca el tablero en la foto entera (y mientras tanto se sigue con el bloqueo)
                    val lock = Encuadre.zona
                    val why = Encuadre.suspect()
                    if (frames % 30 == 0 && lock != null && why == null) { seen = true; sure = true; if (moved(lock)) cam.setZone(lock) }
                    else if (frames % 30 == 0) {
                        val z = Tablero.findOrRead(jpg)
                        seen = z != null || lock != null; sure = z?.seguro == true || lock != null
                        // Buscando: una vez se prueba lo encontrado, la siguiente se vuelve al bloqueo (si lo encontrado era la
                        // multimedia, no se queda ahí); si en lo encontrado se lee, [Encuadre.read] lo bloquea
                        // 11-dic: con zona fijada a mano (y el teléfono quieto) solo se prueba lo que cae en ella
                        val pin = Encuadre.pin(ctx)
                        // 15-dic: con un bloqueo que leyó en los últimos 10 min y el teléfono quieto en el soporte, solo se
                        // prueba lo que se superpone con él. El volante y las manos lo tapan a ratos, y entonces se iba a la
                        // multimedia (30 s por vez; ~1 de cada 5 recortes del viaje del 15-dic)
                        val keepLock = lock != null && !Encuadre.movedInMount() && Encuadre.sinceRead() < 10 * 60_000L
                        val tryNew = z != null && (lock == null || searchFlip++ % 2 == 0) && (pin == null || Encuadre.overlaps(pin, z.r)) &&
                            (!keepLock || Encuadre.overlaps(lock!!, z.r))
                        if (z != null) { misses = 0; problem = null }
                        if (tryNew) { if (moved(z!!.r)) { cam.setZone(z.r); log("grabador: busco el tablero ($why): pruebo $z") } }
                        else if (lock != null) { if (moved(lock)) cam.setZone(lock) }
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
                        // De día y de noche: andando hace rato y sin leer el tablero en 3 min → algo lo tapa o se movió el
                        // soporte (2-dic: la cabeza del conductor lo tapó casi todo el viaje y no se avisó)
                        val now = System.currentTimeMillis()
                        if (now - startedAt > 180_000 && sustained() && now - Vision.leeAt > 180_000) {
                            problem = "No leo el tablero hace 3 min: algo lo tapa (tu cabeza, el volante) o se movió el soporte. Mueve el teléfono hasta que vea la pantalla de la velocidad."
                            correct("tablero", "No leo el tablero. Mueve el teléfono para que vea la velocidad.")
                        }
                    }
                    val crop = runCatching { save(jpg, t0, burst) }.onFailure { log("grabador: guardar $it") }.getOrNull()
                    // 7-dic: cada ~5 s (antes 15): más lecturas del %, la velocidad y el anillo para aprender la potencia
                    // 10-dic: cada ~3 s, como el modo prueba (el usuario notaba que el verboso se ajustaba más: luz y lectura)
                    // 15-dic: en cada foto (~1 s): el aro del volante y las manos tapan la velocidad buena parte del tiempo,
                    // y leyendo cada 3 fotos se perdían las que sí se veían. Si leer tarda mucho (> 0,6 s), una de cada 2
                    if (lookMs <= 600 || frames % 2 == 1) runCatching {
                        val l0 = System.currentTimeMillis(); look(jpg, crop); lookMs = System.currentTimeMillis() - l0
                    }.onFailure { log("grabador: lectura $it") }
                    // Anillo en cada foto (ubicado por el OCR): potencia por segundo
                    if (crop != null) runCatching { ring(crop.first, crop.second, t0, burst) }.onFailure { log("grabador: anillo $it") }
                    crop?.first?.recycle()
                }
                Thread.sleep((EVERY_MS - (System.currentTimeMillis() - t0)).coerceAtLeast(50))
            } catch (e: Exception) { log("grabador: $e"); Thread.sleep(2_000) }
        }
    }

    /** Cada ~5 s intenta leer el tablero (para el indicador "veo bien" del Moto). */
    private fun look(jpg: ByteArray, pre: Pair<Bitmap, Crop>? = null) {
        val z = pre?.second?.z ?: cam.zone?.let { Tablero.margin(it, 0.15f) }
        val own = pre == null
        val bmp = if (pre != null) pre.first else if (z != null) {
            val dec = android.graphics.BitmapRegionDecoder.newInstance(jpg, 0, jpg.size, false)
            val r = Rect((z.left * dec.width).toInt(), (z.top * dec.height).toInt(), (z.right * dec.width).toInt(), (z.bottom * dec.height).toInt())
            dec.decodeRegion(r, BitmapFactory.Options().apply { inSampleSize = if (r.width() > 2400) 2 else 1 }).also { dec.recycle() }
        } else BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = 2 })
        bmp ?: return
        // Con el modo prueba/verboso andando, la luz la ajusta él (10-dic: los dos a la vez se la peleaban)
        if (!Exposicion.prueba) Exposicion.update(cam, bmp, sure && z != null)?.let { log("grabador: $it") }
        val cw = bmp.width; val ch = bmp.height
        val (o, flipped) = Vision.ocrEitherWay(bmp)
        // Auto Hold: el ícono junto a READY, en la misma imagen enderezada que leyó el OCR
        o.words.firstOrNull { Regex("""^R[EF]A[DO0]Y$""", RegexOption.IGNORE_CASE).matches(it.t) }?.let { rw ->
            runCatching {
                val src = if (flipped) Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(180f) }, true) else bmp
                val up = Giro.upright(src)
                AutoHold.sample(ctx, up, rw.r)
                if (up !== src) up.recycle(); if (src !== bmp) src.recycle()
            }
        }
        // Anillo Power/Charge (7-dic): su perfil queda en anillo.csv del viaje, para deducir después la potencia
        // y la imagen del % ya confirmado, como plantilla ([Plantillas])
        val dd0 = dir
        val okSoc = SocCheck.last(ctx)?.takeIf { lastPhotoAt - it.second < 10_000 }?.first
        if (dd0 != null && (o.words.any { it.t.equals("Power", true) } || (okSoc != null && o.words.any { it.t == "$okSoc%" }))) runCatching {
            val src = if (flipped) Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(180f) }, true) else bmp
            val up = Giro.upright(src)
            Anillo.registrar(dd0, lastPhotoAt, up, o.words, Vision.parse(o.words))
            // Dónde está el anillo en la foto del sensor: así se mide en cada foto, sin OCR
            if (z != null) runCatching { Anillo.medir(up, o.words) }.getOrNull()?.let { m -> Anillo.ubicar(m, bmp.width, bmp.height, z, Giro.turn + if (flipped) 180 else 0) }
            okSoc?.let { Plantillas.guardar(ctx, up, o.words, it, lastPhotoAt) }
            if (up !== src) up.recycle(); if (src !== bmp) src.recycle()
        }
        if (own) bmp.recycle()
        val words = o.lines
        // Mensajes del tablero ("Turn power switch off before leaving the vehicle"…): aunque no se lea lo demás.
        // Dos veces seguidas el mismo, y cada uno a lo más una vez cada 10 min
        val all = words.joinToString(" ")
        val msg = Vision.MESSAGES.entries.firstOrNull { it.value.containsMatchIn(all) }?.key
        if (msg != null && msg == lastMsg && System.currentTimeMillis() - (msgSentAt[msg] ?: 0L) > 10 * 60_000L) {
            msgSentAt[msg] = System.currentTimeMillis(); runCatching { onDashMessage?.invoke(msg) }
        }
        lastMsg = msg
        val ok = Vision.isDashboard(words)
        Vision.saw(seen == true || ok, ok)
        if (ok) Senales.mark(Senales.S.TABLERO_ENC)
        if (ok) cam.zone?.let { Encuadre.read(ctx, it) }
        if (ok && z != null) tighten(o.words, cw, ch, flipped, z)
        if (ok) {
            val d = Vision.parse(o.words)
            rememberMount()
            d.speed?.let { v -> runCatching { onSpeed?.invoke(v) } }
            if (d.gear != null || d.cruise != null) runCatching { onGearCruise?.invoke(d.gear, d.cruise) }
            if ((d.speed ?: 0) >= 5) {
                Vision.anda(); movingAt = lastPhotoAt; Senales.mark(Senales.S.TABLERO_VEL, "${d.speed} km/h")
                AutoHold.departing(ctx)?.let { t -> log("Auto Hold: no se vio activado al partir"); runCatching { onAutoHold?.invoke(t) } }
            }
            if (d.speed == 0) { zeroAt = lastPhotoAt; Vision.quieto() }
            if (d.bat != null || d.odo != null || d.rangeKm != null) Encuadre.full()
            // Batería: solo de la fila del ODO (con el ODO o la autonomía: la pantalla del Moto también muestra un %), y
            // validada (7-dic, [SocCheck]: nada bajo 10, que cuadre con la autonomía y con la última, dos iguales)
            val ok = if (d.bat != null && (d.odo != null || d.rangeKm != null) && mountedNow())
                SocCheck.offer(ctx, d.bat, d.rangeKm, lastPhotoAt) { log("grabador: $it") } else null
            if (ok != null) {
                // La primera del viaje va al Moto como % de salida (así no pregunta "¿con cuánto sales?")
                if (lastBat == null && !sentDeparture) { sentDeparture = true; runCatching { onDepartureBattery?.invoke(ok, lastPhotoAt, d.odo) } }
                lastBat = ok; lastBatAt = lastPhotoAt; lastOdo = d.odo ?: lastOdo
                // Al Moto cuando cambia (su batería en vivo); a lo más cada 30 s. 16-dic: el mismo % se repite cada 2 min (el
                // Moto deja en duda un % muy distinto de su estimación hasta recibir otro parecido, y no le llegaba otro)
                if ((ok != liveSent && lastPhotoAt - liveSentAt > 30_000) || lastPhotoAt - liveSentAt > 120_000) {
                    liveSent = ok; liveSentAt = lastPhotoAt; runCatching { onLiveBattery?.invoke(ok, false) }
                }
            }
            // "--" dos veces seguidas: bajo 10 % (una vez por viaje)
            if (d.lowBat) { if (lowSeen++ >= 1 && liveSent != -1) { liveSent = -1; liveSentAt = lastPhotoAt; runCatching { onLiveBattery?.invoke(null, true) } } }
            else if (d.bat != null) lowSeen = 0
            // Lo leído queda en el viaje (crucero = velocidad fijada; 0 = activado sin velocidad; vacío = no se vio)
            dir?.let { dd ->
                val f = File(dd, "lecturas.csv")
                runCatching {
                    if (!f.exists()) f.writeText("t_ms,vel_kmh,crucero_kmh,bateria_pct,autonomia_km,odo_km,bajo10,marcha,ready,mensaje\n")
                    f.appendText(listOf(lastPhotoAt, d.speed, d.cruise, d.bat, d.rangeKm, d.odo, if (d.lowBat) 1 else null, d.gear,
                        if (d.ready) 1 else null, d.msg).joinToString(",") { it?.toString() ?: "" } + "\n")
                }
            }
            log("grabador: leo el tablero${if (flipped) " (girado)" else ""}: $d")
        }
    }

    @Volatile private var sure = false
    /** Lo que tardó la última lectura (OCR) del tablero. */
    private var lookMs = 0L
    private var searchFlip = 0

    /**
     * 10-dic: si el encuadre bloqueado es grande (el 9-dic quedó medio parabrisas por 40 min y casi solo se leía la
     * velocidad), se achica a lo que abarcan los textos del tablero, como hace el modo prueba: letras más grandes en el
     * recorte, ráfaga liviana y la luz medida sobre la pantalla y no sobre el tapiz.
     */
    private fun tighten(words: List<Vision.Word>, cw: Int, ch: Int, flipped: Boolean, m: android.graphics.RectF) {
        val cur = cam.zone ?: return
        if (cur.width() < 0.3f && cur.height() < 0.3f) return
        val b = Tablero.textBox(words, cw, ch, (Giro.turn + if (flipped) 180 else 0) % 360) ?: return
        val all = android.graphics.RectF(m.left + b.left * m.width(), m.top + b.top * m.height(), m.left + b.right * m.width(), m.top + b.bottom * m.height())
        val g = Giro.toSensor(Tablero.margin(Giro.toUpright(all), 0.1f))
        if (!Tablero.plausible(g) || g.width() * g.height() > 0.6f * cur.width() * cur.height()) return
        log("grabador: encuadre grande, lo achico a los textos del tablero")
        cam.setZone(g); Encuadre.read(ctx, g)
    }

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
        dir = d; frames = 0; lastFull = 0; startedAt = System.currentTimeMillis(); misses = 0; confirmed = false; AutoHold.reset()
        acc = File(d, "acel.csv").bufferedWriter().apply { write("t_ms,ax,ay,az\n") }
        // Pistas del viaje (9-dic): cuáles había al empezar y cada una nueva después
        Senales.sink = File(d, "senales.csv").apply { writeText("t_ms,senal,detalle\n" + Senales.S.values().filter { Senales.vigente(it) }
            .joinToString("") { "${System.currentTimeMillis()},${it.name},\n" }) }
        active = true
        log("grabando en ${d.name}")
    }

    /** Se guarda todo; solo si quedan menos de [MIN_FREE] libres se borran los viajes más antiguos. */
    private fun makeRoom() = runCatching {
        val root = File(ctx.getExternalFilesDir(null), "viajes")
        val old = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.toMutableList() ?: return@runCatching
        while (root.usableSpace < MIN_FREE && old.size > 1) { val o = old.removeAt(0); o.deleteRecursively(); log("grabador: poco espacio, borro ${o.name}") }
    }

    /** Última batería segura del tablero en este viaje (y cuándo); al terminar se manda al Moto como % de llegada. */
    @Volatile private var zeroAt = 0L
    /** Última vez que el tablero dijo ≥ 5 km/h. */
    @Volatile private var movingAt = 0L
    /** Segundos seguidos fuera del soporte, y si ya se avisó el fin del viaje (hasta volver a ponerlo). */
    private var offMountS = 0
    private var endSent = false
    /** Sacaste el teléfono del soporte con el auto detenido: terminó el viaje (lo llama el sensor, una vez). */
    @Volatile var onUnmounted: (() -> Unit)? = null
    /** La grabación terminó por estacionado (5 min quieto): se le avisa al Moto. */
    @Volatile var onParked: (() -> Unit)? = null

    /**
     * Cada segundo: con el auto detenido (el tablero dijo 0 km/h después de la última vez que anduvo, o 45 s sin
     * vibración), si el teléfono lleva 4 s fuera de la posición del soporte, lo sacaste al bajarte: fin del viaje.
     */
    /** En la posición del soporte (la de la última lectura del tablero) en este segundo. */
    private fun mountedNow() = mountGrav != null && offMountS == 0

    private fun checkMount(g: DoubleArray, sec: Long) {
        val ref = mountGrav ?: return
        if (angle(g, ref) < SOPORTE_DEG) { if (offMountS == 0) endSent = false; offMountS = 0; return }
        if (++offMountS < 4 || endSent) return
        val now = System.currentTimeMillis()
        // Hubo viaje hace poco (grabando, o anduvo en la última media hora: a veces pausas el Sidekick antes de sacarlo)
        if (!active && now - movingAt > 30 * 60_000L) return
        val stoppedDash = zeroAt > movingAt && now - movingAt > 20_000
        val stoppedVib = motionSec.count { sec - it in 15..60 } < 5   // quieto antes de tomarlo (la mano también vibra)
        if (!stoppedDash && !stoppedVib) return
        endSent = true
        runCatching { onUnmounted?.invoke() }
    }
    @Volatile private var lastBat: Int? = null
    @Volatile private var lastBatAt = 0L
    @Volatile private var lastOdo: Int? = null
    @Volatile private var batCandidate: Int? = null
    /** Al terminar la grabación con una batería leída: (%, hora de la lectura, ODO). */
    @Volatile var onTripBattery: ((Int, Long, Int?) -> Unit)? = null
    @Volatile var onDepartureBattery: ((Int, Long, Int?) -> Unit)? = null
    /** Batería del tablero durante el viaje (o null + true: "--", bajo 10 %). */
    @Volatile var onLiveBattery: ((Int?, Boolean) -> Unit)? = null
    /** Mensaje del tablero que importa (clave de [Vision.MESSAGES]). */
    @Volatile var onDashMessage: ((String) -> Unit)? = null
    /** Auto Hold no activado al partir: el aviso al Moto. */
    @Volatile var onAutoHold: ((String) -> Unit)? = null
    private var liveSent: Int? = null; private var liveSentAt = 0L; private var lowSeen = 0
    private val msgSentAt = HashMap<String, Long>()
    private var lastMsg: String? = null
    @Volatile private var sentDeparture = false

    /** Hasta cuándo una vibración suelta no empieza a grabar (tras un viaje falso). */
    @Volatile private var quietUntil = 0L

    /** El viaje ya se confirmó como real (leyó el tablero o el auto anduvo de verdad): no se revisa más. */
    @Volatile private var confirmed = false

    /** Segundos con vibración en el último minuto. */
    private fun motionLastMinute(): Int { val now = System.currentTimeMillis() / 1000; return motionSec.count { now - it < 60 } }

    /**
     * Viaje falso (7-dic, pedido del usuario: 19 de 26 "viajes" eran fotos negras con el auto estacionado: una puerta,
     * un camión o subirse hacían vibrar el teléfono y grababa 10 min). A los [FALSE_MS]: si no leyó el tablero ni una vez
     * y no hubo vibración de auto andando ([ANDA_S] s del último minuto), se detiene, se borra la carpeta y por
     * [QUIET_MS] hace falta movimiento sostenido para volver a grabar. Si el OCR falla pero el auto anda, no se toca.
     * El "veo el tablero" no sirve aquí: con el encuadre bloqueado de un viaje anterior queda encendido aunque la
     * pantalla esté apagada.
     * Y al final de un viaje real: estacionado, sin vibración ni lectura del tablero por 5 min, se termina (antes seguía
     * 10 min sacando fotos negras).
     */
    private fun falseTrip(): Boolean {
        if (manualOn) return false
        val now = System.currentTimeMillis()
        if (!confirmed) {
            if (Vision.leeAt >= startedAt || motionLastMinute() >= ANDA_S || Senales.anda()) {
                confirmed = true; log("grabador: viaje confirmado (${Senales.resumen()})"); return false
            }
            if (now - startedAt < FALSE_MS) return false
            val d = dir
            log("grabador: viaje falso (${(now - startedAt) / 1000} s sin leer el tablero ni andar): se borra ${d?.name}")
            stop()
            d?.let { runCatching { it.deleteRecursively() } }
            quietUntil = now + QUIET_MS
            lastMotion = 0L
            return true
        }
        if (now - lastMotion > 300_000L && now - Vision.leeAt > 300_000L) {
            log("grabador: estacionado (5 min quieto y sin leer el tablero): termina el viaje")
            stop(); lastMotion = 0L
            // 9-dic (pedido del usuario): el Moto cierra su viaje al mismo tiempo, en silencio (si él también está detenido)
            runCatching { onParked?.invoke() }
            return true
        }
        return false
    }

    @Synchronized fun stop() {
        if (!active) return
        active = false
        val b = lastBat
        if (b != null && lastBatAt > startedAt) runCatching { onTripBattery?.invoke(b, lastBatAt, lastOdo) }
        lastBat = null; batCandidate = null; sentDeparture = false; liveSent = null; lowSeen = 0; AutoHold.reset()
        runCatching { acc?.close() }; acc = null; Senales.sink = null
        log("grabación terminada: $frames fotos en ${dir?.name}")
        cam.setZone(null)
    }

    /** Recorte guardado: qué parte del cuadro ([z], fracciones) y el tamaño del cuadro completo. */
    class Crop(val z: android.graphics.RectF, val fw: Int, val fh: Int)

    /**
     * Guarda el recorte del tablero (con la ráfaga, combinada: [Rafaga]) y lo devuelve (para leerlo y medir el anillo;
     * lo recicla quien llama). Sin tablero, el cuadro completo a media resolución.
     */
    private fun save(jpg: ByteArray, t: Long, burst: Cam.Burst?): Pair<Bitmap, Crop>? {
        val d = dir ?: return null
        frames++
        if (t - lastFull > 60_000) { File(d, "completa_$t.jpg").writeBytes(jpg); lastFull = t }
        val z = cam.zone?.let { Tablero.margin(it, 0.15f) }
        if (z == null) {
            // Sin pantalla encontrada: el cuadro completo a media resolución
            val half = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return null
            File(d, "cuadro_$t.jpg").outputStream().use { half.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            half.recycle(); return null
        }
        fun region(j: ByteArray): Triple<Bitmap, Int, Int>? = runCatching {
            val dec = android.graphics.BitmapRegionDecoder.newInstance(j, 0, j.size, false)!!
            val r = Rect((z.left * dec.width).toInt(), (z.top * dec.height).toInt(), (z.right * dec.width).toInt(), (z.bottom * dec.height).toInt())
            val fw = dec.width; val fh = dec.height
            val b = dec.decodeRegion(r, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
            dec.recycle(); Triple(b, fw, fh)
        }.getOrNull()
        val first = region(jpg) ?: return null
        var crop = first.first
        // 10-dic: solo con recortes de hasta ~1,5 Mpx. El 9-dic, con un encuadre de medio parabrisas (2400×2500), combinar 3
        // arrastraba ~140 MB a la memoria Java y Android cerraba la pantalla (y el grabador) cada ~40 s por "poca memoria"
        if (burst != null && burst.jpgs.size >= 2 && crop.width.toLong() * crop.height <= 1_500_000L) {
            val rest = burst.jpgs.drop(1).mapNotNull { region(it)?.first }.filter { it.width == crop.width && it.height == crop.height }
            if (rest.isNotEmpty()) {
                val t1 = System.currentTimeMillis()
                val res = Rafaga.combinar(listOf(crop) + rest, burst.shortened)
                crop = res.bmp
                if (t - lastBurstLog > 60_000) {
                    lastBurstLog = t
                    log("grabador: ráfaga de ${rest.size + 1} (${if (burst.shortened) "promedio" else "mediana"}, " +
                        String.format(java.util.Locale.US, "%.1f ms ISO %s", burst.expMs ?: 0.0, burst.iso?.toString() ?: "auto") +
                        ", movida ${res.shifts.joinToString(" ") { "${it.first},${it.second}" }} px) en ${System.currentTimeMillis() - t1} ms")
                }
            }
        }
        File(d, "tablero_$t.jpg").outputStream().use { crop.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        return crop to Crop(z, first.second, first.third)
    }
    private var lastBurstLog = 0L
    @Volatile var onRing: ((Anillo.Estimacion) -> Unit)? = null

    /** El anillo en esta foto: a anillo_seg.csv (y su recorte), y al Moto. */
    private fun ring(crop: Bitmap, c: Crop, t: Long, burst: Cam.Burst?) {
        val d = dir ?: return
        val e = Anillo.estimar(crop, c.z, c.fw, c.fh) ?: return
        val extra = listOf(burst?.jpgs?.size ?: 1, burst?.expMs?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "", burst?.iso ?: "").joinToString(",")
        Anillo.guardarSegundo(d, t, e, extra)
        runCatching { onRing?.invoke(e) }
        e.patch.recycle()
    }

    /** Gravedad suavizada (para saber qué eje es la vertical) y giro acumulado por segundo (grados). */
    private val grav = DoubleArray(3)
    private var lastGyroNs = 0L
    private val giroSec = DoubleArray(90)
    private val giroSecAt = LongArray(90)

    /** Giroscopio: giro en torno a la vertical (el auto dobla); ≥ 60° en 90 s en el soporte = el auto anda. */
    private fun onGyro(e: SensorEvent) {
        val ns = e.timestamp
        val dt = if (lastGyroNs == 0L) 0.0 else (ns - lastGyroNs) / 1e9
        lastGyroNs = ns
        if (dt <= 0 || dt > 0.5) return
        val gn = kotlin.math.sqrt(grav[0] * grav[0] + grav[1] * grav[1] + grav[2] * grav[2])
        if (gn < 5) return
        val yaw = (e.values[0] * grav[0] + e.values[1] * grav[1] + e.values[2] * grav[2]) / gn   // rad/s
        if (kotlin.math.abs(yaw) < 0.05) return            // bajo ~3 °/s es ruido o deriva del sensor
        val sec = System.currentTimeMillis() / 1000; val k = (sec % 90).toInt()
        if (giroSecAt[k] != sec) { giroSecAt[k] = sec; giroSec[k] = 0.0 }
        giroSec[k] += Math.toDegrees(kotlin.math.abs(yaw) * dt)
        var sum = 0.0; for (i in 0 until 90) if (sec - giroSecAt[i] < 90) sum += giroSec[i]
        if (sum >= 60 && mountedNow()) Senales.mark(Senales.S.GIRO, "${sum.toInt()}° en 90 s")
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) { onGyro(e); return }
        for (i in 0..2) grav[i] += (e.values[i] - grav[i]) * 0.02
        // Hora de pared del evento (el sensor usa el reloj desde el encendido)
        val t = System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - e.timestamp) / 1_000_000
        val m = kotlin.math.sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())
        if (gAvg < 0) gAvg = m else gAvg += (m - gAvg) * 0.01
        // los primeros 3 s no cuentan (el sensor recién encendido salta)
        if (++samples > 150 && kotlin.math.abs(m - gAvg) > MOTION) {   // vibración o aceleración: el auto se mueve
            lastMotion = System.currentTimeMillis()
            val sec = t / 1000; motionSec[(sec % 60).toInt()] = sec
        }
        val sec = t / 1000
        if (sec != curSec) {
            if (curSum[3] > 0) gravSec[(curSec % 60).toInt()].let { a -> a[0] = curSum[0] / curSum[3]; a[1] = curSum[1] / curSum[3]; a[2] = curSum[2] / curSum[3]; a[3] = curSec.toDouble(); checkMount(a, sec) }
            curSec = sec; curSum.fill(0.0)
        }
        curSum[0] += e.values[0]; curSum[1] += e.values[1]; curSum[2] += e.values[2]; curSum[3] += 1.0
        Encuadre.gravity(e.values[0], e.values[1], e.values[2])
        if (active) runCatching { acc?.write("$t,${e.values[0]},${e.values[1]},${e.values[2]}\n") }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    companion object {
        const val EVERY_MS = 1_000L
        const val BURST = 3
        const val FALSE_MS = 90_000L        // sin ver el tablero en 90 s: viaje falso
        const val QUIET_MS = 30 * 60_000L   // después, 30 min pidiendo movimiento sostenido
        const val STILL_MS = 600_000L      // 10 min quieto = estacionado
        const val MOTION = 0.25            // m/s² sobre la gravedad promedio
        const val MIN_FREE = 5L shl 30        // 5 GB
        const val ANDA_S = 30
        const val TOMADO_DEG = 20.0          // sin posición del soporte: desvío máximo dentro del minuto
        const val SOPORTE_DEG = 40.0         // 2-dic: manejando ≤ 26° de la posición del soporte; en la mano 61–135°              // segundos con vibración en el último minuto para decir que el auto anda
        @Volatile private var running: Recorder? = null
    }
}
