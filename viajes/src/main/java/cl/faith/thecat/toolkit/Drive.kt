package cl.faith.thecat.toolkit

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Modo manejo en el Moto: si sube o baja y la pendiente, en pantalla y ventanita flotante
 * (con la montañita de 500 m atrás y 4 km adelante). Sin consejos: la voz solo avisa la calibración y
 * "Máximo 50" al pasarse del límite de la calle (OpenStreetMap).
 *
 * - Se activa a mano (pantalla de manejo) o solo: con el GPS pasivo (los fixes que piden Uber o Maps, sin gasto
 *   extra) y la red cada 1 min, si el teléfono va a más de ~20 km/h.
 * - Se apaga solo tras 10 min detenido (el viaje se da por terminado a los 3 min).
 * - Vive dentro de ReceiverService (servicio en primer plano), que lo inicia con [init].
 */
object Drive {
    private const val TAG = "Drive"
    private const val AUTO_STOP_MS = 10 * 60_000L
    /** En casa el viaje termina tras 2 min detenido (el dongle de Android Auto queda encendido y no avisa). */
    private const val HOME_STOP_MS = 2 * 60_000L
    private const val HOME_RADIUS_M = 150.0
    private const val LEFT_HOME_M = 300.0
    private val OVERPASS = listOf("https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter")

    @Volatile var active = false; private set
    @Volatile var state: DriveState? = null; private set
    /** Pantalla de manejo abierta (la burbuja se oculta). */
    @Volatile var screenVisible = false
    /** Último envío a ABRP: true bien, false falló, null aún no se envía (o falta clave/token). */
    @Volatile var abrpOk: Boolean? = null; private set
    /** Montañita para la ventanita: (x m, altura m), el auto en x = 0; null si no hay mapa de esa zona. */
    @Volatile var horizon: List<Pair<Double, Double>>? = null; private set
    /** Por qué no hay montañita, para mostrarlo en la ventanita. */
    @Volatile var horizonReason = "esperando GPS"; private set
    /** Velocidades sugeridas para la franja bajo la montañita ([SpeedHints]); vacío fuera de ruta. */
    @Volatile var hints: List<SpeedHints.Hint> = emptyList(); private set
    private var lastSlowMs = 0L
    /** Números fijos de la franja (ver [HintLock]) y metros del viaje donde se armó la montañita actual. */
    private val hintLock = Cinta()
    /** Caminos que sueles recorrer ([KnownRoutes]); null hasta que se cargan. */
    @Volatile private var known: KnownRoutes? = null
    private val knownWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun knownDir() = app.getExternalFilesDir(null) ?: app.filesDir

    /** Tramos guardados de los caminos recorridos ([Tramos]); se leen y escriben en [knownWorker]. */
    @Volatile private var tramos: List<Tramos.Stored> = emptyList()
    /** Máxima a lo largo del camino que viene (distancia → km/h), armada junto con la montañita. */
    @Volatile private var aheadLimits: List<Pair<Double, Int?>> = emptyList()

    private fun loadKnown() = knownWorker.execute {
        runCatching { tramos = Tramos.load(File(knownDir(), Tramos.FILE)) }
        runCatching {
            val k = KnownRoutes()
            k.load(File(knownDir(), KnownRoutes.HISTORY)); k.load(File(knownDir(), KnownRoutes.OWN))
            known = k.takeIf { it.size > 0 }
            Events.add("caminos conocidos: ${k.size} cuadritos")
        }.onFailure { Log.w(TAG, "caminos conocidos: ${it.message}") }
    }

    /** Al terminar un viaje: su recorrido se suma a los caminos propios (y a los que ya están cargados). */
    private fun learnRoute(f: File?) {
        if (f == null) return
        knownWorker.execute {
            runCatching {
                val pts = f.readLines().mapNotNull { line ->
                    val c = line.split(',')
                    val la = c.getOrNull(1)?.toDoubleOrNull(); val lo = c.getOrNull(2)?.toDoubleOrNull()
                    val acc = c.getOrNull(5)?.toDoubleOrNull()
                    if (la == null || lo == null || (acc != null && acc > 30)) null else la to lo
                }
                if (pts.size < 30) return@runCatching
                val own = KnownRoutes().apply { load(File(knownDir(), KnownRoutes.OWN)); addTrack(pts) }
                own.save(File(knownDir(), KnownRoutes.OWN))
                // Instancia nueva (la actual la está leyendo la montañita en otro hilo)
                known = KnownRoutes().apply { load(File(knownDir(), KnownRoutes.HISTORY)); load(File(knownDir(), KnownRoutes.OWN)) }
            }.onFailure { Log.w(TAG, "aprender camino: ${it.message}") }
            // 12-dic: tramos fijos de las velocidades sugeridas (bordes por pendiente y máxima, con coordenadas)
            runCatching {
                val track = f.readLines().drop(1).mapNotNull { line ->
                    val c = line.split(',')
                    val la = c.getOrNull(1)?.toDoubleOrNull(); val lo = c.getOrNull(2)?.toDoubleOrNull()
                    val acc = c.getOrNull(5)?.toDoubleOrNull()
                    if (la == null || lo == null || (acc != null && acc > 30)) null else Triple(la, lo, c.getOrNull(21)?.toDoubleOrNull()?.toInt())
                }
                val dm = dem ?: Dem(demDir(app))
                val store = Tramos.load(File(knownDir(), Tramos.FILE))
                val (nuevos, repetidos) = Tramos.learn(store, track, { la, lo -> dm.elevation(la, lo) }, System.currentTimeMillis())
                if (nuevos + repetidos > 0) {
                    Tramos.save(File(knownDir(), Tramos.FILE), store); tramos = store.toList()
                    Events.add("tramos de velocidad: $nuevos nuevos, $repetidos repetidos (${store.count { it.n >= Tramos.FREQUENT }} frecuentes)")
                }
            }.onFailure { Log.w(TAG, "aprender tramos: ${it.message}") }
        }
    }
    @Volatile private var horizonOdoM = 0.0
    var listener: (() -> Unit)? = null           // pantalla de manejo
    var onTrip: ((JSONObject) -> Unit)? = null   // resumen del viaje (lo guarda el servicio)

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private var engine: DriveEngine? = null
    private var tts: TextToSpeech? = null
    private var bubble: Bubble? = null
    private var bumpsWin: ResaltosFlotante? = null
    /** Barrita del Sidekick y botón de modo: mientras haya viaje, con o sin ventanita (8-dic, pedido del usuario). */
    private var camBar: CamBar? = null
    /** Segundos del anillo en cada % y puntos GPS pendientes de guardar, del viaje [ringTripId] (8-dic). */
    private val ringHist = Anillo.Hist()
    private val routeBuf = StringBuilder()
    private var ringTripId = 0L
    /** Id del viaje en curso (0 sin viaje). */
    val currentTripId get() = engine?.tripId ?: 0L
    private var lastRouteFix = 0L
    private var modoBtn: ModoBoton? = null
    private var recorder: TripRecorder? = null
    private var location: Location? = null
    /** Velocidad del GPS del viaje (km/h), null sin viaje o sin dato reciente. */
    fun velocidadKmh(): Double? = location?.takeIf { active && it.hasSpeed() && System.currentTimeMillis() - it.time < 5_000 }?.let { it.speed * 3.6 }
    private var pressureAlt: Double? = null
    /** Presión del barómetro (hPa), para el registro del viaje (7-dic). */
    @Volatile private var pressureHpa: Float? = null
    private var lastSaved = 0L
    private var savedEnd = false
    private var lastMovingMs = 0L
    /** En este viaje ya te alejaste de la casa (para no terminarlo mientras sales). */
    private var leftHome = false
    private var tripStartWall = 0L
    /** Cuándo terminó el último viaje (para no reabrirlo con la señal del teléfono del auto). */
    private var lastStopWall = 0L
    /** Dónde quedó detenido el auto (para notar que te alejas caminando). */
    private var stopPoint: Location? = null
    private var walkSinceMs = 0L
    private var manual = false
    private var lastNetFix: Location? = null

    fun prefs(c: Context) = c.getSharedPreferences("manejo", Context.MODE_PRIVATE)
    fun voice(c: Context) = prefs(c).getBoolean("voz", true)
    fun bubbleOn(c: Context) = prefs(c).getBoolean("burbuja", !Edition.amigos)
    fun autoOn(c: Context) = !Edition.amigos && prefs(c).getBoolean("auto", true)
    /** Pantalla siempre encendida durante el viaje. */
    fun awakeOn(c: Context) = prefs(c).getBoolean("pantalla", true)
    fun setAwake(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("pantalla", on).apply()
        KeepAwake.set(c.applicationContext, active && on)
    }

    fun hasLocation(c: Context) = c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun hasBackgroundLocation(c: Context) =
        c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Lo llama ReceiverService al crearse: queda atento para activarse solo. */
    fun init(c: Context) {
        app = c.applicationContext
        Events.init(app)
        loadKnown()
        watchForDriving()
        CarLink.watch(app) { on -> main.post { onCarLink(on) } }
        main.post { runCatching { FotoBoton.restore(app) } }   // 9-dic: el botón flotante de fotos, si estaba puesto
    }

    /** Te desconectaste de Android Auto en este viaje: se termina apenas el auto esté detenido. */
    private var carGone = false
    /** % estimado al empezar el viaje (para sugerir el de llegada) y último resumen guardado. */
    private var startSoc: Double? = null

    /** % leído en el tablero al empezar (edición amigos): reemplaza la estimación. */
    fun setStartSoc(soc: Int) { startSoc = soc.toDouble(); startSource = "lectura"; sidekickStart = true }
    /** Ya llegó el % de salida del Sidekick en este viaje (por internet o por Bluetooth): no se vuelve a tomar. */
    @Volatile var sidekickStart = false; private set

    // ---------- Batería en vivo (lecturas del Sidekick) y estimación bajo 10 % ----------
    /** Última batería leída en el tablero durante el viaje y en qué km del viaje; bajo 10 % el tablero muestra "--". */
    @Volatile private var dashSoc: Double? = null
    /** Última lectura aceptada del tablero, para el registro por segundo (7-dic: carga_pct salía siempre vacía). */
    @Volatile private var readSoc: Int? = null
    @Volatile private var readSocAt = 0L
    /** La última lectura del tablero es de hace menos de 2 min: el % del viaje es un dato, no una estimación. */
    val lecturaReciente get() = readSoc != null && System.currentTimeMillis() - readSocAt < 120_000
    /** Última lectura real del tablero en este viaje, o la de salida si vino del Sidekick; bajo 10 % ("--"), -1. */
    fun lecturaViaje(): Double? = if (below10) -1.0 else readSoc?.toDouble() ?: startSoc?.takeIf { sidekickStart }
    @Volatile private var doubtSoc: Int? = null
    /** Hay una lectura del tablero en duda (no cuadra con la anterior): la barrita la muestra en rojo hasta confirmarla. */
    val dudando get() = doubtSoc != null
    private var doubtAt = 0L
    private var dashKm = 0.0
    @Volatile var below10 = false; private set
    private var lowSpoken = 100

    /** El Sidekick leyó la batería ([soc]) o vio "--" ([low]: bajo 10 %). */
    fun onDashBattery(soc: Int?, low: Boolean) = main.post {
        if (!active) return@post
        val km = engine?.trip?.km() ?: 0.0
        // 7-dic: segunda revisión (la primera es la del Sidekick). 17-dic (pedido del usuario: la barrita quedó en 100 con el
        // tablero en 84; la batería bajaba normal pero el Sidekick no la vio un rato): se compara con la última lectura
        // aceptada y los km hechos desde ella, no con una estimación de consumo. Es posible si no subió más de 3 puntos
        // y no bajó más de lo que gastaría el auto a 300 Wh/km (muy holgado) + 3. Lo que no cuadra queda en duda hasta que
        // otra lectura parecida (±2) lo confirme, sin plazo
        val ref = readSoc?.toDouble() ?: startSoc
        if (soc != null && soc in 10..100 && ref != null && !below10) {
            val desde = km - (if (readSoc != null) dashKm else 0.0)
            val maxBaja = desde.coerceAtLeast(0.0) * 300.0 / (Charger.BATTERY_KWH * 10) + 3
            if (soc > ref + 3 || soc < ref - maxBaja) {
                val d = doubtSoc
                if (d == null || kotlin.math.abs(soc - d) > 2) {
                    doubtSoc = soc; doubtAt = System.currentTimeMillis()
                    Events.add("tablero $soc %% dudoso (última lectura %.0f %% hace %.1f km): espero otra lectura".format(ref, desde))
                    return@post
                }
                Events.add("tablero $soc %% confirmado por una segunda lectura")
            }
        }
        doubtSoc = null
        if (soc != null && soc in 10..100) { dashSoc = soc.toDouble(); dashKm = km; below10 = false; lowSpoken = 100
            readSoc = soc; readSocAt = System.currentTimeMillis()
            prefs(app).edit().putInt("sidekick_soc", soc).putLong("sidekick_ms", System.currentTimeMillis()).apply() }
        else if (low && !below10) {
            // Recién pasó bajo 10 %: se parte de 9,5 y se descuenta según lo que se maneja
            below10 = true; dashSoc = 9.5; dashKm = km
            Events.add("batería bajo 10 % (el tablero muestra --): se estima según la conducción")
        }
    }

    private fun whKmNow(): Double = lastTrip?.optDouble("wh_km", Double.NaN)?.takeIf { it in 50.0..400.0 }
        ?: runCatching { LearnedConsumption(prefs(app)).whPerKm() }.getOrNull() ?: 130.0

    /** Batería estimada ahora: la última lectura del tablero (o la de salida) menos lo gastado desde entonces. */
    fun liveSoc(): Double? {
        val a = dashSoc ?: startSoc ?: return null
        val km = engine?.trip?.km() ?: return a
        val s = a - (km - dashKm) * whKmNow() / (Charger.BATTERY_KWH * 10)
        return if (below10) s.coerceIn(0.0, 9.9) else s.coerceIn(0.0, 100.0)
    }

    /** Pedido del usuario (2-dic): cuando el tablero ya no muestra la batería, el Moto la dice (9, 7, 5, 3, 1 %) con los km que quedan. */
    private fun lowBatteryTick() {
        if (!below10) return
        val s = liveSoc() ?: return
        val step = listOf(9, 7, 5, 3, 1).firstOrNull { s < it + 1 && it < lowSpoken } ?: return
        lowSpoken = step
        val km = (s / 100 * Charger.BATTERY_KWH * 1000 / whKmNow()).toInt()
        val txt = "Batería cerca de $step por ciento, unos $km kilómetros."
        Events.add("aviso: $txt"); speak(txt)
    }

    /** Segundos sobre el límite del mapa, por cuánto (para la nota del viaje). Ignora picos de menos de 4 s. */
    class OverLimit {
        var withLimit = 0; var over = 0; var o10 = 0; var o20 = 0; private var run = 0
        fun feed(kmh: Double, limit: Int) {
            if (kmh < 5) { run = 0; return }
            withLimit++
            val d = kmh - limit
            if (d > 2) { run++; if (run >= 4) { over++; if (d > 10) o10++; if (d > 20) o20++ } } else run = 0
        }
        fun toJson() = JSONObject().put("seg_con_limite", withLimit).put("seg_sobre", over).put("seg_sobre_10", o10).put("seg_sobre_20", o20)
    }
    private var overLimit = OverLimit()
    /** Hora (reloj) en que partió el viaje en curso. */
    val startedAt get() = tripStartWall
    /** Cuánto lleva detenido el viaje en curso (ms; 0 si no hay viaje). */
    fun stoppedMs(): Long = if (active) SystemClock.elapsedRealtime() - lastMovingMs else 0L
    private const val SIDEKICK_WAIT_MS = 12 * 60_000L
    /** De dónde salió el % de salida: "lectura", "carga fuera", "lectura + cargador" o "estimado". */
    private var startSource = "estimado"
    /** Id del último viaje guardado (para anotarle el % de llegada). */
    val lastTripId: Long? get() = lastTrip?.optLong("id")
    private var startLoc: Location? = null
    private var lastTrip: JSONObject? = null
    private var carSeen = false

    // ------------------------------------------------------------ viento y temperatura
    /** Último clima consultado (null hasta la primera respuesta). */
    @Volatile var wx: Wx? = null; private set
    private var wxTrip = WxTrip()
    /** Bencina que habría gastado un Kia Morning en este mismo viaje (balance: ahorro vs bencina). */
    private var morning = Gasoline.Meter()
    /** Muestras del viaje para los tips del correo semanal (energía según la velocidad en cada tramo largo). */
    private var tipTracker = TripTips.Tracker()
    /** Peajes al pasar por cada plaza (en vivo). */
    private var tolls = Tolls.Live()
    /** Plaza → cuándo se avisó por voz que venía (un aviso por pasada). */
    private val tollWarned = HashMap<String, Long>()
    private var wxBusy = false
    private var wxAt: Location? = null
    private var wxLastLoc: Location? = null
    private val wxWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Última posición GPS (de menos de 30 s) o null. */
    fun lastFix(): Location? = location?.takeIf { System.currentTimeMillis() - it.time < 30_000 }

    /** Rumbo actual si vas andando. */
    fun headingNow(): Double? = location?.takeIf { it.hasBearing() && it.hasSpeed() && it.speed > 2f &&
        System.currentTimeMillis() - it.time < 10_000 }?.bearing?.toDouble()

    private fun updateWeather(loc: Location?, wall: Long) {
        loc ?: return
        // Distancia recorrida desde el segundo anterior, para los promedios del viaje
        wx?.let { w ->
            val prev = wxLastLoc
            if (prev != null) {
                val m = prev.distanceTo(loc).toDouble()
                if (m in 0.5..200.0) wxTrip.add(w, m, loc.takeIf { it.hasBearing() && it.hasSpeed() && it.speed > 2f }?.bearing?.toDouble())
            }
        }
        wxLastLoc = loc
        val w = wx; val at = wxAt
        val due = w == null || wall - w.tMs > Weather.REFRESH_MS || (at != null && at.distanceTo(loc) > Weather.REFRESH_KM * 1000)
        if (!due || wxBusy) return
        if (w == null && at != null && wall - at.time < 60_000) return   // falló hace poco: esperar un minuto
        wxBusy = true; wxAt = Location(loc).apply { time = wall }
        wxWorker.execute {
            val r = Weather.fetch(loc.latitude, loc.longitude)
            main.post {
                wxBusy = false
                if (r != null) { if (wx == null) Events.add("clima: ${r.text()}"); wx = r }
            }
        }
    }

    /** Inicio silencioso por Android Auto (con el Sidekick en el auto): aceptado al cumplirse el plazo. */
    private val silentStart = Runnable {
        if (active || CarLink.connected != true) return@Runnable
        Events.add("viaje iniciado por Android Auto (aceptado solo)")
        start(app, manual = false)
    }

    private fun onCarLink(on: Boolean) {
        if (on) {
            TripEndPrompt.dismissAsGlitch()
            if (active) { carSeen = true; carGone = false; Events.add("Android Auto conectado: el viaje sigue"); return }
            // Subiste al auto: Android Auto conectado → preguntar 15 s si empieza el viaje (si no contestas, empieza)
            if (!autoOn(app)) { Events.add("Android Auto conectado: Automático apagado, no se pregunta"); return }
            // 9-dic (pedido del usuario): con el Sidekick en el auto no se pregunta nada; el viaje se da por aceptado
            // en silencio al cumplirse el mismo plazo (si Android Auto no se desconecta antes)
            if (CarPhoneWatch.sidekickNear(app)) {
                Events.add("Android Auto conectado: el viaje empieza solo en ${TripEndPrompt.SECONDS} s (Sidekick en el auto, sin preguntar)")
                main.removeCallbacks(silentStart); main.postDelayed(silentStart, TripEndPrompt.SECONDS * 1000L)
                return
            }
            Events.add("Android Auto conectado: ¿empieza el viaje?")
            TripEndPrompt.showStart(app) {
                if (active) return@showStart
                Events.add("viaje iniciado por Android Auto")
                start(app, manual = false)
                if (!active) Events.add("el viaje no pudo empezar (¿falta el permiso de ubicación?)")
            }
            return
        }
        TripEndPrompt.cancelStart(); main.removeCallbacks(silentStart)
        if (!active) return
        if (!carSeen) { Events.add("Android Auto desconectado (no estaba conectado en este viaje)"); return }
        // El dongle no es confiable: la desconexión sola no termina el viaje; cuenta junto con estar detenido
        // o alejarse caminando (ver endReason)
        Events.add("Android Auto desconectado: termina si quedas 1 min detenido o te alejas caminando")
    }


    // ------------------------------------------------------------ activación automática

    /**
     * El teléfono del auto dice por Bluetooth que el auto anda (vibración sostenida o velocidad en el tablero): la señal
     * más segura, porque además confirma que el Moto va en el JAC. Si el cargador dice que el auto está enchufado, no.
     */
    fun onCarPhoneMoving(c: Context) {
        if (!::app.isInitialized) app = c.applicationContext
        main.post {
            if (active || !autoOn(app)) return@post
            // Recién terminado un viaje el teléfono del auto aún puede decir que anda (estacionarse vibra): 3 min sin caso
            if (System.currentTimeMillis() - lastStopWall < 3 * 60_000L) return@post
            val st = Charger.last?.takeIf { it.fresh() }
            if (st != null && st.state != "charger_free") { Events.add("el teléfono del auto siente movimiento, pero el auto está enchufado: no empieza"); return@post }
            endConfirm(null); TripEndPrompt.cancelStart()
            Events.add("viaje iniciado: el teléfono del auto siente que el auto anda")
            start(app, manual = false)
            if (!active) Events.add("el viaje no pudo empezar (¿falta el permiso de ubicación?)")
        }
    }

    private var hintAt = 0L
    /**
     * 9-dic (detección del viaje centrada en el Sidekick): manejando, si el Sidekick está cerca y no dice que el auto
     * anda ni lee el tablero, se le manda en silencio la pista "maneja" (cada 90 s): con eso empieza a grabar aunque
     * no vea el tablero ni sienta la vibración. Sin aviso en pantalla, ni aquí ni allá.
     */
    private fun hintSidekick(wall: Long) {
        if (Edition.amigos || wall - hintAt < 90_000L || !CarPhoneWatch.sidekickNear(app)) return
        val b = CarPhoneWatch.lastSeen(app)
        if (b != null && wall - b.optLong("ts") < 60_000L && (b.optBoolean("anda") || b.optBoolean("lee"))) return
        hintAt = wall
        Thread { runCatching { Vigilancia.order(app, "camsenal", JSONObject().put("arg", "maneja")) } }.apply { isDaemon = true }.start()
    }

    private var noCarLoggedAt = 0L
    /**
     * 3-dic (en una micro con los dos teléfonos): el GPS dice que vas rápido, pero el Sidekick se vio por Bluetooth hace
     * < 3 min y no ve el tablero ni siente el auto andar: no es el auto, no empieza viaje. (Android Auto y el propio
     * Sidekick siguen empezándolo como siempre.)
     */
    private fun sidekickSaysNoCar(): Boolean {
        val b = CarPhoneWatch.lastSeen(app) ?: return false
        if (System.currentTimeMillis() - b.optLong("ts") > 3 * 60_000L) return false
        if (b.optBoolean("tablero") || b.optBoolean("anda") || b.optBoolean("lee")) return false
        if (System.currentTimeMillis() - noCarLoggedAt > 10 * 60_000L) {
            noCarLoggedAt = System.currentTimeMillis()
            Events.add("el GPS dice que vas rápido, pero el Sidekick no ve el tablero: no es el auto, no empieza viaje")
        }
        return true
    }

    private val watchListener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            if (active || !autoOn(app)) return
            val fast = when {
                l.hasSpeed() && l.provider == LocationManager.GPS_PROVIDER -> l.speed > 5.5f
                l.provider == LocationManager.NETWORK_PROVIDER -> {
                    val prev = lastNetFix
                    lastNetFix = l
                    prev != null && l.accuracy < 150 && prev.accuracy < 150 &&
                        l.distanceTo(prev) / ((l.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1e9).coerceAtLeast(1.0) > 6.0 &&
                        l.distanceTo(prev) > 300
                }
                else -> false
            }
            if (!fast) return
            if (sidekickSaysNoCar()) return
            if (l.provider == LocationManager.GPS_PROVIDER) {
                Log.i(TAG, "manejo detectado (gps)"); Events.add("manejo detectado por GPS"); start(app, manual = false)
            } else confirmWithGps()
        }
        @Deprecated("Android < 10") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    // La ubicación por Wi-Fi/antenas salta cientos de metros estando quieto: solo es una sospecha.
    // Se prende el GPS hasta 2 min y el viaje empieza solo si el GPS confirma velocidad de auto.
    private var confirming = false
    private val confirmListener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            if (active) { endConfirm(null); return }
            if (l.hasSpeed() && l.speed > 5.5f && l.accuracy < 50) {
                if (sidekickSaysNoCar()) { endConfirm(null); return }
                endConfirm("manejo confirmado por GPS (%.0f km/h)".format(l.speed * 3.6))
                start(app, manual = false)
            }
        }
        @Deprecated("Android < 10") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }
    private val confirmTimeout = Runnable { endConfirm("salto de ubicación por red descartado: el GPS no vio movimiento") }

    @Suppress("MissingPermission")
    private fun confirmWithGps() {
        if (confirming) return
        confirming = true
        Events.add("posible manejo (ubicación por red): confirmando con GPS…")
        val lm = app.getSystemService(LocationManager::class.java)
        if (runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, confirmListener, main.looper) }.isFailure)
            return endConfirm("no se pudo prender el GPS para confirmar")
        main.postDelayed(confirmTimeout, 120_000L)
    }

    private fun endConfirm(msg: String?) {
        if (!confirming) return
        confirming = false
        main.removeCallbacks(confirmTimeout)
        app.getSystemService(LocationManager::class.java).removeUpdates(confirmListener)
        lastNetFix = null
        msg?.let { Log.i(TAG, it); Events.add(it) }
    }

    @Suppress("MissingPermission")
    fun watchForDriving() {
        if (!::app.isInitialized || !hasLocation(app)) return
        val lm = app.getSystemService(LocationManager::class.java)
        lm.removeUpdates(watchListener)
        if (!autoOn(app)) { endConfirm(null); return }
        runCatching { lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 0L, 0f, watchListener, main.looper) }
        runCatching { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 60_000L, 0f, watchListener, main.looper) }
    }

    // ------------------------------------------------------------ inicio y fin

    @Suppress("MissingPermission")
    fun start(c: Context, manual: Boolean) {
        if (!::app.isInitialized) app = c.applicationContext
        if (active || !hasLocation(app)) return
        active = true
        this.manual = manual
        val p = prefs(app)
        engine = DriveEngine(decodeVec(p.getString("up", null)), decodeVec(p.getString("forward", null)),
            p.getFloat("bias", 0f).toDouble(), p.getInt("bias_n", 0), splitOnLongStop = !Edition.amigos)
        savedEnd = false
        carSeen = CarLink.connected == true; carGone = false
        wx = null; wxTrip = WxTrip(); wxAt = null; wxLastLoc = null; morning = Gasoline.Meter(); tipTracker = TripTips.Tracker(); tolls = Tolls.Live(Tolls.hasTag(app))
        dashSoc = null; readSoc = null; dashKm = 0.0; below10 = false; lowSpoken = 100; overLimit = OverLimit()
        val ext = Charger.endExternal(app)
        startSoc = ext ?: Charger.ensureEstimate(app).let { Charger.estimatedSoc }; lastTrip = null; startLoc = null
        startSource = if (ext != null) "carga fuera" else Charger.estimateSource(app)
        // Sugerencia (no obligatoria): leer el % del tablero al salir; si no, queda la estimación
        // (con el Sidekick en el auto no se pregunta: manda su primera lectura del tablero)
        if (!Edition.amigos && !CarPhoneWatch.sidekickNear(app)) startSoc?.let { ArrivalPanel.showDeparture(app, Math.round(it).toInt()) }
        lastMovingMs = SystemClock.elapsedRealtime()
        sidekickStart = false
        leftHome = false; tripStartWall = System.currentTimeMillis(); stopPoint = null; walkSinceMs = 0L
        val dir = app.getExternalFilesDir(null) ?: app.filesDir
        recorder = TripRecorder(File(dir, "viajes_moto"))
        val lm = app.getSystemService(LocationManager::class.java)
        runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, gpsListener, main.looper) }
        val sm = app.getSystemService(SensorManager::class.java)
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(sensors, it, SensorManager.SENSOR_DELAY_GAME, main) }
        sm.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let { sm.registerListener(sensors, it, SensorManager.SENSOR_DELAY_NORMAL, main) }
        // 15-dic: señal cruda a ~100 Hz para la forma de los resaltos, en paquetes de 0,5 s (casi no despierta al procesador)
        ResaltoSenal.orient = { engine?.estimator?.up to engine?.estimator?.forward }
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(raw, it, 10_000, 500_000, main) }
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(raw, it, 10_000, 500_000, main) }
        if (voice(app)) initTts()
        main.post(tick)
        Log.i(TAG, "inicio (manual=$manual)")
        Events.add("viaje empezó (${if (manual) "a mano" else "automático"})")
        if (!Edition.amigos) XiaoSensores.usar(app, "viaje", true)   // 10-dic: sensores y proximidad de la XIAO
        notifyListeners()
    }

    fun stop(c: Context) {
        if (!active) return
        Resaltos.stopTrip()
        XiaoSensores.usar(app, "viaje", false)
        saveTrip(ended = true)
        // 3-dic (llegó a Santiago y la pila decía 99 %): si en el viaje llegó alguna lectura del tablero del Sidekick, la
        // llegada es esa lectura menos lo andado desde entonces, al tiro. Si después llega su lectura final, la reemplaza.
        if (dashSoc != null && !Edition.amigos) lastTrip?.let { t ->
            liveSoc()?.let { v ->
                val pct = Math.round(v).toInt()
                val km = (engine?.trip?.km() ?: dashKm) - dashKm
                Charger.setArrival(app, pct, t.optLong("id"))
                Events.add("llegada: $pct %% según la última lectura del Sidekick (%.0f %% a %.1f km del final)".format(dashSoc, km))
            }
        }
        // Al bajarte: panel para indicar con cuánto llegó el auto
        // (si ya leíste el % hace poco, por ejemplo antes de bajarte, no se vuelve a preguntar)
        lastTrip?.takeIf { !Edition.amigos && it.optDouble("km", 0.0) >= 0.5 && !Charger.readRecently(app) }?.let { t ->
            val s = Arrival.suggest(startSoc, t.optDouble("km"), t.optDouble("wh_km", 130.0), Charger.lastConfirmed(app))
            val c = app
            // Con el Sidekick en el auto, su lectura del tablero llega sola al terminar: el panel solo si no llegó (dudas)
            if (CarPhoneWatch.sidekickNear(c)) main.postDelayed({
                if (!Charger.readRecently(c)) { Events.add("sin lectura del Sidekick: se pregunta el % de llegada"); ArrivalPanel.show(c, s, t.optLong("id")) }
            }, SIDEKICK_WAIT_MS)
            else ArrivalPanel.show(app, s, t.optLong("id"))
        }
        active = false
        main.removeCallbacks(tick)
        app.getSystemService(LocationManager::class.java).removeUpdates(gpsListener)
        app.getSystemService(SensorManager::class.java).unregisterListener(sensors)
        app.getSystemService(SensorManager::class.java).unregisterListener(raw); ResaltoSenal.flush(app)
        val recFile = recorder?.currentFile
        recorder?.close(); recorder = null
        learnRoute(recFile)
        CloudSync.subirRegistro(app, recFile)
        bubble?.hide(); camBar?.hide(); bumpsWin?.hide(); modoBtn?.hide()
        flushRoute(); ringTripId = 0L; ringHist.clear()
        KeepAwake.set(app, false)
        tts?.shutdown(); tts = null
        saveCalibration()
        engine = null
        state = null
        horizon = null; hints = emptyList(); hintLock.clear(); horizonOdoM = 0.0; horizonGapM = null; horizonReason = "esperando GPS"; lastAhead = emptyList(); recent.clear(); abrpOk = null
        lastStopWall = System.currentTimeMillis()
        Log.i(TAG, "fin")
        Events.add("viaje terminó")
        notifyListeners()
        // Si el viaje no dejó % de llegada, la última lectura del Sidekick pasa a ser el % de todos (10-dic)
        main.postDelayed({ Thread { runCatching { Vigilancia.autoSyncFromSidekick(app) } }.start() }, 30_000)
    }

    fun recalibrate() { engine?.recalibrate(); saveCalibration() }

    // ------------------------------------------------------------ sensores

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            location = l
            if (startLoc == null && l.accuracy < 50) startLoc = l
            val alt = pressureAlt ?: l.takeIf { it.hasAltitude() && (!it.hasVerticalAccuracy() || it.verticalAccuracyMeters < 20) }?.altitude
            engine?.onLocation(l.elapsedRealtimeNanos / 1_000_000, l.takeIf { it.hasSpeed() }?.speed?.toDouble(), alt,
                l.latitude, l.longitude, l.takeIf { it.hasBearing() }?.bearing?.toDouble())
            remember(l)
            updateRoads(l)
        }
        @Deprecated("Android < 10") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    private val raw = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val t = e.timestamp / 1_000_000
            when (e.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> ResaltoSenal.accel(t, e.values[0], e.values[1], e.values[2])
                Sensor.TYPE_GYROSCOPE -> ResaltoSenal.gyro(t, e.values[0], e.values[1], e.values[2])
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
    private var lastAccelMs = 0L

    private val sensors = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    val t = e.timestamp / 1_000_000
                    // Con la señal cruda a 100 Hz el sensor puede entregar más seguido: aquí se sigue a ~50 Hz como antes
                    if (t - lastAccelMs < 15) return
                    lastAccelMs = t
                    engine?.onAccel(t, vec(e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble()))
                    // Resaltos (10-dic): los dos golpes de los ejes
                    runCatching { Resaltos.onAccel(app, t, e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble(), engine?.speedNow(t), location) }
                }
                Sensor.TYPE_PRESSURE -> { pressureHpa = e.values[0]; pressureAlt = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, e.values[0]).toDouble() }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    // ------------------------------------------------------------ calles (OpenStreetMap): límite y camino que viene

    private val roads = SpeedLimits()
    private val roadWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val pendingTiles = java.util.Collections.synchronizedSet(HashSet<String>())
    private val failedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var lastAhead: List<Triple<Double, Double, Double>> = emptyList()

    private fun updateRoads(l: Location) {
        val e = engine ?: return
        for (key in SpeedLimits.neighborKeys(l.latitude, l.longitude)) ensureTile(key)
        val bearing = l.takeIf { it.hasBearing() && it.hasSpeed() && it.speed > 2f }?.bearing?.toDouble()
        e.limit = roads.limitAt(l.latitude, l.longitude, bearing)
        prefetchDem(l, bearing)
        updateHorizon(l, bearing)
    }

    /** Pide por adelantado las alturas que faltan alrededor y por delante. */
    private fun prefetchDem(l: Location, bearing: Double?) {
        val f = demFetch ?: DemFetch(demDir(app)).also { demFetch = it }
        val p = demPrefetch ?: DemPrefetch(f) { dem?.forgetMissing(); main.post { lastHorizonMs = 0L } }.also { demPrefetch = it }
        p.update(l.latitude, l.longitude, bearing, System.currentTimeMillis())
    }

    /** Texto para un bloque sin alturas: bajándose o no hay datos. */
    private fun missingText(key: String): String = when {
        demFetch?.isSea(key) == true -> "no hay datos de altura"
        demPrefetch?.downloading(key) == true -> "bajando alturas…"
        else -> "sin datos de altura" + (demPrefetch?.lastError?.let { " (sin conexión)" } ?: "")
    }

    // ------------------------------------------------------------ montañita (mapa de alturas)

    private var dem: Dem? = null
    private var demPrefetch: DemPrefetch? = null
    private var demFetch: DemFetch? = null
    /** Desde dónde (m adelante) falta la altura en la montañita, y qué decir ahí; null si no falta. */
    @Volatile var horizonGapM: Double? = null; private set
    @Volatile var horizonGapText = ""; private set
    private var lastHorizonMs = 0L
    private val horizonWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** Recorrido reciente (distancia acumulada m, lat, lon) para los 500 m de atrás. */
    private val recent = ArrayDeque<Triple<Double, Double, Double>>()

    /** Carpeta con la altura del terreno (bloques copiados desde el computador). */
    fun demDir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "dem")

    private fun remember(l: Location) {
        if (l.hasAccuracy() && l.accuracy > 30) return
        val last = recent.lastOrNull()
        val d = if (last == null) 0.0 else {
            val r = FloatArray(1)
            Location.distanceBetween(last.second, last.third, l.latitude, l.longitude, r)
            if (r[0] < 5) return   // detenido: no llenar de puntos repetidos
            last.first + r[0]
        }
        recent.addLast(Triple(d, l.latitude, l.longitude))
        while (recent.size > 2 && d - recent.first().first > Horizon.BACK_M + 100) recent.removeFirst()
    }

    /** Cada 3 s (en movimiento): camino de los próximos 4 km y su perfil; pide los cuadros de calles que falten. */
    private fun updateHorizon(l: Location, bearing: Double?) {
        if (SystemClock.elapsedRealtime() - lastHorizonMs < 3_000) return
        val d = dem ?: Dem(demDir(app).apply { mkdirs() }).also { dem = it }
        lastHorizonMs = SystemClock.elapsedRealtime()
        // Si el camino que viene se corta antes de 4 km, faltan calles más allá: pedir los cuadros de su final
        lastAhead.lastOrNull()?.takeIf { it.first < Horizon.CALC_M - 100 }?.let { (_, la, lo) ->
            for (key in SpeedLimits.neighborKeys(la, lo)) ensureTile(key)
        }
        val near = roads.roadsAround(l.latitude, l.longitude, 6)   // copia hecha aquí: los cuadros cambian en este hilo
        val back = recent.toList()
        val odo = back.lastOrNull()?.first ?: 0.0
        val prevAhead = lastAhead
        horizonWorker.execute {
            runCatching {
                // Detenido (sin rumbo) se mantiene el camino anterior, corrido según lo avanzado
                val ahead = if (bearing != null && near.isNotEmpty())
                    RoadAhead.pathAhead(near, l.latitude, l.longitude, bearing, maxM = Horizon.CALC_M, known = known)
                else prevAhead
                // Donde se acaban las alturas por delante, la montañita se corta y lo dice (no se inventa la línea)
                val gap = ahead.firstOrNull { (dd, la, lo) -> dd > 0 && d.elevation(la, lo) == null }
                val h = Horizon.build(back, if (gap == null) ahead else ahead.filter { it.first < gap.first }) { la, lo -> d.elevation(la, lo) }
                val gapText = gap?.let { missingText(DemFetch.blockKey(it.second, it.third)) } ?: ""
                val why = when {
                    h != null -> ""
                    ahead.isEmpty() && bearing == null -> "esperando que avances"
                    ahead.isEmpty() -> "cargando calles…"
                    d.elevation(l.latitude, l.longitude) == null -> missingText(DemFetch.blockKey(l.latitude, l.longitude)).replaceFirstChar { it.uppercase() } + " en esta zona"
                    gap != null -> gapText.replaceFirstChar { it.uppercase() }
                    else -> "sin mapa de esta calle"
                }
                val lims = runCatching { Tramos.limitsAlong(near, ahead) }.getOrDefault(emptyList())
                val cruces = runCatching { Cruces.crossings(near, ahead) }.getOrDefault(emptyList())
                main.post { if (active) { lastAhead = ahead; Resaltos.cruces = cruces; aheadLimits = lims; horizon = h; horizonOdoM = odo; horizonReason = why; horizonGapM = gap?.first?.takeIf { h != null }; horizonGapText = gapText } }
            }.onFailure { Log.w(TAG, "montañita: ${it.message}") }
        }
    }

    /** Carga un cuadro de calles: del teléfono si está guardado (vale 60 días); si no, lo pide a OpenStreetMap. */
    private fun ensureTile(key: String) {
        if (roads.hasTile(key) || !pendingTiles.add(key)) return
        if ((failedUntil[key] ?: 0L) > System.currentTimeMillis()) { pendingTiles.remove(key); return }
        roadWorker.execute {
            try {
                // En la carpeta externa de la app: así también se pueden copiar desde el computador (zonas precargadas)
                val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "velocidades").apply { mkdirs() }
                val f = File(dir, "$key.json")
                val list = if (f.exists() && System.currentTimeMillis() - f.lastModified() < 60L * 86_400_000) {
                    SpeedLimits.fromJson(f.readText())
                } else {
                    val body = "data=" + java.net.URLEncoder.encode(SpeedLimits.overpassQuery(key), "UTF-8")
                    // Servidor principal y uno de respaldo (el gratuito a veces responde "ocupado")
                    val text = OVERPASS.firstNotNullOfOrNull { url ->
                        runCatching {
                            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                            conn.connectTimeout = 15_000; conn.readTimeout = 60_000
                            conn.requestMethod = "POST"; conn.doOutput = true
                            conn.setRequestProperty("User-Agent", "TheCatToolkit/1.0 (uso personal)")
                            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                            conn.outputStream.use { it.write(body.toByteArray()) }
                            if (conn.responseCode != 200) error("HTTP ${conn.responseCode}")
                            conn.inputStream.bufferedReader().readText()
                        }.onFailure { Log.w(TAG, "$url: ${it.message}") }.getOrNull()
                    } ?: error("sin respuesta")
                    val r = SpeedLimits.parseOverpass(text)
                    f.writeText(SpeedLimits.toJson(r))
                    Thread.sleep(2_000)   // no saturar el servicio gratuito
                    r
                }
                main.post { roads.putTile(key, list) }
                Resaltos.ensureOsm(app, key, OVERPASS)
            } catch (t: Throwable) {
                Log.w(TAG, "calles $key: ${t.message}")
                failedUntil[key] = System.currentTimeMillis() + 60_000
            } finally {
                pendingTiles.remove(key)
            }
        }
    }

    // ------------------------------------------------------------ cada segundo

    private val tick = object : Runnable {
        override fun run() {
            val e = engine ?: return
            val now = SystemClock.elapsedRealtime()
            val wall = System.currentTimeMillis()
            val modo = Modo.get(app)
            hintSidekick(wall)
            val s = e.tick(now, wall, voice(app), limitVoice = modo.avisoExceso)
            state = s
            while (e.speech.isNotEmpty()) speak(e.speech.removeFirst())
            if (e.calibrationDirty) { e.calibrationDirty = false; saveCalibration() }
            if ((s.speedKmh ?: 0) >= 3) lastMovingMs = now
            // El panel "¿Con cuánto sales?" se cierra solo al empezar a andar (queda la estimación)
            if ((s.speedKmh ?: 0) >= 15 && ArrivalPanel.departure) ArrivalPanel.hide()
            if ((s.speedKmh ?: 0) < SpeedHints.SLOW_KMH) lastSlowMs = now
            val head = location?.takeIf { it.hasBearing() && it.hasSpeed() && it.speed > 2f }?.let { l -> wx?.headwindKmh(l.bearing.toDouble()) } ?: 0.0
            hints = runCatching {
                // Modo (8-dic): Ciudad y Uber sin números; Carretera siempre
                // 12-dic: por tramos fijos (pendiente y máxima), los guardados de caminos frecuentes mandan ([Tramos])
                when {
                    !modo.recomendaciones -> { hintLock.clear(); emptyList() }
                    horizon == null -> emptyList()               // sin montañita por un momento: se guardan los fijados
                    else -> {
                        val fresh = Tramos.segments(horizon!!, aheadLimits, head)
                        val segs = Tramos.withFixed(fresh, Tramos.fixed(tramos, lastAhead, head))
                        // 15-dic: cinta continua de tramos de ≥ 1 km, fijados antes de entrar en pantalla ([Cinta])
                        // Tu velocidad (tablero si el Sidekick la leyó recién; si no, GPS + 3 %, lo que marca de más el
                        // velocímetro): puede reemplazar la teórica del tramo en que vas ([Cinta.noteSpeed])
                        val mine = sidekickSpeed(wall)?.toDouble() ?: location?.takeIf { it.hasSpeed() && wall - it.time < 5_000 }?.let { it.speed * 3.6 * 1.03 }
                        val odoNow = recent.lastOrNull()?.first ?: horizonOdoM
                        hintLock.noteSpeed(wall, mine, odoNow, head)
                        hintLock.update(horizonOdoM, segs, lastAhead, horizon!!.last().first, head)
                    }
                }
            }.getOrDefault(emptyList())
            val loc = location?.takeIf { wall - it.time < 10_000 }
            val hintHere = hints.firstOrNull { it.startM <= 0 && it.endM > 0 }
            noteRingKw(wall)
            if (e.tripId != ringTripId) { flushRoute(); ringTripId = e.tripId; ringHist.clear() }
            sidekickRing(wall)?.let { (p, c) -> ringHist.add(p, c) }
            location?.takeIf { it.time != lastRouteFix && wall - it.time < 10_000 }?.let { l ->
                lastRouteFix = l.time
                routeBuf.append(l.time).append(',').append("%.6f,%.6f".format(Locale.US, l.latitude, l.longitude)).append(',')
                    .append(if (l.hasAltitude()) "%.1f".format(Locale.US, l.altitude) else "").append(',')
                    .append(if (l.hasSpeed()) "%.1f".format(Locale.US, l.speed * 3.6) else "").append('\n')
            }
            recorder?.write(TripRecorder.Row(
                utcMs = wall, lat = loc?.latitude, lon = loc?.longitude,
                gpsAlt = loc?.takeIf { it.hasAltitude() }?.altitude,
                gpsSpeedKmh = loc?.takeIf { it.hasSpeed() }?.let { it.speed * 3.6 },
                gpsAccuracy = loc?.takeIf { it.hasAccuracy() }?.accuracy,
                // 7-dic: todo lo que sirva para aprender después: la velocidad que lee el Sidekick (anuncio Bluetooth reciente)
                dashSpeed = sidekickSpeed(wall), soc = e.soc ?: readSoc?.takeIf { wall - readSocAt < 60_000 }, odometer = null, range = null, charging = false,
                gradePercent = e.estimator.gradePercent()?.let { e.gradeBias.correct(it) },
                pressureHpa = pressureHpa, cruise = cruiseNow(wall, loc),
                tempC = wx?.tempC, windKmh = wx?.windKmh, windFromDeg = wx?.windFromDeg,
                headwindKmh = loc?.takeIf { it.hasBearing() && it.hasSpeed() && it.speed > 2f }?.let { l -> wx?.headwindKmh(l.bearing.toDouble()) },
                hintKmh = hintHere?.kmh, hintCruise = hintHere?.cruise, hintUp = hintHere?.up,
                limitKmh = e.limit?.kmh, socEst = liveSoc(),
                ringPower = sidekickRing(wall)?.first, ringCharge = sidekickRing(wall)?.second,
                powerKwEst = ringKw(wall), gear = sidekickGear(wall)?.first, cruiseKmh = sidekickGear(wall)?.second))
            // Velocidad contra el límite del mapa (para la nota del viaje, sin avisos): GPS, que no marca de más
            loc?.takeIf { it.hasSpeed() }?.let { l -> e.limit?.let { lim -> overLimit.feed(l.speed * 3.6, lim.kmh) } }
            lowBatteryTick()
            updateWeather(loc, wall)
            runCatching {
                morning.feed(loc?.takeIf { it.hasSpeed() }?.let { it.speed * 3.6 } ?: s.speedKmh?.toDouble(),
                    loc?.let { dem?.elevation(it.latitude, it.longitude) })
                val sample = TripTips.Sample(wall, loc?.takeIf { it.hasSpeed() }?.let { it.speed * 3.6 } ?: s.speedKmh?.toDouble(),
                    loc?.let { dem?.elevation(it.latitude, it.longitude) }, loc?.latitude, loc?.longitude, e.limit?.kmh, e.limit?.road)
                tipTracker.feed(sample)
                // Aviso por voz ~2 km antes de una plaza que está en el camino que viene
                if (loc != null) Tolls.upcoming(lastAhead, Tolls.hasTag(app))?.let { (p, m) ->
                    if (wall - (tollWarned[p.name] ?: 0L) > 20 * 60_000L) {
                        tollWarned[p.name] = wall
                        val txt = Tolls.warning(p, m, wall, loc.latitude, loc.longitude)
                        Events.add("aviso: $txt"); speak(txt)
                    }
                }
                // Resaltos en el camino que viene (10-dic): ventanita, o voz si son 3 o más en el próximo kilómetro
                Resaltos.tick(app, lastAhead, loc, loc?.takeIf { it.hasSpeed() }?.speed?.toDouble(), voice(app)) { speak(it) }
                tolls.feed(sample)?.let { c ->
                    Events.add("peaje " + c.plaza.name + ": " + c.pesos + " pesos (" + c.kind + ", " +
                        (if (c.towardAndes) "hacia Los Andes" else "hacia Viña") + ")")
                    saveTrip(ended = false)                          // queda guardado al tiro
                }
            }
            // Resumen cada minuto y al terminar; viaje terminado tras 3 min detenido
            // Edición amigos: el viaje va de un escaneo del tablero al otro; nada lo termina solo
            if (s.ended && !savedEnd && !Edition.amigos) { saveTrip(ended = true); savedEnd = true }
            else if (!s.ended) { savedEnd = false; if (wall - lastSaved > 60_000) saveTrip(ended = false) }
            updateBubble(s)
            sendAbrp(e, loc, wall)
            notifyListeners()
            if (!Edition.amigos) {
                if (now - lastMovingMs > AUTO_STOP_MS) { stop(app); return }
                endReason(s, loc, now)?.let { why -> Events.add("viaje terminado: $why"); stop(app); return }
            }
            // Desconectado de Android Auto (el cable se soltó andando no cuenta hasta que el auto se detenga)
            if (carGone && (s.speedKmh ?: 0) < 8 && !Edition.amigos) { stop(app); return }
            main.postDelayed(this, 1_000)
        }
    }

    // ------------------------------------------------------------ fin del viaje (varias señales)

    /**
     * ¿Terminó el viaje? El dongle de Android Auto queda encendido un rato (o siempre), así que su desconexión sola
     * no basta (pedido del usuario, 28-nov). Señales, de la más segura a la menos:
     *  - En casa (≤ [HOME_RADIUS_M] m, habiendo salido > [LEFT_HOME_M] m en este viaje):
     *    enchufaste el auto (el cargador responde y no está libre) → al tiro, detenido;
     *    el Moto ve el cargador por el Wi‑Fi de la casa (Android Auto inalámbrico ya lo soltó) → 30 s detenido;
     *    si no, 2 min detenido.
     *  - En cualquier parte: te alejas caminando del auto (GPS a 2–8 km/h por 20 s, > 40 m de donde se detuvo,
     *    sin Android Auto conectado) → terminó.
     *  - Android Auto se desconectó y llevas 1 min detenido → terminó (andando, la desconexión se ignora).
     *  - Y siempre: 10 min detenido ([AUTO_STOP_MS]).
     */
    private fun endReason(s: DriveState, loc: Location?, now: Long): String? {
        val kmh = s.speedKmh ?: 0
        val stoppedMs = now - lastMovingMs
        val aaOff = carSeen && CarLink.connected != true
        val home = Charger.home(app) ?: Config.home(app)
        if (loc != null && home != null) {
            val dist = Charger.distanceM(home.first, home.second, loc.latitude, loc.longitude)
            if (dist > LEFT_HOME_M) leftHome = true
            if (leftHome && dist <= HOME_RADIUS_M && kmh < 3) {
                // Dato del cargador recibido durante este viaje (antes de salir no cuenta)
                val st = Charger.last?.takeIf { it.fresh() && it.atMs > tripStartWall }
                if (st != null && st.state != "charger_free") return "llegaste a casa y enchufaste el auto"
                if (st != null && stoppedMs > 30_000) return "llegaste a casa (el Moto ve el cargador)"
                if (stoppedMs > HOME_STOP_MS) return "llegaste a casa: 2 min detenido"
            }
        }
        // Caminando lejos del auto
        if (kmh >= 10) { stopPoint = null; walkSinceMs = 0L }
        else if (kmh < 3 && stopPoint == null && loc != null) stopPoint = loc
        val sp = stopPoint
        val walking = sp != null && loc != null && loc.hasSpeed() && loc.speed * 3.6 in 2.0..8.0 &&
            (!loc.hasAccuracy() || loc.accuracy <= 25) && sp.distanceTo(loc) > 40 && (aaOff || !carSeen)
        if (walking) { if (walkSinceMs == 0L) walkSinceMs = now; if (now - walkSinceMs > 20_000) return "te bajaste y vas caminando" }
        else walkSinceMs = 0L
        if (aaOff && kmh < 3 && stoppedMs > 60_000) return "Android Auto desconectado y 1 min detenido"
        return null
    }

    private var skSpeedAt = 0L
    private var skSpeed: Int? = null
    /** Velocidad del tablero que leyó el Sidekick hace menos de 15 s (la prefs se lee a lo más cada 2 s). */
    // Crucero (10-dic noche: venía siempre en 0 aunque el usuario lo usó en la bajada a Santos Ossa): la velocidad del
    // tablero fija (±1) 15–20 s y además la del GPS pareja (±1,5 km/h), porque la del Sidekick puede repetirse si no lee.
    private val cruiseDash = CruiseDetector()
    private val cruiseGps = ArrayDeque<Pair<Long, Double>>()
    private fun cruiseNow(wall: Long, loc: android.location.Location?): Boolean {
        cruiseDash.push(wall, sidekickSpeed(wall))
        loc?.takeIf { it.hasSpeed() && wall - it.time < 3_000 }?.let { cruiseGps.addLast(wall to it.speed * 3.6) }
        while (cruiseGps.isNotEmpty() && wall - cruiseGps.first().first > 20_000) cruiseGps.removeFirst()
        val gpsOk = cruiseGps.size >= 15 && cruiseGps.last().first - cruiseGps.first().first >= 15_000 &&
            cruiseGps.maxOf { it.second } - cruiseGps.minOf { it.second } <= 3.0
        // 12-dic: si el Sidekick ve el circulito del crucero en el tablero, manda eso
        if (sidekickGear(wall)?.second != null) return true
        return gpsOk && cruiseDash.active
    }

    private fun sidekickSpeed(wall: Long): Int? {
        if (wall - skSpeedAt > 2_000) {
            skSpeedAt = wall
            skSpeed = CarPhoneWatch.lastSeen(app)?.takeIf { wall - it.optLong("ts") < 6_000 && it.has("vel") }?.optInt("vel")   // 15-dic: 15 s → 6 s (el Sidekick manda solo lo leído hace < 5 s)
        }
        return skSpeed
    }

    private var skRingAt = 0L
    private var skRing: Pair<Int?, Int?>? = null
    /**
     * Anillo del tablero que midió el Sidekick hace menos de 10 s (por el enlace en vivo): (% Power, % Charge), uno de
     * los dos nulo. 7-dic: 100 % del arco Power ≈ 42 kW de batería; Charge todavía sin escala.
     */
    /** Marcha y crucero que leyó el Sidekick en los últimos 15 s (enlace en vivo, 12-dic). */
    private fun sidekickGear(wall: Long): Pair<String?, Int?>? =
        CarPhoneWatch.lastSeen(app)?.takeIf { wall - it.optLong("ts") < 15_000 }?.let { j ->
            (j.optString("marcha").ifEmpty { null }) to (if (j.has("crucero")) j.optInt("crucero") else null)
        }?.takeIf { it.first != null || it.second != null }

    private fun sidekickRing(wall: Long): Pair<Int?, Int?>? {
        if (wall - skRingAt > 900) {
            skRingAt = wall
            skRing = CarPhoneWatch.lastSeen(app)?.takeIf { wall - it.optLong("ts") < 10_000 }?.let { j ->
                when {
                    j.has("anillo_power") -> j.optInt("anillo_power") to null
                    j.has("anillo_charge") -> null to j.optInt("anillo_charge")
                    else -> null
                }
            }
        }
        return skRing
    }

    /**
     * kW de batería según el anillo (positivo gastando, negativo regenerando). Calibrado con las fotos de los viajes del
     * 2 al 7-dic contra la física: 100 % del arco Power ≈ 42 kW de batería (37 en las ruedas, firme); 100 % del arco
     * Charge ≈ 18 kW a la batería (21 en las ruedas, provisorio: pocas bajadas parejas).
     */
    private fun ringKw(wall: Long): Double? = sidekickRing(wall)?.let { (p, c) ->
        when { c != null -> -Anillo.kwCharge(c); p != null -> Anillo.kwPower(p); else -> null }
    }
    private val ringSamples = ArrayDeque<Pair<Long, Double>>()
    /** Una muestra por segundo (la toma el registro del viaje); ABRP recibe el promedio de los últimos 10 s. */
    private fun noteRingKw(wall: Long) {
        ringKw(wall)?.let { ringSamples.addLast(wall to it) }
        while (ringSamples.isNotEmpty() && wall - ringSamples.first().first > Abrp.EVERY_MS) ringSamples.removeFirst()
    }
    private fun abrpPower(wall: Long): Double? =
        ringSamples.filter { wall - it.first <= Abrp.EVERY_MS }.takeIf { it.size >= 3 }?.let { l -> l.sumOf { it.second } / l.size }

    // ------------------------------------------------------------ ABRP

    /** Última potencia (kW de batería, negativa regenerando) que ABRP recibió bien; la muestra la barra del Sidekick. */
    @Volatile var abrpPowerKw: Double? = null; private set
    @Volatile var abrpPowerAt = 0L; private set
    private val abrpWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var lastAbrpMs = 0L
    @Volatile private var abrpBusy = false

    /** Cada 10 s con GPS reciente: ubicación, velocidad, altura y rumbo (y el % cuando exista) a ABRP. */
    private fun sendAbrp(e: DriveEngine, loc: Location?, wall: Long) {
        if (loc == null || !Abrp.configured() || abrpBusy || wall - lastAbrpMs < Abrp.EVERY_MS) return
        lastAbrpMs = wall
        val tlm = Abrp.buildTlm(loc.time / 1000, loc.latitude, loc.longitude,
            loc.takeIf { it.hasSpeed() }?.let { it.speed * 3.6 },
            pressureAlt ?: loc.takeIf { it.hasAltitude() }?.altitude,
            loc.takeIf { it.hasBearing() && it.hasSpeed() && it.speed > 2f }?.bearing?.toDouble(),
            // 12-dic (pedido del usuario): solo un % leído en el tablero hace < 2 min; sin eso, nada (ABRP estima solo y
            // aprende el consumo de los datos reales, no de nuestra estimación)
            // 19-dic: si la sonda CAN está conectada, su % exacto (0,5) y la potencia real de la batería mandan
            Sonda.soc ?: readSoc?.takeIf { lecturaReciente && !below10 }, extTempC = wx?.tempC,
            // 7-dic: potencia del anillo del tablero (promedio de 10 s), para que ABRP aprenda el consumo real
            powerKw = Sonda.potenciaKw ?: abrpPower(wall), voltage = Sonda.voltaje, current = Sonda.corriente,
            charging = Sonda.cargando == true)
        val sentPower = Sonda.potenciaKw ?: abrpPower(wall)
        abrpBusy = true
        abrpWorker.execute {
            val r = Abrp.send(tlm)
            if (r != "ok") Log.w(TAG, "ABRP: $r")
            abrpOk = r == "ok"
            if (r == "ok" && sentPower != null) { abrpPowerKw = sentPower; abrpPowerAt = System.currentTimeMillis() }
            abrpBusy = false
        }
    }

    private fun flushRoute() {
        if (ringTripId != 0L && routeBuf.isNotEmpty()) TripRoute.append(app, ringTripId, routeBuf)
        routeBuf.setLength(0)
    }

    private fun saveTrip(ended: Boolean) {
        val e = engine ?: return
        if (e.trip.km() < 0.3) return
        flushRoute()
        lastSaved = System.currentTimeMillis()
        runCatching { e.tripJson(lastSaved, ended, TripUseCalc.learnedWhPerKm(Store(app).all()) ?: LearnedConsumption(prefs(app)).whPerKm())
            .put("soc_salida", startSoc?.let { Math.round(it).toInt() } ?: JSONObject.NULL)
            .put("soc_salida_fuente", startSource)
            .put("litros_morning", Math.round(morning.liters * 100) / 100.0)
            .put("tips", runCatching { TripTips.toJson(tipTracker.tips()) }.getOrDefault(org.json.JSONArray()))
            .put("peajes", Tolls.toJson(tolls.charges))
            .put("limite", overLimit.toJson())
            .apply { if (below10) put("bajo_10", true) }
            .let { wxTrip.toJson(it) }
            .let { if (e.tripId == ringTripId) ringHist.put(it) else it }
            .apply {
                startLoc?.let { put("ini_lat", Places.round(it.latitude)).put("ini_lon", Places.round(it.longitude)) }
                location?.let { put("fin_lat", Places.round(it.latitude)).put("fin_lon", Places.round(it.longitude)) }
            }
            .also { lastTrip = it; onTrip?.invoke(it) } }
            .onFailure { Log.w(TAG, "no se pudo guardar el viaje", it) }
    }

    private fun saveCalibration() {
        val e = engine ?: return
        prefs(app).edit().apply {
            e.estimator.up?.let { putString("up", it.encode()) } ?: remove("up")
            e.estimator.forward?.let { putString("forward", it.encode()) } ?: remove("forward")
            putFloat("bias", e.gradeBias.bias.toFloat()); putInt("bias_n", e.gradeBias.segments)
        }.apply()
    }

    // ------------------------------------------------------------ voz, burbuja y avisos

    private fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(app) { st ->
            if (st == TextToSpeech.SUCCESS) {
                tts?.language = Locale("es", "CL")
                // Como las indicaciones del navegador: baja el volumen de la música mientras habla
                tts?.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            }
        }
    }

    private fun speak(text: String) {
        if (!voice(app)) return
        initTts()
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, text.hashCode().toString())
    }

    fun setVoice(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("voz", on).apply()
        if (on && active) { initTts(); main.postDelayed({ speak("avisos por voz activados") }, 800) }
    }

    fun setBubble(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("burbuja", on).apply()
        state?.let { updateBubble(it) }
    }

    fun setAuto(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("auto", on).apply()
        watchForDriving()
    }

    private var lastBubbleWhy = ""

    private fun updateBubble(s: DriveState) {
        KeepAwake.set(app, active && awakeOn(app))
        val overlay = android.provider.Settings.canDrawOverlays(app)
        val modo = Modo.get(app)
        val show = active && bubbleOn(app) && !screenVisible && overlay && modo.ventana
        val why = when { !bubbleOn(app) -> "apagada en Manejo"; !overlay -> "falta permiso Mostrar sobre otras apps"; !modo.ventana -> "modo ${modo.nombre}"; screenVisible -> "pantalla de Manejo abierta"; else -> "visible" }
        if (why != lastBubbleWhy) { lastBubbleWhy = why; Events.add("ventanita: $why") }
        if (!show) bubble?.hide()
        else (bubble ?: Bubble(app) { placeBar() }.also { bubble = it }).show(s)
        // Barrita del Sidekick y botón de modo: siempre que haya viaje, aunque la ventanita no esté (no en la edición amigos)
        val extras = active && overlay && !Edition.amigos
        if (!extras) { camBar?.hide(); bumpsWin?.hide(); modoBtn?.hide(); return }
        placeBar()
        (modoBtn ?: ModoBoton(app) { m -> onModo(m) }.also { modoBtn = it }).show()
    }

    /**
     * La barrita va pegada bajo la ventanita si está (la sigue); sola, en su propia posición ("bar_y", 9-dic: antes
     * compartía la de la ventanita y saltaba al aparecer o desaparecer la ventanita).
     */
    private fun placeBar() {
        val b = bubble?.takeIf { it.visible }
        val dp = app.resources.displayMetrics.density
        // 12-dic: la barrita de resaltos va siempre que haya viaje (como la del Sidekick): justo bajo la ventanita de alturas
        // si está, o sola en la posición de las barritas; la del Sidekick, debajo de ella
        val gap = (6 * dp).toInt()
        val top = b?.barY ?: prefs(app).getInt("bar_y", prefs(app).getInt("bubble_y", (160 * dp).toInt()) + (156 * dp).toInt())
        val rw = (bumpsWin ?: ResaltosFlotante(app).also { bumpsWin = it }).also { it.show(top, Resaltos.barra) }
        val y = top + rw.height + gap
        (camBar ?: CamBar(app) { ny, fin -> dragBar(ny, fin) }.also { camBar = it }).show(y)
    }

    /** Arrastrando la barrita: con la ventanita visible se mueven juntas; sin ella, la barrita sola (con su posición propia). */
    private fun dragBar(y: Int, fin: Boolean) {
        val b = bubble?.takeIf { it.visible }
        val above = bumpsWin?.takeIf { it.shown }?.let { it.height + (6 * app.resources.displayMetrics.density).toInt() } ?: 0
        if (b != null) { b.moveForBar(y - above, fin); return }
        // Sin ventanita: se mueven juntas la de resaltos y la del Sidekick (la posición guardada es la de arriba)
        bumpsWin?.takeIf { it.shown }?.show(y - above, Resaltos.barra)
        camBar?.show(y)
        if (fin) prefs(app).edit().putInt("bar_y", y - above).apply()
    }

    private fun onModo(m: Modo) {
        if (voice(app)) { initTts(); speak("Modo ${m.nombre}") }
    }

    /** Cambió el modo (botón flotante o Manejo): se aplica al tiro. */
    fun modoChanged() {
        if (!::app.isInitialized) return
        main.post { state?.let { updateBubble(it) }; notifyListeners() }
    }

    /** Texto corto (botón de la pantalla principal): "↘ BAJA 6.2 %". */
    fun notificationText(): String? {
        val s = state ?: return if (active) "Iniciando…" else null
        val bat = if (below10) liveSoc()?.let { " · 🔋≈ %.0f %%".format(java.util.Locale.US, it) } ?: "" else ""
        return (if (s.big == "—") s.advice else "${arrow(s.terrain)} ${word(s.terrain)} ${s.big}") + bat
    }

    fun arrow(t: Terrain?) = terrainArrow(t)
    fun word(t: Terrain?) = terrainWord(t)

    private fun notifyListeners() { listener?.invoke() }

    /** Color por tipo de tramo (el mismo de la app del tablero). */
    fun color(t: Terrain?): Int = when (t) {
        Terrain.BAJADA -> android.graphics.Color.rgb(80, 200, 120)
        Terrain.SUBIDA -> android.graphics.Color.rgb(240, 170, 60)
        else -> android.graphics.Color.WHITE
    }
}
