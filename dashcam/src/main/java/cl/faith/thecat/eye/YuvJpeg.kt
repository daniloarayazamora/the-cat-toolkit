package cl.faith.thecat.eye

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/** Convierte una imagen de la cámara (YUV_420_888) a JPEG. */
object YuvJpeg {
    fun encode(image: ImageProxy, quality: Int): ByteArray {
        val w = image.width; val h = image.height
        val nv21 = ByteArray(w * h * 3 / 2)
        val y = image.planes[0]; val u = image.planes[1]; val v = image.planes[2]
        var pos = 0
        for (row in 0 until h) {
            val buf = y.buffer
            for (col in 0 until w) nv21[pos++] = buf.get(row * y.rowStride + col * y.pixelStride)
        }
        for (row in 0 until h / 2) for (col in 0 until w / 2) {
            nv21[pos++] = v.buffer.get(row * v.rowStride + col * v.pixelStride)
            nv21[pos++] = u.buffer.get(row * u.rowStride + col * u.pixelStride)
        }
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }
}
