package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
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
 * DETECCIÓN (acelerómetro del Moto, ~50 Hz, en el soporte): la aceleración vertical (sobre la gravedad promedio) da
 * dos golpes seguidos, uno por eje, separados por distancia entre ejes / velocidad (e-JS1: 2,39 m), y antes la calle
 * venía tranquila (en adoquines o calles rotas no se detecta nada). El lugar es donde iba el auto en el primer golpe.
 * Nivel (alto, medio, bajo): golpe / velocidad², que crece con la altura del resalto y no con lo rápido que se pase;
 * se usa la mediana de las pasadas. Umbrales provisorios: cada detección queda en resaltos_log.csv para afinarlos.
 *
 * MAPA: además los de OpenStreetMap (traffic_calming hump/bump/table/cushion), bajados con las calles. Lo detectado
 * manda: si se pasa 3 veces a 20 km/h o más por uno sin sentir nada, deja de avisarse.
 *
 * AVISOS en el camino que viene ([Drive] lastAhead), 10-dic con bips (si la voz está activa):
 *  - Visual: ventanita arriba con el nivel y los metros, desde donde alcanza para frenar tranquilo (1,2 m/s² más 3 s)
 *    hasta la velocidad del nivel (alto 15, medio 25, bajo 35 km/h).
 *  - Bips: 3 lejos (para soltar el acelerador); otros 3 donde frenando suave llegas a la velocidad del nivel (medio:
 *    20–30 km/h) y después bips cada vez más seguidos hasta el resalto. Se callan si ya vas a esa velocidad o si vienes
 *    frenando lo suficiente. También en el tramo anunciado por voz (pedido del usuario: la voz y los bips).
 *  - Voz: 3 o más en el próximo kilómetro → "Tienes 3 resaltos en el próximo kilómetro", y en ese tramo sin la ventanita.
 */
object Resaltos {
    enum class Nivel(val nombre: String, val kmh: Int, val color: Int) {
        ALTO("alto", 15, Color.rgb(200, 40, 40)),
        MEDIO("medio", 25, Color.rgb(230, 120, 20)),
        BAJO("bajo", 35, Color.rgb(200, 170, 20)),
    }

    private const val WHEELBASE_M = 2.39
    private const val TRIG = 1.6            // m/s² verticales para el primer golpe
    private const val CALM = 0.9            // calle tranquila antes (promedio de |vertical|)
    private const val MERGE_M = 18.0
    private const val PATH_M = 12.0         // a cuánto del camino que viene cuenta como "en el camino"
    private const val WINDOW_M = 1_000.0
    private const val VOICE_MIN = 3
    private const val ALTO_IDX = 0.12
    private const val MEDIO_IDX = 0.05

    class R(
        val id: String, var lat: Double, var lon: Double,
        var hits: Int = 0, var misses: Int = 0,
        val idx: MutableList<Double> = mutableListOf(), var last: Long = 0L, var osm: String? = null,
    ) {
        val learned get() = hits > 0 || misses > 0
        fun nivel(): Nivel {
            if (idx.isNotEmpty()) {
                val m = idx.sorted()[idx.size / 2]
                return if (m >= ALTO_IDX) Nivel.ALTO else if (m >= MEDIO_IDX) Nivel.MEDIO else Nivel.BAJO
            }
            return when (osm) { "bump" -> Nivel.ALTO; "cushion" -> Nivel.BAJO; else -> Nivel.MEDIO }
        }
        /** Se avisa: detectado o del mapa, y no descartado por pasadas sin golpe. */
        val activo get() = (hits > 0 || osm != null) && !(misses >= 3 && misses > hits * 2)
    }

    // ------------------------------------------------------------ datos

    private var app: Context? = null
    private val learned = mutableListOf<R>()
    private val osmTiles = HashMap<String, List<R>>()
    private val lock = Any()
    private var loaded = false

    private fun file(c: Context) = File(c.filesDir, "resaltos.json")
    private fun osmDir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "velocidades").apply { mkdirs() }

    private fun load(c: Context): Unit { synchronized(lock) {
        if (loaded) return
        loaded = true; app = c.applicationContext
        runCatching {
            val a = JSONArray(file(c).readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val ix = o.optJSONArray("idx")
                learned += R(o.getString("id"), o.getDouble("lat"), o.getDouble("lon"), o.optInt("hits"), o.optInt("misses"),
                    MutableList(ix?.length() ?: 0) { ix!!.getDouble(it) }, o.optLong("last"), o.optString("osm").ifEmpty { null })
            }
        }
    } }

    private fun save(c: Context) = synchronized(lock) {
        val a = JSONArray()
        for (r in learned) a.put(JSONObject().put("id", r.id).put("lat", r.lat).put("lon", r.lon).put("hits", r.hits)
            .put("misses", r.misses).put("idx", JSONArray(r.idx.takeLast(9))).put("last", r.last).apply { r.osm?.let { put("osm", it) } })
        runCatching { file(c).writeText(a.toString()) }
    }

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
        when (state) {
            0 -> {
                if (tMs >= quietUntil && speed != null && speed in 2.5..25.0 && vert > TRIG && rough < CALM && loc != null) {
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
        // Se sintió: no cuenta como pasada sin golpe (ni la suya ni la del mapa que tenía al lado)
        synchronized(lock) {
            val all = learned + osmTiles.values.flatten()
            passed.keys.removeAll { id -> id == r.id || all.any { it.id == id && meters(lat, lon, it.lat, it.lon) < MERGE_M } }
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
    private val passed = HashMap<String, Pair<Long, Double>>()   // id → (hora, velocidad m/s) al pasarlo
    private var aviso: Aviso? = null

    /** Cada segundo durante el viaje. [say] habla (si la voz está activa). */
    fun tick(c: Context, path: List<Triple<Double, Double, Double>>, loc: Location?, speedMs: Double?, voiceOn: Boolean, say: (String) -> Unit) {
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
                if (p.second * 3.6 >= 20) miss(c, id)
                true
            }
        }
        if (loc == null || path.size < 2) { show(c, null, 0.0); return }
        val ahead = along(path, loc.latitude, loc.longitude)
        // Los que estaban a menos de 40 m y ya no están adelante: se pasaron
        val ids = ahead.map { it.first.id }.toSet()
        for ((id, d) in prevD) if (d < 40 && id !in ids) passed[id] = wall to v
        prevD.clear(); ahead.forEach { (r, d) -> prevD[r.id] = d }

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
        if (first == null) { show(c, null, 0.0); bips(c, null, 0.0, 0.0, false); return }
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
        val sound = voiceOn
        if (!sound || v <= ok) { bips(c, null, 0.0, 0.0, false); return }
        if (!farDone && d <= far && d > near) { farDone = true; play(c, rafaga) }
        if (!nearDone && d <= near) { nearDone = true; farDone = true; play(c, rafaga); nearAt = now }
        // Después de la ráfaga de cerca, bips cada vez más seguidos hasta el resalto; se callan si ya vienes bajando bien
        val req = (v * v - ok * ok) / (2 * max(d, 1.0))
        val good = decel > 0.3 && decel >= 0.8 * req
        bips(c, if (nearDone && now - nearAt > 600 && !good) r.id else null, d, v, true)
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
    private fun bips(c: Context, id: String?, d: Double, v: Double, @Suppress("UNUSED_PARAMETER") x: Boolean) {
        sounds(c)
        if (id == null) { loopId = null; handler.removeCallbacksAndMessages(null); return }
        loopD = d; loopV = v; loopAt = SystemClock.elapsedRealtime()
        if (loopId == id) return
        loopId = id
        handler.removeCallbacksAndMessages(null)
        val step = object : Runnable {
            override fun run() {
                if (loopId != id) return
                val left = loopD - loopV * (SystemClock.elapsedRealtime() - loopAt) / 1000.0
                if (left <= 3) { loopId = null; return }
                // Segundos que faltan / 5: lejos ~0,5 s entre bips, encima ~0,07 s; el tono sube un poco al acercarse
                val secs = left / max(loopV, 1.0)
                play(c, bip, (1.25 - 0.25 * (secs / 6).coerceIn(0.0, 1.0)).toFloat())
                handler.postDelayed(this, (secs / 5 * 1000).toLong().coerceIn(70, 500))
            }
        }
        handler.post(step)
    }

    private fun miss(c: Context, id: String): Unit { synchronized(lock) {
        val r = learned.firstOrNull { it.id == id } ?: osmTiles.values.flatten().firstOrNull { it.id == id }?.let { o ->
            learned.firstOrNull { meters(o.lat, o.lon, it.lat, it.lon) < MERGE_M }
                ?: R("r" + System.currentTimeMillis(), o.lat, o.lon, osm = o.osm).also { learned += it }
        } ?: return
        r.misses++
        if (!r.activo) { Events.init(c); Events.add("resalto descartado: ${r.misses} pasadas sin sentirlo") }
        save(c)
    } }

    fun stopTrip() { loopId = null; handler.removeCallbacksAndMessages(null); beepId = null; speeds.clear(); show(null, null, 0.0); prevD.clear(); passed.clear(); stretchEnd = -1.0; lastTick = 0L; state = 0; gOk = false }

    /**
     * Los resaltos sobre el camino que viene (a menos de [PATH_M] de él), con la distancia por el camino desde donde
     * está el auto, ordenados.
     */
    fun along(path: List<Triple<Double, Double, Double>>, lat: Double, lon: Double): List<Pair<R, Double>> {
        val lat0 = lat; val kx = 111_320.0 * cos(Math.toRadians(lat0)); val ky = 110_540.0
        fun xy(la: Double, lo: Double) = doubleArrayOf((lo - lon) * kx, (la - lat0) * ky)
        val pts = path.map { xy(it.second, it.third) to it.first }
        // Dónde va el auto sobre el camino
        val (cur, _) = project(pts, doubleArrayOf(0.0, 0.0)) ?: return emptyList()
        val reach = path.last().first - cur
        val cands = near(lat, lon, minOf(WINDOW_M, reach) + 200)
        val out = ArrayList<Pair<R, Double>>()
        for (r in cands) {
            val (s, off) = project(pts, xy(r.lat, r.lon)) ?: continue
            val d = s - cur
            if (off <= PATH_M && d > 0 && d <= WINDOW_M) out += r to d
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

    // ------------------------------------------------------------ ventanita

    private fun show(c: Context?, n: Nivel?, d: Double) {
        if (n == null || c == null || !android.provider.Settings.canDrawOverlays(c)) { aviso?.hide(); return }
        (aviso ?: Aviso(c.applicationContext).also { aviso = it }).show(n, d)
    }

    /** Ventanita arriba al centro: "▲ RESALTO ALTO · 120 m", del color del nivel. */
    @SuppressLint("SetTextI18n")
    private class Aviso(private val c: Context) {
        private val wm = c.getSystemService(WindowManager::class.java)
        private val dp = c.resources.displayMetrics.density
        private val bg = GradientDrawable().apply { cornerRadius = 22 * dp }
        private val title = TextView(c).apply { textSize = 26f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        private val dist = TextView(c).apply { textSize = 20f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
        private val view = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = bg
            val p = (14 * dp).toInt(); setPadding(p * 2, p, p * 2, p)
            addView(title); addView(dist)
        }
        private val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = (40 * dp).toInt() }
        private var shown = false

        fun show(n: Nivel, d: Double) {
            bg.setColor(Color.argb(235, Color.red(n.color), Color.green(n.color), Color.blue(n.color)))
            title.text = "▲ RESALTO " + n.nombre.uppercase()
            dist.text = if (d < 15) "ahora" else "${(Math.round(d / 10.0) * 10)} m · pasa a ${n.kmh} km/h"
            if (!shown) runCatching { wm.addView(view, params); shown = true }
        }

        fun hide() { if (shown) runCatching { wm.removeView(view) }; shown = false }
    }
}
