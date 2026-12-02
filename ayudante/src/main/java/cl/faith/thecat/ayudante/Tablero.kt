package cl.faith.thecat.ayudante

import android.graphics.BitmapFactory
import android.graphics.RectF

/**
 * Busca las pantallas encendidas en una foto del auto de noche: zonas brillantes, más anchas que altas.
 * La del tablero (velocidad, %, anillo Power/Charge) se ve por el hueco del volante, cerca del centro del cuadro;
 * la multimedia queda a un lado. Devuelve las zonas (fracciones del cuadro), la más probable primero.
 */
object Tablero {
    class Zona(val r: RectF, val area: Float, val brillo: Int) {
        override fun toString() = String.format(java.util.Locale.US, "x=%.0f y=%.0f w=%.0f h=%.0f (milésimas) brillo %d",
            r.left * 1000, r.top * 1000, r.width() * 1000, r.height() * 1000, brillo)
    }

    /** Brillo promedio (0..255) de la última foto revisada: bajo = de noche. */
    @Volatile var lastMean = 0; private set

    fun find(jpeg: ByteArray): List<Zona> {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 8 })
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h); bmp.recycle()
        val lum = IntArray(w * h) { val c = px[it]; ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10 }
        lastMean = lum.average().toInt()
        val sorted = lum.sortedArray()
        val p995 = sorted[(sorted.size * 0.995).toInt().coerceAtMost(sorted.size - 1)]
        val thr = maxOf(45, p995 / 2)
        val seen = BooleanArray(w * h)
        val out = mutableListOf<Zona>()
        val queue = IntArray(w * h)
        for (start in lum.indices) {
            if (seen[start] || lum[start] < thr) continue
            var head = 0; var tail = 0; queue[tail++] = start; seen[start] = true
            var x0 = w; var y0 = h; var x1 = 0; var y1 = 0; var n = 0; var sum = 0L
            while (head < tail) {
                val i = queue[head++]; val x = i % w; val y = i / w
                n++; sum += lum[i]
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                // vecinos a 2 píxeles: une las letras y el anillo de una misma pantalla
                for (dy in -2..2) for (dx in -2..2) {
                    val nx = x + dx; val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val j = ny * w + nx
                    if (!seen[j] && lum[j] >= thr) { seen[j] = true; queue[tail++] = j }
                }
            }
            val bw = x1 - x0 + 1; val bh = y1 - y0 + 1
            if (bw * bh < 4) continue
            out += Zona(RectF(x0.toFloat() / w, y0.toFloat() / h, (x1 + 1f) / w, (y1 + 1f) / h), bw.toFloat() * bh / (w * h), (sum / n).toInt())
        }
        // De cerca, los números, el anillo y los textos de una misma pantalla salen como manchas separadas:
        // se juntan las que quedan a menos de un 4 % del cuadro entre sí.
        var merged = true
        while (merged) {
            merged = false
            loop@ for (i in out.indices) for (j in i + 1 until out.size) {
                val a = out[i].r; val b = out[j].r
                if (b.left - a.right < 0.04f && a.left - b.right < 0.04f && b.top - a.bottom < 0.04f && a.top - b.bottom < 0.04f) {
                    val u = RectF(a).apply { union(b) }
                    val bri = ((out[i].brillo * out[i].area + out[j].brillo * out[j].area) / (out[i].area + out[j].area)).toInt()
                    out[i] = Zona(u, u.width() * u.height(), bri); out.removeAt(j); merged = true; break@loop
                }
            }
        }
        out.removeAll { it.area < 0.002f || it.r.width() * w < it.r.height() * h }  // muy chica, o más alta que ancha (no es una pantalla)
        // Más probable: la más cercana al centro del cuadro (la del tablero, por el volante)
        return out.sortedBy { val cx = it.r.centerX() - 0.5f; val cy = it.r.centerY() - 0.5f; cx * cx + cy * cy }
    }

    /** Agranda la zona un [m] de su tamaño por lado (para no cortar bordes), sin salirse del cuadro. */
    fun margin(r: RectF, m: Float = 0.2f) = RectF(
        (r.left - r.width() * m).coerceAtLeast(0f), (r.top - r.height() * m).coerceAtLeast(0f),
        (r.right + r.width() * m).coerceAtMost(1f), (r.bottom + r.height() * m).coerceAtMost(1f))
}
