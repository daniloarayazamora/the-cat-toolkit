package cl.faith.thecat.minicat

/**
 * Lector de pantallas LED rojas de 7 segmentos (25-dic, la secadora: "0:58" = h:mm). El lector de texto de ML Kit no
 * lee bien los segmentos sueltos, así que se decodifican a mano: dentro del recuadro guía se marcan los píxeles rojos
 * encendidos, se separan las columnas en dígitos (altos) y dos puntos (bajos) y en cada dígito se mira cuáles de los 7
 * segmentos tienen luz. Los segmentos apagados (rojo oscuro) no cuentan: el umbral es relativo al rojo más brillante.
 */
object SieteSegmentos {
    // bits: a=1 (arriba) b=2 (arriba der.) c=4 (abajo der.) d=8 (abajo) e=16 (abajo izq.) f=32 (arriba izq.) g=64 (medio)
    private val DIGITOS = mapOf(
        0b0111111 to 0, 0b0000110 to 1, 0b1011011 to 2, 0b1001111 to 3, 0b1100110 to 4,
        0b1101101 to 5, 0b1111101 to 6, 0b0000111 to 7, 0b0100111 to 7, 0b1111111 to 8, 0b1101111 to 9, 0b1100111 to 9,
    )

    data class Lectura(val minutos: Int, val texto: String, val conDosPuntos: Boolean)

    /** [px] ARGB de [w]×[h] (solo el recuadro guía). null si no se ve una hora creíble. */
    fun leer(px: IntArray, w: Int, h: Int): Lectura? {
        if (w < 20 || h < 10) return null
        // 1) Rojo encendido: brillo relativo al más rojo del recuadro y bien más rojo que verde/azul
        var maxR = 0
        for (p in px) { val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255; if (r - maxOf(g, b) > 40 && r > maxR) maxR = r }
        if (maxR < 120) return null
        val corte = (maxR * 0.6).toInt()
        val m = BooleanArray(w * h) { i -> val p = px[i]; val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
            r >= corte && r - maxOf(g, b) > 35 }
        // 2) Columnas con luz → tramos
        val col = IntArray(w); for (y in 0 until h) for (x in 0 until w) if (m[y * w + x]) col[x]++
        val minCol = maxOf(1, h / 60)
        val tramos = mutableListOf<IntArray>()   // x0, x1, y0, y1
        var x = 0
        while (x < w) {
            if (col[x] < minCol) { x++; continue }
            val x0 = x; while (x < w && col[x] >= minCol) x++
            val x1 = x - 1
            var y0 = h; var y1 = -1
            for (yy in 0 until h) for (xx in x0..x1) if (m[yy * w + xx]) { if (yy < y0) y0 = yy; if (yy > y1) y1 = yy }
            tramos += intArrayOf(x0, x1, y0, y1)
        }
        if (tramos.isEmpty()) return null
        // Un dígito puede quedar partido en dos tramos (segmentos verticales separados por un hueco en los horizontales
        // apagados, p. ej. el "1" no, pero un "7" sí): se juntan tramos altos muy cercanos si juntos no son más anchos que alto
        val altoMax = tramos.maxOf { it[3] - it[2] + 1 }
        val altos = tramos.filter { it[3] - it[2] + 1 >= altoMax * 0.6 }.toMutableList()
        var i = 0
        while (i < altos.size - 1) {
            val a = altos[i]; val b = altos[i + 1]
            val alto = maxOf(a[3], b[3]) - minOf(a[2], b[2]) + 1
            if (b[0] - a[1] < alto * 0.12 && b[1] - a[0] + 1 < alto * 0.75) {
                altos[i] = intArrayOf(a[0], b[1], minOf(a[2], b[2]), maxOf(a[3], b[3])); altos.removeAt(i + 1)
            } else i++
        }
        if (altos.size !in 3..4) return null
        val y0 = altos.minOf { it[2] }; val y1 = altos.maxOf { it[3] }; val alto = y1 - y0 + 1
        // 3) Dos puntos: un tramo bajo entre el 1.er y el 2.º dígito (3 dígitos: h:mm) o entre el 2.º y el 3.º (4: hh:mm)
        val corteDp = if (altos.size == 3) 0 else 1
        val dp = tramos.any { t -> t[3] - t[2] + 1 < altoMax * 0.6 && t[0] > altos[corteDp][1] && t[1] < altos[corteDp + 1][0] }
        // 4) Segmentos de cada dígito
        val ds = altos.map { t -> digito(m, w, t[0], t[1], y0, y1) ?: return null }
        val horas = ds.take(corteDp + 1).fold(0) { acc, d -> acc * 10 + d }
        val mins = ds[corteDp + 1] * 10 + ds[corteDp + 2]
        if (mins >= 60 || horas > 9) return null
        if (alto < 8) return null
        return Lectura(horas * 60 + mins, "$horas:${"%02d".format(mins)}", dp)
    }

    private fun digito(m: BooleanArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int): Int? {
        val W = x1 - x0 + 1; val H = y1 - y0 + 1
        // Un "1": angosto, solo los segmentos de la derecha
        if (W < H * 0.32) return 1
        fun luz(fx0: Double, fx1: Double, fy0: Double, fy1: Double): Boolean {
            val ax = x0 + (W * fx0).toInt(); val bx = x0 + (W * fx1).toInt().coerceAtMost(W - 1)
            val ay = y0 + (H * fy0).toInt(); val by = y0 + (H * fy1).toInt().coerceAtMost(H - 1)
            var on = 0; var n = 0
            for (yy in ay..by) for (xx in ax..bx) { n++; if (m[yy * w + xx]) on++ }
            return n > 0 && on.toDouble() / n > 0.22
        }
        var bits = 0
        if (luz(0.25, 0.75, 0.0, 0.15)) bits = bits or 1          // a
        if (luz(0.72, 1.0, 0.15, 0.42)) bits = bits or 2          // b
        if (luz(0.72, 1.0, 0.58, 0.85)) bits = bits or 4          // c
        if (luz(0.25, 0.75, 0.85, 1.0)) bits = bits or 8          // d
        if (luz(0.0, 0.28, 0.58, 0.85)) bits = bits or 16         // e
        if (luz(0.0, 0.28, 0.15, 0.42)) bits = bits or 32         // f
        if (luz(0.25, 0.75, 0.42, 0.58)) bits = bits or 64        // g
        return DIGITOS[bits]
    }

    /** "1:25", "1.25", "85" o "85 min" escrito a mano → minutos (null si no se entiende). */
    fun aMano(t: String): Int? {
        val s = t.trim().lowercase()
        Regex("""^(\d{1,2})\s*[:.h]\s*(\d{1,2})\s*(min)?$""").find(s)?.let { r ->
            val h = r.groupValues[1].toInt(); val mm = r.groupValues[2].toInt(); return if (mm < 60) h * 60 + mm else null }
        Regex("""^(\d{1,3})\s*(m|min)?$""").find(s)?.let { return it.groupValues[1].toInt().takeIf { v -> v in 1..600 } }
        return null
    }
}

/** Filtro contra lecturas erróneas (copia del de The Cat Toolkit): un valor se acepta si se repite en varias imágenes. */
class Stabilizer(private val window: Int = 5, private val needed: Int = 3) {
    private val history = mutableMapOf<String, ArrayDeque<Int?>>()
    private val accepted = mutableMapOf<String, Int>()

    fun push(field: String, value: Int?, bigJump: Int = Int.MAX_VALUE): Int? {
        val h = history.getOrPut(field) { ArrayDeque() }
        h.addLast(value)
        while (h.size > window) h.removeFirst()
        val (cand, count) = h.filterNotNull().groupingBy { it }.eachCount().maxByOrNull { it.value }?.toPair() ?: return accepted[field]
        val prev = accepted[field]
        val required = if (prev != null && kotlin.math.abs(cand - prev) > bigJump) window else needed
        if (count >= required) accepted[field] = cand
        return accepted[field]
    }

    fun current(field: String): Int? = accepted[field]
}
