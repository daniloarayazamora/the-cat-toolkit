package cl.faith.thecat.toolkit

import android.content.Context
import android.graphics.Color
import android.location.Location
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Resaltos (lomos de toro, pasos peatonales elevados), 10-dic, pedido del usuario.
 *
 * 10-dic noche, pedido del usuario: se borró todo lo medido y se parte de cero. PRIMERO se miden 100 resaltos del mapa
 * (calibración); mientras tanto no se detecta nada por cuenta propia ni se descartan los del mapa. Desde el 100, sí.
 * Cada resalto del mapa medido toma su nivel (bajo, medio, alto) de sus propias pasadas comparadas con el golpe típico
 * de los medidos (desde 10); el tipo del mapa solo se usa mientras no se ha medido.
 *
 * DETECCIÓN (acelerómetro del Moto, ~50 Hz, en el soporte): la aceleración vertical (sobre la gravedad promedio) da
 * dos golpes seguidos, uno por eje, separados por distancia entre ejes / velocidad (e-JS1: 2,39 m), y antes la calle
 * venía tranquila (en adoquines o calles rotas no se detecta nada). El lugar es donde iba el auto en el primer golpe.
 * Nivel (alto, medio, bajo): golpe / velocidad², que crece con la altura del resalto y no con lo rápido que se pase;
 * se usa la mediana de las pasadas. Umbrales provisorios: cada detección queda en resaltos_log.csv para afinarlos.
 *
 * MAPA: además los de OpenStreetMap (traffic_calming hump/bump/table/cushion), bajados con las calles. Lo detectado
 * manda: si se pasa 3 veces a 20 km/h o más por uno sin sentir nada, deja de avisarse.
 *
 * CALIBRACIÓN CON EL MAPA (10-dic, pedido del usuario: "cuando hay uno en el mapa, lo mides y esa es la altura correcta
 * de un lomo de toro, en vez del ruido del teléfono"): al pasar por uno del mapa se toma el golpe más fuerte de esos
 * segundos (golpe / velocidad²) y se guarda en resaltos_calib.json (y resaltos_calib.csv). Con 100 o más medidos:
 *  - lo detectado fuera del mapa con índice bajo la mitad del cuartil inferior de los medidos es ruido (no se guarda);
 *  - el nivel sale de la mediana de los medidos (≥ 1,6× alto, ≥ 0,6× medio, si no bajo).
 * Además, 3 o más "golpes" seguidos a menos de 60 m uno de otro son calle mala, no resaltos: se borran.
 * Lo detectado que no está en el mapa se guarda y se avisa después; sin calibración, recién desde la 2.ª vez que se siente.
 *
 * AVISOS en el camino que viene ([Drive] lastAhead), 10-dic con bips (si la voz está activa):
 *  - Visual: señas de color en la ventanita de alturas (los 4 km que vienen); la próxima, más grande desde donde hay
 *    que empezar a soltar (velocidad del nivel: alto 15, medio 25, bajo 35 km/h). Sin recuadro aparte.
 *  - Bips: 3 lejos (yendo ya a la velocidad del nivel, medio 20–30 km/h, es lo único que suena); rápido, otros 3 donde
 *    frenando suave llegas bien, y después bips más seguidos y agudos mientras más pasado vengas (la frenada que haría
 *    falta contra una suave). Se callan si vienes frenando lo suficiente. También en el tramo anunciado por voz (pedido del usuario: la voz y los bips).
 *  - Voz: 3 o más en el próximo kilómetro → "Tienes 3 resaltos en el próximo kilómetro" (en ese tramo la seña no se agranda).
 */
object Resaltos {
    enum class Nivel(val nombre: String, val kmh: Int, val color: Int) {
        ALTO("alto", 15, Color.rgb(200, 40, 40)),
        MEDIO("medio", 25, Color.rgb(230, 120, 20)),
        BAJO("bajo", 35, Color.rgb(200, 170, 20)),
    }

    private const val WHEELBASE_M = 2.39
    const val ENTRE_EJES_M = WHEELBASE_M
    /** El alto estimado de los medidos a mano se muestra y fija el nivel solo cuando se haya validado. */
    const val CM_VALIDADO = false
    private const val TRIG = 1.6            // m/s² verticales para el primer golpe
    private const val CALM = 0.9            // calle tranquila antes (promedio de |vertical|)
    private const val MERGE_M = 18.0
    private const val PATH_M = 12.0         // a cuánto del camino que viene cuenta como "en el camino"
    private const val WINDOW_M = 1_000.0
    private const val VOICE_MIN = 3
    /** Barra de resaltos (12-dic): 400 m por omisión. */
    const val BAR_M = 400.0
    private const val ALTO_IDX = 0.12
    private const val MEDIO_IDX = 0.05

    class R(
        val id: String, var lat: Double, var lon: Double,
        var hits: Int = 0, var misses: Int = 0,
        val idx: MutableList<Double> = mutableListOf(), var last: Long = 0L, var osm: String? = null,
        /** 17-dic (pedido del usuario): medido a mano (doble toque, pasando despacio) = dato oficial; [cm]: alto estimado. */
        var oficial: Boolean = false, var cm: Double? = null,
    ) {
        val learned get() = hits > 0 || misses > 0
        val mediana get() = if (idx.isEmpty()) null else idx.sorted()[idx.size / 2]
        fun nivel(): Nivel {
            // 17-dic: el alto medido (cm) aún no fija el nivel: a 16-25 km/h daba 13-18 cm (la suspensión lo infla);
            // se valida primero con las pasadas lentas y la cinta de medir
            if (oficial && CM_VALIDADO) cm?.let { return if (it >= 7.0) Nivel.ALTO else if (it >= 4.0) Nivel.MEDIO else Nivel.BAJO }
            val m = mediana; val ref = refMedian()
            // Medido y con referencia (10 o más del mapa medidos): bajo, medio o alto comparado con el típico
            if (m != null && ref != null) return if (m >= ref * 1.6) Nivel.ALTO else if (m >= ref * 0.6) Nivel.MEDIO else Nivel.BAJO
            // Detectado por cuenta propia sin referencia (no debería pasar: se detecta desde 100 medidos)
            if (m != null && osm == null) return if (m >= ALTO_IDX) Nivel.ALTO else if (m >= MEDIO_IDX) Nivel.MEDIO else Nivel.BAJO
            // Aún sin medir: lo que dice el tipo del mapa, provisorio
            return when (osm) { "bump" -> Nivel.ALTO; "cushion" -> Nivel.BAJO; else -> Nivel.MEDIO }
        }
        /**
         * Se avisa: del mapa, o detectado y creíble (con calibración: índice sobre el mínimo de un resalto de verdad;
         * sin ella: sentido 2 o más veces), y no descartado por pasadas sin golpe.
         */
        val activo get(): Boolean {
            if (oficial) return true
            if (misses >= 3 && misses > hits * 2) return false
            if (osm != null) return true
            if (hits == 0) return false
            val min = minIdx()
            return if (min != null) (mediana ?: 0.0) >= min else hits >= 2
        }
    }

    // ------------------------------------------------------------ datos

    private var app: Context? = null

    // ------------------------------------------------------------ calibración con los del mapa

    private class Cal(val id: String, val peak: Double, val v: Double, val idx: Double, val ts: Long)
    private val calib = mutableListOf<Cal>()
    /** 10-dic noche (pedido del usuario): primero se miden 100 resaltos del mapa; recién ahí se detecta por cuenta propia. */
    private const val CALIB_MIN = 100
    private fun calibFile(c: Context) = File(c.filesDir, "resaltos_calib.json")

    /** Índice típico de un resalto del mapa medido (mediana), o null si aún hay menos de [CALIB_MIN]. */
    fun calibMedian(): Double? = synchronized(lock) {
        if (calib.size < CALIB_MIN) null else calib.map { it.idx }.sorted()[calib.size / 2]
    }
    /** Mínimo para creer que un golpe es un resalto: la mitad del cuartil inferior de los medidos. */
    fun minIdx(): Double? = synchronized(lock) {
        if (calib.size < CALIB_MIN) null else calib.map { it.idx }.sorted()[calib.size / 4] * 0.5
    }
    fun calibCount(): Int = synchronized(lock) { calib.size }
    /**
     * Para el nivel (bajo, medio, alto) de cada resalto medido: el golpe típico de los medidos del mapa, ya desde 10
     * (10-dic noche, pedido del usuario: el mapa solo da la ubicación, el nivel sale de medirlos).
     */
    fun refMedian(): Double? = synchronized(lock) {
        if (calib.size < 10) null else calib.map { it.idx }.sorted()[calib.size / 2]
    }

    // Vertical de los últimos ~12 s (reloj desde el encendido): para medir el golpe al pasar por uno del mapa
    private val vbuf = ArrayDeque<Pair<Long, Double>>()

    /** Golpe más fuerte cerca de [tMs] (la hora del GPS va atrasada y desplazada: ventana de −4 s a +2,5 s). */
    private fun peakAround(tMs: Long): Double = synchronized(vbuf) {
        vbuf.filter { it.first in (tMs - 4_000)..(tMs + 2_500) }.maxOfOrNull { it.second } ?: 0.0
    }

    /** Se pasó por un resalto del mapa a [v] m/s: se mide el golpe y queda como referencia. Devuelve si se sintió. */
    private fun calibrate(c: Context, r: R, tMs: Long, v: Double): Boolean {
        if (v < 2.5 || v > 15.0) return false               // 9–54 km/h: más lento no golpea, más rápido el GPS falla más
        val peak = peakAround(tMs)
        if (peak < 1.0) return false                        // nada: puede estar mal puesto en el mapa (cuenta como pasada sin golpe)
        val idx = peak / (v * v)
        synchronized(lock) {
            calib += Cal(r.id, peak, v, idx, System.currentTimeMillis())
            while (calib.size > 300) calib.removeAt(0)
            val a = JSONArray()
            for (k in calib) a.put(JSONObject().put("id", k.id).put("peak", k.peak).put("v", k.v).put("idx", k.idx).put("ts", k.ts))
            runCatching { calibFile(c).writeText(a.toString()) }
            // El nivel de este resalto sale de sus propias pasadas (mediana), no del tipo que dice el mapa
            val l = learned.firstOrNull { it.id == r.id } ?: learned.firstOrNull { meters(r.lat, r.lon, it.lat, it.lon) < MERGE_M }
                ?: R("r" + System.currentTimeMillis(), r.lat, r.lon, osm = r.osm).also { learned += it }
            l.hits++; l.idx += idx; l.last = System.currentTimeMillis()
            save(c)
        }
        runCatching {
            val f = File(c.getExternalFilesDir(null) ?: c.filesDir, "resaltos_calib.csv")
            if (!f.exists()) f.writeText("hora,id,lat,lon,golpe_ms2,vel_kmh,indice,tipo_mapa\n")
            f.appendText(String.format(java.util.Locale.US, "%d,%s,%.6f,%.6f,%.2f,%.1f,%.4f,%s\n", System.currentTimeMillis(), r.id, r.lat, r.lon, peak, v * 3.6, idx, r.osm ?: ""))
        }
        Events.init(c); Events.add(String.format(java.util.Locale.US, "resalto del mapa medido: golpe %.1f a %.0f km/h (%d de %d)", peak, v * 3.6, calibCount(), CALIB_MIN))
        return true
    }

    // Detecciones recientes (para reconocer calle mala: golpes seguidos a pocos metros)
    private class Det(val t: Long, val lat: Double, val lon: Double, val created: String?)
    private val recent = ArrayDeque<Det>()
    private val learned = mutableListOf<R>()
    private val osmTiles = HashMap<String, List<R>>()
    private val lock = Any()
    private var loaded = false

    private fun file(c: Context) = File(c.filesDir, "resaltos.json")
    private fun osmDir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "velocidades").apply { mkdirs() }

    private fun load(c: Context): Unit { synchronized(lock) {
        if (loaded) return
        loaded = true; app = c.applicationContext
        // Una vez (10-dic noche, pedido del usuario): se borra todo lo medido y se parte de cero con los del mapa
        val pr0 = c.getSharedPreferences("resaltos", 0)
        if (!pr0.getBoolean("desde_cero_100", false)) {
            val ext = c.getExternalFilesDir(null) ?: c.filesDir
            val n = listOf(file(c), calibFile(c), File(ext, "resaltos_log.csv"), File(ext, "resaltos_calib.csv")).count { it.exists() && it.delete() }
            pr0.edit().putBoolean("desde_cero_100", true).putBoolean("limpio_rafagas", true).apply()
            Events.init(c); Events.add("resaltos: mediciones borradas ($n archivos); se miden $CALIB_MIN del mapa antes de detectar por cuenta propia")
        }
        runCatching {
            val a = JSONArray(file(c).readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val ix = o.optJSONArray("idx")
                learned += R(o.getString("id"), o.getDouble("lat"), o.getDouble("lon"), o.optInt("hits"), o.optInt("misses"),
                    MutableList(ix?.length() ?: 0) { ix!!.getDouble(it) }, o.optLong("last"), o.optString("osm").ifEmpty { null },
                    o.optBoolean("oficial"), if (o.has("cm")) o.getDouble("cm") else null)
            }
        }
        runCatching {
            val a = JSONArray(calibFile(c).readText())
            for (i in 0 until a.length()) a.getJSONObject(i).let { calib += Cal(it.getString("id"), it.getDouble("peak"), it.getDouble("v"), it.getDouble("idx"), it.getLong("ts")) }
        }
        // Una vez (10-dic): fuera las ráfagas de ruido ya guardadas (3+ detectados fuera del mapa a < 60 m y < 30 s)
        val pr = c.getSharedPreferences("resaltos", 0)
        if (!pr.getBoolean("limpio_rafagas", false)) {
            val solo = learned.filter { it.osm == null && it.hits > 0 }
            val ruido = solo.filter { r -> solo.count { o -> o !== r && abs(o.last - r.last) < 30_000 && meters(r.lat, r.lon, o.lat, o.lon) < 60 } >= 2 }.toSet()
            if (ruido.isNotEmpty()) { learned.removeAll(ruido); Events.init(c); Events.add("resaltos: ${ruido.size} detecciones de calle mala borradas") }
            pr.edit().putBoolean("limpio_rafagas", true).apply()
            if (ruido.isNotEmpty()) saveLater = true
        }
    } }

    private var saveLater = false

    private fun save(c: Context) = synchronized(lock) {
        saveLater = false
        val a = JSONArray()
        for (r in learned) a.put(JSONObject().put("id", r.id).put("lat", r.lat).put("lon", r.lon).put("hits", r.hits)
            .put("misses", r.misses).put("idx", JSONArray(r.idx.takeLast(9))).put("last", r.last).apply { r.osm?.let { put("osm", it) }; if (r.oficial) put("oficial", true); r.cm?.let { put("cm", it) } })
        runCatching { file(c).writeText(a.toString()) }
    }

    /**
     * Resalto medido a mano (17-dic): queda como oficial donde estaba la rueda delantera al subirlo. Si ya había uno a menos
     * de 15 m (aprendido o del mapa) se convierte en oficial; si no, se agrega. [cm] null = no se pudo estimar el alto.
     */
    fun medido(c: Context, lat: Double, lon: Double, cm: Double?) {
        load(c)
        synchronized(lock) {
            val r = learned.filter { meters(lat, lon, it.lat, it.lon) < 15 }.minByOrNull { meters(lat, lon, it.lat, it.lon) }
                ?: osmTiles.values.flatten().filter { meters(lat, lon, it.lat, it.lon) < 15 }.minByOrNull { meters(lat, lon, it.lat, it.lon) }
                    ?.let { o -> R(o.id, o.lat, o.lon, osm = o.osm).also { learned += it } }
                ?: R("med_${System.currentTimeMillis()}", lat, lon).also { learned += it }
            r.oficial = true; r.hits += 1; r.misses = 0; r.last = System.currentTimeMillis()
            if (cm != null) r.cm = r.cm?.let { (it + cm) / 2 } ?: cm
            if (r.osm == null) { r.lat = lat; r.lon = lon }
        }
        save(c)
    }

    /** Los medidos a mano (para la pantalla y el copiloto). */
    fun oficiales(c: Context): List<R> { load(c); return synchronized(lock) { learned.filter { it.oficial } } }

    fun count(c: Context): Pair<Int, Int> { load(c); return synchronized(lock) { learned.count { it.hits > 0 } to osmTiles.values.sumOf { it.size } } }

    /** Todos los que se avisan cerca de (lat, lon): lo detectado y lo del mapa que no tenga uno detectado al lado. */
    private fun near(lat: Double, lon: Double, radiusM: Double): List<R> = synchronized(lock) {
        val l = learned.filter { meters(lat, lon, it.lat, it.lon) < radiusM }
        val o = osmTiles.values.flatten().filter { meters(lat, lon, it.lat, it.lon) < radiusM && learned.none { x -> meters(x.lat, x.lon, it.lat, it.lon) < MERGE_M } }
        (l + o).filter { it.activo }
    }

    // ------------------------------------------------------------ OpenStreetMap

    private val osmWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val osmPending = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Los resaltos del mapa en el cuadro [key] (mismo cuadro que las calles): del archivo o de Overpass. */
    fun ensureOsm(c: Context, key: String, servers: List<String>) {
        load(c)
        if (synchronized(lock) { osmTiles.containsKey(key) } || !osmPending.add(key)) return
        osmWorker.execute {
            try {
                val f = File(osmDir(c), "resaltos_$key.json")
                val text = if (f.exists() && System.currentTimeMillis() - f.lastModified() < 60L * 86_400_000) f.readText() else {
                    val b = SpeedLimits.tileBounds(key)
                    val q = "[out:json][timeout:25];node[\"traffic_calming\"~\"^(hump|bump|table|cushion|yes)$\"](${b[0]},${b[1]},${b[2]},${b[3]});out;"
                    val body = "data=" + java.net.URLEncoder.encode(q, "UTF-8")
                    val t = servers.firstNotNullOfOrNull { url ->
                        runCatching {
                            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                            conn.connectTimeout = 15_000; conn.readTimeout = 60_000
                            conn.requestMethod = "POST"; conn.doOutput = true
                            conn.setRequestProperty("User-Agent", "TheCatToolkit/1.0 (uso personal)")
                            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                            conn.outputStream.use { it.write(body.toByteArray()) }
                            if (conn.responseCode != 200) error("HTTP ${conn.responseCode}")
                            conn.inputStream.bufferedReader().readText()
                        }.getOrNull()
                    } ?: return@execute
                    f.writeText(t); Thread.sleep(2_000); t
                }
                val el = JSONObject(text).optJSONArray("elements") ?: JSONArray()
                val list = (0 until el.length()).map { el.getJSONObject(it) }.filter { it.has("lat") }.map {
                    R("osm" + it.optLong("id"), it.getDouble("lat"), it.getDouble("lon"), osm = it.optJSONObject("tags")?.optString("traffic_calming") ?: "yes")
                }
                synchronized(lock) { osmTiles[key] = list }
            } catch (_: Throwable) {
            } finally { osmPending.remove(key) }
        }
    }

    // ------------------------------------------------------------ detección

    private val g = DoubleArray(3)
    private var gOk = false
    private var lastT = 0L
    private var rough = 0.0
    private var state = 0               // 0 nada, 1 primer golpe, 2 esperando el segundo
    private var t0 = 0L
    private var peak1 = 0.0
    private var peak2 = 0.0
    private var v0 = 0.0
    private var roughAt0 = 0.0
    private var pos0: DoubleArray? = null
    private var quietUntil = 0L

    /** Muestra del acelerómetro (m/s², [tMs] reloj desde el encendido) con la velocidad (m/s) y la última posición. */
    fun onAccel(c: Context, tMs: Long, x: Double, y: Double, z: Double, speed: Double?, loc: Location?) {
        val dt = if (lastT == 0L) 0.02 else ((tMs - lastT).coerceIn(1, 500)) / 1000.0
        lastT = tMs
        if (!gOk) { g[0] = x; g[1] = y; g[2] = z; gOk = true; return }
        val k = dt / (1.5 + dt)
        g[0] += (x - g[0]) * k; g[1] += (y - g[1]) * k; g[2] += (z - g[2]) * k
        val gn = sqrt(g[0] * g[0] + g[1] * g[1] + g[2] * g[2]).takeIf { it > 5 } ?: return
        val vert = abs((x * g[0] + y * g[1] + z * g[2]) / gn - gn)
        synchronized(vbuf) { vbuf.addLast(tMs to vert); while (vbuf.isNotEmpty() && tMs - vbuf.first().first > 12_000) vbuf.removeFirst() }
        when (state) {
            0 -> {
                if (calibCount() >= CALIB_MIN && tMs >= quietUntil && speed != null && speed in 2.5..25.0 && vert > TRIG && rough < CALM && loc != null) {
                    state = 1; t0 = tMs; peak1 = vert; peak2 = 0.0; v0 = speed; roughAt0 = rough
                    pos0 = posAt(loc, tMs)
                } else rough += (vert - rough) * (dt / (2.0 + dt))
            }
            else -> {
                val gap = WHEELBASE_M / v0 * 1000
                val since = tMs - t0
                if (since <= 200 && since < gap * 0.5) peak1 = max(peak1, vert)
                else if (since >= gap * 0.55 && since <= gap * 1.6) { if (vert > max(1.0, 0.35 * peak1)) peak2 = max(peak2, vert) }
                if (since > gap * 1.6 + 100) {
                    val p = pos0
                    if (peak2 > 0 && p != null) found(c, p[0], p[1], max(peak1, peak2), v0)
                    state = 0; quietUntil = tMs + 1_000; rough = roughAt0
                }
            }
        }
    }

    /** Dónde iba el auto en [tMs]: la última posición corrida según la velocidad y el rumbo. */
    private fun posAt(l: Location, tMs: Long): DoubleArray {
        val ago = (tMs - l.elapsedRealtimeNanos / 1_000_000) / 1000.0
        if (!l.hasBearing() || !l.hasSpeed() || ago <= 0 || ago > 3) return doubleArrayOf(l.latitude, l.longitude)
        val d = l.speed * ago; val b = Math.toRadians(l.bearing.toDouble())
        return doubleArrayOf(l.latitude + d * cos(b) / 110_540.0, l.longitude + d * kotlin.math.sin(b) / (111_320.0 * cos(Math.toRadians(l.latitude))))
    }

    private fun found(c: Context, lat: Double, lon: Double, peak: Double, v: Double) {
        load(c)
        val idx = peak / (v * v)
        val now = System.currentTimeMillis()
        val enMapa = synchronized(lock) { osmTiles.values.flatten().any { meters(lat, lon, it.lat, it.lon) < MERGE_M } }
        fun ruido(por: String) {
            runCatching {
                val f = File(c.getExternalFilesDir(null) ?: c.filesDir, "resaltos_log.csv")
                if (!f.exists()) f.writeText("hora,lat,lon,golpe_ms2,vel_kmh,indice,nivel,pasadas\n")
                f.appendText(String.format(java.util.Locale.US, "%d,%.6f,%.6f,%.2f,%.1f,%.4f,ruido_%s,0\n", now, lat, lon, peak, v * 3.6, idx, por))
            }
        }
        // Calle mala: con 2 o más golpes en los últimos 20 s a menos de 60 m, son todos ruido (los nuevos se borran)
        synchronized(lock) {
            while (recent.isNotEmpty() && now - recent.first().t > 20_000) recent.removeFirst()
            val cerca = recent.filter { meters(lat, lon, it.lat, it.lon) < 60 }
            if (!enMapa && cerca.size >= 2) {
                val borrar = cerca.mapNotNull { it.created }.toSet()
                if (learned.removeAll { it.id in borrar && it.hits <= 1 && it.osm == null }) save(c)
                recent.addLast(Det(now, lat, lon, null))
                ruido("seguidos"); return
            }
        }
        // Con calibración: un golpe mucho más débil que los resaltos del mapa medidos es ruido
        val min = minIdx()
        if (!enMapa && min != null && idx < min) { ruido("debil"); return }
        val r = synchronized(lock) {
            val hit = learned.minByOrNull { meters(lat, lon, it.lat, it.lon) }?.takeIf { meters(lat, lon, it.lat, it.lon) < MERGE_M }
            if (hit != null) {
                // El lugar se afina con cada pasada (promedio)
                hit.lat = (hit.lat * hit.hits + lat) / (hit.hits + 1); hit.lon = (hit.lon * hit.hits + lon) / (hit.hits + 1)
                hit.hits++; hit.idx += idx; hit.last = now; hit
            } else {
                val o = osmTiles.values.flatten().filter { meters(lat, lon, it.lat, it.lon) < MERGE_M }.minByOrNull { meters(lat, lon, it.lat, it.lon) }
                R("r$now", lat, lon, 1, 0, mutableListOf(idx), now, o?.osm).also { learned += it }
            }
        }
        synchronized(lock) { recent.addLast(Det(now, lat, lon, r.id.takeIf { r.hits == 1 })) }
        // Se sintió: no cuenta como pasada sin golpe (ni la suya ni la del mapa que tenía al lado)
        synchronized(lock) {
            val all = learned + osmTiles.values.flatten()
            // (los del mapa se quedan: al pasar se miden igual, y como se sintió no cuentan como pasada sin golpe)
            passed.keys.removeAll { id -> (id == r.id || all.any { it.id == id && meters(lat, lon, it.lat, it.lon) < MERGE_M }) && all.firstOrNull { it.id == id }?.osm == null }
        }
        save(c)
        runCatching {
            val f = File(c.getExternalFilesDir(null) ?: c.filesDir, "resaltos_log.csv")
            if (!f.exists()) f.writeText("hora,lat,lon,golpe_ms2,vel_kmh,indice,nivel,pasadas\n")
            f.appendText(String.format(java.util.Locale.US, "%d,%.6f,%.6f,%.2f,%.1f,%.4f,%s,%d\n", now, lat, lon, peak, v * 3.6, idx, r.nivel().nombre, r.hits))
        }
        Events.init(c); Events.add(String.format(java.util.Locale.US, "resalto %s detectado a %.0f km/h (pasada %d)", r.nivel().nombre, v * 3.6, r.hits))
    }

    // ------------------------------------------------------------ avisos

    private var odo = 0.0
    private var lastTick = 0L
    private var stretchEnd = -1.0            // tramo anunciado por voz (en [odo]): sin ventanita
    private val prevD = HashMap<String, Double>()
    private val passed = HashMap<String, Triple<Long, Double, Long>>()   // id → (hora, velocidad m/s, reloj desde el encendido) al pasarlo

    /** Cada segundo durante el viaje. [say] habla (si la voz está activa). */
    /** Última posición y velocidad del viaje (para la medición manual con doble toque, [ResaltoSenal.marcar]). */
    @Volatile var ultimaUbic: Location? = null
    @Volatile var ultimaVel = 0.0

    fun tick(c: Context, path: List<Triple<Double, Double, Double>>, loc: Location?, speedMs: Double?, voiceOn: Boolean, say: (String) -> Unit) {
        ultimaUbic = loc ?: ultimaUbic; ultimaVel = speedMs ?: 0.0
        if (loc != null) ResaltoSenal.ubic(SystemClock.elapsedRealtime(), loc.latitude, loc.longitude)
        load(c)
        val now = SystemClock.elapsedRealtime()
        val dt = if (lastTick == 0L) 0.0 else ((now - lastTick) / 1000.0).coerceIn(0.0, 3.0)
        lastTick = now
        val v = speedMs ?: 0.0
        odo += v * dt
        // Pasadas sin golpe: a 20 km/h o más un resalto de verdad se siente
        val wall = System.currentTimeMillis()
        passed.entries.removeAll { (id, p) ->
            if (wall - p.first < 5_000) false else {
                // Uno del mapa: se mide el golpe (referencia de un resalto de verdad); si se sintió, no es pasada sin golpe
                val r = synchronized(lock) { learned.firstOrNull { it.id == id } ?: osmTiles.values.flatten().firstOrNull { it.id == id } }
                if (r != null) ResaltoSenal.passed(id, r.osm, r.lat, r.lon, p.second, p.third)   // 15-dic: señal cruda para la forma
                val felt = r?.osm != null && runCatching { calibrate(c, r, p.third, p.second) }.getOrDefault(false)
                if (!felt && p.second * 3.6 >= 20 && calibCount() >= CALIB_MIN) miss(c, id)
                true
            }
        }
        if (saveLater) save(c)
        ResaltoSenal.tick(c)
        if (loc == null || path.size < 2) { marcas = emptyList(); barra = null; show(c, null, 0.0); return }
        val ahead = along(path, loc.latitude, loc.longitude, Horizon.AHEAD_M)
        marcas = ahead.map { it.second to it.first.nivel() }
        // Los que estaban a menos de 40 m y ya no están adelante: se pasaron
        val ids = ahead.map { it.first.id }.toSet()
        for ((id, d) in prevD) if (d < 40 && id !in ids) passed[id] = Triple(wall, v, now)
        prevD.clear(); ahead.forEach { (r, d) -> prevD[r.id] = d }

        if (odo > stretchEnd + 50) stretchEnd = -1.0
        val window = ahead.filter { it.second <= WINDOW_M }
        // Barra (12-dic, pedido del usuario): 400 m; con 3 o más en el próximo kilómetro abarca hasta el último del tramo y se
        // va achicando con el avance hasta volver a 400 m
        if (window.size >= VOICE_MIN) barTramoFin = max(barTramoFin, odo + window.last().second)
        if (barTramoFin >= 0 && odo > barTramoFin + 20) barTramoFin = -1.0
        val rango = if (barTramoFin > odo) max(BAR_M, barTramoFin - odo + 30) else BAR_M
        val enBarra = ahead.filter { it.second <= rango }.map { it.second to it.first.nivel() }
        val cms = ahead.filter { it.second <= rango }.map { if (it.first.oficial) (if (CM_VALIDADO) it.first.cm else null) ?: -1.0 else null }
        if (voiceOn) {
            if (stretchEnd < 0 && window.size >= VOICE_MIN) {
                say("Tienes ${window.size} resaltos en el próximo kilómetro.")
                Events.init(c); Events.add("aviso: ${window.size} resaltos en el próximo kilómetro")
                stretchEnd = odo + window.last().second
            }
            // El tramo anunciado se alarga con los que siguen pegados (a menos de 400 m del último)
            if (stretchEnd >= 0) for ((_, d) in window) if (odo + d <= stretchEnd + 400) stretchEnd = max(stretchEnd, odo + d)
        }
        val next = ahead.firstOrNull { (_, d) -> stretchEnd < 0 || odo + d > stretchEnd + 1 }
        // Frenada medida (para saber si ya vienes bajando bien): de la velocidad de hace ~2 s
        speeds.addLast(now to v); while (speeds.size > 3) speeds.removeFirst()
        val decel = speeds.first().let { (t, v1) -> if (now - t >= 1_500) (v1 - v) / ((now - t) / 1000.0) else 0.0 }
        // 10-dic: los bips van siempre, también en el tramo anunciado por voz (la ventanita no)
        val first = ahead.firstOrNull()
        val cr = runCatching { alongPts(path, loc.latitude, loc.longitude, cruces, rango) }.getOrDefault(emptyList())
        if (first == null) { barra = Barra(rango, emptyList(), 0, odo, cr); show(c, null, 0.0); bips(c, null, 0.0, 0.0, 0.0); return }
        val (r, d) = first
        val n = r.nivel()
        val vt = n.kmh / 3.6
        val ok = (n.kmh + 5) / 3.6                     // medio: llegar a 20–30 km/h
        // Cerca: desde aquí, frenando suave (1,2 m/s², con 1 s para reaccionar) llegas a la velocidad del nivel.
        // Lejos: bastante antes (4 s o 60 m más), para empezar a soltar el acelerador con calma.
        val near = max(0.0, v * v - vt * vt) / (2 * 1.2) + v
        val far = near + max(4 * v, 60.0)
        // Círculo de la barra: verde sin resaltos o a buena velocidad; amarillo, hay que bajar; rojo, ya no alcanzas a frenar
        // bien (más de 2,5 m/s² para llegar a la velocidad del nivel)
        val reqBar = (v * v - ok * ok) / (2 * max(d - v * 0.5, 1.0))
        val estado = when {
            d > rango || v <= ok -> 0
            reqBar > 2.5 -> 2
            d <= far -> 1
            else -> 0
        }
        barra = Barra(rango, enBarra, estado, odo, cr, cms)
        val vis = next?.takeIf { it.first.id == r.id }
        show(c, if (vis != null && d <= max(far, 40.0) && d <= 400) n else null, d)
        if (r.id != beepId) { beepId = r.id; farDone = false; nearDone = false }
        if (!voiceOn) { bips(c, null, 0.0, 0.0, 0.0); return }
        // 3 bips siempre, una vez por resalto: yendo ya a la velocidad correcta es lo único que suena (a ~5 s o 60 m)
        if (!farDone && d <= (if (v <= ok) max(5 * v, 60.0) else far)) { farDone = true; play(c, rafaga) }
        if (v <= ok) { bips(c, null, 0.0, 0.0, 0.0); return }
        // Rápido: otros 3 donde frenando suave llegas bien
        if (!nearDone && d <= near) { nearDone = true; farDone = true; play(c, rafaga); nearAt = now }
        // Y después bips según lo pasado que vengas (10-dic, pedido del usuario: la velocidad más que la distancia):
        // se callan si vienes frenando lo suficiente
        val req = (v * v - ok * ok) / (2 * max(d, 1.0))
        val good = decel > 0.3 && decel >= 0.8 * req
        bips(c, if (nearDone && now - nearAt > 600 && !good) r.id else null, d, v, ok)
    }

    // ------------------------------------------------------------ bips (10-dic, pedido del usuario)

    private val speeds = ArrayDeque<Pair<Long, Double>>()
    private var beepId: String? = null
    private var farDone = false
    private var nearDone = false
    private var nearAt = 0L
    private var pool: android.media.SoundPool? = null
    private var bip = 0
    private var rafaga = 0
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var loopId: String? = null
    private var loopD = 0.0
    private var loopV = 0.0
    private var loopAt = 0L

    private fun sounds(c: Context): android.media.SoundPool {
        pool?.let { return it }
        val p = android.media.SoundPool.Builder().setMaxStreams(2).setAudioAttributes(android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
        bip = p.load(c.applicationContext, cl.faith.thecat.toolkit.R.raw.resalto_bip, 1)
        rafaga = p.load(c.applicationContext, cl.faith.thecat.toolkit.R.raw.resalto_rafaga, 1)
        pool = p
        return p
    }

    private fun play(c: Context, id: Int, rate: Float = 1f) { runCatching { sounds(c).play(id, 1f, 1f, 1, 0, rate) } }

    /** Bips acercándose al resalto [id] (null = callar), con la distancia y velocidad del último segundo. */
    /**
     * Bips hacia el resalto [id] (null = callar) con la distancia y velocidad del último segundo. Lo que manda es cuánto
     * habría que frenar para llegar a [ok] m/s: hasta una frenada suave (1,2 m/s²) no suena nada; al doble, un bip cada
     * ~0,2 s; desde 4 veces, seguidos (~0,07 s) y más agudos.
     */
    private fun bips(c: Context, id: String?, d: Double, v: Double, ok: Double) {
        sounds(c)
        if (id == null) { loopId = null; handler.removeCallbacksAndMessages(null); return }
        loopD = d; loopV = v; loopOk = ok; loopAt = SystemClock.elapsedRealtime()
        if (loopId == id) return
        loopId = id
        handler.removeCallbacksAndMessages(null)
        val step = object : Runnable {
            override fun run() {
                if (loopId != id) return
                val left = loopD - loopV * (SystemClock.elapsedRealtime() - loopAt) / 1000.0
                if (left <= 3) { loopId = null; return }
                val u = (loopV * loopV - loopOk * loopOk) / (2 * left) / COMFORT
                if (u < 1) { handler.postDelayed(this, 250); return }
                play(c, bip, (1 + 0.25 * ((u - 1) / 3).coerceIn(0.0, 1.0)).toFloat())
                handler.postDelayed(this, (600 * Math.pow(u, -1.55)).toLong().coerceIn(70, 600))
            }
        }
        handler.post(step)
    }

    private const val COMFORT = 1.2
    private var loopOk = 0.0

    private fun miss(c: Context, id: String): Unit { synchronized(lock) {
        val r = learned.firstOrNull { it.id == id } ?: osmTiles.values.flatten().firstOrNull { it.id == id }?.let { o ->
            learned.firstOrNull { meters(o.lat, o.lon, it.lat, it.lon) < MERGE_M }
                ?: R("r" + System.currentTimeMillis(), o.lat, o.lon, osm = o.osm).also { learned += it }
        } ?: return
        r.misses++
        if (!r.activo) { Events.init(c); Events.add("resalto descartado: ${r.misses} pasadas sin sentirlo") }
        save(c)
    } }

    fun stopTrip() { marcas = emptyList(); barra = null; barTramoFin = -1.0; loopId = null; handler.removeCallbacksAndMessages(null); beepId = null; speeds.clear(); show(null, null, 0.0); prevD.clear(); passed.clear(); stretchEnd = -1.0; lastTick = 0L; state = 0; gOk = false }

    /**
     * Los resaltos sobre el camino que viene (a menos de [PATH_M] de él), con la distancia por el camino desde donde
     * está el auto, ordenados.
     */
    fun along(path: List<Triple<Double, Double, Double>>, lat: Double, lon: Double, maxM: Double = WINDOW_M): List<Pair<R, Double>> {
        val lat0 = lat; val kx = 111_320.0 * cos(Math.toRadians(lat0)); val ky = 110_540.0
        fun xy(la: Double, lo: Double) = doubleArrayOf((lo - lon) * kx, (la - lat0) * ky)
        val pts = path.map { xy(it.second, it.third) to it.first }
        // Dónde va el auto sobre el camino
        val (cur, _) = project(pts, doubleArrayOf(0.0, 0.0)) ?: return emptyList()
        val reach = path.last().first - cur
        val cands = near(lat, lon, minOf(maxM, reach) + 200)
        val out = ArrayList<Pair<R, Double>>()
        for (r in cands) {
            val (s, off) = project(pts, xy(r.lat, r.lon)) ?: continue
            val d = s - cur
            if (off <= PATH_M && d > 0 && d <= maxM) out += r to d
        }
        return out.sortedBy { it.second }
    }

    /** Proyección de [p] sobre la polilínea: (distancia por el camino, distancia al camino). */
    private fun project(pts: List<Pair<DoubleArray, Double>>, p: DoubleArray): Pair<Double, Double>? {
        var best: Pair<Double, Double>? = null
        for (i in 0 until pts.size - 1) {
            val (a, da) = pts[i]; val (b, db) = pts[i + 1]
            val ex = b[0] - a[0]; val ey = b[1] - a[1]; val l2 = ex * ex + ey * ey
            val t = if (l2 < 1e-6) 0.0 else (((p[0] - a[0]) * ex + (p[1] - a[1]) * ey) / l2).coerceIn(0.0, 1.0)
            val off = hypot(a[0] + ex * t - p[0], a[1] + ey * t - p[1])
            if (best == null || off < best.second) best = (da + (db - da) * t) to off
        }
        return best
    }

    private fun meters(la1: Double, lo1: Double, la2: Double, lo2: Double) =
        hypot((la1 - la2) * 110_540.0, (lo1 - lo2) * 111_320.0 * cos(Math.toRadians(la1)))

    // ------------------------------------------------------------ señas en la ventanita de alturas

    /** Resaltos en los 4 km que vienen: (metros por el camino, nivel), para [HorizonView]. */
    @Volatile var marcas: List<Pair<Double, Nivel>> = emptyList(); private set

    /** Lo que muestra la barra de resaltos: alcance (m), resaltos (m, nivel) y círculo (0 verde, 1 amarillo, 2 rojo). */
    /**
     * [odoM]: metros recorridos (para que las rayas cada 100 m avancen con el auto); [cruces]: metros a las calles
     * perpendiculares que vienen (15-dic, pedido del usuario: rayas que hagan sentir que avanzas, ajustadas a las calles).
     */
    class Barra(val rangoM: Double, val marcas: List<Pair<Double, Nivel>>, val estado: Int,
                val odoM: Double = 0.0, val cruces: List<Double> = emptyList(),
                /** 17-dic: por cada marca, el alto medido a mano (cm; −1 medido sin alto) o null si no es oficial. */
                val cms: List<Double?> = emptyList())
    /** Cruces con calles perpendiculares del camino que viene (lat, lon), los pone Drive junto con el camino. */
    @Volatile var cruces: List<Pair<Double, Double>> = emptyList()


    /** Metros por el camino [path] hasta cada punto (lat, lon) que esté sobre él (a menos de 15 m), en (0, maxM]. */
    private fun alongPts(path: List<Triple<Double, Double, Double>>, lat: Double, lon: Double, pts: List<Pair<Double, Double>>, maxM: Double): List<Double> {
        if (path.size < 2 || pts.isEmpty()) return emptyList()
        val kx = 111_320.0 * cos(Math.toRadians(lat)); val ky = 110_540.0
        fun xy(la: Double, lo: Double) = doubleArrayOf((lo - lon) * kx, (la - lat) * ky)
        val pp = path.map { xy(it.second, it.third) to it.first }
        val (cur, _) = project(pp, doubleArrayOf(0.0, 0.0)) ?: return emptyList()
        return pts.mapNotNull { (la, lo) -> project(pp, xy(la, lo))?.let { (s, off) -> (s - cur).takeIf { off < 15 && it > 0 && it <= maxM } } }.sorted()
    }
    @Volatile var barra: Barra? = null; private set
    private var barTramoFin = -1.0
    /** El próximo, cuando ya está a distancia de aviso (fuera del tramo anunciado por voz): metros; null si no. */
    @Volatile var cerca: Double? = null; private set

    /**
     * 10-dic (pedido del usuario): nada de recuadro aparte; el aviso visual es la seña del resalto en la ventanita de
     * alturas (y en la pantalla de Manejo), más grande cuando hay que empezar a frenar.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun show(c: Context?, n: Nivel?, d: Double) { cerca = if (n != null) d else null }
}

/** Cruces de calles para las rayas de la barra de resaltos (15-dic). Sin Android para poder probarlo. */
object Cruces {
    /**
     * Dónde otra calle cruza [path] (distancia, lat, lon) en ángulo de 60–120° dentro de los primeros [maxM] m: (lat, lon).
     * Lógica sin Android para poder probarla.
     */
    fun crossings(roads: List<SpeedLimits.Road>, path: List<Triple<Double, Double, Double>>, maxM: Double = 2_000.0): List<Pair<Double, Double>> {
        val pp = path.filter { it.first <= maxM }
        if (pp.size < 2) return emptyList()
        val lat0 = pp[0].second; val lon0 = pp[0].third
        val kx = 111_320.0 * cos(Math.toRadians(lat0)); val ky = 110_540.0
        fun xy(la: Double, lo: Double) = doubleArrayOf((lo - lon0) * kx, (la - lat0) * ky)
        val ps = pp.map { xy(it.second, it.third) }
        val minX = ps.minOf { it[0] } - 20; val maxX = ps.maxOf { it[0] } + 20
        val minY = ps.minOf { it[1] } - 20; val maxY = ps.maxOf { it[1] } + 20
        val out = ArrayList<DoubleArray>()
        for (r in roads) {
            if (r.type in NO_CRUCE) continue
            val rs = r.pts.map { xy(it.first, it.second) }
            for (j in 0 until rs.size - 1) {
                val c = rs[j]; val e = rs[j + 1]
                if (maxOf(c[0], e[0]) < minX || minOf(c[0], e[0]) > maxX || maxOf(c[1], e[1]) < minY || minOf(c[1], e[1]) > maxY) continue
                for (i in 0 until ps.size - 1) {
                    val a = ps[i]; val b = ps[i + 1]
                    val rx = b[0] - a[0]; val ry = b[1] - a[1]; val sx = e[0] - c[0]; val sy = e[1] - c[1]
                    val den = rx * sy - ry * sx
                    if (abs(den) < 1e-9) continue
                    val t = ((c[0] - a[0]) * sy - (c[1] - a[1]) * sx) / den
                    val u = ((c[0] - a[0]) * ry - (c[1] - a[1]) * rx) / den
                    if (t < 0 || t > 1 || u < 0 || u > 1) continue
                    val cosA = abs(rx * sx + ry * sy) / (hypot(rx, ry) * hypot(sx, sy))
                    if (cosA > 0.5) continue                     // más inclinada que 60°: es la misma calle o un empalme
                    val p = doubleArrayOf(a[0] + rx * t, a[1] + ry * t)
                    if (out.none { hypot(it[0] - p[0], it[1] - p[1]) < 25 }) out += p
                }
            }
        }
        return out.map { lat0 + it[1] / ky to lon0 + it[0] / kx }
    }
    private val NO_CRUCE = setOf("footway", "path", "cycleway", "steps", "pedestrian", "track", "bridleway", "corridor", "proposed", "construction")
}
