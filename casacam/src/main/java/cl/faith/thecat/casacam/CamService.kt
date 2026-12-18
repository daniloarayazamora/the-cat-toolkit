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
 * - Persona (18-dic, pedido del usuario: el sol de la tarde moviéndose por la pared daba falsos avisos): cada foto de un
 *   movimiento pasa por [Persona] (MediaPipe, en el teléfono). Con persona se guarda "casa_…" (aviso al Moto y psst); sin
 *   persona, "vacia_…" (vigilancia.py la sube a Drive sin avisar).
 * - "Psst" (16-dic, idea del usuario, visto en la tele): al detectar movimiento suena un siseo como de spray; la gente
 *   se gira instintivamente a mirar de dónde vino, así que justo después van 4 fotos más seguidas (0,5–1,7 s) para
 *   tener las caras. Se apaga con la orden "psst 0"; "psst" solo lo hace sonar (prueba).
 * - Las fotos van a Imágenes/TheCatCasa (MediaStore); Termux (casa/vigilancia.py) las sube a Drive y avisa al Moto.
 * - Órdenes por un socket local (127.0.0.1:[PUERTO], una línea): "estado", "armar 1", "armar 0", "foto", "persona" (foto + prueba del detector), "giro N",
 *   y del modo robo ([Robo]): "robo 1|0", "clave NNNNNN" (silbidos), "ubic" (saca las ubicaciones nuevas), "eventos".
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
    @Volatile var armado = false; private set
    private lateinit var robo: Robo
    private val eventos = ArrayDeque<String>()
    fun log(m: String) = synchronized(eventos) { eventos.addLast("${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())} $m"); while (eventos.size > 100) eventos.removeFirst() }
    private var lente = CameraCharacteristics.LENS_FACING_BACK
    @Volatile private var brillo = 128f
    private var ultimaCara = 0L
    @Volatile private var roboFotos = false
    private var siguienteLente = CameraCharacteristics.LENS_FACING_FRONT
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
        primerPlano()
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "casacam:vigilancia")
        wake.acquire()
        thread(isDaemon = true, name = "ordenes") { escuchar() }
        robo = Robo(this, h)
        robo.iniciar()
        if (prefs.getBoolean("armado", false) && !robo.activo) h.post { armar(true) }
    }

    private fun primerPlano() = startForeground(1, aviso(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)

    // 16-dic: si Android reinició el servicio desde atrás (START_STICKY) quedó sin permiso de cámara ("error de cámara 3").
    // Cada vez que la actividad lo arranca (al frente) se vuelve a declarar en primer plano: así recupera la cámara
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        primerPlano()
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
            "persona" -> { probarPersona = true; h.post { fotoAhora() } }   // prueba del detector: foto + puntaje en eventos
            "giro" -> p.getOrNull(1)?.toIntOrNull()?.let { prefs.edit().putInt("giro", ((it % 360) + 360) % 360).apply() }
            "estado" -> {}
            // Números que pueden llamar (Moto y Sidekick), separados por coma; sin argumento dice cuántos hay
            "llamadas" -> {
                p.getOrNull(1)?.let { prefs.edit().putString("llamadas_ok", it).apply() }
                return "{\"llamadas_ok\":${Portero.lista(this).size}}"
            }
            "bloquear" -> return Dueno.bloquear(this, ::log)?.let { "{\"pin\":\"$it\"}" } ?: "{\"error\":\"no se pudo\"}"
            "desbloquear" -> { Dueno.desbloquear(this, ::log); return "{\"pin\":${Dueno.pin(this)?.let { "\"$it\"" } ?: "null"}}" }
            "robo" -> if (p.getOrNull(1) == "1") robo.activar("orden") else robo.desactivar("orden")
            "clave" -> { val k = p.getOrNull(1) ?: ""; if (!Silbido.claveValida(k)) return "{\"error\":\"clave: 6 de 0/1, no todos iguales\"}"; prefs.edit().putString("clave", k).apply() }
            "ubic" -> return "[" + robo.sacarUbicaciones().joinToString(",") + "]"
            // Deja de ser dueña del dispositivo (para deshacer: adb no puede quitarlo en una app que no es de prueba)
            "actualizar" -> {
                val apk = runCatching { android.util.Base64.decode(p.getOrNull(1) ?: "", android.util.Base64.DEFAULT) }.getOrNull()
                    ?: return "{\"error\":\"apk inválido\"}"
                log("actualizando (${apk.size} bytes)")
                Dueno.instalar(this, apk)?.let { return "{\"error\":\"${it.replace("\"", "'")}\"}" }
            }
            "preparar" -> Dueno.preparar(this) { log(it) }
            "adb" -> Dueno.adbWifi(this, { log(it) }, forzar = true)
            "psst" -> when (p.getOrNull(1)) { "1" -> prefs.edit().putBoolean("psst", true).apply(); "0" -> prefs.edit().putBoolean("psst", false).apply(); else -> psst() }
            "soltar_dueno" -> { robo.desactivar("soltar_dueno"); Dueno.soltar(this) }
            "eventos" -> return synchronized(eventos) { org.json.JSONArray(eventos.toList()).toString().also { eventos.clear() } }
            else -> return "{\"error\":\"orden desconocida\"}"
        }
        return "{\"pin\":${Dueno.pin(this)?.let { "\"$it\"" } ?: "null"},\"robo\":${robo.activo},\"tomado\":${robo.tomadoAt},\"enchufado\":${robo.enchufado},\"bateria\":${robo.bateria},\"pasos\":${robo.pasos}," +
            "\"lux\":${robo.lux},\"cerca\":${robo.cerca},\"dueno\":${Dueno.es(this)},\"clave\":${prefs.getString("clave", null) != null}," +
            "\"desactivado_por\":${robo.desactivadoPor?.let { "\"$it\"" } ?: "null"}," +
            "\"armado\":$armado,\"camara\":${cam != null},\"ultimo_mov\":$ultimoMov,\"fotos\":$fotos," +
            "\"giro\":${prefs.getInt("giro", -1)},\"error\":${error?.let { "\"" + it.replace("\"", "'") + "\"" } ?: "null"}}"
    }

    // ---- cámara ----
    private fun armar(on: Boolean) {
        if (::robo.isInitialized && robo.activo) return      // en modo robo la cámara la maneja la alarma
        if (on != armado && ::robo.isInitialized) robo.armado(on)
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
    private fun abrir(cual: Int = CameraCharacteristics.LENS_FACING_BACK, listo: (() -> Unit)? = null) {
        if (cam != null && cual == lente) { listo?.invoke(); return }
        if (cam != null) cerrar()
        lente = cual
        val cm = getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == cual } ?: "0"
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
            if (!(armado || roboFotos) || ahora - ultimoCuadro < 1_000) return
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
            brillo = cur.average().toFloat()
            if (roboFotos) {
                // A oscuras, la cámara de adelante (con la pantalla de la alarma como luz): ¿alguien mirando? → fogonazo
                if (lente == CameraCharacteristics.LENS_FACING_FRONT && robo.lux < 5 && ahora - ultimaCara > 4_000 && hayCara(img)) {
                    ultimaCara = ahora; log("robo: una cara mirando a oscuras: fogonazo")
                    RoboActivity.actual?.let { a -> a.runOnUiThread { a.fogonazo(3_000) } }
                }
                return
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
                // 18-dic: el psst y el aviso solo si en las fotos hay una persona (ver guardar / Persona)
            }
            // la referencia sigue a la escena lento (y no aprende el movimiento mientras dura)
            if (n < CELDAS) for (i in rf.indices) rf[i] = rf[i] * 0.9f + cur[i] * 0.1f
        } finally { img.close() }
    }

    /** Caras en el cuadro (detector de Android, sin servicios de Google), en 320×240 enderezado. */
    private fun hayCara(img: android.media.Image): Boolean = runCatching {
        val pl = img.planes[0]; val b = pl.buffer; val rs = pl.rowStride; val ps = pl.pixelStride
        val w = 320; val hh = 240; val sx = img.width / w; val sy = img.height / hh
        val px = IntArray(w * hh)
        for (y in 0 until hh) for (x in 0 until w) { val v = b.get(y * sy * rs + x * sx * ps).toInt() and 0xff; px[y * w + x] = (0xff shl 24) or (v shl 16) or (v shl 8) or v }
        val bmp = android.graphics.Bitmap.createBitmap(px, w, hh, android.graphics.Bitmap.Config.ARGB_8888)
        val rot = android.graphics.Bitmap.createBitmap(bmp, 0, 0, w, hh, android.graphics.Matrix().apply { postRotate(sensorGiro.toFloat()) }, false)
        val r565 = rot.copy(android.graphics.Bitmap.Config.RGB_565, false)
        val ww = r565.width and 1.inv()
        val usar = if (ww != r565.width) android.graphics.Bitmap.createBitmap(r565, 0, 0, ww, r565.height) else r565
        val n = android.media.FaceDetector(usar.width, usar.height, 2).findFaces(usar, arrayOfNulls(2))
        bmp.recycle(); rot.recycle(); n > 0
    }.getOrDefault(false)

    /** Modo robo: una foto cada 6 s, alternando cámaras (no en el bolsillo); a oscuras con flash o con la pantalla de luz. */
    fun fotosRobo(on: Boolean) {
        roboFotos = on
        h.removeCallbacks(cicloRobo)
        if (on) { armado = false; h.post(cicloRobo) } else { cerrar(); if (prefs.getBoolean("armado", false)) armar(true) }
    }
    private val cicloRobo: Runnable = object : Runnable {
        override fun run() {
            if (!roboFotos) return
            h.postDelayed(this, 6_000)
            if (robo.cerca) return                                   // en el bolsillo o tapado: nada que ver
            val cual = siguienteLente
            siguienteLente = if (cual == CameraCharacteristics.LENS_FACING_FRONT) CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
            val oscuro = robo.lux < 5
            if (oscuro && cual == CameraCharacteristics.LENS_FACING_FRONT) RoboActivity.actual?.let { a -> a.runOnUiThread { a.iluminar(3_000) } }
            abrir(cual) { h.postDelayed({ capturar(1, flash = oscuro && cual == CameraCharacteristics.LENS_FACING_BACK) }, 1_500) }
        }
    }

    /** Siseo de spray: ruido blanco agudo de 0,6 s (pasa altos), a volumen de alarma máximo y después lo deja como estaba. */
    private fun psst() = thread(name = "psst") {
        runCatching {
            val sr = 44_100; val n = (sr * 0.6).toInt(); val rnd = java.util.Random()
            val pcm = ShortArray(n); var x1 = 0.0; var y1 = 0.0
            for (i in 0 until n) {
                val x = rnd.nextGaussian()
                val y = 0.85 * (y1 + x - x1); x1 = x; y1 = y          // pasa altos (~3 kHz): suena a "sss", no a "fff"
                val t = i.toDouble() / sr
                val env = minOf(1.0, t / 0.02) * minOf(1.0, (0.6 - t) / 0.15)
                pcm[i] = (y * env * 9000).coerceIn(-32767.0, 32767.0).toInt().toShort()
            }
            val am = getSystemService(android.media.AudioManager::class.java)
            val antes = am.getStreamVolume(android.media.AudioManager.STREAM_ALARM)
            am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, am.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM), 0)
            val at = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(sr).setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
            at.write(pcm, 0, n); at.play(); Thread.sleep(800); at.release()
            if (!robo.activo) am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, antes, 0)
            log("psst")
        }.onFailure { log("psst: $it") }
    }

    private fun capturar(n: Int, flash: Boolean = false, cada: Long = 1_000L, desde: Long = 0L) {
        val d = cam ?: return; val s = ses ?: return; val j = jpg ?: return
        // La de adelante: la foto sale espejada respecto de la de atrás; se gira según su sensor
        val giro = if (lente == CameraCharacteristics.LENS_FACING_FRONT) sensorGiro else prefs.getInt("giro", -1).takeIf { it >= 0 } ?: sensorGiro
        for (k in 0 until n) h.postDelayed({
            runCatching {
                val r = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(j.surface)
                    set(CaptureRequest.JPEG_QUALITY, 85.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, giro)
                    if (flash) set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                }
                s.capture(r.build(), null, h)
            }
        }, desde + k * cada)
    }

    /** Brillo medio de una foto (miniatura 1/16): la del flash se mide ya con el flash. */
    private fun brilloJpg(j: ByteArray): Float = runCatching {
        val m = android.graphics.BitmapFactory.decodeByteArray(j, 0, j.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = 16 })
        val px = IntArray(m.width * m.height); m.getPixels(px, 0, m.width, 0, 0, m.width, m.height); m.recycle()
        px.map { ((it shr 16 and 255) * 3 + (it shr 8 and 255) * 6 + (it and 255)) / 10f }.average().toFloat()
    }.getOrDefault(128f)

    private val formato = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    private fun guardar(r: ImageReader) {
        val img = r.acquireNextImage() ?: return
        try {
            val b = img.planes[0].buffer; val bytes = ByteArray(b.remaining()); b.get(bytes)
            // Modo robo: si no se ve nada (negra) no se guarda
            if (roboFotos && brilloJpg(bytes) < 12) { log("robo: foto negra, no se guarda"); return }
            if (probarPersona && !roboFotos) {
                probarPersona = false
                detector.execute { val p = Persona.puntaje(this, bytes); log(if (p < 0) "prueba detector: ${Persona.error}" else "prueba detector: persona %.2f".format(p)); escribir("casa", bytes) }
                return
            }
            if (!roboFotos && ultimoMov > 0 && System.currentTimeMillis() - ultimoMov < 12_000) {
                val evento = ultimoMov
                detector.execute {
                    val p = Persona.puntaje(this, bytes)
                    val hay = p < 0 || p >= Persona.UMBRAL
                    if (p < 0) log("detector de personas: ${Persona.error}")
                    else log(if (hay) "persona en la foto (%.2f)".format(p) else "movimiento sin persona (%.2f): luz o sombra".format(p))
                    escribir(if (hay) "casa" else "vacia", bytes)
                    if (hay && psstEvento != evento && prefs.getBoolean("psst", true)) {
                        psstEvento = evento
                        h.post { psst(); capturar(4, cada = 400L, desde = 200L) }
                    }
                }
                return
            }
            escribir(if (roboFotos) (if (lente == CameraCharacteristics.LENS_FACING_FRONT) "robo_frente" else "robo_atras") else "casa", bytes)
        } catch (e: Exception) { error = "no se pudo guardar: ${e.message}" } finally { img.close() }
        if (cerrarTrasFoto && !armado) { cerrarTrasFoto = false; h.postDelayed({ if (!armado) cerrar() }, 500) }
    }

    private val detector = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var psstEvento = 0L
    @Volatile private var probarPersona = false

    private fun escribir(pre: String, bytes: ByteArray) {
        try {
            val v = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "${pre}_${formato.format(Date())}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TheCatCasa")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            fotos++
        } catch (e: Exception) { error = "no se pudo guardar: ${e.message}" }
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
        // En modo robo (p. ej. después de un reinicio forzado) vuelve directo a la alarma
        if (getSharedPreferences("casa", 0).getBoolean("robo", false))
            startActivity(Intent(this, RoboActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        window.decorView.postDelayed({ finish() }, 2_000)
    }
}
