package cl.faith.thecat.casacam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector

/**
 * ¿Hay una persona en la foto? (18-dic, pedido del usuario: el sol de la tarde moviéndose por la pared disparaba avisos).
 * MediaPipe + EfficientDet-Lite0 (COCO, int8, 4,6 MB en assets), en el teléfono. Probado con las 70 fotos de la casa en
 * color a 640 px: vacías ≤ 0,23 (luz, reflejos, exposición), con persona ≥ 0,34 (también alguien chico al fondo).
 */
object Persona {
    const val UMBRAL = 0.30f
    private var det: ObjectDetector? = null
    @Volatile var error: String? = null

    /** Puntaje de la persona más clara (0 si no hay); -1 si el detector falló (entonces se avisa igual). */
    @Synchronized fun puntaje(c: Context, jpg: ByteArray): Float = runCatching {
        val d = det ?: ObjectDetector.createFromOptions(c, ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").build())
            .setScoreThreshold(0.1f).setMaxResults(3).setCategoryAllowlist(listOf("person")).build()).also { det = it }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpg, 0, jpg.size, o)
        var m = 1; while (o.outWidth / (m * 2) >= 640) m *= 2
        val b = BitmapFactory.decodeByteArray(jpg, 0, jpg.size, BitmapFactory.Options().apply { inSampleSize = m })
        val w = 640; val h = (b.height * 640f / b.width).toInt()
        val s = Bitmap.createScaledBitmap(b, w, h, true); if (s !== b) b.recycle()
        val r = d.detect(BitmapImageBuilder(s).build())
        s.recycle()
        r.detections().maxOfOrNull { it.categories()[0].score() } ?: 0f
    }.getOrElse { error = it.toString(); -1f }
}
