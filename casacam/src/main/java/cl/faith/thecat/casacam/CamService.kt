package cl.faith.thecat.casacam

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Range
import java.net.InetAddress
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Cámara de vigilancia del teléfono de la casa (16-dic, pedido del usuario).
 *
 * - Servicio en primer plano de tipo cámara: Android 11 no deja usar la cámara a Termux en segundo plano.
 *   Se inicia desde [MainActivity] (que lanza Termux al arrancar), así tiene la cámara aunque la pantalla esté apagada.
 * - Armado: cámara abierta a ~2 cuadros/s en 640×480; cada segundo compara una grilla de 32×24 brillos con una
 *   referencia que se adapta lento. Cambio en ≥ [CELDAS] celdas (descontando el cambio general de luz) en 2 cuadros
 *   seguidos = movimiento → 3 fotos de hasta 1600 px, una por segundo, y [PAUSA_MS] sin disparar.
 * - Las fotos van a Imágenes/TheCatCasa (MediaStore); Termux (casa/vigilancia.py) las sube a Drive y avisa al Moto.
 * - Órdenes por un socket local (127.0.0.1:[PUERTO], una línea): "estado", "armar 1", "armar 0", "foto", "giro N".
 */
class CamService : Service() {
    companion object {
        const val PUERTO = 8091
        const val CELDAS = 6
        const val UMBRAL = 22f
        const val PAUSA_MS = 20_000L
        fun start(c: Context) = c.startForegroundService(Intent(c, CamService::class.java))
    }

    private val hilo = HandlerThread("cam").apply { start() }
    private val h = Handler(hilo.looper)
    private lateinit var wake: PowerManager.WakeLock
    private var cam: CameraDevice? = null
    private var ses: CameraCaptureSession? = null
    private var yuv: ImageReader? = null
    private var jpg: ImageReader? = null
    private var sensorGiro = 90
    @Volatile private var armado = false
    @Volatile private var ultimoMov = 0L
    @Volatile private var fotos = 0
    @Volatile private var error: String? = null
    private var ref: FloatArray? = null
    private var calentando = 0
    private var seguidos = 0
    private var ultimoCuadro = 0L
    private var cerrarTrasFoto = false

    private val prefs get() = getSharedPreferences("casa", 0)

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cam", "Cámara", NotificationManager.IMPORTANCE_MIN))
        startForeground(1, aviso(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "casacam:vigilancia")
        wake.acquire()
        thread(isDaemon = true, name = "ordenes") { escuchar() }
        if (prefs.getBoolean("armado", false)) h.post { armar(true) }
    }

    // 16-dic: si Android reinició el servicio desde atrás (START_STICKY) quedó sin permiso de cámara ("error de cámara 3").
    // Cada vez que la actividad lo arranca (al frente) se vuelve a declarar en primer plano: así recupera la cámara
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, aviso(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        if (error != null) h.post { error = null; cerrar(); if (armado) abrir() }
        return START_STICKY
    }

    override fun onDestroy() { h.post { cerrar() }; runCatching { wake.release() }; super.onDestroy() }

    private fun aviso(): Notification = Notification.Builder(this, "cam").setSmallIcon(android.R.drawable.ic_menu_camera)
        .setContentTitle(if (armado) "Vigilando" else "Cámara en espera").setOngoing(true).build()

    // ---- órdenes ----
    private fun escuchar() {
        val srv = ServerSocket(PUERTO, 4, InetAddress.getByName("127.0.0.1"))
        while (true) runCatching {
            srv.accept().use { s ->
                s.soTimeout = 5_000
                val linea = s.getInputStream().bufferedReader().readLine()?.trim() ?: ""
                val r = orden(linea)
                s.getOutputStream().write((r + "\n").toByteArray())
            }
        }
    }

    private fun orden(l: String): String {
        val p = l.split(" ")
        when (p[0]) {
            "armar" -> { val on = p.getOrNull(1) == "1"; h.post { armar(on) } }
            "foto" -> h.post { fotoAhora() }
            "giro" -> p.getOrNull(1)?.toIntOrNull()?.let { prefs.edit().putInt("giro", ((it % 360) + 360) % 360).apply() }
            "estado" -> {}
            else -> return "{\"error\":\"orden desconocida\"}"
        }
        return "{\"armado\":$armado,\"camara\":${cam != null},\"ultimo_mov\":$ultimoMov,\"fotos\":$fotos," +
            "\"giro\":${prefs.getInt("giro", -1)},\"error\":${error?.let { "\"" + it.replace("\"", "'") + "\"" } ?: "null"}}"
    }

    // ---- cámara ----
    private fun armar(on: Boolean) {
        armado = on; prefs.edit().putBoolean("armado", on).apply()
        getSystemService(NotificationManager::class.java).notify(1, aviso())
        if (on) abrir() else cerrar()
    }

    private fun fotoAhora() {
        if (cam != null && ses != null) { capturar(1); return }
        cerrarTrasFoto = !armado
        abrir { h.postDelayed({ capturar(1) }, 2_500) }   // 2,5 s para que se ajuste la exposición
    }

    @Suppress("MissingPermission")
    private fun abrir(listo: (() -> Unit)? = null) {
        if (cam != null) { listo?.invoke(); return }
        val cm = getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } ?: "0"
        val ch = cm.getCameraCharacteristics(id)
        sensorGiro = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val mapa = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val ys = mapa.getOutputSizes(ImageFormat.YUV_420_888).filter { it.width <= 640 }.maxByOrNull { it.width * it.height }!!
        val js = mapa.getOutputSizes(ImageFormat.JPEG).filter { it.width <= 1600 }.maxByOrNull { it.width * it.height }!!
        yuv = ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, 2).apply { setOnImageAvailableListener({ cuadro(it) }, h) }
        jpg = ImageReader.newInstance(js.width, js.height, ImageFormat.JPEG, 3).apply { setOnImageAvailableListener({ guardar(it) }, h) }
        val fps = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.minByOrNull { it.upper * 100 + it.lower }
        ref = null; calentando = 0; seguidos = 0
        runCatching {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    error = null
                    cam = d; error = null
                    @Suppress("DEPRECATION")
                    d.createCaptureSession(listOf(yuv!!.surface, jpg!!.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            ses = s
                            val r = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(yuv!!.surface)
                                fps?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.lower, it.upper)) }
                            }
                            s.setRepeatingRequest(r.build(), null, h)
                            listo?.invoke()
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) { error = "no se pudo configurar la cámara"; cerrar() }
                    }, h)
                }
                override fun onDisconnected(d: CameraDevice) { error = "cámara desconectada"; cerrar() }
                override fun onError(d: CameraDevice, e: Int) { error = "error de cámara $e"; cerrar() }
            }, h)
        }.onFailure { error = it.message; cerrar() }
    }

    private fun cerrar() {
        runCatching { ses?.close() }; runCatching { cam?.close() }
        runCatching { yuv?.close() }; runCatching { jpg?.close() }
        ses = null; cam = null; yuv = null; jpg = null
    }

    // ---- detección de movimiento ----
    private fun cuadro(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        val ahora = System.currentTimeMillis()
        try {
            if (!armado || ahora - ultimoCuadro < 1_000) return
            ultimoCuadro = ahora
            val pl = img.planes[0]; val b = pl.buffer; val rs = pl.rowStride; val ps = pl.pixelStride
            val gw = 32; val gh = 24; val cw = img.width / gw; val chh = img.height / gh
            val cur = FloatArray(gw * gh)
            for (gy in 0 until gh) for (gx in 0 until gw) {
                var s = 0; var n = 0
                var y = gy * chh
                while (y < (gy + 1) * chh) {
                    var x = gx * cw
                    while (x < (gx + 1) * cw) { s += b.get(y * rs + x * ps).toInt() and 0xff; n++; x += 4 }
                    y += 4
                }
                cur[gy * gw + gx] = s.toFloat() / n
            }
            val rf = ref
            if (rf == null || calentando < 5) { ref = cur; calentando++; return }
            val d = FloatArray(cur.size) { cur[it] - rf[it] }
            val global = d.sortedArray()[d.size / 2]           // cambio general de luz (nubes, ampolleta): se descuenta
            val n = d.count { abs(it - global) > UMBRAL }
            seguidos = if (n >= CELDAS) seguidos + 1 else 0
            if (seguidos >= 2 && ahora - ultimoMov > PAUSA_MS) {
                ultimoMov = ahora; seguidos = 0
                capturar(3)
            }
            // la referencia sigue a la escena lento (y no aprende el movimiento mientras dura)
            if (n < CELDAS) for (i in rf.indices) rf[i] = rf[i] * 0.9f + cur[i] * 0.1f
        } finally { img.close() }
    }

    private fun capturar(n: Int) {
        val d = cam ?: return; val s = ses ?: return; val j = jpg ?: return
        val giro = prefs.getInt("giro", -1).takeIf { it >= 0 } ?: sensorGiro
        for (k in 0 until n) h.postDelayed({
            runCatching {
                val r = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(j.surface)
                    set(CaptureRequest.JPEG_QUALITY, 85.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, giro)
                }
                s.capture(r.build(), null, h)
            }
        }, k * 1_000L)
    }

    private val formato = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    private fun guardar(r: ImageReader) {
        val img = r.acquireNextImage() ?: return
        try {
            val b = img.planes[0].buffer; val bytes = ByteArray(b.remaining()); b.get(bytes)
            val v = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "casa_${formato.format(Date())}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TheCatCasa")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            fotos++
        } catch (e: Exception) { error = "no se pudo guardar: ${e.message}" } finally { img.close() }
        if (cerrarTrasFoto && !armado) { cerrarTrasFoto = false; h.postDelayed({ if (!armado) cerrar() }, 500) }
    }
}

/** Solo arranca el servicio (con la app al frente, así Android le da la cámara) y se cierra. */
class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // Prende la pantalla un momento (sin desbloqueo) para estar "al frente": así Android le da la cámara al servicio
        // aunque Termux la abra al arrancar con la pantalla apagada (16-dic: si no, "error de cámara 3", bloqueada)
        setShowWhenLocked(true); setTurnScreenOn(true)
        CamService.start(this)
        window.decorView.postDelayed({ finish() }, 2_000)
    }
}
