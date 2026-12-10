package cl.faith.thecat.toolkit

import android.content.Context
import android.graphics.Color
import android.location.Location
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max

/**
 * Resaltos (lomos de toro, pasos peatonales elevados), 10-dic, pedido del usuario.
 *
 * 10-dic, pedido del usuario: la medición con el acelerómetro (detección de resaltos y calibración con los del mapa)
 * se quitó porque no funcionaba bien; lo que había medido se borra una vez del teléfono.
 *
 * MAPA: solo los de OpenStreetMap (traffic_calming hump/bump/table/cushion), bajados con las calles. Nivel según el
 * tipo: bump alto, cushion bajo, el resto medio.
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

    private const val PATH_M = 12.0         // a cuánto del camino que viene cuenta como "en el camino"
    private const val WINDOW_M = 1_000.0
    private const val VOICE_MIN = 3

    class R(val id: String, val lat: Double, val lon: Double, val osm: String) {
        fun nivel(): Nivel = when (osm) { "bump" -> Nivel.ALTO; "cushion" -> Nivel.BAJO; else -> Nivel.MEDIO }
    }

    // ------------------------------------------------------------ datos

    private val osmTiles = HashMap<String, List<R>>()
    private val lock = Any()
    private var loaded = false

    private fun osmDir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "velocidades").apply { mkdirs() }

    /** Una vez (10-dic, pedido del usuario): se borra lo medido con el acelerómetro. */
    private fun load(c: Context): Unit { synchronized(lock) {
        if (loaded) return
        loaded = true
        val pr = c.getSharedPreferences("resaltos", 0)
        if (pr.getBoolean("sin_mediciones", false)) return
        val ext = c.getExternalFilesDir(null) ?: c.filesDir
        val n = listOf(File(c.filesDir, "resaltos.json"), File(c.filesDir, "resaltos_calib.json"),
            File(ext, "resaltos_log.csv"), File(ext, "resaltos_calib.csv")).count { it.exists() && it.delete() }
        pr.edit().clear().putBoolean("sin_mediciones", true).apply()
        if (n > 0) { Events.init(c); Events.add("resaltos: mediciones del acelerómetro borradas ($n archivos); quedan solo los del mapa") }
    } }

    /** Los del mapa a menos de [radiusM] de (lat, lon). */
    private fun near(lat: Double, lon: Double, radiusM: Double): List<R> = synchronized(lock) {
        osmTiles.values.flatten().filter { meters(lat, lon, it.lat, it.lon) < radiusM }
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
                    R("osm" + it.optLong("id"), it.getDouble("lat"), it.getDouble("lon"), it.optJSONObject("tags")?.optString("traffic_calming") ?: "yes")
                }
                synchronized(lock) { osmTiles[key] = list }
            } catch (_: Throwable) {
            } finally { osmPending.remove(key) }
        }
    }

    // ------------------------------------------------------------ avisos

    private var odo = 0.0
    private var lastTick = 0L
    private var stretchEnd = -1.0            // tramo anunciado por voz (en [odo]): sin ventanita

    /** Cada segundo durante el viaje. [say] habla (si la voz está activa). */
    fun tick(c: Context, path: List<Triple<Double, Double, Double>>, loc: Location?, speedMs: Double?, voiceOn: Boolean, say: (String) -> Unit) {
        load(c)
        val now = SystemClock.elapsedRealtime()
        val dt = if (lastTick == 0L) 0.0 else ((now - lastTick) / 1000.0).coerceIn(0.0, 3.0)
        lastTick = now
        val v = speedMs ?: 0.0
        odo += v * dt
        if (loc == null || path.size < 2) { marcas = emptyList(); show(c, null, 0.0); return }
        val ahead = along(path, loc.latitude, loc.longitude, Horizon.AHEAD_M)
        marcas = ahead.map { it.second to it.first.nivel() }
        if (odo > stretchEnd + 50) stretchEnd = -1.0
        val window = ahead.filter { it.second <= WINDOW_M }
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
        if (first == null) { show(c, null, 0.0); bips(c, null, 0.0, 0.0, 0.0); return }
        val (r, d) = first
        val n = r.nivel()
        val vt = n.kmh / 3.6
        val ok = (n.kmh + 5) / 3.6                     // medio: llegar a 20–30 km/h
        // Cerca: desde aquí, frenando suave (1,2 m/s², con 1 s para reaccionar) llegas a la velocidad del nivel.
        // Lejos: bastante antes (4 s o 60 m más), para empezar a soltar el acelerador con calma.
        val near = max(0.0, v * v - vt * vt) / (2 * 1.2) + v
        val far = near + max(4 * v, 60.0)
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

    fun stopTrip() { marcas = emptyList(); loopId = null; handler.removeCallbacksAndMessages(null); beepId = null; speeds.clear(); show(null, null, 0.0); stretchEnd = -1.0; lastTick = 0L }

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
    /** El próximo, cuando ya está a distancia de aviso (fuera del tramo anunciado por voz): metros; null si no. */
    @Volatile var cerca: Double? = null; private set

    /**
     * 10-dic (pedido del usuario): nada de recuadro aparte; el aviso visual es la seña del resalto en la ventanita de
     * alturas (y en la pantalla de Manejo), más grande cuando hay que empezar a frenar.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun show(c: Context?, n: Nivel?, d: Double) { cerca = if (n != null) d else null }
}
