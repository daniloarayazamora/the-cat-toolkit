package cl.faith.thecat.toolkit

import android.content.Context
import java.io.File
import java.util.Locale
import java.util.zip.GZIPOutputStream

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
        if (p.id == "manual") runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90).startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 500) }
        Events.init(c); Events.add(String.format(Locale.US, "señal de resalto guardada (%s, %.0f km/h%s)", p.id, p.v * 3.6, if (p.v < SLOW_MS) ", pasada lenta" else ""))
    }
}
