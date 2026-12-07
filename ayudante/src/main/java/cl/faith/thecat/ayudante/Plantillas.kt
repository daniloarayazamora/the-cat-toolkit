package cl.faith.thecat.ayudante

import android.content.Context
import android.graphics.Bitmap
import java.io.File

/**
 * Plantillas de los números del tablero (7-dic, idea del usuario: con 88 % la siguiente lectura debería parecerse a la
 * imagen de 87, 88 u 89). Etapa 2: se guardan las imágenes del "NN%" cuando el valor está confirmado ([SocCheck]) y el
 * OCR leyó exactamente eso; con todos los dígitos juntos se podrá comparar contra los vecinos en vez de confiar en el OCR.
 * Probado con las fotos del 7-dic: con solo tres referencias (58, 57, 55) eligió bien casi todas las fotos donde se veía
 * el %, incluso varias que el OCR no leyó.
 * Quedan en plantillas/pct_<valor>_<hora>.png, a lo más [POR_VALOR] por valor.
 */
object Plantillas {
    private const val POR_VALOR = 5

    /** [up]: imagen enderezada; [words]: palabras del OCR en sus coordenadas; [v]: % confirmado. */
    fun guardar(c: Context, up: Bitmap, words: List<Vision.Word>, v: Int, t: Long) = runCatching {
        val w = words.firstOrNull { it.t == "$v%" || it.t == "$v %" } ?: return@runCatching
        val dir = File(c.getExternalFilesDir(null), "plantillas").apply { mkdirs() }
        val same = dir.listFiles { f -> f.name.startsWith("pct_${v}_") }?.sortedBy { it.name } ?: emptyList()
        if (same.size >= POR_VALOR) return@runCatching
        val r = android.graphics.Rect(w.r).apply { inset(-maxOf(2, width() / 10), -maxOf(2, height() / 5)) }
        if (!r.intersect(0, 0, up.width, up.height) || r.width() < 8 || r.height() < 6) return@runCatching
        val b = Bitmap.createBitmap(up, r.left, r.top, r.width(), r.height())
        File(dir, "pct_${v}_$t.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        b.recycle()
    }
}
