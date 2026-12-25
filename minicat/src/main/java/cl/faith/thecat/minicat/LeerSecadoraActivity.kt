package cl.faith.thecat.minicat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import java.util.concurrent.Executors

/**
 * Lee la pantalla de la secadora (25-dic): imagen en vivo con un recuadro guía donde se pone el visor rojo; cada 300 ms
 * se decodifican los segmentos ([SieteSegmentos]). Como en el tablero: "✔ Usar 0:58" la guarda con un toque, y si la
 * misma hora se lee 3 veces se guarda sola y se cierra. El recuadro se pone verde con una lectura segura.
 */
class LeerSecadoraActivity : ComponentActivity() {
    private val exec = Executors.newSingleThreadExecutor()
    private val stable = Stabilizer(window = 5, needed = 3)
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var useBtn: Button
    private lateinit var guia: Guia
    private var lastMs = 0L
    @Volatile private var done = false
    private var candidate: Int? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val d = resources.displayMetrics.density
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        guia = Guia(this)
        status = TextView(this).apply {
            text = "Pon los números rojos de la secadora dentro del recuadro…"; textSize = 20f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; setPadding(24, 16, 24, 8)
        }
        useBtn = Button(this).apply { isAllCaps = false; textSize = 24f; visibility = View.INVISIBLE; setOnClickListener { candidate?.let { accept(it) } } }
        val cancel = Button(this).apply { text = "✕"; textSize = 22f; setOnClickListener { finish() } }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            addView(status)
            addView(LinearLayout(context).apply {
                val p = (8 * d).toInt(); setPadding(p, 0, p, p)
                addView(cancel, LinearLayout.LayoutParams((64 * d).toInt(), -2))
                addView(useBtn, LinearLayout.LayoutParams(0, -2, 1f))
            })
        }
        setContentView(FrameLayout(this).apply {
            addView(preview); addView(guia)
            addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        })
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera() else status.text = "Sin permiso de cámara"
    }

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            val provider = f.get()
            val pv = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
            val an = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).build()
                .also { it.setAnalyzer(exec, ::analyze) }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, an)
        }, mainExecutor)
    }

    private fun label(min: Int) = "${min / 60}:${"%02d".format(min % 60)}"

    private fun accept(min: Int) {
        if (done) return
        done = true
        Secadora.fijar(applicationContext, min, "pantalla")
        guia.sure = true
        status.text = "Guardado: ${label(min)}"
        status.postDelayed({ finish() }, 500)
    }

    private fun analyze(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (done || now - lastMs < 300) { proxy.close(); return }
        lastMs = now
        val rot = proxy.imageInfo.rotationDegrees
        val bmp = runCatching { proxy.toBitmap() }.getOrNull()
        proxy.close()
        bmp ?: return
        val img = if (rot == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, true)
        // El recuadro guía de la vista llevado a la imagen (la vista previa la muestra recortada al centro, FILL_CENTER)
        val vw = preview.width.toFloat(); val vh = preview.height.toFloat()
        if (vw <= 0 || vh <= 0) return
        val g = guia.rect(vw, vh)
        val s = maxOf(vw / img.width, vh / img.height)
        val ox = (vw - img.width * s) / 2; val oy = (vh - img.height * s) / 2
        val x0 = ((g.left - ox) / s).toInt().coerceIn(0, img.width - 1); val x1 = ((g.right - ox) / s).toInt().coerceIn(x0 + 1, img.width)
        val y0 = ((g.top - oy) / s).toInt().coerceIn(0, img.height - 1); val y1 = ((g.bottom - oy) / s).toInt().coerceIn(y0 + 1, img.height)
        var crop = Bitmap.createBitmap(img, x0, y0, x1 - x0, y1 - y0)
        if (crop.width > 480) crop = Bitmap.createScaledBitmap(crop, 480, crop.height * 480 / crop.width, true)
        val px = IntArray(crop.width * crop.height); crop.getPixels(px, 0, crop.width, 0, 0, crop.width, crop.height)
        val l = SieteSegmentos.leer(px, crop.width, crop.height)
        val ok = stable.push("min", l?.minutos)
        runOnUiThread {
            if (done) return@runOnUiThread
            guia.leyendo = l != null
            if (l != null) {
                candidate = l.minutos
                useBtn.text = "✔ Usar ${l.texto}"; useBtn.visibility = View.VISIBLE
                status.text = "Leyendo… ${l.texto} (¿bien? toca ✔)"
            }
            if (ok != null && ok == l?.minutos) accept(ok)
        }
    }

    override fun onDestroy() { super.onDestroy(); exec.shutdown() }

    /** Recuadro guía al centro (80 % del ancho, proporción del visor de la secadora): blanco, amarillo leyendo, verde listo. */
    class Guia(c: Context) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4 * d }
        var leyendo = false; set(v) { if (field != v) { field = v; invalidate() } }
        var sure = false; set(v) { field = v; invalidate() }
        fun rect(w: Float, h: Float): RectF { val rw = w * 0.8f; val rh = rw / 1.8f; return RectF((w - rw) / 2, (h - rh) / 2.6f, (w + rw) / 2, (h - rh) / 2.6f + rh) }
        override fun onDraw(cv: Canvas) {
            paint.color = when { sure -> Color.rgb(60, 220, 90); leyendo -> Color.rgb(255, 210, 60); else -> Color.WHITE }
            cv.drawRoundRect(rect(width.toFloat(), height.toFloat()), 12 * d, 12 * d, paint)
        }
    }
}
