package cl.faith.thecat.toolkit

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Guía para instalar la cámara del tablero: encuentra la pantalla del tablero en la imagen (un rectángulo azul
 * iluminado sobre fondo oscuro) y dice qué corregir: distancia, centrado, giro, ángulo de vista, nitidez y brillo.
 * Lógica sin Android (recibe los píxeles ARGB ya achicados) para poder probarla con fotos en el PC.
 */
object DashAim {
    class Pt(val x: Double, val y: Double)

    class Result(
        val found: Boolean,
        /** Esquinas en fracciones del cuadro (0..1): sup-izq, sup-der, inf-der, inf-izq. */
        val corners: List<Pt> = emptyList(),
        val coverage: Double = 0.0,      // ancho de la pantalla / ancho del cuadro
        val dx: Double = 0.0,            // centro de la pantalla − centro del cuadro (fracción, + = a la derecha)
        val dy: Double = 0.0,            // + = abajo
        val rollDeg: Double = 0.0,       // + = la pantalla se ve girada en sentido horario
        val sideRatio: Double = 1.0,     // alto lado izq / alto lado der
        val vertRatio: Double = 1.0,     // ancho arriba / ancho abajo
        val sharpness: Double = 0.0,
        val saturated: Double = 0.0,     // fracción de píxeles quemados dentro de la pantalla
        val tips: List<String> = emptyList(),
        val ok: Boolean = false,
        val touches: Boolean = false,    // la pantalla toca el borde del cuadro
    )

    // Metas (más holgadas desde el 27-nov: la lectura corrige la perspectiva por software y el usuario encontró la
    // calibración muy sensible): pantalla entre 65 y 95 % del ancho, centrada ±10 %, giro ≤ 3°, perspectiva ≤ 20 %
    const val MIN_COVER = 0.65; const val MAX_COVER = 0.95
    const val MAX_OFFSET = 0.20; const val MAX_ROLL = 3.0; const val MAX_PERSPECTIVE = 0.20; const val MAX_TILT_V = 0.45; const val MAX_SATURATED = 0.05
    /** Histéresis: un aviso activo solo se quita cuando el valor vuelve a este porcentaje del límite. */
    const val CLEAR = 0.7

    /** [invert]: las indicaciones de dirección van al revés (la cámara está montada al revés respecto de quien la mueve). */
    fun analyze(px: IntArray, w: Int, h: Int, sharpRef: Double = 0.0, invert: Boolean = false): Result {
        val n = w * h
        // "Pantalla": azul y luminoso. score = azul − promedio(rojo, verde) + brillo/4
        val score = IntArray(n)
        val lum = IntArray(n)
        for (i in 0 until n) {
            val c = px[i]; val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            lum[i] = (r * 77 + g * 150 + b * 29) shr 8
            score[i] = (b - (r + g) / 2 + lum[i] / 4).coerceIn(0, 255)
        }
        val th = otsu(score)
        val mask = BooleanArray(n) { score[it] > th }
        // Tiene que haber contraste de verdad entre la pantalla y el resto (una imagen pareja no es una pantalla)
        var inS = 0L; var inN = 0; var outS = 0L
        for (i in 0 until n) if (mask[i]) { inS += score[i]; inN++ } else outS += score[i]
        if (inN == 0 || inN == n || inS / inN - outS / (n - inN) < 25)
            return Result(false, tips = listOf("No veo la pantalla del tablero: apunta la cámara hacia ella (con el auto encendido)."))
        val comp = largestComponent(mask, w, h) ?: return Result(false, tips = listOf("No veo la pantalla del tablero: apunta la cámara hacia ella (con el auto encendido)."))
        if (comp.size < n * 0.03) return Result(false, tips = listOf("La pantalla se ve muy chica o no la encuentro: acerca la cámara y apúntala al tablero."))
        // Bordes: en cada columna (del 20 al 80 % del ancho) el primer y último píxel de la pantalla, y en cada fila
        // el primero y el último; se ajusta una recta a cada borde y las esquinas son sus cruces. Así no molestan
        // las esquinas redondeadas ni el brillo alrededor.
        val inComp = BooleanArray(n); comp.forEach { inComp[it] = true }
        var minX = w; var maxX = 0; var minY = h; var maxY = 0
        for (i in comp) { val x = i % w; val y = i / w; if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y }
        val topPts = ArrayList<DoubleArray>(); val botPts = ArrayList<DoubleArray>()
        for (x in (minX + (maxX - minX) / 5)..(maxX - (maxX - minX) / 5)) {
            var t = -1; var bt = -1
            for (y in minY..maxY) if (inComp[y * w + x]) { if (t < 0) t = y; bt = y }
            if (t >= 0) { topPts += doubleArrayOf(x + 0.5, t.toDouble()); botPts += doubleArrayOf(x + 0.5, bt + 1.0) }
        }
        val leftPts = ArrayList<DoubleArray>(); val rightPts = ArrayList<DoubleArray>()
        for (y in (minY + (maxY - minY) / 5)..(maxY - (maxY - minY) / 5)) {
            var l = -1; var r = -1
            for (x in minX..maxX) if (inComp[y * w + x]) { if (l < 0) l = x; r = x }
            if (l >= 0) { leftPts += doubleArrayOf(y + 0.5, l.toDouble()); rightPts += doubleArrayOf(y + 0.5, r + 1.0) }
        }
        if (topPts.size < 4 || leftPts.size < 4) return Result(false, tips = listOf("No distingo bien la pantalla: evita reflejos y que se vea entera."))
        val lTop = fit(topPts); val lBot = fit(botPts); val lLef = fit(leftPts); val lRig = fit(rightPts)
        // y = a·x + b (arriba/abajo) cruzado con x = c·y + d (izq/der)
        fun cross(hl: DoubleArray, vl: DoubleArray): Pt {
            val x = (vl[0] * hl[1] + vl[1]) / (1 - vl[0] * hl[0]); val y = hl[0] * x + hl[1]
            return Pt(x / w, y / h)
        }
        val c = listOf(cross(lTop, lLef), cross(lTop, lRig), cross(lBot, lRig), cross(lBot, lLef))
        val quadArea = 0.5 * abs((c[0].x * c[1].y - c[1].x * c[0].y) + (c[1].x * c[2].y - c[2].x * c[1].y) +
            (c[2].x * c[3].y - c[3].x * c[2].y) + (c[3].x * c[0].y - c[0].x * c[3].y)) * n
        if (quadArea < 1 || comp.size / quadArea < 0.45) return Result(false, tips = listOf("No distingo bien la pantalla: evita reflejos y que se vea entera."))

        val left = minOf(c[0].x, c[3].x); val right = maxOf(c[1].x, c[2].x)
        val top = minOf(c[0].y, c[1].y); val bottom = maxOf(c[2].y, c[3].y)
        val coverage = right - left
        val cx = c.sumOf { it.x } / 4; val cy = c.sumOf { it.y } / 4
        val dx = cx - 0.5; val dy = cy - 0.5
        // Giro: promedio de los bordes de arriba y de abajo (en píxeles reales para no deformar con el aspecto)
        fun ang(a: Pt, b: Pt) = Math.toDegrees(atan2((b.y - a.y) * h, (b.x - a.x) * w))
        val roll = (ang(c[0], c[1]) + ang(c[3], c[2])) / 2
        fun len(a: Pt, b: Pt) = hypot((b.x - a.x) * w, (b.y - a.y) * h)
        val sideRatio = len(c[0], c[3]) / len(c[1], c[2])
        val vertRatio = len(c[0], c[1]) / len(c[3], c[2])

        // Nitidez (varianza del laplaciano) y brillo quemado dentro del rectángulo de la pantalla
        val x0 = (left * w).toInt().coerceIn(1, w - 2); val x1 = (right * w).toInt().coerceIn(1, w - 2)
        val y0 = (top * h).toInt().coerceIn(1, h - 2); val y1 = (bottom * h).toInt().coerceIn(1, h - 2)
        var s = 0.0; var s2 = 0.0; var cnt = 0; var sat = 0
        for (y in y0..y1) for (x in x0..x1) {
            val i = y * w + x
            val l = 4 * lum[i] - lum[i - 1] - lum[i + 1] - lum[i - w] - lum[i + w]
            s += l; s2 += l.toDouble() * l; cnt++
            // Quemado = mancha (el píxel y sus vecinos a 2 px en cruz): las letras blancas del tablero son trazos finos
            if (lum[i] >= 250 && x >= 2 && x < w - 2 && y >= 2 && y < h - 2 &&
                lum[i - 2] >= 250 && lum[i + 2] >= 250 && lum[i - 2 * w] >= 250 && lum[i + 2 * w] >= 250) sat++
        }
        val sharp = if (cnt > 0) s2 / cnt - (s / cnt) * (s / cnt) else 0.0
        val saturated = if (cnt > 0) sat.toDouble() / cnt else 0.0

        val touches = left < 0.01 || right > 0.99 || top < 0.01 || bottom > 0.99
        val raw = Result(true, c, coverage, dx, dy, roll, sideRatio, vertRatio, sharp, saturated, touches = touches)
        return advise(raw, invert, sharpRef, mutableSetOf())
    }

    /**
     * Indicaciones para una medición. [active] son los avisos que estaban activos: se mantienen hasta que el valor
     * vuelve claramente dentro de la meta (histéresis), para que no parpadeen. Se actualiza en el lugar.
     */
    fun advise(m: Result, invert: Boolean, sharpRef: Double, active: MutableSet<String>): Result {
        if (!m.found) { active.clear(); return m }
        fun check(key: String, value: Double, limit: Double): Boolean {
            val on = if (key in active) value > limit * CLEAR else value > limit
            if (on) active += key else active -= key
            return on
        }
        val tips = mutableListOf<String>()
        val far = check("lejos", if (m.touches) 1.0 else (m.coverage - MAX_COVER + 0.03).coerceAtLeast(0.0), 0.03)
        val near = !far && check("cerca", (MIN_COVER + 0.03 - m.coverage).coerceAtLeast(0.0), 0.03)
        if (far) tips += "Aléjala un poco: la pantalla ${if (m.touches) "se sale del cuadro" else "queda muy justa"}."
        if (near) tips += "Acércala: la pantalla ocupa ${(m.coverage * 100).roundToInt()} % del ancho (meta ≈ 80 %)."
        val goRight = (m.dx > 0) != invert; val goDown = (m.dy > 0) != invert
        val sideRight = (m.sideRatio > 1) != invert; val fromAbove = (m.vertRatio > 1) != invert
        if (check("x", abs(m.dx), MAX_OFFSET)) tips += "Apúntala más hacia la ${if (goRight) "derecha" else "izquierda"}."
        if (check("y", abs(m.dy), MAX_OFFSET)) tips += "Apúntala más hacia ${if (goDown) "abajo" else "arriba"}."
        if (check("giro", abs(m.rollDeg), MAX_ROLL))
            tips += "Gírala ${abs(m.rollDeg).roundToInt()}° en el sentido ${if (m.rollDeg > 0) "del reloj" else "contrario al reloj"}."
        if (check("lado", abs(m.sideRatio - 1), MAX_PERSPECTIVE))
            tips += "La mira de lado: muévela hacia la ${if (sideRight) "derecha" else "izquierda"} y vuelve a apuntarla al centro."
        // Arriba/abajo se tolera más: sobre el volante la mira desde arriba y la app endereza la imagen antes de leer
        if (check("vert", abs(m.vertRatio - 1), MAX_TILT_V))
            tips += "La cámara está más ${if (fromAbove) "arriba" else "abajo"} que la pantalla: ponla más ${if (fromAbove) "abajo" else "arriba"} y vuelve a apuntarla."
        if (check("brillo", m.saturated, MAX_SATURATED)) tips += "Hay brillo quemado o un reflejo: baja el brillo o evita el reflejo."
        if (sharpRef > 0 && check("foco", (sharpRef * 0.6 - m.sharpness).coerceAtLeast(0.0) / sharpRef, 0.01)) tips += "Se ve borrosa: toca Enfocar."
        return Result(true, m.corners, m.coverage, m.dx, m.dy, m.rollDeg, m.sideRatio, m.vertRatio, m.sharpness, m.saturated,
            tips, tips.isEmpty(), m.touches)
    }

    /**
     * Estabiliza la medición: mediana de las últimas [size] imágenes en que se vio la pantalla. Si deja de verse en
     * 3 imágenes seguidas, se informa "no encontrada".
     */
    class Smoother(private val size: Int = 8) {
        private val window = ArrayDeque<Result>()
        private var misses = 0
        fun reset() { window.clear(); misses = 0 }
        /** Cuánto se movieron las esquinas entre las últimas imágenes (fracción del cuadro); null si hay pocas. */
        fun jitter(): Double? {
            if (window.size < 4) return null
            return (0 until 4).maxOf { i ->
                maxOf(window.maxOf { it.corners[i].x } - window.minOf { it.corners[i].x },
                    window.maxOf { it.corners[i].y } - window.minOf { it.corners[i].y })
            }
        }
        fun push(r: Result): Result {
            if (!r.found) { if (++misses >= 3) window.clear(); return if (window.isEmpty()) r else merged() }
            misses = 0
            window.addLast(r); while (window.size > size) window.removeFirst()
            return merged()
        }
        private fun med(f: (Result) -> Double) = window.map(f).sorted().let { it[it.size / 2] }
        private fun merged(): Result {
            val corners = (0 until 4).map { i -> Pt(med { it.corners[i].x }, med { it.corners[i].y }) }
            return Result(true, corners, med { it.coverage }, med { it.dx }, med { it.dy }, med { it.rollDeg }, med { it.sideRatio },
                med { it.vertRatio }, med { it.sharpness }, med { it.saturated }, touches = window.count { it.touches } * 2 > window.size)
        }
    }

    /** Movimiento de las esquinas sobre el cual la imagen se considera "se mueve". */
    const val MAX_JITTER = 0.02
    /** Desplazamiento de una esquina respecto de la posición fijada sobre el cual se avisa. */
    const val MAX_DRIFT = 0.04

    fun jitterText(j: Double?): String = when {
        j == null -> "Quietud: midiendo…"
        j <= MAX_JITTER -> "Quieta ✓ (se mueve ${"%.1f".format(j * 100)} %)"
        else -> "Se mueve ${"%.1f".format(j * 100)} % (meta < ${(MAX_JITTER * 100).roundToInt()} %)"
    }

    /** Mayor distancia de una esquina a la de la posición fijada (fracción del cuadro). */
    fun drift(m: Result, ref: List<Pt>): Double =
        if (!m.found || ref.size != 4 || m.corners.size != 4) 1.0
        else (0 until 4).maxOf { hypot(m.corners[it].x - ref[it].x, m.corners[it].y - ref[it].y) }

    /**
     * Con la posición fijada ya no se compara con las metas: solo se avisa si la cámara se corrió respecto de esa
     * posición, si se ve borrosa o si hay brillo quemado.
     */
    fun adviseLocked(m: Result, ref: List<Pt>, sharpRef: Double, active: MutableSet<String>): Result {
        if (!m.found) { active.clear(); return m }
        fun check(key: String, value: Double, limit: Double): Boolean {
            val on = if (key in active) value > limit * CLEAR else value > limit
            if (on) active += key else active -= key
            return on
        }
        val tips = mutableListOf<String>()
        val d = drift(m, ref)
        if (check("corrida", d, MAX_DRIFT))
            tips += "Se corrió ${(d * 100).roundToInt()} % de la posición fijada: déjala como estaba o toca \"Fijar posición\" de nuevo."
        if (check("brillo", m.saturated, MAX_SATURATED)) tips += "Hay brillo quemado o un reflejo: baja el brillo o evita el reflejo."
        if (sharpRef > 0 && check("foco", (sharpRef * 0.6 - m.sharpness).coerceAtLeast(0.0) / sharpRef, 0.01)) tips += "Se ve borrosa: toca Enfocar."
        return Result(true, m.corners, m.coverage, m.dx, m.dy, m.rollDeg, m.sideRatio, m.vertRatio, m.sharpness, m.saturated,
            tips, tips.isEmpty(), m.touches)
    }

    fun cornersToString(c: List<Pt>) = c.joinToString(";") { "${it.x},${it.y}" }
    fun cornersFromString(s: String?): List<Pt> = runCatching {
        s!!.split(";").map { p -> p.split(",").let { Pt(it[0].toDouble(), it[1].toDouble()) } }.takeIf { it.size == 4 }
    }.getOrNull() ?: emptyList()

    /** Una línea con la posición: ancho, centro, giro y perspectiva (✓ si todo está dentro de la meta). */
    fun summary(r: Result): String {
        if (!r.found) return "Pantalla no encontrada"
        return "Ancho ${(r.coverage * 100).roundToInt()} % · centro ${"%+d".format((r.dx * 100).roundToInt())}/${"%+d".format((r.dy * 100).roundToInt())} % · " +
            "giro ${"%+.1f".format(r.rollDeg)}° · lados ${"%.2f".format(r.sideRatio)}/${"%.2f".format(r.vertRatio)}" + if (r.ok) " ✓" else ""
    }

    /** Tabla de valores medidos con su meta (para mostrar en la pantalla de calibración). */
    fun table(r: Result, sharpBest: Double): String {
        if (!r.found) return "Pantalla no encontrada"
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        fun pct(v: Double) = "${(v * 100).roundToInt()} %"
        val l = mutableListOf<String>()
        l += "Ancho      ${pct(r.coverage).padStart(6)}   meta ${pct(MIN_COVER)}–${pct(MAX_COVER)}  ${mark(!r.touches && r.coverage in MIN_COVER..MAX_COVER)}"
        l += "Centro X   ${"%+d %%".format((r.dx * 100).roundToInt()).padStart(6)}   meta ±${pct(MAX_OFFSET)}      ${mark(abs(r.dx) <= MAX_OFFSET)}"
        l += "Centro Y   ${"%+d %%".format((r.dy * 100).roundToInt()).padStart(6)}   meta ±${pct(MAX_OFFSET)}      ${mark(abs(r.dy) <= MAX_OFFSET)}"
        l += "Giro       ${"%+.1f°".format(r.rollDeg).padStart(6)}   meta ±${MAX_ROLL.roundToInt()}°        ${mark(abs(r.rollDeg) <= MAX_ROLL)}"
        l += "Izq/der    ${"%.2f".format(r.sideRatio).padStart(6)}   meta 1 ±${"%.2f".format(MAX_PERSPECTIVE)}   ${mark(abs(r.sideRatio - 1) <= MAX_PERSPECTIVE)}"
        l += "Arr/abajo  ${"%.2f".format(r.vertRatio).padStart(6)}   meta 1 ±${"%.2f".format(MAX_TILT_V)}   ${mark(abs(r.vertRatio - 1) <= MAX_TILT_V)}"
        l += "Quemado    ${"%.1f %%".format(r.saturated * 100).padStart(6)}   meta < ${pct(MAX_SATURATED)}      ${mark(r.saturated <= MAX_SATURATED)}"
        l += "Nitidez    ${"%.0f".format(r.sharpness).padStart(6)}   mejor vista ${"%.0f".format(sharpBest)}"
        return l.joinToString("\n")
    }

    /** Recta v = a·u + b por mínimos cuadrados, descartando una vez los puntos que se alejan (letras, reflejos). */
    private fun fit(pts: List<DoubleArray>): DoubleArray {
        fun ls(p: List<DoubleArray>): DoubleArray {
            val m = p.size.toDouble(); val su = p.sumOf { it[0] }; val sv = p.sumOf { it[1] }
            val suu = p.sumOf { it[0] * it[0] }; val suv = p.sumOf { it[0] * it[1] }
            val den = m * suu - su * su
            val a = if (abs(den) < 1e-9) 0.0 else (m * suv - su * sv) / den
            return doubleArrayOf(a, (sv - a * su) / m)
        }
        val first = ls(pts)
        val res = pts.map { abs(it[1] - (first[0] * it[0] + first[1])) }
        val med = res.sorted()[res.size / 2]
        val kept = pts.filterIndexed { i, _ -> res[i] <= maxOf(1.5, 2.5 * med) }
        return if (kept.size >= 4) ls(kept) else first
    }

    private fun otsu(v: IntArray): Int {
        val hist = IntArray(256); v.forEach { hist[it]++ }
        val total = v.size.toDouble(); var sum = 0.0
        for (i in 0..255) sum += i * hist[i].toDouble()
        var sumB = 0.0; var wB = 0.0; var best = 0.0; var th = 0
        for (t in 0..255) {
            wB += hist[t]; if (wB == 0.0) continue
            val wF = total - wB; if (wF == 0.0) break
            sumB += t * hist[t].toDouble()
            val mB = sumB / wB; val mF = (sum - sumB) / wF
            val between = wB * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; th = t }
        }
        return th
    }

    /** Píxeles (índices) del mayor grupo conectado de la máscara. */
    private fun largestComponent(mask: BooleanArray, w: Int, h: Int): IntArray? {
        val seen = BooleanArray(mask.size); var best: IntArray? = null
        val stack = IntArray(mask.size)
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var sp = 0; stack[sp++] = start; seen[start] = true
            val members = ArrayList<Int>()
            while (sp > 0) {
                val i = stack[--sp]; members += i
                val x = i % w; val y = i / w
                if (x > 0 && mask[i - 1] && !seen[i - 1]) { seen[i - 1] = true; stack[sp++] = i - 1 }
                if (x < w - 1 && mask[i + 1] && !seen[i + 1]) { seen[i + 1] = true; stack[sp++] = i + 1 }
                if (y > 0 && mask[i - w] && !seen[i - w]) { seen[i - w] = true; stack[sp++] = i - w }
                if (y < h - 1 && mask[i + w] && !seen[i + w]) { seen[i + w] = true; stack[sp++] = i + w }
            }
            if (best == null || members.size > best.size) best = members.toIntArray()
        }
        return best
    }
}
