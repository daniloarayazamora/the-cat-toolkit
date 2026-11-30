package cl.faith.thecat.toolkit

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Tips del correo semanal (pedido del usuario, 30-nov): en cada tramo largo del viaje, cuánta energía ahorraste o
 * gastaste de más por la velocidad que elegiste, comparado con una velocidad de referencia:
 *  - subida: la sugerida por la app ([SpeedHints.climbKmh], tope 100 y el máximo de la calle);
 *  - bajada: la que el auto toma solo ([SpeedHints.coastKmh], tope el máximo de la calle o 110);
 *  - ruta plana: el máximo de la calle (OpenStreetMap). Sin máximo conocido no hay tip en plano.
 * Solo en ruta (≥ [ROAD_KMH] km/h); subidas y bajadas de ≥ [SLOPE_MIN_M] m y ≥ [RISE_MIN_M] m de desnivel,
 * plano de ≥ [FLAT_MIN_M] m. La pendiente sale del terreno (DEM), no del celular.
 * Energía de batería, segundo a segundo, sobre la MISMA distancia y el mismo terreno:
 *   fuerza = m·a + m·g·pendiente + rodadura + aire; tracción ÷ [MOTOR_EFF]; frenando recupera [REGEN].
 * Lo que el auto termina con más velocidad que al entrar no se cuenta como gasto (esa energía sigue en el auto).
 * Positivo = ahorro, negativo = gasto extra.
 */
object TripTips {
    data class Sample(val ms: Long, val kmh: Double?, val elevM: Double?, val lat: Double?, val lon: Double?,
                      val limitKmh: Int?, val road: String?)

    data class Tip(val startMs: Long, val kind: String, val lat: Double?, val lon: Double?, val road: String?,
                   val km: Double, val gradePct: Double, val avgKmh: Double, val refKmh: Int, val refWhy: String, val wh: Double)

    const val ROAD_KMH = 45.0
    const val SLOPE_MIN_M = 800.0
    const val RISE_MIN_M = 15.0
    const val FLAT_MIN_M = 2_000.0
    const val MIN_WH = 30.0
    const val MOTOR_EFF = 0.88
    const val REGEN = 0.63          // ~70 % recuperado × ~90 % al volver a usarlo
    private const val RHO = 1.2
    private const val G = 9.81
    private const val GRADE_WIN_M = 150.0
    private const val JOIN_M = 250.0

    /** Junta las muestras de un viaje (una por segundo). */
    class Tracker {
        val samples = ArrayList<Sample>()
        fun feed(s: Sample) { samples += s }
        fun tips() = analyze(samples)
    }

    private class Run(var kind: Int, val i0: Int, var i1: Int)    // kind: 1 sube, −1 baja, 0 plano, 9 ciudad

    fun analyze(samples: List<Sample>): List<Tip> {
        val n = samples.size
        if (n < 60) return emptyList()
        // Velocidad suavizada (m/s) y aceleración acotada, como el medidor de bencina
        val v = DoubleArray(n)
        val raw = ArrayDeque<Double>()
        for (i in 0 until n) {
            raw.addLast(samples[i].kmh ?: raw.lastOrNull() ?: 0.0); if (raw.size > 5) raw.removeFirst()
            var x = raw.average() / 3.6
            if (i > 0) x = min(max(x, v[i - 1] - 3.0), v[i - 1] + 3.0)
            v[i] = x
        }
        val d = DoubleArray(n)
        for (i in 1 until n) d[i] = d[i - 1] + (v[i - 1] + v[i]) / 2
        // Altura del terreno (sin datos suficientes, todo plano)
        val hasElev = samples.count { it.elevM != null } >= n * 0.8
        val h = DoubleArray(n)
        if (hasElev) {
            var last = samples.first { it.elevM != null }.elevM!!
            for (i in 0 until n) { samples[i].elevM?.let { last = it }; h[i] = last }
        }
        val grade = DoubleArray(n)
        if (hasElev) {
            var a = 0; var b = 0
            for (i in 0 until n) {
                while (d[i] - d[a] > GRADE_WIN_M) a++
                while (b < n - 1 && d[b] - d[i] < GRADE_WIN_M) b++
                val dd = d[b] - d[a]
                grade[i] = if (dd > 100) ((h[b] - h[a]) / dd).coerceIn(-0.15, 0.15) else 0.0
            }
        }
        val th = Math.tan(Math.toRadians(SpeedHints.MIN_DEG))
        val kind = IntArray(n) { i ->
            when { v[i] * 3.6 < ROAD_KMH -> 9; grade[i] >= th -> 1; grade[i] <= -th -> -1; else -> 0 }
        }
        // Tramos seguidos del mismo tipo; un trozo corto distinto entre dos iguales se une a ellos
        var runs = toRuns(kind)
        runs = joinShort(runs, d)
        for (r in runs) if (r.kind == 1 || r.kind == -1) {
            if (d[r.i1] - d[r.i0] < SLOPE_MIN_M || abs(h[r.i1] - h[r.i0]) < RISE_MIN_M) r.kind = 0
        }
        runs = merge(runs)

        val out = ArrayList<Tip>()
        for (r in runs) {
            if (r.kind == 9) continue
            val len = d[r.i1] - d[r.i0]
            if (r.kind == 0 && len < FLAT_MIN_M) continue
            val g = (h[r.i1] - h[r.i0]) / len
            val limit = samples.subList(r.i0, r.i1 + 1).mapNotNull { it.limitKmh }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            val (ref, why) = when (r.kind) {
                1 -> min(SpeedHints.climbKmh(g * 100), min(SpeedHints.CRUISE_MAX, limit ?: SpeedHints.CRUISE_MAX).toDouble()) to "sugerida"
                -1 -> {
                    val cap = (limit ?: SpeedHints.CAR_MAX).toDouble()
                    val coast = SpeedHints.coastKmh(g * 100)
                    if (coast != null && coast < cap) coast to "sugerida" else cap to if (limit != null) "máximo" else "sugerida"
                }
                else -> (limit ?: continue).toDouble() to "máximo"
            }
            val vr = ref / 3.6
            var actual = 0.0; var refE = 0.0
            for (i in r.i0 + 1..r.i1) {
                val ds = d[i] - d[i - 1]
                actual += battery(v[i - 1], v[i], grade[i], ds)
                refE += battery(vr, vr, grade[i], ds)
            }
            actual -= 0.5 * EcoAdvisor.massKg * (v[r.i1] * v[r.i1] - v[r.i0] * v[r.i0])
            val wh = (refE - actual) / 3600
            if (abs(wh) < MIN_WH) continue
            // El tip es sobre la velocidad elegida: más lento que la referencia debe dar ahorro y más rápido, gasto.
            // Si sale al revés, la diferencia viene de acelerar y frenar (tráfico), no de la velocidad: no hay tip.
            val avg = if (secs0(samples, r) > 0) len / secs0(samples, r) * 3.6 else v[r.i0] * 3.6
            if ((avg < ref && wh < 0) || (avg > ref && wh > 0)) continue
            val s0 = samples.subList(r.i0, r.i1 + 1).firstOrNull { it.lat != null } ?: samples[r.i0]
            val road = samples.subList(r.i0, r.i1 + 1).mapNotNull { it.road }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            val secs = (samples[r.i1].ms - samples[r.i0].ms) / 1000.0
            out += Tip(samples[r.i0].ms, when (r.kind) { 1 -> "subida"; -1 -> "bajada"; else -> "ruta" }, s0.lat, s0.lon, road,
                len / 1000, g * 100, if (secs > 0) len / secs * 3.6 else v[r.i0] * 3.6, Math.round(ref).toInt(), why, wh)
        }
        return out
    }

    private fun secs0(s: List<Sample>, r: Run) = (s[r.i1].ms - s[r.i0].ms) / 1000.0

    /** Joules de batería para pasar de [v0] a [v1] (m/s) en [ds] m con esa pendiente (fracción). */
    fun battery(v0: Double, v1: Double, grade: Double, ds: Double): Double {
        if (ds <= 0) return 0.0
        val m = EcoAdvisor.massKg
        val v = (v0 + v1) / 2
        val dt = if (v > 0.1) ds / v else 1.0
        val f = m * (v1 - v0) / dt + m * G * grade + EcoAdvisor.crr * m * G + 0.5 * RHO * EcoAdvisor.cdA * v * v
        val w = f * ds
        return if (w > 0) w / MOTOR_EFF else w * REGEN
    }

    /** Tramos seguidos del mismo tipo; cada uno empieza donde termina el anterior (sin huecos de distancia). */
    private fun toRuns(kind: IntArray): MutableList<Run> {
        val out = ArrayList<Run>()
        for (i in kind.indices) {
            val last = out.lastOrNull()
            if (last != null && last.kind == kind[i]) last.i1 = i else out += Run(kind[i], last?.i1 ?: 0, i)
        }
        return out
    }

    private fun joinShort(runs: MutableList<Run>, d: DoubleArray): MutableList<Run> {
        var changed = true
        var rs = runs
        while (changed) {
            changed = false
            for (k in 1 until rs.size - 1) {
                val r = rs[k]
                if (d[r.i1] - d[r.i0] < JOIN_M && rs[k - 1].kind == rs[k + 1].kind && r.kind != rs[k - 1].kind) {
                    r.kind = rs[k - 1].kind; changed = true
                }
            }
            rs = merge(rs)
        }
        return rs
    }

    private fun merge(runs: List<Run>): MutableList<Run> {
        val out = ArrayList<Run>()
        for (r in runs) {
            val last = out.lastOrNull()
            if (last != null && last.kind == r.kind) last.i1 = r.i1 else out += Run(r.kind, r.i0, r.i1)
        }
        return out
    }

    fun toJson(tips: List<Tip>) = JSONArray(tips.map {
        JSONObject().put("inicio", it.startMs).put("tipo", it.kind).put("lat", it.lat?.let(Places::round) ?: JSONObject.NULL)
            .put("lon", it.lon?.let(Places::round) ?: JSONObject.NULL).put("calle", it.road ?: JSONObject.NULL)
            .put("km", Math.round(it.km * 10) / 10.0).put("pendiente_pct", Math.round(it.gradePct * 10) / 10.0)
            .put("vel_media", Math.round(it.avgKmh)).put("vel_ref", it.refKmh).put("ref", it.refWhy).put("wh", Math.round(it.wh))
    })
}

/**
 * Tips para los viajes guardados antes de que existieran (o sin "tips"): se rehacen desde su CSV segundo a segundo,
 * con la altura del terreno y los máximos de las calles guardadas en el teléfono. Una vez por viaje.
 */
object TipsBackfill {
    fun run(c: android.content.Context) {
        val ext = c.getExternalFilesDir(null) ?: c.filesDir
        val csvs = java.io.File(ext, "viajes_moto").listFiles { f -> f.name.endsWith(".csv") }?.sortedBy { it.name } ?: return
        val pending = Store(c).all().filter { it.optBoolean("terminado") && !it.has("tips") }
        if (pending.isEmpty()) return
        val dem = Dem(Drive.demDir(c))
        val roads = SpeedLimits()
        val roadDir = java.io.File(ext, "velocidades")
        var n = 0
        for (t in pending) {
            val t0 = t.optLong("inicio", t.optLong("id")); val t1 = t.optLong("fin")
            val samples = csvs.flatMap { f -> runCatching { read(f, t0, t1, dem, roads, roadDir) }.getOrDefault(emptyList()) }
            t.put("tips", TripTips.toJson(TripTips.analyze(samples)))
            Store(c).save(t); n++
        }
        Events.add("tips calculados para $n viajes anteriores")
    }

    private fun read(f: java.io.File, t0: Long, t1: Long, dem: Dem, roads: SpeedLimits, roadDir: java.io.File): List<TripTips.Sample> {
        val lines = f.readLines()
        if (lines.size < 2) return emptyList()
        val h = lines[0].split(",")
        val iu = h.indexOf("utc"); val ila = h.indexOf("lat"); val ilo = h.indexOf("lon"); val iv = h.indexOf("vel_gps_kmh")
        val out = ArrayList<TripTips.Sample>()
        for (l in lines.drop(1)) {
            val r = l.split(",")
            val ms = (r.getOrNull(iu)?.toLongOrNull() ?: continue) * 1000
            if (ms < t0 - 5_000 || ms > t1 + 5_000) continue
            val la = r.getOrNull(ila)?.toDoubleOrNull(); val lo = r.getOrNull(ilo)?.toDoubleOrNull()
            var lim: SpeedLimit? = null
            if (la != null && lo != null) {
                for (k in SpeedLimits.neighborKeys(la, lo)) if (!roads.hasTile(k)) {
                    val tf = java.io.File(roadDir, "$k.json")
                    roads.putTile(k, if (tf.exists()) runCatching { SpeedLimits.fromJson(tf.readText()) }.getOrDefault(emptyList()) else emptyList())
                }
                lim = roads.limitAt(la, lo, null)
            }
            out += TripTips.Sample(ms, r.getOrNull(iv)?.toDoubleOrNull(), if (la != null && lo != null) dem.elevation(la, lo) else null,
                la, lo, lim?.kmh, lim?.road)
        }
        return out
    }
}
