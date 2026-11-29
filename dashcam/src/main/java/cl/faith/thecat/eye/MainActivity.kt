package cl.faith.thecat.eye

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.Camera
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

@SuppressLint("SetTextI18n", "MissingPermission", "ClickableViewAccessibility")
class MainActivity : ComponentActivity() {

    private val scope = MainScope()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val filter = Stabilizer()
    private val prefs by lazy { getSharedPreferences("abrp", Context.MODE_PRIVATE) }

    private lateinit var preview: PreviewView
    private lateinit var readingView: TextView
    private lateinit var statusView: TextView
    private lateinit var rawView: TextView
    private lateinit var tokenField: EditText
    private lateinit var keyField: EditText
    private lateinit var sendButton: Button
    private lateinit var dimButton: Button

    private var camera: Camera? = null
    private var lastAnalysis = 0L
    @Volatile private var lastSocSeen = 0L
    @Volatile private var lastSpeedSeen = 0L
    @Volatile private var charging = false
    @Volatile private var location: Location? = null
    private var sending = false
    private var dimmed = false
    private var lastSent = 0L
    private var lastSentSoc: Int? = null
    private var okCount = 0

    // Pendiente, consejos y grabación de viajes
    private lateinit var slopeView: TextView
    private lateinit var voiceButton: Button
    private lateinit var estimator: SlopeEstimator
    private lateinit var recorder: TripRecorder
    private var tts: TextToSpeech? = null
    private var voice = false
    private var lastSpoken = 0L
    private var shownTerrain: Terrain? = null
    private var candidateTerrain: Terrain? = null
    private var candidateSince = 0L
    @Volatile private var pressure: Float? = null
    @Volatile private var calibSum: Vec? = null
    @Volatile private var calibCount = 0
    private var forwardSaved = false
    private lateinit var btInternet: BtInternet
    /** Corrección del reloj del teléfono según la hora del GPS (algunos teléfonos sin internet tienen la fecha mal). */
    @Volatile private var clockOffset = 0L

    // Pantallas: manejando / detenido / configuración, y avisos encima
    private lateinit var settingsScreen: View
    private lateinit var driveScreen: View
    private lateinit var stoppedScreen: View
    private lateinit var gearButton: Button
    private lateinit var alertView: TextView
    private lateinit var bigSlope: TextView
    private lateinit var adviceView: TextView
    private lateinit var batteryView: TextView
    private lateinit var profileView: ProfileView
    private lateinit var tripView: TextView
    private lateinit var dotsView: TextView
    private lateinit var stoppedView: TextView
    private var showingSettings = false
    private val trip = TripStats()
    private val learned by lazy { LearnedConsumption(prefs) }
    private var learnedThisTrip = false
    private var stoppedSince = 0L
    private var alertUntil = 0L
    private val alertLast = mutableMapOf<String, Long>()
    private var noInternetSince = 0L
    private var lastSendOk = 0L
    private var nightApplied: Boolean? = null

    // Crucero, seguimiento de recomendaciones, fotos del indicador y envío al celular
    private val cruise = CruiseDetector()
    private val savings = SavingsTracker()
    private lateinit var phoneSync: PhoneSync
    private var lastSync = 0L
    private var syncedEnd = false
    private var tripId = 0L
    @Volatile private var lastSnap = 0L
    @Volatile private var snapCount = 0
    private lateinit var snapDir: File

    private lateinit var writer: FileWriter
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)

    // ------------------------------------------------------------ ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Teléfono dedicado al auto: se muestra aunque esté bloqueado y enciende la pantalla al abrirse
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true); setTurnScreenOn(true)
            // Si el bloqueo es solo "deslizar" (sin clave), se quita solo
            getSystemService(android.app.KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        val dir = getExternalFilesDir(null) ?: filesDir
        writer = FileWriter(File(dir, "abrpcam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"), true)
        estimator = SlopeEstimator(decodeVec(prefs.getString("up", null)), decodeVec(prefs.getString("forward", null)))
        forwardSaved = estimator.forward != null
        recorder = TripRecorder(File(dir, "viajes"))
        snapDir = File(dir, "fotos").apply { mkdirs() }
        snapCount = snapDir.list()?.size ?: 0
        phoneSync = PhoneSync(this)
        voice = prefs.getBoolean("voice", false)
        setContentView(buildUi())

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION)
        if (needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) start()
        else requestPermissions(needed, 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start()
        else statusView.text = "✖ Sin permiso de cámara la app no puede funcionar."
    }

    override fun onDestroy() {
        scope.cancel()
        analysisExecutor.shutdown()
        recognizer.close()
        getSystemService(SensorManager::class.java).unregisterListener(sensorListener)
        tts?.shutdown()
        if (::btInternet.isInitialized) btInternet.stop()
        recorder.close()
        runCatching { writer.close() }
        super.onDestroy()
    }

    private fun start() {
        startCamera()
        startGps()
        startSendLoop()
        // Envío activado por defecto si ya hay clave y token (salvo que el usuario lo haya detenido)
        if (prefs.getBoolean("sending", true) && keyField.text.isNotBlank() && tokenField.text.isNotBlank()) setSending(true)
        startSensors()
        startSlopeLoop()
        btInternet = BtInternet(this, ::log).also { it.start() }
        scope.launch {
            delay(5_000)
            while (isActive) { btInternet.ensure(); delay(30_000) }
        }
        if (voice) initTts()
    }

    private fun log(msg: String) {
        runCatching { writer.write("[${time.format(Date())}] $msg\n"); writer.flush() }
    }

    // ------------------------------------------------------------ cámara + reconocimiento de texto

    private var cameraProvider: ProcessCameraProvider? = null
    private val analysis by lazy {
        ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                .setResolutionStrategy(androidx.camera.core.resolutionselector.ResolutionStrategy(
                    android.util.Size(1280, 720),
                    androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build())
            .build()
            .also { it.setAnalyzer(analysisExecutor, ::analyze) }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({ cameraProvider = future.get(); bindCamera() }, mainExecutor)

        // Tocar la imagen enfoca y ajusta la exposición en ese punto (útil con reflejos)
        preview.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val point = preview.meteringPointFactory.createPoint(e.x, e.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).disableAutoCancel().build())
            }
            true
        }
    }

    /** La lectura del tablero funciona siempre; la imagen de la cámara solo se muestra en la configuración. */
    private fun bindCamera() {
        val provider = cameraProvider ?: return
        provider.unbindAll()
        camera = if (showingSettings) {
            val pv = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, analysis)
        } else {
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
        }
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        val media = proxy.image
        if (now - lastAnalysis < 500 || media == null) { proxy.close(); return } // ~2 imágenes por segundo
        lastAnalysis = now
        maybeSaveSnapshot(proxy, now)
        recognizer.process(InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees))
            .addOnSuccessListener { result ->
                val lines = result.textBlocks.flatMap { b -> b.lines }.map { TextLine(it.text, it.boundingBox?.height() ?: 0) }
                onReading(DashParser.parse(lines), lines)
            }
            .addOnCompleteListener { proxy.close() }
    }

    /** Mientras el auto avanza, guarda una foto cada 5 s (máx. 200) para ajustar la lectura del gráfico Power/Charge. */
    private fun maybeSaveSnapshot(proxy: ImageProxy, now: Long) {
        val v = speedNow() ?: return
        if (v < 10 || now - lastSnap < 5_000 || snapCount >= 200) return
        lastSnap = now
        snapCount++
        val name = "foto_%d_%dkmh_%s.jpg".format(utcNow() / 1000, v,
            estimator.gradePercent()?.let { "%+.1fpct".format(Locale.US, it) } ?: "sinpend")
        runCatching { File(snapDir, name).writeBytes(YuvJpeg.encode(proxy, 85)) }
            .onFailure { log("foto: ${it.message}") }
    }

    private fun onReading(r: DashReading, lines: List<TextLine>) {
        val now = System.currentTimeMillis()
        if (r.soc != null) lastSocSeen = now
        if (r.speed != null) lastSpeedSeen = now
        filter.push("soc", r.soc, bigJump = 2)
        filter.push("speed", r.speed)
        filter.push("odo", r.odometer)
        filter.push("range", r.range)
        filter.push("charging", if (r.charging) 1 else 0)
        charging = filter.current("charging") == 1

        rawView.text = "Texto visto: " + lines.joinToString(" · ") { it.text.replace("\n", " ") }.take(300)
        val socNow = filter.current("soc")
        val real = socNow?.let { learned.realRangeKm(it) }
        batteryView.text = "${socNow?.let { "$it %" } ?: "— %"}  ${filter.current("range")?.let { "$it km" } ?: ""}" +
            (real?.let { "\nreal ≈ $it km" } ?: "")
        batteryView.alpha = if (now - lastSocSeen > 10_000) 0.4f else 1f
        readingView.text = buildString {
            append("Carga: ${filter.current("soc")?.let { "$it %" } ?: "—"}")
            append(if (now - lastSocSeen > 10_000) "  (no se ve)\n" else "\n")
            append("Velocidad: ${speedNow()?.let { "$it km/h" } ?: "—"}\n")
            append("Odómetro: ${filter.current("odo")?.let { "$it km" } ?: "—"}\n")
            append("Autonomía: ${filter.current("range")?.let { "$it km" } ?: "—"}\n")
            append(if (charging) "⚡ Cargando" else "")
        }
    }

    /** Hora real (UTC, ms): la del teléfono corregida con el GPS. */
    private fun utcNow() = System.currentTimeMillis() + clockOffset

    /** true si la hora no es confiable: el teléfono tiene una fecha antigua y aún no hay GPS para corregirla. */
    private fun clockBad() = utcNow() < 1_700_000_000_000L

    /** Velocidad del tablero si se vio hace poco; si no, la del GPS. */
    private fun speedNow(): Int? {
        if (System.currentTimeMillis() - lastSpeedSeen < 5_000) filter.current("speed")?.let { return it }
        return location?.takeIf { it.hasSpeed() && utcNow() - it.time < 10_000 }
            ?.let { Math.round(it.speed * 3.6f) }
    }

    // ------------------------------------------------------------ GPS

    private fun startGps() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(LocationManager::class.java)
        // Objeto completo (no lambda): en Android 10 o anterior estos métodos no tienen implementación por defecto
        val listener = object : LocationListener {
            override fun onLocationChanged(it: Location) {
                location = it
                if (it.provider == LocationManager.GPS_PROVIDER) {
                    val diff = it.time - System.currentTimeMillis()
                    if (kotlin.math.abs(diff - clockOffset) > 30_000) {
                        clockOffset = diff
                        log("Reloj del teléfono corregido con el GPS: ${diff / 1000} s")
                    }
                }
                if (it.hasSpeed() && it.provider == LocationManager.GPS_PROVIDER) {
                    estimator.onSpeed(it.elapsedRealtimeNanos / 1_000_000, it.speed.toDouble())
                }
            }
            @Deprecated("Requerido en Android < 10")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, listener, mainLooper) }
        runCatching { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5_000L, 0f, listener, mainLooper) }
    }

    // ------------------------------------------------------------ sensores y pendiente

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    val a = vec(e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble())
                    estimator.onAccel(e.timestamp / 1_000_000, a)
                    calibSum?.let { calibSum = it + a; calibCount++ }
                }
                Sensor.TYPE_PRESSURE -> pressure = e.values[0]
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun startSensors() {
        val sm = getSystemService(SensorManager::class.java)
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME) }
            ?: run { slopeView.text = "Este teléfono no tiene acelerómetro" }
        sm.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

    /** Una vez por segundo: pendiente, consejo y una fila en el archivo del viaje. */
    private fun startSlopeLoop() = scope.launch {
        while (isActive) {
            delay(1_000)
            val now = System.currentTimeMillis()
            if (!forwardSaved && estimator.forward != null) {
                forwardSaved = true
                prefs.edit().putString("forward", estimator.forward!!.encode()).apply()
                Toast.makeText(this@MainActivity, "Listo: ya sé hacia dónde apunta el auto", Toast.LENGTH_SHORT).show()
            }
            val grade = estimator.gradePercent()
            val speed = speedNow()
            val (big, small) = when {
                estimator.up == null -> "—" to "Falta calibrar la pendiente: ⚙ → Calibrar"
                estimator.forward == null -> "—" to "Acelera con decisión en línea recta para que aprenda hacia dónde va el auto"
                grade == null -> "—" to "Esperando señal GPS…"
                else -> showAdvice(EcoAdvisor.advise(grade, speed), now).split("  ", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            }
            slopeView.text = "$big  $small"
            bigSlope.text = big
            adviceView.text = small

            val soc = filter.current("soc").takeIf { now - lastSocSeen < 60_000 }
            val prevStart = trip.startMs
            trip.update(now, speed?.let { it / 3.6 }, grade, filter.current("odo"), soc)
            if (trip.startMs != prevStart) { savings.reset(); syncedEnd = false; learnedThisTrip = false; tripId = utcNow() }
            if (tripId == 0L) tripId = utcNow()
            cruise.push(now, filter.current("speed").takeIf { now - lastSpeedSeen < 3_000 })
            savings.update(now, shownTerrain, speed?.let { it / 3.6 }, estimator.dvdt(), grade)
            val cruiseLine = TerrainShape.cruiseAdvice(shownTerrain, cruise.active, speed, grade, trip.profile.toList())
            if (cruiseLine != null) adviceView.text = if (small.isBlank()) cruiseLine else "$small\n$cruiseLine"
            profileView.points = trip.profile.toList()
            profileView.color = bigSlope.currentTextColor
            tripView.text = tripLine()
            dotsView.text = statusDots(now)
            checkAlerts(now, soc)
            chooseScreen(now, speed)
            applyNight()
            syncToPhone(now)

            val loc = location?.takeIf { utcNow() - it.time < 10_000 }
            if (!clockBad()) recorder.write(TripRecorder.Row(
                utcMs = utcNow(), lat = loc?.latitude, lon = loc?.longitude,
                gpsAlt = loc?.takeIf { it.hasAltitude() }?.altitude,
                gpsSpeedKmh = loc?.takeIf { it.hasSpeed() }?.let { it.speed * 3.6 },
                gpsAccuracy = loc?.takeIf { it.hasAccuracy() }?.accuracy,
                dashSpeed = filter.current("speed").takeIf { now - lastSpeedSeen < 5_000 },
                soc = filter.current("soc").takeIf { now - lastSocSeen < 60_000 },
                odometer = filter.current("odo"), range = filter.current("range"), charging = charging,
                gradePercent = grade, pressureHpa = pressure, cruise = cruise.active,
            ))
        }
    }

    /** Muestra el consejo; el tipo de tramo solo cambia si se mantiene 3 s (evita parpadeos). */
    private fun showAdvice(a: Advice, now: Long): String {
        if (a.terrain != candidateTerrain) { candidateTerrain = a.terrain; candidateSince = now }
        if (a.terrain != shownTerrain && now - candidateSince >= 3_000) {
            shownTerrain = a.terrain
            if (voice && now - lastSpoken > 15_000) {
                lastSpoken = now
                tts?.speak(a.speech, TextToSpeech.QUEUE_FLUSH, null, "consejo")
            }
        }
        val c = when (shownTerrain) {
            Terrain.BAJADA -> Color.rgb(80, 200, 120)
            Terrain.SUBIDA -> Color.rgb(240, 170, 60)
            else -> Color.WHITE
        }
        slopeView.setTextColor(c)
        bigSlope.setTextColor(c)
        return a.text
    }

    // ------------------------------------------------------------ pantallas y avisos

    private fun tripLine(): String {
        val km = trip.km()
        if (km < 0.1) return "Viaje: recién empieza"
        val used = trip.socUsed()?.let { " · −$it %" } ?: ""
        val cons = trip.kwhPer100()?.let { " · %.1f kWh/100".format(it) } ?: ""
        return "Viaje: %.1f km%s%s".format(km, used, cons)
    }

    /** Tres puntos: GPS · internet · ABRP. Verde bien, rojo mal, gris no aplica. */
    private fun statusDots(now: Long): CharSequence {
        val green = Color.rgb(80, 200, 120); val red = Color.rgb(240, 90, 90); val gray = Color.DKGRAY
        val gps = if (location?.let { utcNow() - it.time < 5_000 && it.provider == LocationManager.GPS_PROVIDER } == true) green else red
        val net = if (::btInternet.isInitialized && btInternet.hasInternet()) green else red
        val abrp = when {
            !sending -> gray
            now - lastSendOk < 60_000 -> green
            else -> red
        }
        val sb = SpannableStringBuilder()
        for (c in listOf(gps, net, abrp)) {
            val start = sb.length
            sb.append("●")
            sb.setSpan(ForegroundColorSpan(c), start, sb.length, 0)
        }
        return sb
    }

    private fun alert(key: String, text: String, cooldownMs: Long, now: Long) {
        if (now - (alertLast[key] ?: 0L) < cooldownMs) return
        alertLast[key] = now
        alertView.text = text
        alertView.visibility = View.VISIBLE
        alertUntil = now + 6_000
        if (voice) tts?.speak(text.lineSequence().first(), TextToSpeech.QUEUE_ADD, null, key)
        log("aviso: ${text.replace("\n", " ")}")
    }

    private fun checkAlerts(now: Long, soc: Int?) {
        if (alertView.visibility == View.VISIBLE && now > alertUntil) alertView.visibility = View.GONE
        if (soc != null && soc >= 97 && shownTerrain == Terrain.BAJADA) {
            alert("regen", "Batería llena: casi no regenera\nFrena con tiempo, no dejes subir tanto", 3 * 60_000, now)
        }
        if (soc != null && soc < 10) alert("soc10", "Carga bajo 10 %", 30 * 60_000, now)
        else if (soc != null && soc < 20) alert("soc20", "Carga bajo 20 %", 60 * 60_000, now)
        val online = ::btInternet.isInitialized && btInternet.hasInternet()
        if (online) noInternetSince = 0 else if (noInternetSince == 0L) noInternetSince = now
        if (sending && noInternetSince > 0 && now - noInternetSince > 60_000) {
            alert("net", "Sin internet\nRevisa 'Conexión compartida por Bluetooth' en tu Moto", 5 * 60_000, now)
        }
    }

    /** Manejando o detenido (tras 1 minuto quieto, con un viaje hecho). La configuración se abre con ⚙. */
    private fun chooseScreen(now: Long, speedKmh: Int?) {
        if ((speedKmh ?: 0) >= 3) stoppedSince = 0 else if (stoppedSince == 0L) stoppedSince = now
        if (showingSettings) return
        val stopped = stoppedSince > 0 && now - stoppedSince > 60_000 && trip.km() >= 0.3
        driveScreen.visibility = if (stopped) View.GONE else View.VISIBLE
        stoppedScreen.visibility = if (stopped) View.VISIBLE else View.GONE
        if (!stopped && driveScreen.visibility == View.GONE && !showingSettings) syncedEnd = false
        if (stopped) {
            // Al terminar un viaje, su consumo se suma al aprendido (para la autonomía real)
            if (!learnedThisTrip && (trip.socUsed() ?: 0) >= 2) {
                learnedThisTrip = true
                learned.add(trip.km(), trip.kwhUsed() ?: 0.0)
            }
            val km = trip.km()
            val min = trip.minutes()
            stoppedView.text = buildString {
                append("Último viaje\n")
                append("%.1f km · %d min\n".format(km, min))
                val used = trip.socUsed()
                if (used != null) append("Usó %d %% (≈ %.1f kWh)\n".format(used, trip.kwhUsed() ?: 0.0))
                trip.kwhPer100()?.let { append("%.1f kWh/100 km".format(it)) } ?: append("Consumo: falta más recorrido para calcularlo")
                append(coachingLine())
            }
        }
    }

    private fun coachingLine(): String {
        savings.finish()
        if (savings.episodes.isEmpty()) return ""
        return "\nConsejos seguidos: %d (≈ +%.0f Wh)\nNo seguidos: %d (≈ %.0f Wh sin ahorrar)".format(
            savings.followedCount, savings.savedWh, savings.notFollowedCount, savings.missedWh)
    }

    private fun tripJson(ended: Boolean): org.json.JSONObject = org.json.JSONObject()
        .put("id", tripId).put("inicio", tripId).put("fin", utcNow()).put("terminado", ended)
        .put("km", Math.round(trip.km() * 10) / 10.0).put("minutos", trip.minutes())
        .put("carga_usada", trip.socUsed() ?: org.json.JSONObject.NULL)
        .put("carga_inicial", trip.socStart() ?: org.json.JSONObject.NULL)
        .put("carga_final", trip.socNow() ?: org.json.JSONObject.NULL)
        .put("kwh", trip.kwhUsed()?.let { Math.round(it * 100) / 100.0 } ?: org.json.JSONObject.NULL)
        .put("kwh_100km", trip.kwhPer100()?.let { Math.round(it * 10) / 10.0 } ?: org.json.JSONObject.NULL)
        .put("wh_km", Math.round(learned.whPerKm() ?: trip.kwhPer100()?.let { it * 10 } ?: 130.0))
        .put("ahorro_wh", Math.round(savings.savedWh * 10) / 10.0)
        .put("perdido_wh", Math.round(savings.missedWh * 10) / 10.0)
        .put("seguidos", savings.followedCount).put("no_seguidos", savings.notFollowedCount)
        .put("tramos", savings.toJson(clockOffset))

    /** Cada minuto durante el viaje, y una vez al quedar detenido, envía el resumen al celular. */
    private fun syncToPhone(now: Long) {
        if (trip.km() < 0.3 || clockBad()) return
        val ended = stoppedScreen.visibility == View.VISIBLE
        val due = (ended && !syncedEnd) || now - lastSync >= 60_000
        if (!due) return
        if (ended) savings.finish()
        lastSync = now
        val body = tripJson(ended)
        scope.launch {
            val r = withContext(Dispatchers.IO) { phoneSync.send(body) }
            if (r == "ok" && ended) syncedEnd = true
            log("resumen al celular (terminado=$ended): $r")
        }
    }

    private fun showSettings(show: Boolean) {
        showingSettings = show
        settingsScreen.visibility = if (show) View.VISIBLE else View.GONE
        driveScreen.visibility = if (show) View.GONE else View.VISIBLE
        stoppedScreen.visibility = View.GONE
        gearButton.text = if (show) "✕" else "⚙"
        bindCamera()
    }

    /** De noche (20:00–7:00) baja el brillo y atenúa los colores, salvo que se use 'Pantalla oscura'. */
    private fun applyNight() {
        val hour = java.util.Calendar.getInstance().apply { timeInMillis = utcNow() }.get(java.util.Calendar.HOUR_OF_DAY)
        val night = hour >= 20 || hour < 7
        if (night == nightApplied) return
        nightApplied = night
        driveScreen.alpha = if (night) 0.6f else 1f
        stoppedScreen.alpha = if (night) 0.6f else 1f
        if (!dimmed) window.attributes = window.attributes.apply { screenBrightness = if (night) 0.05f else -1f }
    }

    private fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) tts?.language = Locale("es", "CL")
        }
    }

    private fun toggleVoice() {
        voice = !voice
        prefs.edit().putBoolean("voice", voice).apply()
        voiceButton.text = if (voice) "Voz: sí" else "Voz: no"
        if (voice) { initTts(); tts?.speak("avisos por voz activados", TextToSpeech.QUEUE_FLUSH, null, "voz") }
    }

    // ------------------------------------------------------------ calibración

    private fun calibrate() {
        AlertDialog.Builder(this)
            .setTitle("Calibrar pendiente (1 de 2)")
            .setMessage("Detén el auto (en P) y no toques el teléfono.\n\nPulsa 'Medir' y espera 3 segundos.")
            .setPositiveButton("Medir") { _, _ -> measure { first -> calibrateStep2(first) } }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun calibrateStep2(first: Vec) {
        AlertDialog.Builder(this)
            .setTitle("Calibrar pendiente (2 de 2)")
            .setMessage("Ahora detente en el MISMO lugar pero mirando en sentido contrario (da la vuelta) y pulsa 'Medir'.\n\n" +
                "Así se cancela la inclinación del lugar. Si estás en un lugar que sabes que es plano, puedes pulsar 'Terminar'.")
            .setPositiveButton("Medir") { _, _ -> measure { second -> finishCalibration(SlopeEstimator.upFromTwo(first, second)) } }
            .setNeutralButton("Terminar (es plano)") { _, _ -> finishCalibration(first.unit()) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun measure(done: (Vec) -> Unit) = scope.launch {
        Toast.makeText(this@MainActivity, "Midiendo… no toques el teléfono", Toast.LENGTH_SHORT).show()
        calibCount = 0
        calibSum = vec(0.0, 0.0, 0.0)
        delay(3_000)
        val sum = calibSum!!
        val n = calibCount
        calibSum = null
        if (n < 20) { Toast.makeText(this@MainActivity, "No llegaron datos del acelerómetro", Toast.LENGTH_LONG).show(); return@launch }
        done(sum * (1.0 / n))
    }

    private fun finishCalibration(up: Vec) {
        estimator.up = up
        estimator.resetForward()
        forwardSaved = false
        prefs.edit().putString("up", up.encode()).remove("forward").apply()
        AlertDialog.Builder(this)
            .setTitle("Calibración lista")
            .setMessage("Falta un paso automático: la próxima vez que manejes, acelera con decisión en línea recta " +
                "(y frena firme) un par de veces. La app aprende sola hacia dónde apunta el auto y te avisa.\n\n" +
                "Si mueves el teléfono o el soporte, vuelve a calibrar.")
            .setPositiveButton("Entendido", null)
            .show()
    }

    // ------------------------------------------------------------ envío a ABRP

    private fun startSendLoop() = scope.launch {
        while (isActive) {
            delay(2_000)
            if (!sending) continue
            val soc = filter.current("soc")
            val now = System.currentTimeMillis()
            val fresh = now - lastSocSeen < 60_000
            val due = now - lastSent >= 15_000 || (soc != lastSentSoc && now - lastSent >= 5_000)
            if (soc == null || !fresh) { statusView.text = "Esperando leer la carga en el tablero…"; continue }
            if (clockBad()) { statusView.text = "Esperando GPS: la fecha del teléfono está mal y ABRP la rechazaría"; continue }
            if (!due) continue

            val loc = location?.takeIf { utcNow() - it.time < 60_000 }
            val tlm = AbrpSender.buildTlm(
                utc = utcNow() / 1000, soc = soc, speed = speedNow(), charging = charging,
                odometer = filter.current("odo"), range = filter.current("range"),
                lat = loc?.latitude, lon = loc?.longitude, elevation = loc?.takeIf { it.hasAltitude() }?.altitude,
            )
            lastSent = now
            val key = keyField.text.toString().trim()
            val token = tokenField.text.toString().trim()
            val result = withContext(Dispatchers.IO) { AbrpSender.send(key, token, tlm) }
            log("envío $tlm → $result")
            if (result == "ok") {
                okCount++
                lastSendOk = System.currentTimeMillis()
                lastSentSoc = soc
                statusView.setTextColor(Color.rgb(80, 200, 120))
                statusView.text = "✔ Enviado a ABRP ${time.format(Date())} ($okCount envíos)"
            } else {
                statusView.setTextColor(Color.rgb(240, 90, 90))
                statusView.text = "✖ ${time.format(Date())} $result"
            }
        }
    }

    private fun toggleSending() {
        val key = keyField.text.toString().trim()
        val token = tokenField.text.toString().trim()
        if (!sending && (key.isEmpty() || token.isEmpty())) {
            Toast.makeText(this, "Falta la clave API o el token de ABRP", Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit().putString("key", key).putString("token", token).putBoolean("sending", !sending).apply()
        setSending(!sending)
    }

    private fun setSending(on: Boolean) {
        sending = on
        sendButton.text = if (sending) "Detener envío" else "Enviar a ABRP"
        statusView.setTextColor(Color.LTGRAY)
        statusView.text = if (sending) "Envío activado" else "Envío detenido"
        log(if (sending) "envío activado" else "envío detenido")
    }

    private fun toggleDim() {
        dimmed = !dimmed
        window.attributes = window.attributes.apply { screenBrightness = if (dimmed) 0.01f else -1f }
        dimButton.text = if (dimmed) "Pantalla normal" else "Pantalla oscura"
    }

    // ------------------------------------------------------------ interfaz

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); fitsSystemWindows = true }

        // --- Manejando
        bigSlope = TextView(this).apply { textSize = 30f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD); text = "—" }
        batteryView = TextView(this).apply { textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.END; text = "— %" }
        adviceView = TextView(this).apply { textSize = 17f; setTextColor(Color.WHITE); maxLines = 2 }
        profileView = ProfileView(this)
        tripView = TextView(this).apply { textSize = 12f; setTextColor(Color.LTGRAY) }
        dotsView = TextView(this).apply { textSize = 14f }
        driveScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(2))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(bigSlope, LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(batteryView, LinearLayout.LayoutParams(WRAP, WRAP))
                addView(View(context), LinearLayout.LayoutParams(dp(40), 1)) // espacio para ⚙
            })
            addView(adviceView)
            addView(profileView, LinearLayout.LayoutParams(MATCH, 0, 1f))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(tripView, LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(dotsView, LinearLayout.LayoutParams(WRAP, WRAP))
            })
        }

        // --- Detenido
        stoppedView = TextView(this).apply { textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        stoppedScreen = FrameLayout(this).apply {
            visibility = View.GONE
            addView(stoppedView, FrameLayout.LayoutParams(MATCH, MATCH))
        }

        // --- Configuración (la de antes: cámara + panel)
        val settings = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        settings.addView(preview, LinearLayout.LayoutParams(0, MATCH, 1f))
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4)) }
        slopeView = TextView(this).apply { textSize = 13f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD) }
        voiceButton = button(if (voice) "Voz: sí" else "Voz: no") { toggleVoice() }
        readingView = TextView(this).apply { textSize = 13f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD); text = "Apunta la cámara al tablero…" }
        statusView = TextView(this).apply { textSize = 11f; setTextColor(Color.LTGRAY); text = "Envío detenido" }
        rawView = TextView(this).apply { textSize = 10f; setTextColor(Color.GRAY) }
        keyField = field("Clave API de Iternio", prefs.getString("key", "")!!)
        tokenField = field("Token del auto (ABRP)", prefs.getString("token", "")!!)
        sendButton = button("Enviar a ABRP") { toggleSending() }
        dimButton = button("Pantalla oscura") { toggleDim() }
        panel.addView(readingView)
        panel.addView(statusView)
        panel.addView(slopeView)
        panel.addView(row(button("Calibrar") { calibrate() }, voiceButton))
        panel.addView(keyField)
        panel.addView(tokenField)
        panel.addView(row(sendButton))
        panel.addView(row(dimButton, button("Ayuda") { showHelp() }))
        panel.addView(row(button("Otras apps") { openOtherLauncher() }))
        panel.addView(rawView)
        settings.addView(ScrollView(this).apply { addView(panel) }, LinearLayout.LayoutParams(0, MATCH, 1f))
        settingsScreen = settings

        // --- Aviso que tapa la pantalla unos segundos
        alertView = TextView(this).apply {
            textSize = 20f; setTextColor(Color.BLACK); setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(250, 190, 60)); visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }

        gearButton = button("⚙") { showSettings(!showingSettings) }.apply { textSize = 16f; alpha = 0.7f }

        root.addView(driveScreen, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(stoppedScreen, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(settingsScreen, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(alertView, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(gearButton, FrameLayout.LayoutParams(dp(44), dp(40), Gravity.TOP or Gravity.END))
        return root
    }

    /** Abre la pantalla de inicio normal de Android (la que no es esta app). */
    private fun openOtherLauncher() {
        val home = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
        val other = packageManager.queryIntentActivities(home, 0).firstOrNull { it.activityInfo.packageName != packageName }
        if (other == null) { Toast.makeText(this, "No hay otra pantalla de inicio", Toast.LENGTH_SHORT).show(); return }
        startActivity(home.setClassName(other.activityInfo.packageName, other.activityInfo.name)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onBackPressed() {
        // Como pantalla de inicio, "atrás" no debe cerrar la app
        moveTaskToBack(true)
    }

    private fun showHelp() {
        val t = TextView(this).apply { text = HELP; textSize = 14f; setPadding(dp(20), dp(12), dp(20), dp(12)); setTextIsSelectable(true) }
        AlertDialog.Builder(this).setTitle("Cómo usar The Cat eye for ABRP").setView(ScrollView(this).apply { addView(t) })
            .setPositiveButton("Entendido", null).show()
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for (v in views) addView(v, LinearLayout.LayoutParams(0, WRAP, 1f))
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 11f; setOnClickListener { onClick() }
    }

    private fun field(hint: String, value: String) = EditText(this).apply {
        this.hint = hint; setText(value); isSingleLine = true; textSize = 12f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        private val HELP = """
            QUÉ HACE
            • Lee con la cámara el tablero del auto (carga %, velocidad, odómetro, autonomía y si está cargando) y lo envía a ABRP.
            • ABRP en tu celular recibe los datos desde internet: los teléfonos no necesitan conectarse entre sí.

            1. CLAVES (una sola vez)
            • Clave API: pídela gratis a Iternio (contact@iternio.com), indicando que es para enviar telemetría de tu propio auto.
            • Token: en ABRP → ajustes de tu auto → Live Data / Datos en vivo → Generic. Copia el token.
            • Escribe ambos en ⚙ (configuración). Quedan guardados.

            2. INSTALAR EL TELÉFONO
            • Ponlo en un soporte firme frente al tablero, en horizontal y derecho (el texto no debe verse de lado ni al revés).
            • Que se vea toda la pantalla del tablero, lo más grande posible, sin tapar tu visión ni la zona de los airbags.
            • Conéctalo a un cargador USB.
            • Internet: por Bluetooth desde tu celular ('Conexión compartida por Bluetooth' activada en él). La app se reconecta sola.

            PANTALLAS
            • Manejando: pendiente en grande (↗ ↘ →), consejo, carga y autonomía del tablero (NEDC, optimista) y, tras 20 km de viajes, la autonomía real estimada con tu consumo medido, perfil de altura del último km, resumen del viaje y tres puntos de estado: GPS · internet · ABRP (verde bien, rojo falla, gris apagado).
            • Detenido (1 minuto quieto después de un viaje): resumen del viaje (km, minutos, % y kWh usados, consumo). El consumo usa la batería de 31,4 kWh y se calcula desde 2 % usados y 2 km.
            • ⚙ abre la configuración (cámara, claves, calibrar, voz, ayuda); ✕ la cierra.
            • Avisos que tapan la pantalla 6 s (tócalos para cerrarlos): batería llena en bajada (casi no regenera), carga bajo 20 % y 10 %, sin internet.
            • De noche (20:00–7:00) el brillo y los colores bajan solos.

            3. COMPROBAR LA LECTURA (en ⚙)
            • Verás la carga, velocidad, etc. Un valor se acepta solo si se repite en varias imágenes seguidas.
            • Si algo no se lee, toca la imagen sobre los números: enfoca y ajusta la luz en ese punto (ayuda con reflejos).
            • 'Texto visto' muestra todo lo que la cámara reconoce, para ver qué falla.

            4. ENVIAR
            • Pulsa 'Enviar a ABRP'. Se envía cada 15 s, o antes si cambia la carga.
            • En verde: enviado bien. En rojo: el motivo del error (clave/token, sin internet, etc.).
            • Si la carga deja de verse por más de 1 minuto, se deja de enviar para no mandar datos viejos.
            • La velocidad sale del tablero; si no se ve, del GPS de este teléfono, que también envía la posición.

            5. 'PANTALLA OSCURA'
            • Baja el brillo al mínimo para que el teléfono se caliente menos y no moleste de noche. La cámara sigue funcionando.

            PENDIENTE Y CONSEJOS PARA AHORRAR
            • Arriba a la derecha: ↗ subida, → plano, ↘ bajada, con el % de pendiente y una sugerencia.
            • El teléfono debe estar MUY firme: si el soporte se mueve o vibra, la medición falla.
            • Calibrar (una vez, o si mueves el teléfono): botón 'Calibrar'. Mide detenido en un lugar, y luego detenido en el mismo lugar mirando al revés; así no necesitas un lugar plano.
            • Después, acelera con decisión en línea recta un par de veces: la app aprende sola hacia dónde apunta el auto.
            • Necesita el GPS (para restar las aceleraciones y frenadas, que si no parecerían pendiente).
            • En bajada sugiere hasta qué velocidad dejar que suba sin acelerar (máximo 110 km/h). Si usas el crucero, súbelo o suéltalo en esas bajadas: si no, el auto frena regenerando y pierde energía.
            • En subida: no aceleres para mantener la velocidad; deja que baje un poco.
            • Las cifras son estimaciones con datos aproximados del auto. Siempre mandan las señales y el tráfico.
            • 'Voz: sí' anuncia cada cambio de tramo, para no tener que mirar la pantalla.

            CRUCERO
            • La app detecta sola cuándo vas con crucero (la velocidad queda fija).
            • Terreno parejo → "buen momento para crucero". Terreno ondulado con crucero → "mejor sin crucero". Bajada con crucero → "súbelo o suéltalo".

            ¿SEGUISTE LOS CONSEJOS?
            • En cada subida o bajada la app evalúa si seguiste el consejo y estima la energía ahorrada o el ahorro que se perdió (en Wh; 1 kWh = 1000 Wh).
            • Bajada: frenar o regenerar para mantener la velocidad pierde ~1/3 de esa energía; dejar subir la velocidad la aprovecha.
            • Subida: bajar unos km/h ahorra resistencia del aire.
            • Son estimaciones con un modelo físico del auto.
            • El resumen se envía a la app 'Viajes' de tu celular por Bluetooth, y al detenerte te llega una notificación.

            FOTOS DEL INDICADOR
            • Mientras avanzas guarda una foto del tablero cada 5 s (máximo 200), en la carpeta 'fotos', para ajustar la lectura del gráfico Power/Charge.

            GRABACIÓN DE VIAJES
            • Cada viaje se graba solo (una fila por segundo: posición, altura, velocidad, carga, pendiente…) en la carpeta 'viajes' de la app.
            • Sirve para analizar las rutas que repites: pásalos al computador de vez en cuando.

            PANTALLA DE INICIO
            • The Cat eye for ABRP es la pantalla de inicio del teléfono: se abre sola al encenderlo y al tocar el botón de inicio.
            • 'Otras apps' lleva al inicio normal de Android (para usar otras aplicaciones o los Ajustes).
            • Para que deje de ser la pantalla de inicio: Ajustes → Aplicaciones → Aplicaciones predeterminadas → Aplicación de pantalla de inicio.

            REGISTRO
            • Cada envío queda anotado en un archivo abrpcam_….txt en la carpeta de la app.
        """.trimIndent()
    }
}
