package cl.faith.thecat.ayudante

import android.graphics.Bitmap

/**
 * Combina los recortes del tablero de una ráfaga ([Cam.shootBurst], 7-dic, idea del usuario). Antes de combinar se
 * alinean (el teléfono vibra en el soporte: unos píxeles entre foto y foto).
 *  - Promedio (de noche, fotos cortas con ISO alto): se va el ruido y queda nítido.
 *  - Mediana (de día): en cada punto el valor del medio; los reflejos que se mueven por el vidrio desaparecen.
 */
object Rafaga {
    class Resultado(val bmp: Bitmap, val shifts: List<Pair<Int, Int>>)

    /** [frames] del mismo tamaño (se reciclan todas menos la devuelta). */
    fun combinar(frames: List<Bitmap>, media: Boolean): Resultado {
        val base = frames.first()
        if (frames.size < 2) return Resultado(base, listOf(0 to 0))
        val w = base.width; val h = base.height
        val px = frames.map { b -> IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) } }
        val lum = px.map { a -> IntArray(a.size) { i -> val c = a[i]; ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10 } }
        val al = (1 until frames.size).map { align(lum[0], lum[it], w, h) }
        val shifts = ArrayList<Pair<Int, Int>>().apply { add(0 to 0); al.forEach { add(it.first to it.second) } }
        // 15-dic: fotos que no calzan ni alineadas (una mano o el volante que se movió, un salto más grande que ±16 px)
        // dejaban la imagen doble y el OCR no la leía: solo entran las que quedan parecidas a la primera
        // 16-dic: tampoco las que quedaron en el borde de la búsqueda (±16 px o más): el salto real fue mayor y la
        // alineación falló. Con el velo del sol sobre el vidrio la imagen tiene tan poco contraste que la diferencia media
        // igual quedaba bajo MATCH y se colaban: 13:35–13:53 casi todas las ráfagas salieron dobles y el % no se leyó
        val minC = al.minOfOrNull { it.third } ?: 0.0
        fun borde(a: Triple<Int, Int, Double>) = kotlin.math.abs(a.first) >= 16 || kotlin.math.abs(a.second) >= 16
        val keep = listOf(0) + (1 until frames.size).filter { val c = al[it - 1].third; !borde(al[it - 1]) && (c <= MATCH || c <= 1.5 * minC && c <= 2 * MATCH) }
        if (keep.size < 2) { frames.drop(1).forEach { it.recycle() }; return Resultado(base, shifts) }
        val outPx = IntArray(w * h)
        val n = keep.size
        val r = IntArray(n); val g = IntArray(n); val bl = IntArray(n)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0
            for (k in keep) {
                val (dx, dy) = shifts[k]
                val xx = x + dx; val yy = y + dy
                if (xx !in 0 until w || yy !in 0 until h) continue
                val c = px[k][yy * w + xx]
                r[m] = c shr 16 and 255; g[m] = c shr 8 and 255; bl[m] = c and 255; m++
            }
            outPx[y * w + x] = if (media || m < 3) (0xFF shl 24) or (avg(r, m) shl 16) or (avg(g, m) shl 8) or avg(bl, m)
                else (0xFF shl 24) or (med(r, m) shl 16) or (med(g, m) shl 8) or med(bl, m)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(outPx, 0, w, 0, 0, w, h)
        frames.forEach { it.recycle() }
        return Resultado(out, shifts)
    }

    private fun avg(a: IntArray, m: Int): Int { var s = 0; for (i in 0 until m) s += a[i]; return if (m == 0) 0 else s / m }
    private fun med(a: IntArray, m: Int): Int { java.util.Arrays.sort(a, 0, m); return a[m / 2] }

    /** Desplazamiento (dx, dy) de [b] respecto de [a]: primero grueso a media resolución (±16 px), después ±1 px. */
    /** Diferencia media de brillo (0–255) bajo la que dos fotos alineadas se consideran la misma imagen. */
    private const val MATCH = 10.0

    private fun align(a: IntArray, b: IntArray, w: Int, h: Int): Triple<Int, Int, Double> {
        fun cost(dx: Int, dy: Int, step: Int): Double {
            var s = 0L; var n = 0
            val m = 20
            var y = m
            while (y < h - m) {
                val yy = y + dy
                if (yy in 0 until h) {
                    var x = m
                    while (x < w - m) {
                        val xx = x + dx
                        if (xx in 0 until w) { s += kotlin.math.abs(a[y * w + x] - b[yy * w + xx]); n++ }
                        x += step
                    }
                }
                y += step
            }
            return if (n < 50) Double.MAX_VALUE else s.toDouble() / n
        }
        var best = 0 to 0; var bc = cost(0, 0, 4)
        for (dy in -16..16 step 2) for (dx in -16..16 step 2) { val c = cost(dx, dy, 4); if (c < bc) { bc = c; best = dx to dy } }
        val (cx, cy) = best; bc = cost(cx, cy, 2)
        for (dy in cy - 1..cy + 1) for (dx in cx - 1..cx + 1) { val c = cost(dx, dy, 2); if (c < bc) { bc = c; best = dx to dy } }
        return Triple(best.first, best.second, bc)
    }
}
