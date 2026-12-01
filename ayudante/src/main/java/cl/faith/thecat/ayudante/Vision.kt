package cl.faith.thecat.ayudante

import android.graphics.Bitmap
import android.graphics.Matrix
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * Qué tan bien ve la cámara el tablero, para el indicador "veo bien" del Moto (va en la señal Bluetooth):
 * bandera 16 = vio el tablero hace poco, 32 = además leyó sus números (textos propios del tablero: km/h, ODO,
 * Power, Charge o un %). Lo actualizan el grabador y el modo prueba.
 */
object Vision {
    @Volatile var tableroAt = 0L; private set
    @Volatile var leeAt = 0L; private set
    /** Se llama cuando cambian las banderas (para volver a anunciar el estado). */
    @Volatile var onChange: (() -> Unit)? = null
    private var lastFlags = 0
    private const val FRESH_MS = 90_000L

    val flags: Int get() {
        val now = System.currentTimeMillis()
        return (if (now - tableroAt < FRESH_MS) 16 else 0) or (if (now - leeAt < FRESH_MS) 32 else 0)
    }

    fun saw(tablero: Boolean, reads: Boolean) {
        val now = System.currentTimeMillis()
        if (tablero) tableroAt = now
        if (reads) { leeAt = now; tableroAt = now }
        check()
    }

    /** Revisa si las banderas cambiaron (también al vencerse). */
    @Synchronized fun check() {
        val f = flags
        if (f != lastFlags) { lastFlags = f; onChange?.invoke() }
    }

    private val ocr by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Líneas de texto de la imagen (sin internet). */
    fun read(b: Bitmap): List<String> = runCatching {
        val r = Tasks.await(ocr.process(InputImage.fromBitmap(b, 0)), 10, java.util.concurrent.TimeUnit.SECONDS)
        r.textBlocks.flatMap { bl -> bl.lines.map { it.text } }
    }.getOrDefault(emptyList())

    /** ¿Es texto del tablero? (no de la multimedia ni de otro teléfono) */
    fun isDashboard(words: List<String>): Boolean {
        val all = words.joinToString(" ")
        return Regex("""km\s*/?\s*[hH]|kmvh|ODO|O[D0]O|Power|Charg|\d\s*%""", RegexOption.IGNORE_CASE).containsMatchIn(all)
    }

    /** Lee la imagen derecha y, si no reconoce el tablero, girada (el teléfono puede ir de cabeza en el techo). */
    fun readEitherWay(b: Bitmap): Pair<List<String>, Boolean> {
        val w = read(b)
        if (isDashboard(w)) return w to false
        val rot = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(180f) }, true)
        val w2 = read(rot); rot.recycle()
        return if (isDashboard(w2)) w2 to true else w to false
    }
}
