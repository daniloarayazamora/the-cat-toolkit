package cl.faith.thecat.ayudante

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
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
}
