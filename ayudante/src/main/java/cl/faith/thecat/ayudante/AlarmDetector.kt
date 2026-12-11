package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Reconoce la alarma del auto por el micrófono.
 * Calibración: mientras suena la alarma se guarda su "huella" (cómo reparte la energía entre frecuencias, de 300 a
 * 6000 Hz en 40 bandas). Vigilancia: cada cuadro de 64 ms se compara con la huella; si en una ventana de 4 s más de
 * un tercio de los cuadros son fuertes, se parecen y tienen el tono de la bocina, es la alarma (la bocina suena a
 * pulsos). El ruido de fondo se sigue solo.
 * El parecido solo no basta: un retumbo grave (motor, viento, un golpe al teléfono) reparte la energía parecido. Por eso
 * además se exige el tono de la bocina: un pico angosto en su frecuencia (~490 Hz en el JAC), 8 veces sobre lo que hay
 * alrededor; el ruido no tiene picos (~2) y la bocina sí (>100).
 */
class AlarmDetector(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val onAlarm: () -> Unit,
) {
    private val prefs = ctx.getSharedPreferences("alarma", Context.MODE_PRIVATE)
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var calibrating: MutableList<FloatArray>? = null
    private val calPeaks = mutableListOf<Double>()
    @Volatile var level = 0.0; private set          // dB del último cuadro
    @Volatile var floor = 40.0; private set         // ruido de fondo (dB)
    @Volatile var similarity = 0.0; private set
    private var lastAlarm = 0L

    /** Últimos 8 s del micrófono (para saber qué sonido hizo match). */
    private val ring = ShortArray(16_000 * 8)
    private var ringPos = 0
    private var ringFull = false
    /** WAV con los 8 s anteriores a la última detección (lo sube la evidencia y lo suelta). */
    @Volatile var lastClip: ByteArray? = null

    val calibrated get() = template() != null
    val listening get() = running && !paused

    private fun template(): FloatArray? = prefs.getString("huella", null)?.split(",")?.map { it.toFloat() }?.toFloatArray()

    /** Tono de la bocina (Hz): el medido al calibrar o, con una calibración antigua, la banda más fuerte bajo 1000 Hz. */
    private fun tone(): Double? = prefs.getFloat("tono", 0f).toDouble().takeIf { it > 0 } ?: template()?.let { t ->
        val lo = ln(300.0); val hi = ln(6000.0)
        val b = (0 until BANDS).filter { exp(lo + (hi - lo) * (it + 0.5) / BANDS) < 1000 }.maxBy { t[it] }
        exp(lo + (hi - lo) * (b + 0.5) / BANDS)
    }

    /** Espectro del último cuadro (magnitudes, 16 kHz / 1024: 15,6 Hz por casilla). */
    private var mag = DoubleArray(512)
    @Volatile var prominence = 0.0; private set

    /** Qué tanto sobresale el pico más alto cerca de [f0] (±10 %) respecto de lo que lo rodea. */
    private fun peak(f0: Double, rate: Int = 16_000, n: Int = 1024): Pair<Double, Double> {
        val k0 = (f0 * 0.9 * n / rate).toInt(); val k1 = (f0 * 1.1 * n / rate).toInt() + 1
        val k = (k0..k1).maxBy { mag[it] }
        val around = ((k - 14)..(k - 4)).plus((k + 4)..(k + 14)).filter { it in 1 until n / 2 }.map { mag[it] }.sorted()
        val med = around.getOrElse(around.size / 2) { 1e-9 }.coerceAtLeast(1e-9)
        return mag[k] / med to k.toDouble() * rate / n
    }

    fun start() {
        if (running) return
        running = true
        Thread { loop() }.apply { isDaemon = true; name = "alarma" }.start()
    }

    fun stop() { running = false }
    /** Suelta el micrófono un rato (para grabar audio con MediaRecorder). */
    fun pause(p: Boolean) { paused = p }

    /** Graba la huella durante [ms] (la alarma tiene que estar sonando). Bloqueante; devuelve el resultado en texto. */
    fun calibrate(ms: Long = 10_000): String {
        val frames = mutableListOf<FloatArray>()
        synchronized(calPeaks) { calPeaks.clear() }
        calibrating = frames
        Thread.sleep(ms)
        calibrating = null
        val loud = frames.filter { it[BANDS] > floor + 15 }
        if (loud.size < 20) return "No escuché nada fuerte (${loud.size} cuadros). Haz sonar la alarma más cerca y prueba de nuevo."
        val avg = FloatArray(BANDS)
        for (f in loud) for (i in 0 until BANDS) avg[i] += f[i]
        normalize(avg)
        // Tono: la frecuencia del pico más marcado (entre 250 y 2000 Hz) de los cuadros fuertes, el valor del medio
        val peaks = synchronized(calPeaks) { calPeaks.sorted() }
        val f0 = peaks.getOrNull(peaks.size / 2)
        prefs.edit().putString("huella", avg.joinToString(",")).putFloat("nivel", loud.map { it[BANDS] }.average().toFloat())
            .putFloat("tono", (f0 ?: 0.0).toFloat()).apply()
        log("alarma: huella guardada con ${loud.size} cuadros, tono ${f0?.toInt() ?: "?"} Hz (${peaks.size} cuadros con tono)")
        return "Listo, alarma aprendida (${loud.size} cuadros fuertes" + (f0?.let { ", tono de ${it.toInt()} hertz" } ?: ", sin tono claro") + ")."
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val rate = 16_000; val n = 1024
        var rec: AudioRecord? = null
        val buf = ShortArray(n)
        val window = ArrayDeque<Boolean>()
        while (running) {
            try {
                if (paused) { rec?.stop(); rec?.release(); rec = null; window.clear(); Thread.sleep(500); continue }
                if (rec == null) {
                    rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), n * 4))
                    rec.startRecording()
                }
                var got = 0
                while (got < n) { val r = rec.read(buf, got, n - got); if (r <= 0) break; got += r }
                if (got < n) continue
                for (v in buf) { ring[ringPos] = v; ringPos = (ringPos + 1) % ring.size; if (ringPos == 0) ringFull = true }
                val f = features(buf, rate)
                level = f[BANDS].toDouble()
                calibrating?.let { c ->
                    c.add(f)
                    if (f[BANDS] > floor + 15) {
                        // pico más marcado entre 250 y 2000 Hz, si de verdad es un tono
                        val k = (16..128).maxBy { mag[it] }
                        val (pr, hz) = peak(k * rate.toDouble() / n)
                        if (pr > 8) synchronized(calPeaks) { calPeaks.add(hz) }
                    }
                }
                // Ruido de fondo: sube lento, baja rápido (así un ruido fuerte no lo arrastra)
                floor += if (level < floor) (level - floor) * 0.05 else (level - floor) * 0.002
                val t = template(); val f0 = tone()
                val match = if (t != null && f0 != null && level > floor + MIN_DB) {
                    similarity = cosine(t, f)
                    prominence = peak(f0).first
                    similarity > 0.75 && prominence > 8
                } else false
                window.addLast(match); while (window.size > 62) window.removeFirst()
                val now = System.currentTimeMillis()
                if (window.size == 62 && window.count { it } >= 20 && now - lastAlarm > 180_000) {
                    lastAlarm = now; window.clear()
                    lastClip = runCatching { clip(rate) }.getOrNull()
                    log("alarma: ¡detectada! (nivel ${level.toInt()} dB, fondo ${floor.toInt()} dB, parecido ${"%.2f".format(similarity)}, tono ${prominence.toInt()}× en ${f0?.toInt()} Hz)")
                    onAlarm()
                }
            } catch (e: Exception) {
                log("alarma: $e"); runCatching { rec?.release() }; rec = null; Thread.sleep(2_000)
            }
        }
        runCatching { rec?.stop(); rec?.release() }
    }

    /** Lo que hay en el anillo, en orden, como WAV mono 16 bits. */
    private fun clip(rate: Int): ByteArray {
        val len = if (ringFull) ring.size else ringPos
        val start = if (ringFull) ringPos else 0
        val data = len * 2
        val b = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(data)
        for (i in 0 until len) b.putShort(ring[(start + i) % ring.size])
        return b.array()
    }

    /** 40 bandas logarítmicas normalizadas + el nivel en dB al final. */
    private fun features(s: ShortArray, rate: Int): FloatArray {
        val n = s.size
        val re = DoubleArray(n); val im = DoubleArray(n)
        var sum = 0.0
        for (i in 0 until n) { val v = s[i] / 32768.0; sum += v * v; re[i] = v * (0.5 - 0.5 * cos(2 * Math.PI * i / (n - 1))) }
        fft(re, im)
        for (k in 0 until n / 2) mag[k] = sqrt(re[k] * re[k] + im[k] * im[k])
        val out = FloatArray(BANDS + 1)
        val lo = ln(300.0); val hi = ln(6000.0)
        for (k in 1 until n / 2) {
            val hz = k.toDouble() * rate / n
            if (hz < 300 || hz >= 6000) continue
            val b = ((ln(hz) - lo) / (hi - lo) * BANDS).toInt().coerceIn(0, BANDS - 1)
            out[b] += sqrt(re[k] * re[k] + im[k] * im[k]).toFloat()
        }
        normalize(out, BANDS)
        out[BANDS] = (20 * log10(sqrt(sum / n) + 1e-9) + 100).toFloat()   // dB relativos (silencio ~ 30–40)
        return out
    }

    private fun normalize(v: FloatArray, len: Int = v.size) {
        var s = 0.0; for (i in 0 until len) s += v[i] * v[i]
        val m = sqrt(s).toFloat().takeIf { it > 0 } ?: return
        for (i in 0 until len) v[i] /= m
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double { var s = 0.0; for (i in 0 until BANDS) s += a[i] * b[i]; return s }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * Math.PI / len
            for (i in 0 until n step len) for (k in 0 until len / 2) {
                val c = cos(ang * k); val sn = sin(ang * k)
                val ur = re[i + k]; val ui = im[i + k]
                val vr = re[i + k + len / 2] * c - im[i + k + len / 2] * sn
                val vi = re[i + k + len / 2] * sn + im[i + k + len / 2] * c
                re[i + k] = ur + vr; im[i + k] = ui + vi; re[i + k + len / 2] = ur - vr; im[i + k + len / 2] = ui - vi
            }
            len = len shl 1
        }
    }

    companion object {
        const val BANDS = 40
        /** Cuántos dB sobre el fondo tiene que sonar (era 12; el 11-dic hubo una falsa alarma a +14). */
        const val MIN_DB = 18
    }
}
