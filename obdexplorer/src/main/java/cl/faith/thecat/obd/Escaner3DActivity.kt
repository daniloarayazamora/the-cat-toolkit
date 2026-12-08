package cl.faith.thecat.obd

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Escáner 3D guiado de la cabina (8-dic, pedido del usuario: modelo 3D para ubicar el soporte del Sidekick).
 * Recorre ~10 lugares; en cada uno dice dónde ponerse y hacia dónde apuntar (punto que hay que centrar en la mira,
 * relativo a la referencia "centro del volante desde tu asiento"). Saca la foto sola cuando apuntas bien, estás
 * quieto y te moviste desde la anterior. Fotos en Imágenes/TheCat3D/<sesión> con un CSV de orientación; "Compartir"
 * las manda (p. ej. a Drive) para armar el modelo en el PC (fotogrametría, tools/modelo3d.py).
 */
@SuppressLint("SetTextI18n")
class Escaner3DActivity : ComponentActivity(), SensorEventListener {

    /** Un lugar: dónde ponerse, a qué apuntar (giro + a la derecha, inclinación + hacia abajo) y cuántas fotos. */
    private class Lugar(val donde: String, val que: String, val giro: Float, val baja: Float, val n: Int)

    private val lugares = listOf(
        Lugar("En tu asiento, con la cabeza donde la tienes al manejar", "el volante y el tablero", 0f, 20f, 5),
        Lugar("En tu asiento, igual", "el techo sobre tu cabeza (donde va el soporte)", 0f, -55f, 5),
        Lugar("En tu asiento, igual", "la radio y la consola", 40f, 25f, 3),
        Lugar("En tu asiento, con el teléfono a un palmo del volante", "el tablero de cerca", 0f, 20f, 4),
        Lugar("En el asiento del copiloto, inclinado hacia el centro", "el volante y el tablero", -50f, 20f, 5),
        Lugar("En el asiento del copiloto", "el techo del lado del conductor", -50f, -35f, 4),
        Lugar("Atrás, entre los dos asientos delanteros", "el volante y el tablero", -10f, 15f, 5),
        Lugar("Atrás, entre los asientos", "el techo delantero sobre el conductor", -10f, -20f, 4),
        Lugar("Afuera, con la puerta del conductor abierta", "el volante y el asiento", 90f, 20f, 5),
        Lugar("Afuera, puerta abierta", "el techo sobre el conductor", 90f, -30f, 3),
    )

    private lateinit var preview: PreviewView
    private lateinit var mira: Mira
    private lateinit var titulo: TextView
    private lateinit var ayuda: TextView
    private lateinit var refBtn: Button
    private var capture: ImageCapture? = null
    private lateinit var sm: SensorManager
    private val tone by lazy { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }.getOrNull() }

    private val sesion = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private val uris = ArrayList<Uri>()
    private val csv = StringBuilder("foto,lugar,giro_rel,bajada,ladeo,t_ms\n")

    // Orientación
    private var giro = 0f; private var baja = 0f; private var ladeo = 0f
    private var giro0: Float? = null
    private var quietoDesde = 0L; private var ultGiro = 0f; private var ultBaja = 0f
    private var movido = true
    private var lugar = 0; private var fotosLugar = 0
    private var ocupado = false; private var terminado = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sm = getSystemService(SensorManager::class.java)
        setContentView(buildUi())
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) camara()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        textos()
    }

    @Deprecated("simple") override fun onRequestPermissionsResult(rc: Int, p: Array<String>, r: IntArray) {
        @Suppress("DEPRECATION") super.onRequestPermissionsResult(rc, p, r)
        if (r.firstOrNull() == PackageManager.PERMISSION_GRANTED) camara() else ayuda.text = "Sin permiso de cámara no puedo escanear."
    }

    override fun onResume() {
        super.onResume()
        sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }
    override fun onPause() { sm.unregisterListener(this); super.onPause() }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun camara() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            val p = f.get()
            val pv = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
            capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
            p.unbindAll()
            p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, capture)
        }, mainExecutor)
    }

    override fun onSensorChanged(e: SensorEvent) {
        val now = SystemClock.elapsedRealtime()
        if (e.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION) {
            val a = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
            if (a > 0.8f) { movido = true; quietoDesde = now }
            return
        }
        val r = FloatArray(9); SensorManager.getRotationMatrixFromVector(r, e.values)
        // La cámara de atrás mira hacia -Z del teléfono: dirección en el mundo = -(columna Z)
        val dx = -r[2]; val dy = -r[5]; val dz = -r[8]
        giro = Math.toDegrees(atan2(dx.toDouble(), dy.toDouble())).toFloat()
        baja = Math.toDegrees(asin((-dz).coerceIn(-1f, 1f).toDouble())).toFloat()
        ladeo = Math.toDegrees(atan2(r[6].toDouble(), r[7].toDouble())).toFloat()
        if (abs(ang(giro - ultGiro)) > 1.5f || abs(baja - ultBaja) > 1.5f) { quietoDesde = now; ultGiro = giro; ultBaja = baja }
        val l = lugares.getOrNull(lugar) ?: return
        val g0 = giro0
        if (g0 == null) { mira.objetivo(null, 0f, 0f); return }
        val eg = ang(l.giro - ang(giro - g0)); val eb = l.baja - baja
        mira.objetivo(true, eg, eb)
        val apuntado = abs(eg) < 10f && abs(eb) < 10f
        val quieto = now - quietoDesde > 700
        mira.listo = apuntado
        ayuda.text = when {
            terminado -> ayuda.text
            !apuntado -> buildString {
                if (abs(eg) >= 10f) append(if (eg > 0) "Gira a la derecha. " else "Gira a la izquierda. ")
                if (abs(eb) >= 10f) append(if (eb > 0) "Apunta más abajo." else "Apunta más arriba.")
            }
            !movido && fotosLugar > 0 -> "Bien. Ahora muévete un palmo (de lado o arriba/abajo) y vuelve a apuntar."
            !quieto -> "Quieto…"
            else -> "📷"
        }
        if (apuntado && quieto && (movido || fotosLugar == 0) && !ocupado && !terminado) foto()
        mira.invalidate()
    }

    private fun ang(a: Float): Float { var x = a; while (x > 180) x -= 360; while (x < -180) x += 360; return x }

    private fun foto(manual: Boolean = false) {
        val c = capture ?: return
        if (giro0 == null && !manual) return
        ocupado = true; movido = false
        val n = uris.size + 1
        val nombre = "cabina_${sesion}_%02d_l%02d".format(n, lugar + 1)
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$nombre.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TheCat3D/$sesion")
        }
        val out = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv).build()
        val g = giro0?.let { ang(giro - it) } ?: Float.NaN; val b = baja; val la = ladeo
        c.takePicture(out, mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                r.savedUri?.let { uris += it }
                csv.append("$nombre.jpg,${lugar + 1},%.1f,%.1f,%.1f,${System.currentTimeMillis()}\n".format(Locale.US, g, b, la))
                tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                fotosLugar++
                if (fotosLugar >= (lugares.getOrNull(lugar)?.n ?: 0)) siguiente() else textos()
                ocupado = false
            }
            override fun onError(e: ImageCaptureException) { ocupado = false; ayuda.text = "No pude guardar la foto: ${e.message}" }
        })
    }

    private fun siguiente() {
        lugar++; fotosLugar = 0; movido = true
        if (lugar >= lugares.size) fin() else { tone?.startTone(ToneGenerator.TONE_PROP_ACK, 300); textos() }
    }

    private fun textos() {
        val l = lugares.getOrNull(lugar)
        titulo.text = when {
            terminado -> "Listo: ${uris.size} fotos"
            giro0 == null -> "Antes de empezar"
            l != null -> "Lugar ${lugar + 1} de ${lugares.size} · foto ${fotosLugar + 1} de ${l.n}\n${l.donde}.\nApunta a: ${l.que}."
            else -> ""
        }
        if (giro0 == null) ayuda.text = "1) Pon una hoja tamaño carta u oficio sobre el tablero, al lado del volante, y déjala ahí todo el escaneo (me da la escala).\n" +
            "2) Siéntate al volante, apunta al CENTRO del volante y aprieta \"Fijar referencia\"."
        refBtn.text = if (giro0 == null) "Fijar referencia" else "Saltar este lugar"
    }

    private fun fin() {
        terminado = true
        runCatching {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "cabina_$sesion.csv")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/TheCat3D/$sesion")
            }
            contentResolver.insert(MediaStore.Files.getContentUri("external"), cv)?.let { u ->
                contentResolver.openOutputStream(u)?.use { it.write(csv.toString().toByteArray()) }; uris += u
            }
        }
        textos()
        ayuda.text = "Fotos en Imágenes › TheCat3D › $sesion. Aprieta \"Compartir\" y elige Drive (mejor con Wi-Fi: son ~${uris.size * 4} MB)."
        mira.objetivo(null, 0f, 0f)
    }

    private fun compartir() {
        if (uris.isEmpty()) return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, "Escaneo 3D cabina $sesion"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Compartir fotos"))
    }

    private fun buildUi(): View = FrameLayout(this).apply {
        preview = PreviewView(context)
        addView(preview, FrameLayout.LayoutParams(MATCH, MATCH))
        mira = Mira(context)
        addView(mira, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0x99000000.toInt()); setPadding(dp(12), dp(36), dp(12), dp(8))
            titulo = TextView(context).apply { textSize = 17f; setTextColor(Color.WHITE) }
            ayuda = TextView(context).apply { textSize = 15f; setTextColor(Color.YELLOW) }
            addView(titulo); addView(ayuda)
        }, FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0x99000000.toInt()); setPadding(dp(8), dp(8), dp(8), dp(24))
            refBtn = Button(context).apply { setOnClickListener {
                if (terminado) return@setOnClickListener
                if (giro0 == null) { giro0 = giro; movido = true; textos() } else siguiente()
            } }
            addView(refBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(context).apply { text = "📷 a mano"; setOnClickListener { if (!ocupado && !terminado) foto(manual = true) } },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(context).apply { text = "Compartir"; setOnClickListener { if (!terminado && uris.isNotEmpty()) fin(); compartir() } },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }, FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
    }

    /** Mira al centro y un punto donde está el objetivo (≈ 1° por 1,5 % de la pantalla); verde si está dentro. */
    private class Mira(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6f }
        private val f = Paint(Paint.ANTI_ALIAS_FLAG)
        private var activo = false; private var eg = 0f; private var eb = 0f
        var listo = false
        fun objetivo(a: Boolean?, g: Float, b: Float) { activo = a == true; eg = g; eb = b; postInvalidate() }
        override fun onDraw(cv: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val r = width * 0.12f
            p.color = if (listo && activo) Color.GREEN else Color.WHITE
            cv.drawCircle(cx, cy, r, p); cv.drawLine(cx - r * 1.4f, cy, cx + r * 1.4f, cy, p); cv.drawLine(cx, cy - r * 1.4f, cx, cy + r * 1.4f, p)
            if (!activo) return
            val k = width / 60f
            val x = (cx + eg * k).coerceIn(30f, width - 30f); val y = (cy + eb * k).coerceIn(30f, height - 30f)
            f.color = if (listo) Color.GREEN else Color.RED
            cv.drawCircle(x, y, 28f, f)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    override fun onDestroy() { tone?.release(); super.onDestroy() }

    companion object { private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT }
}
