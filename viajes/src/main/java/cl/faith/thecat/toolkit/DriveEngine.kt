package cl.faith.thecat.toolkit

import org.json.JSONObject
import kotlin.math.roundToInt

/** Lo que se muestra en la pantalla de manejo, la notificación y la pantallita flotante. */
data class DriveState(
    val big: String,            // "6.2 %" o "—" (sube/baja lo dice terrain)
    val advice: String,         // estado de la calibración/GPS (vacío al mostrar la pendiente)
    val terrain: Terrain?,
    val speedKmh: Int?,
    val trip: String,
    val profile: List<Pair<Double, Double>>,
    val ended: Boolean,         // detenido hace rato con un viaje hecho
    val calibrated: Boolean,
    val gpsOk: Boolean,
)

fun terrainArrow(t: Terrain?) = when (t) { Terrain.SUBIDA -> "↗"; Terrain.BAJADA -> "↘"; else -> "→" }
fun terrainWord(t: Terrain?) = when (t) { Terrain.SUBIDA -> "SUBE"; Terrain.BAJADA -> "BAJA"; else -> "PLANO" }

/**
 * Lógica de manejo sin Android (para poder probarla): si sube o baja, la pendiente, el viaje y el aviso hablado
 * al pasarse del máximo. Sin consejos.
 * Recibe acelerómetro y GPS; [tick] se llama una vez por segundo.
 * Viene de la app del tablero; aquí la velocidad sale del GPS y la carga (%) llegará después desde la cámara.
 */
/** [splitOnLongStop]: tras 10 min detenido, al volver a andar empieza un viaje nuevo (en la edición amigos no). */
class DriveEngine(up: Vec?, forward: Vec?, bias: Double, biasSegments: Int, splitOnLongStop: Boolean = true) {
    val estimator = SlopeEstimator(up, forward)
    val mount = MountWatcher()
    val gradeBias = GradeBias(bias, biasSegments)
    val trip = TripStats(splitOnLongStop = splitOnLongStop)
    val savings = SavingsTracker()
    private var lat: Double? = null
    private var lon: Double? = null
    private var bearing: Double? = null

    /** Frases para decir en voz alta (se vacía al leerlas). */
    val speech = ArrayDeque<String>()
    /** Se pone en true cuando cambia la calibración (para guardarla). */
    var calibrationDirty = false

    private var speed: Double? = null
    private var lastFixMs = 0L
    private var altitude: Double? = null
    private var lastTickMs = 0L
    private var shown: Terrain? = null
    private var candidate: Terrain? = null
    private var candidateSince = 0L
    private var stoppedSince = 0L
    var tripId = 0L; private set
    private var forwardKnown = forward != null
    var soc: Int? = null   // desde la cámara del tablero (pendiente)
    /** Velocidad máxima de la calle actual (OpenStreetMap), la pone Drive con cada posición. Solo para el aviso hablado. */
    var limit: SpeedLimit? = null
    private var overSince = 0L
    private var lastOverWarn = Long.MIN_VALUE / 2   // "nunca": el primer aviso puede sonar de inmediato

    /** [tMs] tiempo monótono (ms). */
    fun onAccel(tMs: Long, a: Vec) {
        estimator.onAccel(tMs, a)
        when (val e = mount.onAccel(tMs, a, speedNow(tMs), estimator.up != null)) {
            is MountWatcher.Event.Initial -> {
                estimator.up = e.up; estimator.resetForward(); gradeBias.reset(); calibrationDirty = true
            }
            is MountWatcher.Event.Moved -> {
                estimator.up = e.up; estimator.resetForward(); gradeBias.reset(); calibrationDirty = true
                forwardKnown = false
                speech.addLast("Teléfono movido, vuelvo a calibrar la pendiente")
            }
            null -> {}
        }
        if (!forwardKnown && estimator.forward != null) {
            forwardKnown = true; calibrationDirty = true
            speech.addLast("Pendiente calibrada")
        }
    }

    /** Posición: [tMs] monótono, [speed] m/s, [altitude] m (barómetro o GPS). */
    fun onLocation(tMs: Long, speed: Double?, altitude: Double?, lat: Double? = null, lon: Double? = null, bearing: Double? = null) {
        lastFixMs = tMs
        this.lat = lat; this.lon = lon; this.bearing = bearing
        this.speed = speed
        this.altitude = altitude
        if (speed != null) estimator.onSpeed(tMs, speed)
    }

    fun speedNow(tMs: Long): Double? = speed.takeIf { tMs - lastFixMs < 5_000 }

    /** Borra la calibración: se vuelve a aprender sola en la próxima detención. */
    fun recalibrate() {
        estimator.up = null; estimator.resetForward(); gradeBias.reset(); forwardKnown = false; calibrationDirty = true
    }

    fun tick(tMs: Long, wallMs: Long, voice: Boolean, limitVoice: Boolean = true): DriveState {
        val v = speedNow(tMs)
        val dt = if (lastTickMs == 0L) 0.0 else ((tMs - lastTickMs).coerceIn(0, 3_000)) / 1000.0
        lastTickMs = tMs
        val raw = estimator.gradePercent()
        val before = gradeBias.segments
        gradeBias.update((v ?: 0.0) * dt, v, raw, altitude.takeIf { v != null })
        if (gradeBias.segments != before) calibrationDirty = true
        val grade = gradeBias.correct(raw)
        val kmh = v?.let { (it * 3.6).roundToInt() }

        // Solo el número: si sube o baja lo dice el tipo de tramo (con 3 s de margen para no parpadear)
        val (big, advice) = when {
            estimator.up == null -> "—" to "Calibrando: con el auto detenido, deja el teléfono quieto en el soporte"
            estimator.forward == null -> "—" to "Acelera con decisión en línea recta para que aprenda hacia dónde va el auto"
            v == null -> "—" to "Esperando señal GPS…"
            grade == null -> "—" to "Calculando…"
            else -> {
                showTerrain(EcoAdvisor.advise(grade, kmh), tMs)
                // En grados sexagesimales (6 % ≈ 3,4°); internamente todo sigue en %
                "%.1f°".format(Math.toDegrees(kotlin.math.atan(kotlin.math.abs(grade) / 100))) to ""
            }
        }

        val prevStart = trip.startMs
        trip.update(wallMs, v, grade, null, soc)
        if (trip.startMs != prevStart || tripId == 0L) { savings.reset(); tripId = wallMs }
        checkOverLimit(tMs, kmh, voice && limitVoice)
        if ((kmh ?: 0) >= 3) stoppedSince = 0 else if (stoppedSince == 0L) stoppedSince = tMs
        val ended = stoppedSince > 0 && tMs - stoppedSince > END_AFTER_MS && trip.km() >= 0.3

        return DriveState(big, advice, shown, kmh, tripLine(), trip.profile.toList(), ended,
            estimator.ready, v != null)
    }

    /**
     * Aviso hablado "Máximo 50" si va más de [OVER_KMH] km/h sobre el máximo durante 4 s seguidos; se repite
     * como mucho cada 90 s mientras siga pasado. No aparece nada en pantalla.
     */
    private fun checkOverLimit(tMs: Long, kmh: Int?, voice: Boolean) {
        val lim = limit
        if (lim == null || kmh == null || kmh <= lim.kmh + OVER_KMH) { overSince = 0; return }
        if (overSince == 0L) overSince = tMs
        if (voice && tMs - overSince >= 4_000 && tMs - lastOverWarn > 90_000) {
            lastOverWarn = tMs
            speech.addLast("Máximo ${lim.kmh}")
        }
    }

    /** Color del número: el tipo de tramo solo cambia si se mantiene 3 s (evita parpadeos). Sin voz. */
    private fun showTerrain(a: Advice, tMs: Long) {
        if (a.terrain != candidate) { candidate = a.terrain; candidateSince = tMs }
        if (a.terrain != shown && tMs - candidateSince >= 3_000) shown = a.terrain
    }

    fun tripLine(): String {
        val km = trip.km()
        if (km < 0.1) return "Viaje: recién empieza"
        val used = trip.socUsed()?.let { " · −$it %" } ?: ""
        val cons = trip.kwhPer100()?.let { " · %.1f kWh/100".format(it) } ?: ""
        return "Viaje: %.1f km · %d min%s%s".format(km, trip.minutes(), used, cons)
    }

    /** Resumen del viaje en el mismo formato que enviaba el teléfono del tablero. */
    fun tripJson(wallMs: Long, ended: Boolean, whPerKm: Double?): JSONObject {
        if (ended) savings.finish()
        return JSONObject()
            .put("id", tripId).put("inicio", tripId).put("fin", wallMs).put("terminado", ended)
            .put("km", Math.round(trip.km() * 10) / 10.0).put("minutos", trip.minutes())
            .put("carga_usada", trip.socUsed() ?: JSONObject.NULL)
            .put("carga_inicial", trip.socStart() ?: JSONObject.NULL)
            .put("carga_final", trip.socNow() ?: JSONObject.NULL)
            .put("kwh", trip.kwhUsed()?.let { Math.round(it * 100) / 100.0 } ?: JSONObject.NULL)
            .put("kwh_100km", trip.kwhPer100()?.let { Math.round(it * 10) / 10.0 } ?: JSONObject.NULL)
            .put("wh_km", Math.round(whPerKm ?: trip.kwhPer100()?.let { it * 10 } ?: 130.0))
            .put("ahorro_wh", Math.round(savings.savedWh * 10) / 10.0)
            .put("perdido_wh", Math.round(savings.missedWh * 10) / 10.0)
            .put("seguidos", savings.followedCount).put("no_seguidos", savings.notFollowedCount)
            .put("tramos", savings.toJson())
            .put("origen", "moto")
    }

    companion object {
        /** Detenido más de 3 minutos = viaje terminado (en Uber las paradas para recoger son más cortas). */
        const val END_AFTER_MS = 3 * 60_000L
        /** Margen sobre el máximo antes de avisar (el velocímetro del auto marca un poco más que el GPS). */
        const val OVER_KMH = 5
    }
}
