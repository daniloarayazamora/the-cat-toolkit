package cl.faith.thecat.ayudante

import android.graphics.Bitmap
import android.graphics.RectF
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.util.concurrent.TimeUnit

/**
 * ¿La cabeza del conductor tapa el tablero? Con el detector de personas de ML Kit (sin internet): qué parte de una zona
 * de la foto es persona. Sirve de espaldas (pelo, hombros), que es como la ve la cámara del techo.
 */
object Cabeza {
    private val seg by lazy {
        Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build())
    }

    /** Máscara de persona (0..1) reducida a [w]×[h], sobre la foto tal como viene. */
    class Mask(val w: Int, val h: Int, val p: FloatArray) {
        /** Fracción de la zona (fracciones de la foto) que es persona (> 0,5). */
        fun fraction(r: RectF = RectF(0f, 0f, 1f, 1f)): Float {
            val x0 = (r.left * w).toInt().coerceIn(0, w - 1); val x1 = (r.right * w).toInt().coerceIn(x0 + 1, w)
            val y0 = (r.top * h).toInt().coerceIn(0, h - 1); val y1 = (r.bottom * h).toInt().coerceIn(y0 + 1, h)
            var n = 0; var on = 0
            for (y in y0 until y1) for (x in x0 until x1) { n++; if (p[y * w + x] > 0.5f) on++ }
            return if (n == 0) 0f else on.toFloat() / n
        }
    }

    fun mask(b: Bitmap): Mask? = runCatching {
        val small = Bitmap.createScaledBitmap(b, 512, 512 * b.height / b.width, true)
        val m = Tasks.await(seg.process(InputImage.fromBitmap(small, 0)), 10, TimeUnit.SECONDS)
        val buf = m.buffer.apply { rewind() }.asFloatBuffer()
        val arr = FloatArray(m.width * m.height).also { buf.get(it) }
        if (small !== b) small.recycle()
        Mask(m.width, m.height, arr)
    }.getOrNull()
}
