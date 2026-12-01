package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import java.io.File

/**
 * Cámara trasera con vista previa automática y fotos con exposición manual a pedido (por adb).
 * Sirve para leer una pantalla muy oscura: exposición larga + ISO alto + foco fijo cercano.
 * La foto queda en getExternalFilesDir()/foto.jpg.
 */
@Suppress("DEPRECATION")
class Cam(private val ctx: Context, private val view: TextureView, private val log: (String) -> Unit) {
    private val mgr = ctx.getSystemService(CameraManager::class.java)
    private val h = Handler(HandlerThread("cam").apply { start() }.looper)
    private val id = mgr.cameraIdList.first {
        mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }
    private val ch = mgr.getCameraCharacteristics(id)
    private var dev: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    val out: File get() = File(ctx.getExternalFilesDir(null), "foto.jpg")
    /** Si no es nulo, la próxima foto se guarda también con este nombre en files/serie/ (fotos programadas). */
    @Volatile var keepAs: String? = null
    /** Se llama una vez con el JPEG de la próxima foto (para mandarla por Bluetooth). */
    @Volatile var onPhoto: ((ByteArray) -> Unit)? = null

    /**
     * Zona de interés (la pantalla del tablero) como fracción del cuadro del sensor, en el mismo sentido que las
     * fotos (que salen sin girar). La exposición y el enfoque se miden ahí: así la pantalla, lo único iluminado
     * de noche, no sale quemada. Nula = todo el cuadro.
     */
    @Volatile var zone: android.graphics.RectF? = null; private set
    /** Compensación de exposición en pasos de la cámara (negativo = más oscuro). */
    @Volatile var ev = 0; private set
    val evRange get() = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)

    fun setZone(z: android.graphics.RectF?) { zone = z; restartPreview() }
    fun setEv(v: Int) { ev = evRange?.let { v.coerceIn(it.lower, it.upper) } ?: 0; restartPreview() }

    /** Regiones de medición (exposición y foco) y compensación, para la vista previa y para las fotos. */
    private fun CaptureRequest.Builder.applyMetering() {
        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        val z = zone ?: return
        val a = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
        val r = android.graphics.Rect((a.left + z.left * a.width()).toInt(), (a.top + z.top * a.height()).toInt(),
            (a.left + z.right * a.width()).toInt(), (a.top + z.bottom * a.height()).toInt())
        val m = arrayOf(android.hardware.camera2.params.MeteringRectangle(r, android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX))
        if ((ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) set(CaptureRequest.CONTROL_AE_REGIONS, m)
        if ((ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) set(CaptureRequest.CONTROL_AF_REGIONS, m)
    }

    private fun restartPreview() {
        val d = dev ?: return; val s = session ?: return; val ps = previewSurface ?: return
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(ps)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            applyMetering()
        }
        s.setRepeatingRequest(b.build(), null, h)
    }

    /**
     * La vista previa llega girada según la orientación natural (vertical) del teléfono; con la pantalla apaisada
     * hay que girarla para que coincida con las fotos (y con el recuadro de la zona), sin deformarla.
     */
    fun fitPreview() {
        val w = view.width.toFloat(); val hh = view.height.toFloat()
        if (w <= 0 || hh <= 0) return
        @Suppress("DEPRECATION")
        val rot = (ctx as? android.app.Activity)?.windowManager?.defaultDisplay?.rotation ?: return
        val m = android.graphics.Matrix()
        if (rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270) {
            val viewR = android.graphics.RectF(0f, 0f, w, hh)
            val bufR = android.graphics.RectF(0f, 0f, 1080f, 1440f).apply { offset(viewR.centerX() - centerX(), viewR.centerY() - centerY()) }
            m.setRectToRect(viewR, bufR, android.graphics.Matrix.ScaleToFit.FILL)
            val sc = minOf(hh / 1080f, w / 1440f)
            m.postScale(sc, sc, viewR.centerX(), viewR.centerY())
            m.postRotate(90f * (rot - 2), viewR.centerX(), viewR.centerY())
        } else if (rot == android.view.Surface.ROTATION_180) m.postRotate(180f, w / 2, hh / 2)
        view.setTransform(m)
    }

    fun open() {
        if (!view.isAvailable) {
            view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, hh: Int) = open()
                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, hh: Int) = fitPreview()
                override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
            }
            return
        }
        if (dev != null) return
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val size = map.getOutputSizes(ImageFormat.JPEG).filter { it.width <= 4800 }.maxBy { it.width * it.height }
        reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ r ->
                r.acquireLatestImage()?.use { img ->
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    out.writeBytes(bytes)
                    onPhoto?.let { cb -> onPhoto = null; cb(bytes) }
                    keepAs?.let { n -> File(ctx.getExternalFilesDir(null), "serie").apply { mkdirs() }.resolve(n).writeBytes(bytes); keepAs = null }
                    log("foto lista ${img.width}x${img.height}")
                }
            }, h)
        }
        view.surfaceTexture!!.setDefaultBufferSize(1440, 1080)
        view.post { fitPreview() }
        log("cámara: exposición ${ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)} ns, ISO " +
            "${ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)}, foco mín " +
            "${ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)} dioptrías")
        openDevice()
    }

    @SuppressLint("MissingPermission")
    private fun openDevice() = mgr.openCamera(id, object : CameraDevice.StateCallback() {
        override fun onOpened(d: CameraDevice) { dev = d; startSession(d) }
        override fun onDisconnected(d: CameraDevice) { d.close(); dev = null }
        override fun onError(d: CameraDevice, e: Int) { log("error de cámara $e"); d.close(); dev = null }
    }, h)

    private fun startSession(d: CameraDevice) {
        val ps = Surface(view.surfaceTexture).also { previewSurface = it }
        d.createCaptureSession(listOf(ps, reader!!.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                restartPreview()
                log("cámara lista")
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { log("no se pudo configurar la cámara") }
        }, h)
    }

    fun close() { session?.close(); dev?.close(); session = null; dev = null }

    /**
     * Foto. expMs/iso nulos = exposición automática; focusM nulo = autofoco, si no foco fijo a esa distancia en metros.
     * zoom > 1 recorta el centro (en el sensor).
     */
    fun shoot(expMs: Double?, iso: Int?, focusM: Double?, zoom: Float) {
        val d = dev ?: return log("cámara no abierta")
        val s = session ?: return log("cámara sin sesión")
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader!!.surface)
            set(CaptureRequest.JPEG_QUALITY, 92.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, 0)   // sin girar: los píxeles coinciden con la zona (coordenadas del sensor)
            applyMetering()
            if (expMs != null) {
                val er = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
                val sr = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
                val ns = (expMs * 1e6).toLong().coerceIn(er.lower, er.upper)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
                set(CaptureRequest.SENSOR_FRAME_DURATION, ns)
                set(CaptureRequest.SENSOR_SENSITIVITY, (iso ?: 800).coerceIn(sr.lower, sr.upper))
            }
            if (focusM != null) {
                val min = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10f
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, (1 / focusM).toFloat().coerceIn(0f, min))
            } else set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            if (zoom > 1f) {
                val a = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
                val w = (a.width() / zoom).toInt(); val hh = (a.height() / zoom).toInt()
                set(CaptureRequest.SCALER_CROP_REGION, android.graphics.Rect(
                    a.centerX() - w / 2, a.centerY() - hh / 2, a.centerX() + w / 2, a.centerY() + hh / 2))
            }
        }
        out.delete()
        s.capture(b.build(), null, h)
        log("disparo exp=${expMs ?: "auto"} ms iso=${iso ?: "auto"} foco=${focusM ?: "auto"} zoom=$zoom")
    }
}
