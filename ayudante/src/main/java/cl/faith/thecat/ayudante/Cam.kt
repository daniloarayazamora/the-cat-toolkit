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
    /** Grados que hay que girar la imagen del sensor para verla derecha con el teléfono vertical (casi siempre 90). */
    val sensorDeg: Int get() = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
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

    private var photosLogged = 0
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

    /**
     * 8-dic: si otra cámara (la gran angular de la calibración) la interrumpe justo al reiniciar la vista, Android tira
     * CameraAccessException y la app se caía (17:17:35, la calibración quedó muda). Ahora se anota y se reintenta.
     */
    private var reintentos = 0
    private fun restartPreview() {
        try { restartPreviewRaw(); reintentos = 0 }
        catch (e: Exception) {
            log("cámara: no pude reiniciar la vista (${e.javaClass.simpleName}); reintento")
            if (reintentos++ < 5) h.postDelayed({ restartPreview() }, 1500)
        }
    }
    private fun restartPreviewRaw() {
        val d = dev ?: return; val s = session ?: return; val ps = previewSurface ?: return
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(ps)
            applyMetering()
            if (frozen) {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                frozenD?.let { set(CaptureRequest.LENS_FOCUS_DISTANCE, it) }
            } else set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        s.setRepeatingRequest(b.build(), null, h)
    }

    /**
     * La vista previa llega girada según la orientación natural (vertical) del teléfono; con la pantalla apaisada
     * hay que girarla para que coincida con las fotos (y con el recuadro de la zona), sin deformarla.
     */
    /** Giro extra de la vista previa (algunos Android, como el del G100, ya la giran solos). Solo la vista, no las fotos. */
    @Volatile var previewTurn = 0f

    // Si la app partió con el teléfono vertical o bloqueado, la vista cambia de tamaño al quedar horizontal: recalcular
    init { view.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob -> if (r - l != orr - ol || b - t != ob - ot) fitPreview() } }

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
            m.postRotate(90f * (rot - 2) + previewTurn, viewR.centerX(), viewR.centerY())
        } else if (rot == android.view.Surface.ROTATION_180) m.postRotate(180f, w / 2, hh / 2)
        view.setTransform(m)
    }

    /** Último error al abrir (3 = Android no deja usar la cámara a una app que no está a la vista). */
    @Volatile var lastError = 0
    /** Abierta y lista para fotos. */
    val isOpen get() = dev != null && session != null

    /**
     * Vista previa sin pantalla (4-dic): si la app parte con la pantalla apagada (tras una actualización, por ejemplo)
     * la vista nunca está disponible y la cámara quedaba cerrada (sin grabar ni fotos). Entonces la vista previa va a
     * un lector chico que se descarta, y al aparecer la vista se reabre sobre ella.
     */
    private var drain: ImageReader? = null

    fun open() {
        if (!view.isAvailable) {
            view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, hh: Int) {
                    if (dev != null && drain != null) { log("cámara: aparece la vista, se pasa a ella"); close() }
                    open()
                }
                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, hh: Int) = fitPreview()
                // No se suelta: con la pantalla apagada la cámara sigue mandando imágenes ahí (3-dic)
                override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = false
                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
            }
        }
        if (dev != null) return
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val size = map.getOutputSizes(ImageFormat.JPEG).filter { it.width <= 4800 }.maxBy { it.width * it.height }
        // 4 imágenes (7-dic): la ráfaga del grabador ([shootBurst]) entrega varias seguidas
        reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 4).apply {
            setOnImageAvailableListener({ r ->
                while (true) {
                    val img = runCatching { r.acquireNextImage() }.getOrNull() ?: break
                    img.use {
                        val buf = it.planes[0].buffer
                        val bytes = ByteArray(buf.remaining()).also { b -> buf.get(b) }
                        val bs = burstSink
                        if (bs != null) bs(bytes)
                        else {
                            out.writeBytes(bytes)
                            onPhoto?.let { cb -> onPhoto = null; cb(bytes) }
                            keepAs?.let { n -> File(ctx.getExternalFilesDir(null), "serie").apply { mkdirs() }.resolve(n).writeBytes(bytes); keepAs = null }
                            // 11-dic: una línea por foto (cada segundo en viaje) borraba el resto del registro en ~1 h
                            if (photosLogged++ % 300 == 0) log("foto lista ${it.width}x${it.height} (se anota 1 de cada 300)")
                        }
                    }
                }
            }, h)
        }
        if (view.isAvailable) {
            view.surfaceTexture!!.setDefaultBufferSize(1440, 1080)
            view.post { fitPreview() }
        } else if (drain == null) {
            drain = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, h)
            }
            log("cámara: sin pantalla, vista previa sin mostrar")
        }
        log("cámara: exposición ${ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)} ns, ISO " +
            "${ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)}, foco mín " +
            "${ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)} dioptrías")
        // Sin caerse si Android la bloquea (app detrás): queda anotado y se reintenta
        runCatching { openDevice() }.onFailure { e ->
            lastError = if (e is android.hardware.camera2.CameraAccessException && e.reason == android.hardware.camera2.CameraAccessException.CAMERA_DISABLED)
                CameraDevice.StateCallback.ERROR_CAMERA_DISABLED else -1
            log("cámara: no abre ($e)")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openDevice() = mgr.openCamera(id, object : CameraDevice.StateCallback() {
        override fun onOpened(d: CameraDevice) { dev = d; lastError = 0; startSession(d) }
        override fun onDisconnected(d: CameraDevice) { d.close(); dev = null }
        override fun onError(d: CameraDevice, e: Int) { log("error de cámara $e"); lastError = e; d.close(); dev = null }
    }, h)

    private fun startSession(d: CameraDevice) {
        val ps = (if (view.isAvailable) { drain?.close(); drain = null; Surface(view.surfaceTexture) } else drain!!.surface).also { previewSurface = it }
        d.createCaptureSession(listOf(ps, reader!!.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                restartPreview()
                log("cámara lista")
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { log("no se pudo configurar la cámara") }
        }, h)
    }

    fun close() { session?.close(); dev?.close(); session = null; dev = null; frozen = false; frozenD = null; drain?.close(); drain = null }

    /**
     * Ajuste de una foto: [focusM] foco fijo en metros (nulo = autofoco), [afLock] enfocar sobre la zona y esperar
     * que se fije antes de disparar, [ev] compensación (nula = la actual), [expMs]+[iso] exposición manual.
     */
    data class Ajuste(val label: String, val focusM: Double? = null, val afLock: Boolean = false, val ev: Int? = null,
                      val expMs: Double? = null, val iso: Int? = null) {
        fun toJson(): String = org.json.JSONObject().put("label", label).put("focusM", focusM ?: org.json.JSONObject.NULL)
            .put("afLock", afLock).put("ev", ev ?: org.json.JSONObject.NULL).put("expMs", expMs ?: org.json.JSONObject.NULL)
            .put("iso", iso ?: org.json.JSONObject.NULL).toString()
        companion object {
            fun fromJson(t: String?): Ajuste? = t?.let { runCatching { val j = org.json.JSONObject(it)
                Ajuste(j.getString("label"), j.optDouble("focusM").takeIf { d -> !d.isNaN() }, j.optBoolean("afLock"),
                    if (j.isNull("ev")) null else j.getInt("ev"), j.optDouble("expMs").takeIf { d -> !d.isNaN() },
                    if (j.isNull("iso")) null else j.getInt("iso")) }.getOrNull() }
        }
    }
    /** Lo que la cámara hizo de verdad (puede no obedecer los ajustes manuales). */
    class Shot(val jpg: ByteArray, val expNs: Long?, val iso: Int?, val focusD: Float?, val afState: Int?)

    @Volatile private var lockedD: Float? = null
    /**
     * Foco congelado: tras enfocar una vez sobre el tablero, el autofoco se apaga y el lente queda quieto (en el J6 el
     * foco manual no funciona, pero con el autofoco apagado el lente se queda donde estaba; en teléfonos con foco manual
     * además se fija en [frozenD] dioptrías). Se suelta al cerrar la cámara.
     */
    @Volatile var frozen = false; private set
    @Volatile var frozenD: Float? = null; private set

    /**
     * Enfoca sobre la zona y congela el lente ahí. Si hay una distancia que ya leyó bien ([learned], dioptrías) y el
     * autofoco cae lejos de ella (más de 0,25 dioptrías, p. ej. 0,8 m contra 1,5 m) o no informa, se usa la aprendida.
     * Devuelve el mensaje para el registro y si se usó la aprendida.
     */
    @Synchronized fun freezeFocus(learned: Float? = null): Pair<String, Boolean> {
        val d = dev ?: return "cámara cerrada" to false; val s = session ?: return "cámara sin sesión" to false
        val st = runCatching { lockFocus(d, s) }.getOrNull()
        val ok = st == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
        val af = lockedD?.takeIf { it > 0f }
        fun m(x: Float?) = x?.let { String.format(java.util.Locale.US, "%.2f m", 1 / it) } ?: "?"
        val useLearned = learned != null && (af == null || !ok || kotlin.math.abs(af - learned) > 0.25f)
        frozenD = if (useLearned) learned else af; frozen = true
        runCatching { restartPreview() }
        val msg = if (useLearned) "foco congelado en ${m(learned)} (el que ha leído bien; el autofoco decía ${m(af)})"
                  else "foco congelado en ${m(af)}" + if (ok) "" else " (no confirmó el enfoque)"
        return msg to useLearned
    }

    fun releaseFocus() { if (!frozen) return; frozen = false; frozenD = null; runCatching { restartPreview() } }

    /** Ajuste por omisión de las fotos (lo elige el barrido de la cámara). Nulo = automático. */
    @Volatile var profile: Ajuste? = null

    /** Enfoca sobre la zona y espera que se fije (hasta 4 s). Devuelve el estado del autofoco. */
    private fun lockFocus(d: CameraDevice, s: CameraCaptureSession): Int? {
        val ps = previewSurface ?: return null
        val done = java.util.concurrent.ArrayBlockingQueue<Int>(1)
        lockedD = null
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, res: android.hardware.camera2.TotalCaptureResult) {
                val st = res.get(android.hardware.camera2.CaptureResult.CONTROL_AF_STATE) ?: return
                if (st == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    st == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                    lockedD = res.get(android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE); done.offer(st)
                }
            }
        }
        fun req(trigger: Int?) = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(ps); set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO); applyMetering()
            trigger?.let { set(CaptureRequest.CONTROL_AF_TRIGGER, it) }
        }.build()
        s.setRepeatingRequest(req(null), cb, h)
        s.capture(req(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL), null, h)
        s.capture(req(CaptureRequest.CONTROL_AF_TRIGGER_START), cb, h)
        return done.poll(4, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Pedido de foto con el [Ajuste]; [expMs]/[iso] pueden reemplazar los del ajuste (la ráfaga los acorta). */
    private fun still(d: CameraDevice, a: Ajuste?, expMs: Double?, iso: Int?) = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader!!.surface)
            set(CaptureRequest.JPEG_QUALITY, 92.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, 0)
            applyMetering()
            a?.ev?.let { v -> set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evRange?.let { v.coerceIn(it.lower, it.upper) } ?: 0) }
            if (expMs != null) {
                val er = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
                val sr = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
                val ns = (expMs * 1e6).toLong().coerceIn(er.lower, er.upper)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
                set(CaptureRequest.SENSOR_FRAME_DURATION, ns)
                set(CaptureRequest.SENSOR_SENSITIVITY, (iso ?: 400).coerceIn(sr.lower, sr.upper))
            }
            when {
                a?.focusM != null -> {
                    val min = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10f
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, (1 / a.focusM).toFloat().coerceIn(0f, min))
                }
                a?.afLock == true -> set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                frozen -> { set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF); frozenD?.let { set(CaptureRequest.LENS_FOCUS_DISTANCE, it) } }
                else -> set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            }

    @Volatile private var burstSink: ((ByteArray) -> Unit)? = null

    /** Ráfaga: [jpgs] seguidas; [shortened] = cada una más corta que el ajuste (de noche: se promedian para quitar ruido). */
    class Burst(val jpgs: List<ByteArray>, val shortened: Boolean, val expMs: Double?, val iso: Int?)

    /**
     * 7-dic (idea del usuario): [n] fotos seguidas en vez de una. De noche cada una con a lo más [maxExpMs] (sube el ISO
     * para la misma luz): cada foto sale nítida aunque el auto vibre y al promediarlas se va el ruido del ISO alto. De
     * día, las mismas fotos permiten quedarse con la mediana: los reflejos que se mueven por el vidrio desaparecen.
     */
    @Synchronized fun shootBurst(n: Int, a: Ajuste? = profile, maxExpMs: Double = 4.0): Burst? {
        val d = dev ?: return null
        val s = session ?: return null
        var e = a?.expMs; var iso = a?.iso
        var shortened = false
        if (e != null && e > maxExpMs) {
            val maxIso = minOf(3200, ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.upper ?: 3200)
            val light = e * (iso ?: 400)
            val ne = maxOf(maxExpMs, light / maxIso)
            if (ne < e - 0.01) { iso = (light / ne).toInt(); e = ne; shortened = true }
        }
        val got = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        burstSink = { got.offer(it) }
        try {
            val req = still(d, a?.let { Ajuste(it.label, ev = it.ev, focusM = it.focusM) }, e, iso).build()
            s.captureBurst(List(n) { req }, null, h)
            val list = ArrayList<ByteArray>()
            val until = System.currentTimeMillis() + 10_000
            while (list.size < n) {
                val j = got.poll(maxOf(1, until - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
                list.add(j)
            }
            if (list.isEmpty()) return null
            runCatching { out.writeBytes(list.first()) }
            return Burst(list, shortened, e, iso)
        } finally { burstSink = null }
    }

    /** Foto con un [Ajuste] (o el perfil), esperando el JPEG y lo que la cámara informó. Bloqueante, de a una. */
    @Synchronized fun shootSync(a: Ajuste? = profile): Shot? {
        val d = dev ?: return null
        val s = session ?: return null
        val af = if (a?.afLock == true) runCatching { lockFocus(d, s) }.getOrNull() else null
        val got = java.util.concurrent.ArrayBlockingQueue<ByteArray>(1)
        var res: android.hardware.camera2.TotalCaptureResult? = null
        val resDone = java.util.concurrent.CountDownLatch(1)
        onPhoto = { got.offer(it) }
        val b = still(d, a, a?.expMs, a?.iso)
        s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, t: android.hardware.camera2.TotalCaptureResult) { res = t; resDone.countDown() }
            override fun onCaptureFailed(ss: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) { resDone.countDown() }
        }, h)
        val jpg = got.poll(12, java.util.concurrent.TimeUnit.SECONDS)
        resDone.await(2, java.util.concurrent.TimeUnit.SECONDS)
        if (a?.afLock == true) runCatching { restartPreview() }
        if (jpg == null) { onPhoto = null; return null }
        val r = res
        return Shot(jpg, r?.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME), r?.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY),
            r?.get(android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE), af ?: r?.get(android.hardware.camera2.CaptureResult.CONTROL_AF_STATE))
    }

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
