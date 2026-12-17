package cl.faith.thecat.toolkit

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Copia exacta del detector de casacam (Silbido.kt), para practicar la clave en el Moto con el mismo criterio.
 *
 * Clave de silbidos (16-dic, pedido del usuario): 6 tonos, cada uno alto (1) o bajo (0). Solo importa la diferencia
 * entre alto y bajo, no la nota exacta.
 *
 * Por cuadro de 64 ms (16 kHz, salto de 32 ms): el pico del espectro entre 500 y 4000 Hz. Es silbido si concentra
 * ≥ 30 % de la energía de 300–5000 Hz (un tono casi puro; la voz y el ruido reparten la energía). Cuadros seguidos con
 * el mismo tono (± 1,5 semitonos) forman una nota de ≥ 3 cuadros. Para clasificar: las notas se ordenan por altura y
 * se busca el salto más grande entre vecinas; si es de ≥ 3 semitonos, las de arriba son 1 y las de abajo 0. Por eso la
 * clave no puede ser toda igual (000000 ni 111111).
 */
class Silbido {
    companion object {
        const val SR = 16_000
        private const val N = 1024
        private const val HOP = 512
        fun claveValida(k: String) = k.length == 6 && k.all { it == '0' || it == '1' } && k.toSet().size == 2
    }

    private val win = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / (N - 1))).toFloat() }
    private val buf = FloatArray(N); private var lleno = 0
    private val re = DoubleArray(N); private val im = DoubleArray(N)

    /** Notas terminadas (altura en semitonos desde 440 Hz). */
    val notas = ArrayList<Double>()
    private var actual = ArrayList<Double>()
    /** Cuadros desde el último tono: para saber cuándo terminó de silbar. */
    var silencio = 0; private set

    fun reiniciar() { notas.clear(); actual.clear(); silencio = 0; lleno = 0 }

    /** Muestras PCM de 16 bits. */
    fun agregar(pcm: ShortArray, n: Int) {
        for (i in 0 until n) {
            buf[lleno++] = pcm[i] / 32768f
            if (lleno == N) { cuadro(); System.arraycopy(buf, HOP, buf, 0, N - HOP); lleno = N - HOP }
        }
    }

    private fun cuadro() {
        var rms = 0.0
        for (i in 0 until N) { re[i] = (buf[i] * win[i]).toDouble(); im[i] = 0.0; rms += buf[i] * buf[i] }
        rms = sqrt(rms / N)
        fft(re, im)
        val bin = SR.toDouble() / N
        var tot = 0.0; var pico = 0.0; var kp = -1
        for (k in (300 / bin).toInt()..(5000 / bin).toInt()) {
            val p = re[k] * re[k] + im[k] * im[k]; tot += p
            if (k * bin in 500.0..4000.0 && p > pico) { pico = p; kp = k }
        }
        // energía del pico y sus vecinos (el silbido se reparte en 2–3 bins)
        val cerca = if (kp > 0) (kp - 1..kp + 1).sumOf { re[it] * re[it] + im[it] * im[it] } else 0.0
        val tono = rms > 0.004 && kp > 0 && tot > 0 && cerca / tot >= 0.30
        if (tono) {
            silencio = 0
            // interpolación parabólica para afinar la frecuencia
            val a = ln(re[kp - 1] * re[kp - 1] + im[kp - 1] * im[kp - 1] + 1e-12)
            val b = ln(pico + 1e-12)
            val c = ln(re[kp + 1] * re[kp + 1] + im[kp + 1] * im[kp + 1] + 1e-12)
            val d = 0.5 * (a - c) / (a - 2 * b + c)
            val st = 12 * ln((kp + d) * bin / 440.0) / ln(2.0)
            if (actual.isNotEmpty() && kotlin.math.abs(st - actual.sorted()[actual.size / 2]) > 1.5) cerrarNota()
            actual.add(st)
        } else { silencio++; cerrarNota() }
    }

    private fun cerrarNota() {
        if (actual.size >= 3) notas.add(actual.sorted()[actual.size / 2])
        actual = ArrayList()
    }

    /** Las últimas 6 notas como "0"/"1", o null si no hay 6 o no se distingue alto de bajo. */
    fun codigo(): String? {
        if (notas.size < 6) return null
        val u = notas.takeLast(6)
        val s = u.sorted()
        var salto = 0.0; var corte = 0.0
        for (i in 0 until 5) if (s[i + 1] - s[i] > salto) { salto = s[i + 1] - s[i]; corte = (s[i] + s[i + 1]) / 2 }
        if (salto < 3.0) return null
        return u.joinToString("") { if (it > corte) "1" else "0" }
    }

    private fun fft(x: DoubleArray, y: DoubleArray) {
        val n = x.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = x[i]; x[i] = x[j]; x[j] = t; t = y[i]; y[i] = y[j]; y[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ar = x[i + k + len / 2] * cr - y[i + k + len / 2] * ci
                    val ai = x[i + k + len / 2] * ci + y[i + k + len / 2] * cr
                    x[i + k + len / 2] = x[i + k] - ar; y[i + k + len / 2] = y[i + k] - ai
                    x[i + k] += ar; y[i + k] += ai
                    val t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t
                }
                i += len
            }
            len = len shl 1
        }
    }
}
