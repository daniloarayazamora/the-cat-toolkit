package cl.faith.thecat.ayudante

import android.content.Context
import android.graphics.Bitmap

/**
 * Aviso de Auto Hold al partir (4-dic, pedido del usuario: "deja solo el aviso de la activación al partir"). El
 * usuario lo activa en cada viaje: encendido = activado, parpadeando = reteniendo. Si al empezar a moverse el ícono no
 * se vio encendido desde que el tablero dijo READY, se le avisa una vez por viaje.
 *
 * El ícono se ubica respecto de la palabra READY que lee el OCR (en anchos de READY: [dx] a la derecha y [dy] hacia
 * arriba, en la imagen enderezada) y se compara su brillo con el de una caja vecina vacía. Queda apagado hasta
 * calibrarlo con las fotos de un viaje real (orden "autohold dx,dy,umbral"; "autohold no" lo apaga).
 */
object AutoHold {
    private fun prefs(c: Context) = c.getSharedPreferences("camara", 0)

    class Cal(val dx: Float, val dy: Float, val thr: Float)
    fun cal(c: Context): Cal? = prefs(c).getString("autohold", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
        ?.takeIf { it.size == 3 }?.let { Cal(it[0], it[1], it[2]) }
    fun setCal(c: Context, arg: String): String {
        if (arg == "no") { prefs(c).edit().remove("autohold").apply(); return "aviso de Auto Hold apagado" }
        val v = arg.split(',').mapNotNull { it.toFloatOrNull() }
        if (v.size != 3) return "autohold: se espera dx,dy,umbral"
        prefs(c).edit().putString("autohold", v.joinToString(",")).apply(); return "aviso de Auto Hold calibrado ($arg)"
    }

    /** Brillo del ícono menos el del fondo vecino; null si no hay READY o se sale de la imagen. */
    fun level(up: Bitmap, ready: android.graphics.Rect, k: Cal): Float? {
        val w = ready.width().toFloat().takeIf { it > 8 } ?: return null
        val cx = ready.exactCenterX() + k.dx * w; val cy = ready.exactCenterY() - k.dy * w
        val half = 0.22f * w
        fun mean(x: Float, y: Float): Float? {
            val l = (x - half).toInt(); val t = (y - half).toInt(); val s = (2 * half).toInt().coerceAtLeast(2)
            if (l < 0 || t < 0 || l + s > up.width || t + s > up.height) return null
            val px = IntArray(s * s); up.getPixels(px, 0, s, l, t, s, s)
            return px.map { ((it shr 16 and 255) + (it shr 8 and 255) + (it and 255)) / 3f }.average().toFloat()
        }
        val icon = mean(cx, cy) ?: return null
        val bg = mean(cx, cy + 0.45f * w) ?: return null   // entre la fila de testigos y READY: vacío
        return icon - bg
    }

    // Estado del viaje
    @Volatile private var seenOn = false
    @Volatile private var samples = 0
    @Volatile private var warned = false
    fun reset() { seenOn = false; samples = 0; warned = false }

    /** Una lectura del tablero con READY: anota si el ícono se ve encendido. */
    fun sample(c: Context, up: Bitmap, ready: android.graphics.Rect) {
        val k = cal(c) ?: return
        val l = level(up, ready, k) ?: return
        samples++; if (l >= k.thr) seenOn = true
    }

    /** Empezó a moverse: si nunca se vio encendido, el aviso (una vez por viaje). Devuelve el texto o null. */
    fun departing(c: Context): String? {
        if (cal(c) == null || warned || samples == 0) return null
        warned = true
        return if (seenOn) null else "Auto Hold no está activado"
    }
}
