package cl.faith.thecat.ayudante

import android.graphics.BitmapFactory
import android.graphics.RectF

/**
 * Busca las pantallas encendidas en una foto del auto de noche: zonas brillantes, más anchas que altas.
 * La del tablero (velocidad, %, anillo Power/Charge) se ve por el hueco del volante, cerca del centro del cuadro;
 * la multimedia queda a un lado. Devuelve las zonas (fracciones del cuadro), la más probable primero.
 */
object Tablero {
    /**
     * [r]: en la foto tal como sale del sensor (para recortar y medir la luz); [u]: en la foto enderezada (ver [Giro]).
     * [azul]: qué tan azulada es (el tablero ~0,3–0,7; la multimedia blanca o rosada ~0). [seguro]: salió del filtro azulado.
     */
    class Zona(val r: RectF, val area: Float, val brillo: Int, val azul: Float = 0f, val seguro: Boolean = false, val u: RectF = r,
               val texto: Boolean = false) {
        override fun toString() = String.format(java.util.Locale.US, "x=%.0f y=%.0f w=%.0f h=%.0f (milésimas) brillo %d azul %.2f%s",
            r.left * 1000, r.top * 1000, r.width() * 1000, r.height() * 1000, brillo, azul, if (texto) " (por sus textos)" else if (seguro) " (tablero)" else "")
    }

    private const val GAP = 0.06f
    /** Zona donde se leyó el tablero la última vez (la prefiere al elegir). */
    @Volatile var lastGood: RectF? = null

    /** La zona buena queda guardada (4-dic): tras actualizarse o reiniciar, el video del tablero no se va a la multimedia. */
    @Volatile var lastGoodAt = 0L
    /** Tamaño razonable para el tablero (4-dic: la lectura por texto a veces devuelve una sola palabra, ~1 % del cuadro). */
    fun plausible(r: RectF?) = r != null && r.width() >= 0.06f && r.height() >= 0.025f
    /**
     * Zona fijada a mano desde el PC (4-dic): la busqueda automatica confundio la multimedia con el tablero (el "24 min ·
     * 29 km" de Maps parece texto del tablero). Mientras este fijada, manda sobre lo que se encuentre.
     */
    fun pinned(c: android.content.Context): RectF? = c.getSharedPreferences("camara", 0).getString("zona_fija", null)
        ?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 4 }?.let { RectF(it[0], it[1], it[2], it[3]) }
    fun pin(c: android.content.Context, r: RectF?) {
        c.getSharedPreferences("camara", 0).edit().apply {
            if (r == null) remove("zona_fija") else putString("zona_fija", "${r.left},${r.top},${r.right},${r.bottom}")
        }.apply()
        if (r != null) { lastGood = RectF(r); lastGoodAt = System.currentTimeMillis() }
    }
    fun remember(c: android.content.Context, r: RectF) {
        if (!plausible(r) || pinned(c) != null) return
        lastGood = RectF(r); lastGoodAt = System.currentTimeMillis()
        c.getSharedPreferences("camara", 0).edit().putString("zona_tablero", "${r.left},${r.top},${r.right},${r.bottom}").apply()
    }
    fun saved(c: android.content.Context): RectF? = pinned(c) ?: lastGood ?: c.getSharedPreferences("camara", 0).getString("zona_tablero", null)
        ?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 4 }?.let { RectF(it[0], it[1], it[2], it[3]) }
        ?.takeIf { plausible(it) }?.also { lastGood = it }
    /** El teléfono va de cabeza (la última lectura necesitó girar la imagen): la izquierda del auto queda a la derecha. */
    @Volatile var upsideDown = false

    /** Brillo promedio (0..255) de la última foto revisada: bajo = de noche. */
    @Volatile var lastMean = 0; private set

    /**
     * Pantallas encendidas en la foto. El tablero del JAC es azul-verdoso, apaisado (~2,2 veces más ancho que alto) y
     * queda a la izquierda de la multimedia (blanca o de colores, y más brillante). Por eso se buscan primero las zonas
     * azuladas, aunque sean tenues (la multimedia encandila y deja al tablero bajo el umbral de brillo), y si no hay,
     * las brillantes. La más probable primero.
     */
    fun find(jpeg: ByteArray): List<Zona> {
        // Se busca en la foto enderezada (con el teléfono vertical el tablero sale de lado en el sensor)
        val t = Giro.turn
        val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 8 })
        val bmp = Giro.upright(raw, t).also { if (it !== raw) raw.recycle() }
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h); bmp.recycle()
        val R = IntArray(w * h) { px[it] shr 16 and 255 }; val G = IntArray(w * h) { px[it] shr 8 and 255 }; val B = IntArray(w * h) { px[it] and 255 }
        val lum = IntArray(w * h) { (R[it] * 3 + G[it] * 6 + B[it]) / 10 }
        lastMean = lum.average().toInt()
        val sorted = lum.sortedArray()
        val p995 = sorted[(sorted.size * 0.995).toInt().coerceAtMost(sorted.size - 1)]
        val thr = maxOf(45, p995 / 2)
        // Azul-verdoso del tablero: azul y verde sobre el rojo, y con azul de verdad (las luces verdes de la consola no)
        val bluish = BooleanArray(w * h) { lum[it] >= 30 && (G[it] + B[it]) / 2 - R[it] >= 0.25 * lum[it] && B[it] >= 0.6 * G[it] }
        val bright = BooleanArray(w * h) { lum[it] >= thr }

        fun blobs(mask: BooleanArray, seguro: Boolean): List<Zona> {
            val seen = BooleanArray(w * h); val queue = IntArray(w * h)
            val rects = mutableListOf<RectF>()
            for (start in mask.indices) {
                if (seen[start] || !mask[start]) continue
                var head = 0; var tail = 0; queue[tail++] = start; seen[start] = true
                var x0 = w; var y0 = h; var x1 = 0; var y1 = 0
                while (head < tail) {
                    val i = queue[head++]; val x = i % w; val y = i / w
                    if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                    // vecinos a 2 píxeles: une las letras y el anillo de una misma pantalla
                    for (dy in -2..2) for (dx in -2..2) {
                        val nx = x + dx; val ny = y + dy
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                        val j = ny * w + nx
                        if (!seen[j] && mask[j]) { seen[j] = true; queue[tail++] = j }
                    }
                }
                if ((x1 - x0 + 1) * (y1 - y0 + 1) >= 4) rects += RectF(x0.toFloat() / w, y0.toFloat() / h, (x1 + 1f) / w, (y1 + 1f) / h)
            }
            // De cerca, los números, el anillo y los textos de una misma pantalla salen como manchas separadas: se juntan
            var merged = true
            while (merged) {
                merged = false
                loop@ for (i in rects.indices) for (j in i + 1 until rects.size) {
                    val a = rects[i]; val b = rects[j]
                    if (b.left - a.right < GAP && a.left - b.right < GAP && b.top - a.bottom < GAP && a.top - b.bottom < GAP) {
                        a.union(b); rects.removeAt(j); merged = true; break@loop
                    }
                }
            }
            return rects.filter { it.width() * it.height() >= 0.002f && it.width() * w >= it.height() * h }.map { r ->
                // Color promedio de lo encendido dentro de la zona
                var sr = 0L; var sg = 0L; var sb = 0L; var n = 0
                for (y in (r.top * h).toInt() until (r.bottom * h).toInt()) for (x in (r.left * w).toInt() until (r.right * w).toInt()) {
                    val i = y * w + x; if (lum[i] > 25) { sr += R[i]; sg += G[i]; sb += B[i]; n++ }
                }
                val m = if (n == 0) 1f else (sr + sg + sb) / (3f * n)
                val azul = if (n == 0) 0f else ((sg + sb) / (2f * n) - sr.toFloat() / n) / maxOf(1f, m)
                Zona(Giro.toSensor(r, t), r.width() * r.height(), m.toInt(), azul, seguro, r)
            }
        }

        // Zonas apenas azuladas pegadas al borde son el interior iluminado, no el tablero. Si no hay nada azulado, entre las
        // brillantes solo sirve una con algo de azul: la multimedia (blanca, ~0) no se toma por el tablero.
        fun edge(r: RectF) = r.left < 0.01f || r.top < 0.01f || r.right > 0.99f || r.bottom > 0.99f
        val out = blobs(bluish, true).filter { it.azul > 0.15f && !(edge(it.u) && it.azul < 0.3f) }
            .ifEmpty { blobs(bright, false).filter { it.azul > 0.15f && !edge(it.u) } }
        fun score(z: Zona): Double {
            val cx = z.u.centerX() - 0.5f; val cy = z.u.centerY() - 0.5f
            val near = Math.exp(-(cx * cx + cy * cy) / 0.08)
            val ar = z.u.width() * w / (z.u.height() * h)
            val shape = Math.exp(-Math.pow((ar - 2.2) / 0.8, 2.0))                 // apaisado como el tablero
            val color = if (z.azul > 0.15f) 4.0 else 0.25                           // azulado, no blanco
            val realX = if (upsideDown) 1 - z.u.centerX() else z.u.centerX()
            val left = 1.3 - 0.6 * realX                                            // a la izquierda de la multimedia
            val known = lastGood?.let { g -> if (RectF.intersects(g, z.r)) 3.0 else 1.0 } ?: 1.0
            return z.area * near * shape * color * left * known
        }
        return out.sortedByDescending { score(it) }
    }

    /**
     * El tablero, primero por color y forma; si no aparece (de día la pantalla se ve oscura y sin azul), leyendo la foto
     * entera y ubicándolo por sus textos (km/h, %, km, ODO, Power, Charge, la hora). Nulo si no está por ningún lado.
     */
    fun findOrRead(jpeg: ByteArray): Zona? = find(jpeg).firstOrNull() ?: byText(jpeg)

    private val KEY = Regex("""km\s*/?\s*h|ODO|Power|Charg|READY|\d\s*%|\d+\s*k[mn]|\d{1,2}:\d{2}""", RegexOption.IGNORE_CASE)

    fun byText(jpeg: ByteArray): Zona? {
        val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return null
        val w = full.width; val h = full.height
        val (o, flipped) = Vision.ocrEitherWay(full); full.recycle()
        if (!Vision.isDashboard(o.lines)) return null
        val deg = (Giro.turn + if (flipped) 180 else 0) % 360
        val r = textBox(o.words, w, h, deg)?.let { Giro.toSensor(margin(Giro.toUpright(it, deg), 0.1f), deg) } ?: return null
        return Zona(r, r.width() * r.height(), 0, 0f, true, Giro.toUpright(r), texto = true)
    }

    /**
     * Rectángulo (fracciones, en la orientación del sensor) que abarca los textos propios del tablero, en una imagen de
     * [w]×[h] leída enderezada [deg] grados (las cajas de las palabras vienen en la imagen enderezada).
     */
    fun textBox(words: List<Vision.Word>, w: Int, h: Int, deg: Int): RectF? {
        val keys = words.filter { KEY.containsMatchIn(it.t) }.ifEmpty { return null }
        val uw = if (deg % 180 == 90) h else w; val uh = if (deg % 180 == 90) w else h
        val box = android.graphics.Rect(keys[0].r); keys.forEach { box.union(it.r) }
        val u = RectF(box.left.toFloat() / uw, box.top.toFloat() / uh, box.right.toFloat() / uw, box.bottom.toFloat() / uh)
        return Giro.toSensor(u, deg)
    }

    /** Agranda la zona un [m] de su tamaño por lado (para no cortar bordes), sin salirse del cuadro. */
    fun margin(r: RectF, m: Float = 0.2f) = RectF(
        (r.left - r.width() * m).coerceAtLeast(0f), (r.top - r.height() * m).coerceAtLeast(0f),
        (r.right + r.width() * m).coerceAtMost(1f), (r.bottom + r.height() * m).coerceAtMost(1f))
}
