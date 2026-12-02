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
    private const val TARGET = 215.0

    /** Con el recorte del tablero recién fotografiado (con los ajustes actuales). Devuelve un texto si cambió algo. */
    @Synchronized fun update(cam: Cam, crop: Bitmap, sure: Boolean): String? {
        val now = System.currentTimeMillis()
        if (!sure) {
            if (active && now - lastSeen > 120_000) { active = false; cam.profile = null; return "exposición automática (no veo el tablero hace 2 min)" }
            return null
        }
        lastSeen = now
        val s = Bitmap.createScaledBitmap(crop, minOf(300, crop.width), (minOf(300, crop.width) * crop.height / crop.width).coerceAtLeast(1), true)
        val px = IntArray(s.width * s.height); s.getPixels(px, 0, s.width, 0, 0, s.width, s.height); if (s !== crop) s.recycle()
        val l = px.map { c -> ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10 }.sorted()
        val p99 = l[(l.size * 0.99).toInt().coerceAtMost(l.size - 1)].toDouble()
        val burnt = l.count { it >= 250 }.toDouble() / l.size
        var f = (TARGET / maxOf(p99, 5.0)).coerceIn(0.5, 2.0)
        if (burnt > 0.03) f = minOf(f, 0.6)
        if (active && kotlin.math.abs(f - 1) < 0.12) return null          // ya está bien
        var e = (if (active) expMs else 8.0) * (if (active) f else 1.0)
        var i = if (active) iso else 400
        if (e > 30) { i = (i * e / 30).toInt().coerceAtMost(1600); e = 30.0 }
        if (e < 1 && i > 100) { i = maxOf(100, (i * e).toInt()); e = 1.0 }
        expMs = e.coerceIn(0.1, 30.0); iso = i
        active = true
        cam.profile = Cam.Ajuste("tablero", expMs = expMs, iso = iso)
        return String.format(java.util.Locale.US, "exposición sobre el tablero: %.1f ms ISO %d (letras %d)", expMs, iso, p99.toInt())
    }

    fun reset(cam: Cam) { active = false; cam.profile = null }
}
