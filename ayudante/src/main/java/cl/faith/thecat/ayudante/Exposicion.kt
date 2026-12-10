package cl.faith.thecat.ayudante

import android.graphics.Bitmap

/**
 * Exposición manual medida SOBRE EL TABLERO (no sobre toda la escena): la automática se deja engañar por la multimedia
 * o el interior iluminado y deja el tablero quemado u oscuro. Se ajusta el tiempo para que las letras blancas del
 * tablero (el 1 % más brillante del recorte) queden cerca de 215 sin quemarse; tiempos cortos para que no salga movido
 * (máx. 30 ms) y el ISO sube solo si no alcanza. Si deja de ver el tablero por 2 min, vuelve a la automática.
 */
object Exposicion {
    @Volatile var expMs = 8.0; private set
    @Volatile var iso = 400; private set
    @Volatile var active = false; private set
    @Volatile private var lastSeen = 0L
    /** El modo prueba/verboso está midiendo: el grabador no toca la luz (10-dic). */
    @Volatile var prueba = false
    private const val TARGET = 215.0

    /** Con el recorte del tablero recién fotografiado (con los ajustes actuales). Devuelve un texto si cambió algo. */
    @Synchronized fun update(cam: Cam, crop: Bitmap, sure: Boolean): String? {
        val now = System.currentTimeMillis()
        if (!sure) {
            if (active && now - lastSeen > 120_000) { reset(cam); return "exposición automática (no veo el tablero hace 2 min)" }
            return null
        }
        lastSeen = now
        val s = Bitmap.createScaledBitmap(crop, minOf(300, crop.width), (minOf(300, crop.width) * crop.height / crop.width).coerceAtLeast(1), true)
        val px = IntArray(s.width * s.height); s.getPixels(px, 0, s.width, 0, 0, s.width, s.height); if (s !== crop) s.recycle()
        val l = px.map { c -> ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10 }.sorted()
        val p99 = l[(l.size * 0.99).toInt().coerceAtMost(l.size - 1)].toDouble()
        val burnt = l.count { it >= 250 }.toDouble() / l.size
        // Quemado (las letras topan en 255): no se sabe cuánto sobra, se baja harto de una vez
        var f = (TARGET / maxOf(p99, 5.0)).coerceIn(0.5, 2.0)
        if (burnt > 0.03 || p99 >= 252) f = minOf(f, 0.4)
        if (active && kotlin.math.abs(f - 1) < 0.12) { lastP99 = p99; return null }          // ya está bien
        // Luz total en "ms a ISO 400"; se reparte después
        val light = if (active) expMs * iso / 400.0 else 8.0
        // 5-dic: si ya se subió harto y las letras no se aclaran (fuera de foco o el recorte no es el tablero),
        // seguir subiendo solo termina en 30 ms ISO 1600 y luego quemado al volver a enfocar: se deja de subir
        if (active && f > 1 && lastP99 > 0 && light >= 2 * lightAtLastRaise && p99 < lastP99AtRaise * 1.1) {
            lastP99 = p99; return null
        }
        if (f < 1) { lastP99AtRaise = 0.0; lightAtLastRaise = 0.0 }
        if (f > 1 && (lastP99AtRaise == 0.0 || p99 >= lastP99AtRaise * 1.1)) { lightAtLastRaise = light; lastP99AtRaise = p99 }
        lastP99 = p99
        val (e, i) = split((light * f).coerceIn(0.025, 120.0))
        expMs = e; iso = i
        active = true
        cam.profile = Cam.Ajuste("tablero", expMs = expMs, iso = iso)
        return String.format(java.util.Locale.US, "exposición sobre el tablero: %.1f ms ISO %d (letras %d)", expMs, iso, p99.toInt())
    }

    private var lastP99 = 0.0
    private var lastP99AtRaise = 0.0
    private var lightAtLastRaise = 0.0

    /**
     * Reparte la luz (ms a ISO 400) entre tiempo e ISO: ISO 400 mientras el tiempo quepa en 10 ms (7-dic: con 20 ms andando de noche las letras salían movidas);
     * después sube el ISO hasta 1600 y solo al final el tiempo hasta 30 ms. Con mucha luz, bajo 1 ms baja el ISO.
     * 5-dic: antes, al bajar la luz desde 30 ms ISO 1600 bajaba solo el tiempo y quedaba en ISO 1600 (ruido).
     */
    private fun split(light: Double): Pair<Double, Int> = when {
        light <= 1.0 -> if (light >= 0.25) 1.0 to (light * 400).toInt() else maxOf(0.1, light * 4) to 100
        light <= 10.0 -> light to 400
        light <= 40.0 -> 10.0 to (400 * light / 10).toInt()
        else -> minOf(30.0, light / 4) to 1600
    }

    fun reset(cam: Cam) { active = false; cam.profile = null; lastP99 = 0.0; lastP99AtRaise = 0.0; lightAtLastRaise = 0.0 }
}
