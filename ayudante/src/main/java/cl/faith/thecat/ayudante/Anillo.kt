package cl.faith.thecat.ayudante

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import java.io.File

/**
 * Anillo Power/Charge del tablero (7-dic, etapa 1: solo registrar). El anillo rodea los textos "Power" y "Charge";
 * todavía no se sabe qué parte del arco indica la potencia (en reposo se ven un arco verde y uno azul), así que se
 * guarda el perfil completo alrededor del círculo y después se cruza con la velocidad, la pendiente y la bajada del %
 * para deducir los kW (y con eso mandar "power" a ABRP).
 *
 * Perfil: 36 sectores de 10° (0° = derecha, donde está el "100%", sentido horario, en la imagen enderezada); cada uno
 * "VVSt": brillo 00–99 y saturación 0–9 del punto más brillante del sector a lo ancho del anillo, y su color:
 * g verde, b azul/celeste, r rojo/naranjo, w blanco/gris claro, k oscuro (apagado).
 * Visto detenido (6-dic): el "0" a la izquierda (180°); arriba (180°→360°) el arco Power, azul; abajo (180°→0°) el
 * Charge, verde; los dos enteros en reposo: lo que marca la potencia debe ser un cambio de brillo o color encima.
 */
object Anillo {
    private val rxPower = Regex("""^P[o0]wer$""", RegexOption.IGNORE_CASE)
    private val rxCharge = Regex("""^Charg""", RegexOption.IGNORE_CASE)

    class Medida(val cx: Int, val cy: Int, val r: Int, val perfil: String)

    /** Mide el anillo en la imagen enderezada [up] con las palabras del OCR (en las mismas coordenadas). */
    fun medir(up: Bitmap, words: List<Vision.Word>): Medida? {
        val p = words.firstOrNull { rxPower.matches(it.t) }?.r ?: return null
        val c = words.firstOrNull { rxCharge.containsMatchIn(it.t) }?.r
        val cx = if (c != null) (p.centerX() + c.centerX()) / 2 else p.centerX()
        val cy = if (c != null) (p.centerY() + c.centerY()) / 2 else p.centerY()
        val w = maxOf(p.width(), c?.width() ?: 0).coerceAtLeast(8)
        // Radio: el que da el anillo más "encendido" (color y brillo) entre 0,8 y 2,2 veces el ancho de "Power"
        var bestR = 0; var bestScore = -1.0
        var rr = (w * 0.8).toInt()
        while (rr <= (w * 2.2).toInt()) {
            var sc = 0.0
            for (k in 0 until 72) { val hsv = at(up, cx, cy, rr, k * 5.0) ?: continue; sc += hsv[1] * hsv[2] }
            if (sc > bestScore) { bestScore = sc; bestR = rr }
            rr += maxOf(1, w / 20)
        }
        if (bestR == 0) return null
        val band = maxOf(2, bestR / 12)
        val sb = StringBuilder()
        for (s in 0 until 36) {
            var best: FloatArray? = null
            for (a in 0 until 5) for (dr in -band..band step maxOf(1, band / 3)) {
                val hsv = at(up, cx, cy, bestR + dr, s * 10.0 + a * 2.0) ?: continue
                if (best == null || hsv[2] > best[2]) best = hsv
            }
            val b = best
            if (b == null) { sb.append("--0?"); continue }
            val v = (b[2] * 99).toInt().coerceIn(0, 99)
            val t = when {
                b[2] < 0.25f -> 'k'
                b[1] < 0.25f -> 'w'
                b[0] in 70f..170f -> 'g'
                b[0] in 170f..260f -> 'b'
                b[0] < 40f || b[0] > 330f -> 'r'
                else -> 'o'
            }
            sb.append(String.format(java.util.Locale.US, "%02d%d%c", v, (b[1] * 9.99f).toInt().coerceIn(0, 9), t))
        }
        return Medida(cx, cy, bestR, sb.toString())
    }

    private fun at(b: Bitmap, cx: Int, cy: Int, r: Int, deg: Double): FloatArray? {
        val a = Math.toRadians(deg)
        val x = (cx + r * kotlin.math.cos(a)).toInt(); val y = (cy + r * kotlin.math.sin(a)).toInt()
        if (x !in 0 until b.width || y !in 0 until b.height) return null
        return FloatArray(3).also { Color.colorToHSV(b.getPixel(x, y), it) }
    }

    /** Agrega una fila a anillo.csv de la carpeta [dir] (del viaje o de la prueba). */
    fun registrar(dir: File, t: Long, up: Bitmap, words: List<Vision.Word>, d: Vision.Dash?) {
        val m = runCatching { medir(up, words) }.getOrNull() ?: return
        val f = File(dir, "anillo.csv")
        runCatching {
            if (!f.exists()) f.writeText("t_ms,vel_kmh,bateria_pct,cx,cy,radio_px,perfil36\n")
            f.appendText(listOf(t, d?.speed, d?.bat, m.cx, m.cy, m.r, m.perfil).joinToString(",") { it?.toString() ?: "" } + "\n")
        }
    }

    // ------------------------------------------------------------------ Estimación en cada foto (7-dic, etapa 2)
    //
    // Análisis del viaje del 7-dic (331 fotos cruzadas con la física): el arco Power tiene una pista delgada y encima un
    // relleno grueso que parte del "0" (180°) y avanza hacia el "100%" (~338°); el Charge igual hacia abajo (180° → ~22°).
    // 100 % del arco Power ≈ 37 kW en las ruedas ≈ [KW_POWER] kW de batería, lineal. El relleno se reconoce comparándolo
    // con el grosor de la propia pista al final del arco (las fotos movidas engrosan la pista: con un umbral fijo el arco
    // parecía lleno). Charge todavía sin escala.

    const val KW_POWER = 42.0
    /** 100 % del arco Charge ≈ 21 kW en las ruedas ≈ 18 kW a la batería (provisorio: 32 fotos en bajadas parejas, 2–7-dic). */
    const val KW_CHARGE = 18.0
    private const val P0 = 180; private const val PEND = 338; private const val CEND = 22

    // Dónde tapa el aro (0–1 por grado, recordado entre fotos); se borra si el anillo cambia de lugar en la foto.
    private val aroP = FloatArray(360); private val aroC = FloatArray(360)
    private var mapaEn: Pos? = null
    private fun mapaVigente(p: Pos) {
        val m = mapaEn
        if (m == null || kotlin.math.abs(m.fx - p.fx) > 0.4f * p.fr || kotlin.math.abs(m.fy - p.fy) > 0.4f * p.fr ||
            kotlin.math.abs(m.fr - p.fr) > 0.25f * p.fr) { aroP.fill(0f); aroC.fill(0f); mapaEn = p }
    }

    /** Dónde está el anillo en la foto del sensor (fracciones del cuadro completo) y cuánto girar para enderezarlo. */
    class Pos(val fx: Float, val fy: Float, val fr: Float, val deg: Int, val at: Long)
    @Volatile var pos: Pos? = null; private set

    /**
     * Con el anillo medido en la imagen enderezada ([m]), guarda su posición en la foto del sensor. [w]×[h]: el recorte
     * antes de enderezar, que cubre [z] (fracciones del cuadro); [deg]: grados que se giró para enderezar.
     */
    fun ubicar(m: Medida, w: Int, h: Int, z: RectF, deg: Int) {
        val d = ((deg % 360) + 360) % 360
        val (x, y) = when (d) {
            90 -> m.cy to (h - 1 - m.cx)
            180 -> (w - 1 - m.cx) to (h - 1 - m.cy)
            270 -> (w - 1 - m.cy) to m.cx
            else -> m.cx to m.cy
        }
        pos = Pos(z.left + x.toFloat() / w * z.width(), z.top + y.toFloat() / h * z.height(), m.r.toFloat() / w * z.width(), d, System.currentTimeMillis())
    }

    /**
     * [power]/[charge]: fracción del arco llena (null = no se puede medir, p. ej. tapada). [powerMin]/[chargeMin]: si el
     * relleno se mete bajo algo que tapa el arco (el aro del volante), al menos esto; [visP]/[visC]: fracción del arco,
     * desde el 0, que se ve sin cortes en esta foto (8-dic).
     */
    class Estimacion(val power: Double?, val charge: Double?, val pistaP: Double, val pistaC: Double, val patch: Bitmap,
                     val powerMin: Double? = null, val chargeMin: Double? = null, val visP: Double = 1.0, val visC: Double = 1.0) {
        /** kW de batería: positivo traccionando, negativo regenerando. Null si el relleno quedó cortado. */
        val cortado get() = powerMin != null || chargeMin != null
        val kw: Double? get() = when {
            cortado -> null
            charge != null && charge > 0 -> -charge * KW_CHARGE
            power != null -> power * KW_POWER
            else -> null
        }
    }

    /**
     * Mide el relleno en un recorte [crop] que cubre [z] del cuadro de [fw]×[fh] px. Null si no se sabe dónde está el
     * anillo (se ubica con el OCR cada ~5 s), si quedó fuera del recorte o si las dos pistas están borrosas.
     */
    fun estimar(crop: Bitmap, z: RectF, fw: Int, fh: Int): Estimacion? {
        val p = pos?.takeIf { System.currentTimeMillis() - it.at < 120_000 } ?: return null
        val sx = crop.width / (z.width() * fw); val sy = crop.height / (z.height() * fh)
        val cx = (p.fx - z.left) * fw * sx; val cy = (p.fy - z.top) * fh * sy
        val r = p.fr * fw * sx
        if (r < 12) return null
        val hs = (r * 1.35f).toInt()
        val l = (cx - hs).toInt(); val t = (cy - hs).toInt()
        if (l < 0 || t < 0 || l + 2 * hs > crop.width || t + 2 * hs > crop.height) return null
        val sq = Bitmap.createBitmap(crop, l, t, 2 * hs, 2 * hs)
        val up = if (p.deg == 0) sq else Bitmap.createBitmap(sq, 0, 0, sq.width, sq.height, android.graphics.Matrix().apply { postRotate(p.deg.toFloat()) }, true).also { sq.recycle() }
        val n = up.width
        val px = IntArray(n * up.height).also { up.getPixels(it, 0, n, 0, 0, n, up.height) }
        val c = n / 2f
        val hsv = FloatArray(3)
        // Grosor coloreado a lo ancho del anillo (19 puntos en ±18 % del radio) en el ángulo [deg]
        fun thick(deg: Int, blue: Boolean): Int {
            val a = Math.toRadians(deg.toDouble()); val ca = kotlin.math.cos(a); val sa = kotlin.math.sin(a)
            var k = 0
            for (i in -9..9) {
                val rr = r + i * r * 0.02
                val x = (c + rr * ca).toInt(); val y = (c + rr * sa).toInt()
                if (x !in 0 until n || y !in 0 until up.height) continue
                Color.colorToHSV(px[y * n + x], hsv)
                if (hsv[1] > 0.30f && hsv[2] > 0.28f && (if (blue) hsv[0] in 175f..250f else hsv[0] >= 80f && hsv[0] < 175f)) k++
            }
            return k
        }
        // 7-dic tarde (viaje de día por la ciudad): la pista delgada se ve azul y engrosada por el desenfoque (4–8 de 19)
        // y al final del arco a veces no se ve (0): con la base tomada ahí, la pista entera pasaba por relleno y marcaba
        // 50–80 % con 3–8 kW. Ahora la base es el cuartil bajo de todo el arco (con menos de 75 % lleno es pista) y el
        // relleno tiene que cubrir al menos 9 de 19. Contra la física: 100 % ≈ 37,6 kW en las ruedas, igual que de noche.
        // 8-dic (pedido del usuario): el aro del volante puede tapar parte del arco (soporte de hoy: el Power entre las
        // 11 y las 2, ~90°). La pista vacía NO hace falta verla (de noche o pálida no se ve): lo que se busca es el
        // ESTORBO. Cada grado del arco es: con color (pista o relleno: se ve), gris (el aro: tapado) u oscuro (pantalla
        // apagada ahí: no se sabe). Lo gris se recuerda entre fotos (el aro queda en el mismo lugar mientras no se mueva
        // el soporte; girar el volante no cambia su borde), así de noche, cuando el aro también se ve oscuro, se sabe
        // igual dónde está. Tapado = 30° seguidos grises o recordados como aro. Si el relleno termina justo donde empieza
        // lo tapado, el valor real es "al menos eso": no se informa (ni a ABRP ni a la calibración de kW). Si termina en
        // zona oscura que no es aro, el valor vale aunque la pista vacía no se vea. Sin color en todo el arco (anillo mal
        // ubicado) no se informa nada (antes decía 0 kW).
        fun clase(deg: Int): Int {          // 1 color, 2 gris (aro), 0 oscuro
            val a = Math.toRadians(deg.toDouble()); val ca = kotlin.math.cos(a); val sa = kotlin.math.sin(a)
            var gris = 0
            for (i in -9..9) {
                val rr = r + i * r * 0.02
                val x = (c + rr * ca).toInt(); val y = (c + rr * sa).toInt()
                if (x !in 0 until n || y !in 0 until up.height) continue
                Color.colorToHSV(px[y * n + x], hsv)
                if (hsv[1] > 0.15f && hsv[2] > 0.30f && hsv[0] in 70f..260f) return 1
                if (hsv[1] < 0.18f && hsv[2] in 0.15f..0.85f) gris++
            }
            return if (gris >= 10) 2 else 0
        }
        mapaVigente(p)
        class Arco(val f: Double?, val min: Double?, val base: Double, val vis: Double)
        fun arc(range: IntProgression, blue: Boolean): Arco {
            val span = (if (blue) PEND - P0 else P0 - CEND).toDouble()
            val prof = range.map { thick(it, blue) }
            val cl = range.map { clase(it) }
            val mapa = if (blue) aroP else aroC
            for ((i, d) in range.withIndex()) {
                val k = d.coerceIn(0, 359)
                when (cl[i]) { 2 -> mapa[k] += (1f - mapa[k]) * 0.2f; 1 -> mapa[k] *= 0.5f }
            }
            val tapado = range.mapIndexed { i, d -> cl[i] == 2 || (cl[i] == 0 && mapa[d.coerceIn(0, 359)] > 0.5f) }
            var corte = prof.size; var run = 0
            for (i in prof.indices) {
                if (tapado[i]) { if (++run >= 30) { corte = i - run + 1; break } } else run = 0
            }
            if (corte > prof.size - 15) corte = prof.size
            val vis = corte.toDouble() / prof.size
            if (corte < 10 || cl.count { it == 1 } < 10) return Arco(null, null, 0.0, vis)   // casi nada visible
            val visibles = prof.subList(0, corte)
            val base = visibles.sorted()[visibles.size / 4].toDouble()
            if (base >= 9) {                                                  // pista borrosa o arco casi lleno
                // relleno hasta lo tapado: al menos hasta donde se ve
                return if (corte < prof.size) Arco(null, (kotlin.math.abs(range.elementAt(corte - 1) - P0) / span).coerceIn(0.0, 1.0), base, vis)
                else Arco(null, null, base, vis)
            }
            val thr = maxOf(base * 1.6, base + 4, 9.0)
            var lastI = -1; var gap = 0
            for (i in 0 until corte) {
                if (prof[i] >= thr) { lastI = i; gap = 0 } else if (++gap > 4) break
            }
            val f = if (lastI < 0) 0.0 else (kotlin.math.abs(range.elementAt(lastI) - P0) / span).coerceIn(0.0, 1.0)
            return if (corte < prof.size && lastI >= corte - 5) Arco(null, f, base, vis) else Arco(f, null, base, vis)
        }
        val ap = arc(182..PEND, true)
        val ac = arc(178 downTo CEND, false)
        if (ap.f == null && ac.f == null && ap.min == null && ac.min == null) { up.recycle(); return null }
        return Estimacion(ap.f, ac.f, ap.base, ac.base, up, ap.min, ac.min, ap.vis, ac.vis)
    }

    /** Una fila por foto en anillo_seg.csv y el recorte del anillo, enderezado y sin pérdida, en anillo/. */
    fun guardarSegundo(dir: File, t: Long, e: Estimacion, extra: String) {
        runCatching {
            val f = File(dir, "anillo_seg.csv")
            if (!f.exists()) f.writeText("t_ms,power_pct,charge_pct,pista_power,pista_charge,kw_bateria_est,rafaga,exp_ms,iso," +
                "power_min_pct,charge_min_pct,visible_power_pct,visible_charge_pct\n")
            fun pct(v: Double?) = v?.let { String.format(java.util.Locale.US, "%.1f", it * 100) } ?: ""
            f.appendText(listOf(t, pct(e.power), pct(e.charge), e.pistaP.toInt(), e.pistaC.toInt(),
                e.kw?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "", extra,
                pct(e.powerMin), pct(e.chargeMin), pct(e.visP), pct(e.visC)).joinToString(",") + "\n")
            val d = File(dir, "anillo").apply { mkdirs() }
            File(d, "anillo_$t.png").outputStream().use { e.patch.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
