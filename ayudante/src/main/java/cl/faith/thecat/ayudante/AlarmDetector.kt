package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Reconoce la alarma del auto por el micrófono.
 * Calibración: mientras suena la alarma se guarda su "huella" (cómo reparte la energía entre frecuencias, de 300 a
 * 6000 Hz en 40 bandas). Vigilancia: cada cuadro de 64 ms se compara con la huella; si en una ventana de 4 s más de
 * la mitad de los cuadros son fuertes y se parecen, es la alarma. El ruido de fondo se sigue solo.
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
    @Volatile var level = 0.0; private set          // dB del último cuadro
    @Volatile var floor = 40.0; private set         // ruido de fondo (dB)
    @Volatile var similarity = 0.0; private set
    private var lastAlarm = 0L

    val calibrated get() = template() != null
    val listening get() = running && !paused

    private fun template(): FloatArray? = prefs.getString("huella", null)?.split(",")?.map { it.toFloat() }?.toFloatArray()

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
        calibrating = frames
        Thread.sleep(ms)
        calibrating = null
        val loud = frames.filter { it[BANDS] > floor + 15 }
        if (loud.size < 20) return "No escuché nada fuerte (${loud.size} cuadros). Haz sonar la alarma más cerca y prueba de nuevo."
        val avg = FloatArray(BANDS)
        for (f in loud) for (i in 0 until BANDS) avg[i] += f[i]
        normalize(avg)
        prefs.edit().putString("huella", avg.joinToString(",")).putFloat("nivel", loud.map { it[BANDS] }.average().toFloat()).apply()
        log("alarma: huella guardada con ${loud.size} cuadros")
        return "Listo, alarma aprendida (${loud.size} cuadros fuertes)."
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
                val f = features(buf, rate)
                level = f[BANDS].toDouble()
                calibrating?.add(f)
                // Ruido de fondo: sube lento, baja rápido (así un ruido fuerte no lo arrastra)
                floor += if (level < floor) (level - floor) * 0.05 else (level - floor) * 0.002
                val t = template()
                val match = if (t != null && level > floor + 12) cosine(t, f).also { similarity = it } > 0.8 else false
                window.addLast(match); while (window.size > 62) window.removeFirst()
                val now = System.currentTimeMillis()
                if (window.size == 62 && window.count { it } > 31 && now - lastAlarm > 180_000) {
                    lastAlarm = now; window.clear()
                    log("alarma: ¡detectada! (nivel ${level.toInt()} dB, fondo ${floor.toInt()} dB)")
                    onAlarm()
                }
            } catch (e: Exception) {
                log("alarma: $e"); runCatching { rec?.release() }; rec = null; Thread.sleep(2_000)
            }
        }
        runCatching { rec?.stop(); rec?.release() }
    }

    /** 40 bandas logarítmicas normalizadas + el nivel en dB al final. */
    private fun features(s: ShortArray, rate: Int): FloatArray {
        val n = s.size
        val re = DoubleArray(n); val im = DoubleArray(n)
        var sum = 0.0
        for (i in 0 until n) { val v = s[i] / 32768.0; sum += v * v; re[i] = v * (0.5 - 0.5 * cos(2 * Math.PI * i / (n - 1))) }
        fft(re, im)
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

    companion object { const val BANDS = 40 }
}
