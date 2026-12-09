package cl.faith.thecat.toolkit

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.location.Location
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Foto rápida (botón flotante 📷, [FotoBoton]): abre la cámara trasera, espera un momento a que enfoque, saca la foto,
 * la recorta cuadrada (1:1, el centro), la guarda con las coordenadas del momento del toque y se cierra sola.
 */
class SnapActivity : ComponentActivity() {
    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private val tapMs = System.currentTimeMillis()
    private var where: Location? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // La posición del momento del toque (no la de cuando termine de guardar)
        where = Drive.lastFix() ?: Places.lastKnown(this)
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        status = TextView(this).apply {
            text = "📷"; textSize = 26f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(140, 0, 0, 0)); setPadding(16, 16, 16, 16)
        }
        val side = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(preview, FrameLayout.LayoutParams(side, side, Gravity.CENTER))
            addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        })
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera() else { toast("Sin permiso de cámara"); finish() }
    }

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            val provider = f.get()
            val pv = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
            val cap = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
            provider.unbindAll()
            runCatching { provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, cap) }
                .onFailure { toast("No se pudo abrir la cámara"); finish(); return@addListener }
            // Un momento para la exposición y el enfoque
            preview.postDelayed({ shoot(cap) }, 700)
        }, mainExecutor)
    }

    private fun shoot(cap: ImageCapture) {
        status.text = "📷 …"
        cap.takePicture(exec, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(img: ImageProxy) {
                val file = runCatching { save(img) }.onFailure { Events.add("foto no guardada: ${it.message}") }.getOrNull()
                img.close()
                runOnUiThread {
                    if (file != null) {
                        val w = where
                        toast(if (w != null) "📷 Foto guardada con ubicación" else "📷 Foto guardada (sin ubicación)")
                        Events.add("foto $file" + (w?.let { " en %.5f, %.5f".format(Locale.US, it.latitude, it.longitude) } ?: " sin ubicación"))
                    } else toast("No se pudo guardar la foto")
                    finish()
                }
            }
            override fun onError(e: ImageCaptureException) { runOnUiThread { toast("Error de cámara: ${e.message}"); finish() } }
        })
    }

    /** Endereza, recorta el cuadrado central y lo guarda en la galería con las coordenadas. */
    private fun save(img: ImageProxy): String {
        var bmp = img.toBitmap()
        val rot = img.imageInfo.rotationDegrees
        if (rot != 0) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, true)
        val side = minOf(bmp.width, bmp.height)
        val sq = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
        return Photos.save(this, sq, tapMs, where)
    }

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() { exec.shutdown(); super.onDestroy() }
}
