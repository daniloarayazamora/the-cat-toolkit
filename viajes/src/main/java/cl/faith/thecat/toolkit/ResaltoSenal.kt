package cl.faith.thecat.toolkit

import android.content.Context
import java.io.File
import java.util.Locale
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Señal cruda de cada pasada por un resalto conocido (15-dic, pedido del usuario): para reconstruir su forma en el PC.
 *
 * Durante el viaje se guardan los últimos 40 s del acelerómetro y del giroscopio a ~100 Hz (Android los entrega en
 * paquetes, así que casi no despierta al procesador). Al pasar por un resalto del mapa o aprendido se escribe la ventana
 * alrededor de la pasada a files/resaltos_senal/ (gzip, ~10-30 kB):
 *  - pasada normal (≥ 9 km/h): de −6 s a +5 s; sirve para ajustar el modelo de suspensión (cuarto de auto)
 *  - pasada lenta (< 9 km/h, "a paso de hombre"): de −15 s a +15 s; el cabeceo del auto (giroscopio) entre el eje
 *    delantero y el trasero (2,4 m) da el perfil del resalto directamente
 * Cabecera: id, osm, lat, lon, velocidad GPS, hora de la pasada (reloj desde el encendido) y la orientación del teléfono
 * en el auto (arriba y adelante, en ejes del teléfono) si ya está calibrada. Filas: t_ms,tipo(a|g),x,y,z.
 * El copiloto las baja al PC (tools/resaltos_perfil.py) y las borra del teléfono.
 */
object ResaltoSenal {
    private const val KEEP_MS = 70_000L
    const val SLOW_MS = 2.5                 // m/s (9 km/h)

    private class S(val t: Long, val g: Boolean, val x: Float, val y: Float, val z: Float)
    private val buf = ArrayDeque<S>()
    private class Pending(val id: String, val osm: String?, val lat: Double, val lon: Double, val v: Double, val tMs: Long,
                          val up: Vec?, val fwd: Vec?, val after: Long, val before: Long)
    private val pending = mutableListOf<Pending>()
    @Volatile private var lastT = 0L

    /** Posiciones de los últimos 70 s (reloj desde el encendido), para ubicar el resalto medido a mano. */
    private val ubics = ArrayDeque<DoubleArray>()
    fun ubic(t: Long, lat: Double, lon: Double) = synchronized(ubics) {
        ubics.addLast(doubleArrayOf(t.toDouble(), lat, lon))
        while (ubics.isNotEmpty() && t - ubics.first()[0] > KEEP_MS) ubics.removeFirst()
    }
    private fun ubicEn(t: Long): Pair<Double, Double>? = synchronized(ubics) {
        val l = ubics.toList()
        if (l.isEmpty()) return null
        val k = l.indexOfFirst { it[0] >= t }
        if (k <= 0) return (if (k == 0) l[0] else l.last()).let { it[1] to it[2] }
        val a = l[k - 1]; val b = l[k]; val f = (t - a[0]) / max(1.0, b[0] - a[0])
        a[1] + (b[1] - a[1]) * f to a[2] + (b[2] - a[2]) * f
    }

    /**
     * Medición manual → resalto oficial (17-dic, pedido del usuario). Con la orientación del teléfono: el cabeceo del auto
     * (giroscopio en el eje lateral) integrado da el ángulo; con la rueda delantera arriba y la trasera abajo, alto ≈
     * entre ejes · sen(ángulo). El momento: cuando empieza el cabeceo (sube la rueda delantera). Sin orientación: el momento
     * por la magnitud del giroscopio y sin alto. Devuelve (t, cm o null) o null si no hubo resalto claro.
     */
    private fun analizar(rows: List<S>, up: Vec?, fwd: Vec?): Pair<Long, Double?>? {
        val gs = rows.filter { it.g }
        if (gs.size < 200) return null
        val lat = if (up != null && fwd != null) vec(up[1] * fwd[2] - up[2] * fwd[1], up[2] * fwd[0] - up[0] * fwd[2], up[0] * fwd[1] - up[1] * fwd[0]).let { if (it.norm() > 0.5) it.unit() else null } else null
        val w = gs.map { s -> if (lat != null) vec(s.x.toDouble(), s.y.toDouble(), s.z.toDouble()) dot lat else sqrt((s.x * s.x + s.y * s.y + s.z * s.z).toDouble()) }
        // alisado 0,3 s
        val n = 15; val ws = DoubleArray(w.size) { i -> var a = 0.0; var k = 0; for (j in max(0, i - n)..min(w.size - 1, i + n)) { a += w[j]; k++ }; a / k }
        val pk = ws.indices.maxByOrNull { abs(ws[it]) } ?: return null
        if (abs(ws[pk]) < 0.04) return null                    // < ~2°/s: no hubo cabeceo de resalto
        var ini = pk; while (ini > 0 && abs(ws[ini]) > abs(ws[pk]) * 0.25) ini--
        val t = gs[ini].t
        if (lat == null) return t to null
        // ángulo de cabeceo en ±5 s del inicio, sin la deriva (recta entre los extremos de la ventana)
        val a0 = gs.indexOfFirst { it.t >= t - 2_000 }.coerceAtLeast(0); val a1 = gs.indexOfLast { it.t <= t + 6_000 }
        if (a1 - a0 < 100) return t to null
        val th = DoubleArray(a1 - a0 + 1); for (i in 1 until th.size) th[i] = th[i - 1] + w[a0 + i] * (gs[a0 + i].t - gs[a0 + i - 1].t) / 1000.0
        val m = th.indices.maxOf { i -> abs(th[i] - th.last() * i / (th.size - 1)) }
        return t to (Resaltos.ENTRE_EJES_M * sin(m) * 100).takeIf { it in 1.0..30.0 }
    }

    fun dir(c: Context) = File(c.filesDir, "resaltos_senal").apply { mkdirs() }

    fun accel(tMs: Long, x: Float, y: Float, z: Float) = add(S(tMs, false, x, y, z))
    fun gyro(tMs: Long, x: Float, y: Float, z: Float) = add(S(tMs, true, x, y, z))

    private fun add(s: S) = synchronized(buf) {
        buf.addLast(s); lastT = s.t
        while (buf.isNotEmpty() && s.t - buf.first().t > KEEP_MS) buf.removeFirst()
    }

    /** Se pasó por el resalto [id] a [v] m/s a la hora [tMs] (reloj desde el encendido): se escribe cuando haya datos de después. */
    fun passed(id: String, osm: String?, lat: Double, lon: Double, v: Double, tMs: Long) {
        val (up, fwd) = orient?.invoke() ?: (null to null)
        val slow = v < SLOW_MS
        synchronized(pending) {
            pending += Pending(id, osm, lat, lon, v, tMs, up, fwd, if (slow) 15_000 else 5_000, if (slow) 15_000 else 6_000)
        }
    }

    /** Medición manual (17-dic, pedido del usuario): doble toque en la barra de resaltos = "vamos a medir"; el usuario pasa
     *  muy despacio por un resalto y se guarda la señal desde 5 s antes del toque hasta 60 s después (id "manual"). */
    const val MANUAL_ANTES = 5_000L
    const val MANUAL_DESPUES = 60_000L
    @Volatile var midiendoHasta = 0L; private set

    fun marcar(c: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < midiendoHasta) return
        if (lastT == 0L || now - lastT > 5_000) {
            android.widget.Toast.makeText(c, "Para medir tiene que estar activo el viaje (Manejo)", android.widget.Toast.LENGTH_LONG).show(); return
        }
        val l = Resaltos.ultimaUbic
        val (up, fwd) = orient?.invoke() ?: (null to null)
        synchronized(pending) {
            pending += Pending("manual", null, l?.latitude ?: 0.0, l?.longitude ?: 0.0, Resaltos.ultimaVel, now, up, fwd, MANUAL_DESPUES, MANUAL_ANTES)
        }
        midiendoHasta = now + MANUAL_DESPUES
        runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90).startTone(android.media.ToneGenerator.TONE_PROP_ACK, 400) }
        android.widget.Toast.makeText(c, "Midiendo 1 minuto: pasa muy despacio por el resalto, sin frenar encima", android.widget.Toast.LENGTH_LONG).show()
        Events.init(c); Events.add("medición manual de resalto: empieza (1 min)")
    }

    /** Cada segundo durante el viaje (en un hilo de fondo): escribe las pasadas que ya tienen sus segundos de después. */
    fun tick(c: Context) {
        val ready = synchronized(pending) { pending.filter { lastT >= it.tMs + it.after }.also { pending.removeAll(it) } }
        if (ready.isNotEmpty()) io.execute { for (p in ready) runCatching { write(c, p) } }
    }
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** Orientación del teléfono en el auto (arriba, adelante), la pone Drive. */
    @Volatile var orient: (() -> Pair<Vec?, Vec?>)? = null

    /** Al terminar el viaje: se escribe lo que haya (aunque falte el final de la ventana) y se vacía el búfer. */
    fun flush(c: Context) {
        val all = synchronized(pending) { pending.toList().also { pending.clear() } }
        io.execute { for (p in all) runCatching { write(c, p) }; synchronized(buf) { buf.clear() } }
    }

    private fun write(c: Context, p: Pending) {
        val rows = synchronized(buf) { buf.filter { it.t in (p.tMs - p.before)..(p.tMs + p.after) } }
        if (rows.size < 100) return
        val f = File(dir(c), String.format(Locale.US, "%d_%s.csv.gz", System.currentTimeMillis(), p.id))
        GZIPOutputStream(f.outputStream()).bufferedWriter().use { w ->
            fun v(a: Vec?) = a?.let { String.format(Locale.US, "%.4f;%.4f;%.4f", it[0], it[1], it[2]) } ?: ""
            w.write(String.format(Locale.US, "# id=%s osm=%s lat=%.6f lon=%.6f v_gps=%.2f t_pasada=%d up=%s adelante=%s\n",
                p.id, p.osm ?: "", p.lat, p.lon, p.v, p.tMs, v(p.up), v(p.fwd)))
            w.write("t_ms,tipo,x,y,z\n")
            for (s in rows) w.write(String.format(Locale.US, "%d,%s,%.4f,%.4f,%.4f\n", s.t - p.tMs, if (s.g) "g" else "a", s.x, s.y, s.z))
        }
        if (p.id == "manual") {
            val r = runCatching { analizar(rows, p.up, p.fwd) }.getOrNull()
            val pos = r?.let { ubicEn(it.first) }
            if (r != null && pos != null) {
                Resaltos.medido(c, pos.first, pos.second, r.second)
                Events.init(c); Events.add(String.format(Locale.US, "resalto medido a mano: oficial en %.5f,%.5f%s", pos.first, pos.second, r.second?.let { String.format(Locale.US, ", %.0f cm", it) } ?: ", sin alto"))
            } else { Events.init(c); Events.add("medición manual: no encontré un resalto claro (la señal queda para el PC)") }
            runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90).startTone(if (pos != null) android.media.ToneGenerator.TONE_PROP_BEEP2 else android.media.ToneGenerator.TONE_PROP_NACK, 500) }
        }
        Events.init(c); Events.add(String.format(Locale.US, "señal de resalto guardada (%s, %.0f km/h%s)", p.id, p.v * 3.6, if (p.v < SLOW_MS) ", pasada lenta" else ""))
    }
}
