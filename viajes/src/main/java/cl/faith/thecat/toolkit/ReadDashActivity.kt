package cl.faith.thecat.toolkit

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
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
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors

/**
 * Lee el % de carga del tablero con la cámara del Moto. Se ve la imagen en vivo con un recuadro donde está leyendo
 * el % (amarillo leyendo, verde seguro). Si la lectura se ve bien, "✔ Usar X %" la guarda con un toque; si no,
 * cuando el mismo % se lee 3 veces se guarda sola y se cierra. Lectura como la app del tablero ([DashParser]).
 * Mientras está abierta, el panel de llegada se aparta ([ArrivalPanel.pauseForCamera]) y vuelve al cerrar sin guardar.
 */
class ReadDashActivity : ComponentActivity() {
    private val exec = Executors.newSingleThreadExecutor()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val stable = Stabilizer(window = 5, needed = 3)
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var useBtn: Button
    private lateinit var boxes: BoxOverlay
    private var lastMs = 0L
    @Volatile private var done = false
    private var lastMinutes: Int? = null
    private var lastRange: Int? = null
    /** Última lectura creíble (aún no confirmada 3 veces), para el botón de un toque. */
    private var candidate: Int? = null
    private val kmPerPct by lazy { Charger.kmPerPct(this) }
    private var lastOdo: Int? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val d = resources.displayMetrics.density
        preview = PreviewView(this)
        boxes = BoxOverlay(this)
        status = TextView(this).apply {
            text = "Apunta al tablero (auto encendido)…"; textSize = 20f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; setPadding(24, 16, 24, 8)
        }
        useBtn = Button(this).apply {
            isAllCaps = false; textSize = 24f; visibility = View.INVISIBLE
            setOnClickListener { candidate?.let { accept(it) } }
        }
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
            addView(preview)
            addView(boxes)
            addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        })
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
        else { status.text = "Sin permiso de cámara"; }
    }

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            val provider = f.get()
            val pv = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
            val an = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                .also { it.setAnalyzer(exec, ::analyze) }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, an)
        }, mainExecutor)
    }

    /** Guarda [soc] en el panel de llegada (con los minutos y la autonomía vistos) y cierra. */
    private fun accept(soc: Int) {
        if (done) return
        done = true
        status.text = "Guardado: $soc %" + (lastMinutes?.let { " · cargando, faltan $it min" } ?: "")
        boxes.sure = true
        if (intent.getBooleanExtra(EXTRA_RESULT, false)) setResult(RESULT_OK, android.content.Intent().putExtra(EXTRA_SOC, soc))
        else ArrivalPanel.setReading(applicationContext, soc, lastMinutes, lastRange)
        status.postDelayed({ finish() }, 500)
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        val media = proxy.image
        if (done || now - lastMs < 400 || media == null) { proxy.close(); return }
        lastMs = now
        val rot = proxy.imageInfo.rotationDegrees
        // Tamaño de la imagen ya girada (los recuadros de ML Kit vienen en ese sistema)
        val imgW = if (rot % 180 == 0) proxy.width else proxy.height
        val imgH = if (rot % 180 == 0) proxy.height else proxy.width
        recognizer.process(InputImage.fromMediaImage(media, rot))
            .addOnSuccessListener { r ->
                val all = r.textBlocks.flatMap { it.lines }
                val lines = all.map { TextLine(it.text, it.boundingBox?.height() ?: 0) }
                val reading = DashParser.parse(lines)
                // Autonomía vs %: si no calzan con lo aprendido, el lector se equivocó en un número
                val credible = DashCheck.consistent(reading.soc, reading.range, kmPerPct)
                val soc = reading.soc?.takeIf { credible }
                if (reading.range != null && soc != null) lastRange = reading.range
                reading.minutesToFull?.let { lastMinutes = it }
                // Dónde está el % leído: la línea con ese "NN%"
                val box = reading.soc?.let { v -> all.firstOrNull { l -> Regex("""(?<!\d)$v\s*%""").containsMatchIn(DashParser.joinDigits(l.text)) }?.boundingBox }
                val min = stable.push("min", reading.minutesToFull)
                // De paso, el odómetro (para ajustar los km del ahorro vs bencina): solo si se leyó igual varias veces
                if (!Edition.amigos) stable.push("odo", reading.odometer, bigJump = 0)?.takeIf { reading.odometer == it }?.let { km ->
                    if (km != lastOdo) { lastOdo = km; Odometer.record(this, km) }
                }
                val ok = stable.push("soc", soc)
                runOnUiThread {
                    if (done) return@runOnUiThread
                    boxes.set(box, imgW, imgH, preview.width, preview.height, credible)
                    if (soc != null) {
                        candidate = soc
                        useBtn.text = "✔ Usar $soc %"; useBtn.visibility = View.VISIBLE
                    }
                    if (ok != null) {
                        if (min != null) lastMinutes = min
                        accept(ok)
                    } else if (!credible) status.text = "Lectura dudosa (no calza con la autonomía)…"
                    else if (soc != null) status.text = "Leyendo… $soc % (¿bien? toca ✔)"
                }
            }
            .addOnCompleteListener { proxy.close() }
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdown(); recognizer.close()
        // Si no se guardó nada, vuelve el panel de llegada
        if (!done && !intent.getBooleanExtra(EXTRA_RESULT, false)) ArrivalPanel.resumeAfterCamera()
    }

    companion object {
        /** Devolver el % a quien abrió la cámara (setResult) en vez de dejarlo en el panel de llegada. */
        const val EXTRA_RESULT = "devolver"
        const val EXTRA_SOC = "soc"
    }
}

/** Recuadro sobre la imagen en vivo donde se está leyendo el %: amarillo leyendo, verde seguro, rojo dudoso. */
class BoxOverlay(c: Context) : View(c) {
    private val d = c.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4 * d }
    private var rect: RectF? = null
    private var credible = true
    var sure = false; set(v) { field = v; invalidate() }

    /**
     * [box] en píxeles de la imagen girada ([imgW]×[imgH]); la vista previa la muestra recortada al centro
     * (FILL_CENTER), así que se escala con el mayor factor y se centra.
     */
    fun set(box: Rect?, imgW: Int, imgH: Int, viewW: Int, viewH: Int, credible: Boolean) {
        this.credible = credible
        rect = if (box == null || imgW <= 0 || imgH <= 0) null else {
            val s = maxOf(viewW.toFloat() / imgW, viewH.toFloat() / imgH)
            val ox = (viewW - imgW * s) / 2; val oy = (viewH - imgH * s) / 2
            val pad = 6 * d
            RectF(box.left * s + ox - pad, box.top * s + oy - pad, box.right * s + ox + pad, box.bottom * s + oy + pad)
        }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val r = rect ?: return
        paint.color = when { sure -> Color.rgb(60, 220, 90); !credible -> Color.rgb(255, 90, 80); else -> Color.rgb(255, 210, 60) }
        c.drawRoundRect(r, 8 * d, 8 * d, paint)
    }
}
