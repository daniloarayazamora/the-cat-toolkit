package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.location.Location
import android.location.LocationManager
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Base64
import android.view.Surface
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Vigilancia del auto (con chip y datos): avisa al Moto por Firebase si suena la alarma, y obedece sus órdenes:
 * "robo" on/off (ubicación + fotos de ambas cámaras cada 3 min), "fotos", "ubicacion", "audio" (30 s), "estado", "prueba".
 * Las fotos y el audio se suben a Drive (carpeta "Auto vigilancia") por el web app del proyecto y el aviso trae el enlace.
 */
class Guard(
    private val ctx: Context,
    private val log: (String) -> Unit,
    /** Foto con la cámara trasera (la del tablero), bloqueante. */
    private val backPhoto: () -> ByteArray?,
    /** Suelta y vuelve a tomar la cámara trasera (para usar la delantera). */
    private val releaseBack: (Boolean) -> Unit,
) {
    val detector: AlarmDetector = AlarmDetector(ctx, log) { onAlarm() }
    private val prefs = ctx.getSharedPreferences("vigilancia", Context.MODE_PRIVATE)
    private val work = Executors.newSingleThreadExecutor()
    @Volatile var robbery = prefs.getBoolean("robo", false); private set
    @Volatile var lastSent: String = "—"; private set
    /** Recibe el estado para anunciarlo por Bluetooth (respaldo sin internet). */
    @Volatile var statusSink: ((ByteArray) -> Unit)? = null
    /** Órdenes de la cámara del tablero (verboso, camprueba, ves): las atiende la pantalla; la respuesta vuelve al Moto. */
    @Volatile var extra: ((String) -> String?)? = null
    /** Despierta el modo estacionado (orden, alarma). */
    @Volatile var onWake: ((String) -> Unit)? = null
    /** Prueba del modo estacionado (orden "estacionar <min>"). */
    @Volatile var onPark: ((Int) -> Unit)? = null
    /** Hibernar (true) / despertar (false) por orden (22-dic); devuelve el texto para el Moto. */
    @Volatile var onHibernate: ((Boolean) -> String)? = null
    /** Hay red sin cobro (Wi-Fi): los informes esperan a tenerla. */
    @Volatile var cheapNet: () -> Boolean = { true }
    /** Medir luz y foco sobre esta zona (la cámara). */
    @Volatile var meter: ((android.graphics.RectF) -> Unit)? = null
    /** Congelar (true) o soltar (false) el foco; devuelve lo que hizo. */
    @Volatile var focus: ((Boolean) -> String)? = null
    @Volatile private var alarmAt = 0L
    private val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun start() {
        instance = this
        Fcm.init(ctx, Fcm.TOPIC_COMMANDS, log)
        detector.start()
        if (robbery) startRobbery()
        Thread { batteryWatch() }.apply { isDaemon = true; name = "bateria" }.start()
        Thread { while (!stopped) { runCatching { if (outboxFile.exists()) flushOutbox() }; Thread.sleep(30_000) } }.apply { isDaemon = true; name = "pendientes" }.start()
        // Los informes por Wi-Fi (4-dic: ahorro de datos); con la orden "registro" salen igual por datos
        Thread { Thread.sleep(60_000); while (!stopped) { if (cheapNet()) runCatching { uploadReports(false) }; Thread.sleep(10 * 60_000L) } }.apply { isDaemon = true; name = "informes" }.start()
        // Estado en vivo al Moto por Bluetooth cada 10 s (y al tiro cuando cambia algo)
        Thread { Thread.sleep(8_000); while (!stopped) { runCatching { live?.ensure(); publishStatus() }; Thread.sleep(10_000) } }.apply { isDaemon = true; name = "vivo" }.start()
        // 10-dic (pedido del usuario): aviso al Moto al volver con una versión nueva o tras un reinicio pedido
        Thread { Thread.sleep(25_000); runCatching { avisarArranque() } }.apply { isDaemon = true; name = "arranque" }.start()
    }

    private fun avisarArranque() {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION") val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode
        val sp = ctx.getSharedPreferences("reinicio", 0)
        val prev = sp.getInt("version", -1)
        val msgs = mutableListOf<String>()
        if (prev < code) msgs += "Sidekick actualizado a la versión ${info.versionName}." +
            (sp.getString("novedades_$code", null)?.takeIf { it.isNotBlank() }?.let { " Novedades: $it" } ?: "")
        val pedido = sp.getLong("hecho", 0L)
        if (pedido > sp.getLong("avisado", 0L) && System.currentTimeMillis() - pedido < 15 * 60_000L) msgs += "Sidekick de vuelta tras el reinicio pedido."
        sp.edit().putInt("version", code).putLong("avisado", pedido).apply()
        if (msgs.isNotEmpty()) { log(msgs.joinToString(" ")); tellMoto(msgs.joinToString(" ")) }
    }

    /**
     * Al cerrarse la pantalla (10-dic): antes sus hilos y su enlace Bluetooth seguían vivos, y con cada reapertura se sumaba
     * otro vigilante (el 9-dic, 10 a la vez: los avisos llegaban repetidos al Moto y el enlace se caía).
     */
    @Volatile private var stopped = false
    fun stop() {
        stopped = true
        runCatching { live?.stop() }; live = null
        runCatching { detector.stop() }
        if (instance === this) instance = null
    }

    /** Avisa al Moto cuando la batería del teléfono del auto baja de 20, 10 y 5 % sin estar cargando (una vez cada umbral). */
    private fun batteryWatch() {
        var warned = 101
        while (!stopped) {
            runCatching {
                val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val pct = b?.let { it.getIntExtra("level", 0) * 100 / maxOf(1, it.getIntExtra("scale", 100)) } ?: 100
                val plugged = (b?.getIntExtra("plugged", 0) ?: 0) != 0
                publishStatus(pct, plugged)
                // 20-dic (pedido del usuario): el aviso lleva etiqueta (el nuevo reemplaza al anterior en el Moto) y se anula
                // solo apenas el teléfono vuelve a cargar
                if (plugged) { if (warned <= 20) runCatching { notifyMoto("info", JSONObject().put("anular", "bateria_sidekick")) }; warned = 101 }
                else for (t in intArrayOf(20, 10, 5)) if (pct <= t && warned > t) {
                    warned = t
                    notifyMoto("info", JSONObject().put("etiqueta", "bateria_sidekick").put("texto", "Batería del teléfono del auto: $pct % y no está cargando." +
                        if (t <= 5) " Se va a apagar pronto: la vigilancia se detiene." else " Revisa la batería externa o el panel."))
                    break
                }
            }
            Thread.sleep(60_000)
        }
    }

    fun publishStatus(pct: Int? = null, plugged: Boolean? = null) {
        val b = if (pct == null) ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) else null
        val p = pct ?: b?.let { it.getIntExtra("level", 0) * 100 / maxOf(1, it.getIntExtra("scale", 100)) } ?: 0
        val ch = plugged ?: ((b?.getIntExtra("plugged", 0) ?: 0) != 0)
        var f = 0
        if (ch) f = f or 1
        if (System.currentTimeMillis() - alarmAt < 600_000) f = f or 2
        if (robbery) f = f or 4
        if (detector.calibrated) f = f or 8
        f = f or Vision.flags          // 16 ve el tablero, 32 lee sus números
        // Versión 2 (3-dic): también la última lectura del tablero y el último "sacado del soporte", para que el Moto
        // los tenga por Bluetooth aunque no haya internet. Horas en minutos desde 1970 (2 bytes); el contador del final
        // hace que cada minuto el anuncio cambie y se vuelva a emitir.
        fun lo(ms: Long) = ((ms / 60_000L) and 0xFF).toByte()
        fun hi(ms: Long) = (((ms / 60_000L) shr 8) and 0xFF).toByte()
        val soc = when { dashLow -> 254; dashSoc != null -> dashSoc!!.coerceIn(0, 100); else -> 255 }
        // Byte 10 (3-dic): velocidad leída hace menos de 5 s (255: no la está leyendo). 15-dic: antes valía la del último
        // minuto y el Moto la tomaba como actual (102 km/h mostrados ~1 min después de frenar)
        val spd = dashSpeed?.takeIf { System.currentTimeMillis() - dashSpeedAt < SPEED_FRESH_MS }?.coerceIn(0, 250) ?: 255
        val st = byteArrayOf(2, p.toByte(), f.toByte(), soc.toByte(), lo(dashAt), hi(dashAt),
            endSeq.toByte(), lo(endAt), hi(endAt), (tick++ and 0xFF).toByte(), spd.toByte())
        statusSink?.invoke(st)
        // El mismo estado por el enlace en vivo (Moto conectado): sin esperar el anuncio (que va cada 30 s). Byte 11
        // (7-dic, solo por el enlace: el anuncio no tiene espacio): anillo del tablero, 0–100 % de Power, 101–201 = 101 +
        // % de Charge, 255 sin lectura de los últimos 10 s
        val ring = ringCode.takeIf { System.currentTimeMillis() - ringAt < 10_000L } ?: 255
        // Bytes 12 y 13 (12-dic): marcha (código de P/R/N/D) y crucero (km/h, 0 = puesto sin número); 255 = no se vio en 15 s
        val now2 = System.currentTimeMillis()
        val gear = gearCode.takeIf { now2 - gearAt < 15_000L } ?: 255
        val cru = cruiseCode.takeIf { now2 - cruiseAt < 15_000L } ?: 255
        liveStatus = st + ring.toByte() + gear.toByte() + cru.toByte()
        if (live?.connected == true && liveBusy.compareAndSet(false, true)) liveExec.execute {
            try { liveStatus?.let { live?.send(Fcm.pack("vivo", JSONObject().put("b", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)))) } }
            finally { liveBusy.set(false) }
        }
    }

    /** Enlace en vivo por Bluetooth con el Moto (lo arma MainActivity). */
    @Volatile var live: LiveLink? = null
    @Volatile private var liveStatus: ByteArray? = null
    private val liveBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val liveExec = java.util.concurrent.Executors.newSingleThreadExecutor()

    @Volatile private var ringCode = 255
    @Volatile private var ringAt = 0L
    @Volatile private var ringSentAt = 0L
    /** Anillo medido en una foto (fracciones; null = borroso). Al Moto si cambió harto o cada 5 s. */
    fun noteRing(power: Double?, charge: Double?) {
        val code = when {
            charge != null && charge > 0 -> 101 + (charge * 100).toInt().coerceIn(0, 100)
            power != null -> (power * 100).toInt().coerceIn(0, 100)
            else -> return
        }
        val now = System.currentTimeMillis()
        val changed = kotlin.math.abs(code - ringCode) >= 5 || (code > 100) != (ringCode > 100)
        ringCode = code; ringAt = now
        if (changed || now - ringSentAt > 5_000) { ringSentAt = now; publishStatus() }
    }

    @Volatile private var dashSpeed: Int? = null
    @Volatile private var dashSpeedAt = 0L
    // 12-dic: marcha y crucero del tablero, por el enlace en vivo (bytes 12 y 13)
    @Volatile private var gearCode = 255; @Volatile private var gearAt = 0L
    @Volatile private var cruiseCode = 255; @Volatile private var cruiseAt = 0L
    fun noteGearCruise(g: Char?, cr: Int?) {
        val now = System.currentTimeMillis(); var changed = false
        if (g != null) { val c = g.code; changed = c != gearCode; gearCode = c; gearAt = now }
        if (cr != null) { val c = cr.coerceIn(0, 250); changed = changed || c != cruiseCode; cruiseCode = c; cruiseAt = now }
        if (changed) publishStatus()
    }
    /** Lectura de velocidad: se publica si cambió o cada 3 s aunque se repita (el Moto la descarta a los 6 s sin estado nuevo). */
    fun noteSpeed(v: Int) {
        val now = System.currentTimeMillis()
        val publish = v != dashSpeed || now - speedPublishedAt >= 3_000L
        dashSpeed = v; dashSpeedAt = now
        if (publish) { speedPublishedAt = now; publishStatus() }
        // Si deja de leer, un estado nuevo a los 5 s apaga la velocidad en el Moto
        speedExpire.removeCallbacksAndMessages(null)
        speedExpire.postDelayed({ if (System.currentTimeMillis() - dashSpeedAt >= SPEED_FRESH_MS) publishStatus() }, SPEED_FRESH_MS + 100)
    }
    @Volatile private var speedPublishedAt = 0L
    private val speedExpire = android.os.Handler(android.os.Looper.getMainLooper())
    private val SPEED_FRESH_MS = 5_000L

    @Volatile private var dashSoc: Int? = null
    @Volatile private var dashLow = false
    @Volatile private var dashAt = 0L
    @Volatile private var endSeq = prefs.getInt("fin_seq", 0)
    @Volatile private var endAt = prefs.getLong("fin_ms", 0L)
    private var tick = 0

    /** Nueva lectura del tablero (o "--"): va al anuncio Bluetooth. */
    fun noteDash(soc: Int?, at: Long, low: Boolean) {
        if (at < dashAt) return
        dashSoc = soc; dashLow = low && soc == null; dashAt = at
        runCatching { publishStatus() }
    }

    /** Lo sacaste del soporte (fin del viaje): va al anuncio Bluetooth con un número nuevo. */
    fun noteEnd(at: Long) {
        endSeq = (endSeq % 255) + 1; endAt = at
        prefs.edit().putInt("fin_seq", endSeq).putLong("fin_ms", at).apply()
        runCatching { publishStatus() }
    }

    // ---------- Avisos al Moto ----------
    /**
     * Aviso al Moto por Firebase. Si no hay internet queda en una cola guardada (pendientes.json) y se manda en orden
     * apenas se pueda (se reintenta cada 30 s). Devuelve true solo si salió ahora.
     */
    private fun notifyMoto(type: String, fields: JSONObject): Boolean = synchronized(outboxLock) {
        if (!fields.has("ts")) fields.put("ts", System.currentTimeMillis())
        // Hora del hecho: "ts" lo pisa la firma con la hora de envío (un aviso guardado sale más tarde)
        if (!fields.has("hora")) fields.put("hora", fields.optLong("ts"))
        val q = outbox()
        // Primero por Bluetooth (Moto conectado en vivo); internet solo si no hay enlace (3-dic)
        if (q.length() == 0 && live?.send(Fcm.pack(type, JSONObject(fields.toString()))) == true) {
            lastSent = "$type ${SimpleDateFormat("HH:mm", Locale.US).format(Date())} (Bluetooth)"; return true
        }
        if (q.length() > 0) { q.put(JSONObject().put("t", type).put("f", fields)); saveOutbox(q); return flushOutbox() && outbox().length() == 0 }
        try { Fcm.send(Fcm.TOPIC_ALERTS, Fcm.pack(type, fields)); lastSent = "$type ${SimpleDateFormat("HH:mm", Locale.US).format(Date())}"; return true }
        catch (e: Exception) {
            log("aviso al Moto falló (${e.message}): queda pendiente")
            q.put(JSONObject().put("t", type).put("f", fields)); saveOutbox(q); return false
        }
    }

    /** Texto informativo al Moto (por la cola: si no hay internet sale después). */
    fun tellMoto(texto: String, type: String = "info", fields: JSONObject = JSONObject()) = work.execute { notifyMoto(type, fields.put("texto", texto)) }

    // 10-dic: uno para todo el proceso (con dos vigilantes vivos, cada uno con su candado mandaba los mismos pendientes)
    private val outboxLock get() = OUTBOX_LOCK
    private val outboxFile get() = File(ctx.filesDir, "pendientes.json")
    private fun outbox(): org.json.JSONArray = runCatching { org.json.JSONArray(outboxFile.readText()) }.getOrDefault(org.json.JSONArray())
    private fun saveOutbox(q: org.json.JSONArray) {
        // A lo más 60 avisos y de las últimas 24 h
        val now = System.currentTimeMillis(); val keep = org.json.JSONArray()
        for (i in maxOf(0, q.length() - 60) until q.length()) q.optJSONObject(i)?.takeIf { now - it.optJSONObject("f")!!.optLong("ts") < 24 * 3600_000L }?.let { keep.put(it) }
        if (keep.length() == 0) outboxFile.delete() else outboxFile.writeText(keep.toString())
    }

    /** Manda los pendientes en orden; para en el primero que falla. */
    private fun flushOutbox(): Boolean = synchronized(outboxLock) {
        val q = outbox(); if (q.length() == 0) return true
        var i = 0
        while (i < q.length()) {
            val m = q.getJSONObject(i)
            val msg = Fcm.pack(m.getString("t"), m.getJSONObject("f"))
            if (live?.send(msg) != true) try { Fcm.send(Fcm.TOPIC_ALERTS, msg) } catch (e: Exception) { break }
            i++
        }
        val rest = org.json.JSONArray(); for (k in i until q.length()) rest.put(q.get(k))
        saveOutbox(rest)
        if (i > 0) { log("pendientes enviados al Moto: $i" + if (rest.length() > 0) " (quedan ${rest.length()})" else ""); lastSent = "pendientes ${SimpleDateFormat("HH:mm", Locale.US).format(Date())}" }
        return rest.length() == 0
    }

    /** Batería leída en el tablero al final del viaje: el Moto la toma como % de llegada (sin aviso en pantalla). */
    /** Lo sacaste del soporte con el auto detenido: el Moto cierra el viaje al tiro. */
    fun sendTripEnd(motivo: String = "soporte") = work.execute {
        val ok = notifyMoto("fin_viaje", JSONObject().put("ts", System.currentTimeMillis()).put("motivo", motivo))
        log("fin del viaje al Moto (${if (motivo == "estacionado") "estacionado" else "sacado del soporte"})${if (ok) "" else " (falló)"}")
    }

    /** Batería del tablero en el viaje (o "--": bajo 10 %), para que el Moto la estime en vivo. */
    fun sendLiveBattery(soc: Int?, low: Boolean) = work.execute {
        notifyMoto("bateria_viaje", JSONObject().put("soc", soc ?: -1).put("bajo10", low).put("ts", System.currentTimeMillis()))
        log("batería en vivo al Moto: ${soc?.let { "$it %" } ?: "--"}")
    }

    /** Mensaje del tablero (auto encendido al bajarte, llave adentro…): aviso al Moto (y al reloj). */
    fun sendDashMessage(key: String) = work.execute {
        val txt = Vision.MESSAGE_TEXT[key] ?: return@execute
        val ok = notifyMoto("tablero", JSONObject().put("texto", txt).put("clave", key))
        log("aviso del tablero al Moto: $key${if (ok) "" else " (falló)"}")
    }

    fun sendTripBattery(soc: Int, readAt: Long, odo: Int?, departure: Boolean = false) = work.execute {
        val ok = notifyMoto("bateria", JSONObject().put("soc", soc).put("lectura_ts", readAt).put("salida", departure)
            .apply { odo?.let { put("odo", it) } })
        log("batería ${if (departure) "de salida" else "del viaje"} al Moto: $soc %${if (ok) "" else " (falló)"}")
    }

    /**
     * Informes a Drive (carpeta "The Cat Toolkit", por el web app; 3-dic): el registro (sidekick-registro.txt) si cambió,
     * y las lecturas del tablero de cada viaje terminado (sidekick-lecturas-<viaje>.csv). Cada 10 min si hay internet,
     * o al tiro con la orden "registro". Devuelve qué subió.
     */
    @Synchronized fun uploadReports(force: Boolean): String {
        val done = mutableListOf<String>()
        val folder = "The Cat Toolkit"
        val reg = File(ctx.filesDir, "registro.txt")
        if (reg.exists() && (force || reg.lastModified() > prefs.getLong("informe_registro", 0L))) {
            val mod = reg.lastModified()
            if (upload("sidekick-registro.txt", "text/plain", reg.readBytes(), folder) != null) {
                prefs.edit().putLong("informe_registro", mod).apply(); done += "registro"
            } else return "sin conexión (o falló la subida)"
        }
        val now = System.currentTimeMillis()
        // Todos los CSV de cada viaje (lecturas, anillo, aceleraciones…; 7-dic: todo lo que sirva para aprender), los chicos
        File(ctx.getExternalFilesDir(null), "viajes").listFiles()?.sortedBy { it.name }?.takeLast(10)?.forEach { d ->
            d.listFiles { f -> f.name.endsWith(".csv") && f.length() in 1..4_000_000 }?.forEach { f ->
                if (now - f.lastModified() < 5 * 60_000L) return@forEach   // viaje en curso
                val base = f.name.removeSuffix(".csv")
                val k = if (base == "lecturas") "informe_" + d.name else "informe_${base}_" + d.name
                if (prefs.getLong(k, 0L) >= f.lastModified()) return@forEach
                if (upload("sidekick-$base-${d.name}.csv", "text/csv", f.readBytes(), folder) != null) {
                    prefs.edit().putLong(k, f.lastModified()).apply(); done += "$base ${d.name}"
                }
            }
        }
        if (done.isNotEmpty()) log("informes subidos a Drive: ${done.joinToString(", ")}")
        return if (done.isEmpty()) "nada nuevo que subir" else "subido: ${done.joinToString(", ")}"
    }

    // ---------- Mensaje a los ladrones ----------
    private var tts: android.speech.tts.TextToSpeech? = null
    @Volatile private var ttsReady = false
    var message: String
        get() = prefs.getString("mensaje", null) ?: DEFAULT_MSG
        set(v) { prefs.edit().putString("mensaje", v).apply() }
    var messageOn: Boolean
        get() = prefs.getBoolean("mensaje_on", true)
        set(v) { prefs.edit().putBoolean("mensaje_on", v).apply() }

    /**
     * Dice el mensaje [times] veces por el parlante, como alarma (a todo volumen aunque el teléfono esté en silencio) y
     * deja el volumen como estaba. No bloquea: las fotos se sacan mientras habla (y el audio de evidencia lo registra).
     */
    /** Grabación con la voz del dueño (llega del Moto en pedazos); si está, se usa en vez de la voz sintética. */
    private val voiceFile get() = File(ctx.filesDir, "voz_ladrones.ogg")
    var useVoice: Boolean
        get() = prefs.getBoolean("usa_voz", false) && voiceFile.exists()
        set(v) { prefs.edit().putBoolean("usa_voz", v).apply() }
    private val voiceParts = mutableMapOf<Int, String>()
    private var voiceId = ""

    /** Un pedazo de la grabación; al tener todos, la guarda y avisa al Moto. */
    private fun voicePart(j: JSONObject) {
        val id = j.optString("id"); val n = j.optInt("n"); val i = j.optInt("i")
        if (id != voiceId) { voiceId = id; voiceParts.clear() }
        voiceParts[i] = j.optString("d")
        if (voiceParts.size < n) return
        val bytes = runCatching { android.util.Base64.decode((0 until n).joinToString("") { voiceParts[it] ?: error("falta $it") }, android.util.Base64.DEFAULT) }
            .getOrElse { notifyMoto("info", JSONObject().put("texto", "Tu grabación llegó incompleta: envíala de nuevo.")); return }
        voiceFile.writeBytes(bytes); voiceParts.clear()
        useVoice = true; messageOn = true
        log("mensaje: grabación recibida (${bytes.size} bytes)")
        notifyMoto("info", JSONObject().put("texto", "Tu grabación llegó (${bytes.size / 1024} KB): la diré al sonar la alarma."))
    }

    fun warn(times: Int = 3) {
        if (useVoice) { warnVoice(times); return }
        if (tts == null) tts = android.speech.tts.TextToSpeech(ctx) { st ->
            ttsReady = st == android.speech.tts.TextToSpeech.SUCCESS
            if (ttsReady) tts?.language = Locale("es", "CL")
        }
        Thread {
            repeat(50) { if (!ttsReady) Thread.sleep(100) }
            val t = tts ?: return@Thread
            if (!ttsReady) { log("mensaje: el sintetizador de voz no partió"); return@Thread }
            val am = ctx.getSystemService(android.media.AudioManager::class.java)
            val st = android.media.AudioManager.STREAM_ALARM
            val before = am.getStreamVolume(st)
            runCatching { am.setStreamVolume(st, am.getStreamMaxVolume(st), 0) }
            t.setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            val done = java.util.concurrent.CountDownLatch(1)
            t.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { if (id == "fin") done.countDown() }
                @Deprecated("") override fun onError(id: String?) { done.countDown() }
            })
            for (i in 1..times) {
                t.speak(message, android.speech.tts.TextToSpeech.QUEUE_ADD, null, if (i == times) "fin" else "m$i")
                if (i < times) t.playSilentUtterance(1_500, android.speech.tts.TextToSpeech.QUEUE_ADD, "p$i")
            }
            done.await(90, TimeUnit.SECONDS)
            runCatching { am.setStreamVolume(st, before, 0) }
            log("mensaje dicho $times veces")
        }.apply { isDaemon = true; name = "mensaje" }.start()
    }

    /** Reproduce la grabación [times] veces como alarma (a todo volumen) y deja el volumen como estaba. */
    private fun warnVoice(times: Int) = Thread {
        val am = ctx.getSystemService(android.media.AudioManager::class.java)
        val st = android.media.AudioManager.STREAM_ALARM
        val before = am.getStreamVolume(st)
        runCatching { am.setStreamVolume(st, am.getStreamMaxVolume(st), 0) }
        try {
            repeat(times) { k ->
                val done = java.util.concurrent.CountDownLatch(1)
                val mp = android.media.MediaPlayer().apply {
                    setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    setDataSource(voiceFile.path); setOnCompletionListener { done.countDown() }; prepare(); start()
                }
                done.await(30, TimeUnit.SECONDS); mp.release()
                if (k < times - 1) Thread.sleep(1_500)
            }
            log("mensaje: grabación dicha $times veces")
        } catch (e: Exception) { log("mensaje: no pude reproducir la grabación ($e)") }
        finally { runCatching { am.setStreamVolume(st, before, 0) } }
    }.apply { isDaemon = true; name = "mensaje" }.start()

    private fun onAlarm() = work.execute {
        // Con el Moto enlazado por Bluetooth el dueño está en el auto: no es robo (pedido del usuario 11-dic)
        if (live?.connected == true) { detector.lastClip = null; log("alarma: escuchada con el Moto conectado, la ignoro"); return@execute }
        runCatching { onWake?.invoke("alarma") }
        alarmAt = System.currentTimeMillis(); publishStatus()
        if (messageOn) warn()
        // Sin internet: SMS firmado y llamada al dueño (si el teléfono tiene chip)
        // Ciclo: primero el aviso por internet (alerta en el Moto y reloj cada 20 s); si en 2 min no la revisas, SMS y
        // llamadas. Sin internet, SMS y llamadas al tiro. Revisar la alerta en el Moto (o contestar) corta la fila.
        val online = notifyMoto("alarma", JSONObject().put("texto", "El teléfono del auto escuchó la alarma."))
        escalate(alarmAt, if (online) CALL_AFTER_MS else 0L)
        // Después, evidencia: ubicación, fotos de ambas cámaras y audio
        evidence("Alarma: fotos, ubicación y audio", withAudio = true)
    }

    /** Cuándo el dueño revisó la alarma en el Moto (orden "visto"). */
    @Volatile private var seenAt = 0L

    /** Hay una fila de avisos por teléfono en curso (una sola a la vez). */
    @Volatile private var escalating = false

    /**
     * Fila de avisos por teléfono si no revisaste la alarma en el Moto: tras [after], un SMS firmado y luego llamadas (cada
     * una hace vibrar el reloj sin parar), hasta [CALLS]. Se corta apenas llega "visto" (revisaste la alerta o contestaste).
     */
    private fun escalate(since: Long, after: Long = CALL_AFTER_MS) {
        if (escalating) return
        escalating = true
        Thread {
            try {
                val end = System.currentTimeMillis() + after
                while (System.currentTimeMillis() < end && seenAt < since) Thread.sleep(1_000)
                if (seenAt >= since) return@Thread
                val tel = SinRed.owner(ctx) ?: return@Thread log("alarma sin revisar, pero no hay número del dueño")
                log("alarma sin revisar: SMS ${SinRed.sms(ctx, tel)}")
                Thread.sleep(8_000)
                for (k in 1..CALLS) {
                    if (seenAt >= since) break
                    log("alarma sin revisar: llamada $k de $CALLS al dueño")
                    SinRed.call(ctx, tel, 45) { seenAt >= since }
                    if (seenAt >= since) break
                    Thread.sleep(15_000)
                }
                log(if (seenAt >= since) "alarma reconocida: se corta la fila" else "fila terminada sin respuesta")
                notifyMoto("info", JSONObject().put("texto", if (seenAt >= since) "Alarma reconocida." else "No reconociste la alarma: SMS y $CALLS llamadas."))
            } finally { escalating = false }
        }.apply { isDaemon = true }.start()
    }

    /** Órdenes ya recibidas (tipo@hora): la misma puede llegar por Bluetooth y por internet. */
    private val seenOrders = LinkedHashMap<String, Long>()

    fun onCommand(j: JSONObject, via: String = "internet") {
        val now = System.currentTimeMillis()
        runCatching { onWake?.invoke("orden ${j.optString("t")}") }   // modo estacionado: todo despierto para atenderla
        synchronized(seenOrders) {
            seenOrders.entries.removeAll { now - it.value > 20 * 60_000L }
            if (seenOrders.put(j.optString("t") + "@" + j.optLong("ts"), now) != null) { log("orden repetida (${j.optString("t")}, por $via): ya la hice"); return }
        }
        runCommand(j, via)
    }

    private fun runCommand(j: JSONObject, via: String) = work.execute {
        log("orden del Moto por $via: ${j.optString("t")}")
        when (j.optString("t")) {
            "visto" -> { seenAt = System.currentTimeMillis(); log("el dueño revisó la alarma: no llamo") }
            "prueba" -> if (j.optString("arg") == "sms") {
                val r = SinRed.alert(ctx, log, force = true)
                notifyMoto("info", JSONObject().put("texto", "Prueba del aviso sin internet: $r."))
            } else if (j.optString("arg") == "llamada") {
                // Solo las llamadas (sin aviso previo): llama hasta que contestes, a lo más 5 veces
                escalate(System.currentTimeMillis(), 0L)
            } else if (j.optString("arg") == "reloj") {
                // Prueba completa: aviso como alarma (el reloj vibra cada 20 s) y llamada si no la revisas en 2 min
                val t0 = System.currentTimeMillis()
                if (notifyMoto("prueba", JSONObject().put("texto", "Prueba del ciclo de alarma: revisa la alerta en el teléfono (Detener) antes de 2 min o vienen SMS y llamadas."))) escalate(t0)
            } else notifyMoto("prueba", JSONObject().put("texto", "Prueba OK: el teléfono del auto recibe órdenes y avisa."))
            "telefono" -> {
                prefs.edit().putString("tel_dueno", j.optString("arg").filter { it.isDigit() || it == '+' }).apply()
                notifyMoto("info", JSONObject().put("texto", "Número para avisos sin internet: " + (SinRed.owner(ctx) ?: "ninguno") + "."))
            }
            // Quién más puede llamar al Sidekick (17-dic): lista separada por coma; se cambia sin recompilar
            "permitidos" -> {
                val l = j.optString("arg").split(",").map { n -> n.filter { it.isDigit() || it == '+' } }.filter { it.count(Char::isDigit) >= 8 }
                prefs.edit().putString("tel_permitidos", l.joinToString(",")).apply()
                notifyMoto("info", JSONObject().put("texto", "Pueden llamar al Sidekick: el Moto y ${l.size} número${if (l.size == 1) "" else "s"} más."))
            }
            "robo" -> if (j.optBoolean("on")) startRobbery() else stopRobbery()
            "fotos" -> evidence("Fotos pedidas", withAudio = false)
            "ubicacion" -> location()?.let { notifyMoto("info", locFields(it).put("texto", "Ubicación del auto")) }
                ?: notifyMoto("info", JSONObject().put("texto", "No pude obtener la ubicación (sin GPS)."))
            "audio" -> evidence("Audio pedido", withAudio = true, photos = false)
            "consola" -> consola(j.optString("arg"), j.optString("id"))
            "hibernar", "despertar" -> {
                val txt = runCatching { onHibernate?.invoke(j.optString("t") == "hibernar") }.getOrNull() ?: "no pude"
                notifyMoto("info", JSONObject().put("texto", txt))
            }
            "estacionar" -> runCatching { onPark?.invoke(j.optString("arg").toIntOrNull() ?: 5) }
            "autohold" -> log(AutoHold.setCal(ctx, j.optString("arg")))
            "zona" -> { videoZone(j.optString("arg")); log("zona del tablero: " + (Tablero.pinned(ctx)?.toString() ?: "automática")) }
            "video" -> { videoZone(j.optString("zona")); video((j.optString("arg").toIntOrNull() ?: 60).coerceIn(5, 90)) }
            "estado" -> notifyMoto("info", JSONObject().put("texto", status()))
            "reiniciar" -> reiniciar(j.optString("arg"), j.optLong("ts"))
            "registro" -> notifyMoto("info", JSONObject().put("texto", "Informes del Sidekick a Drive: " + uploadReports(true) + "."))
            // mensaje: sin texto lo informa; "on"/"off" lo activa o apaga; "defecto" vuelve al original; otro texto lo reemplaza
            "mensaje" -> {
                when (val a = j.optString("arg").trim()) {
                    "" -> {}
                    "on" -> messageOn = true
                    "off" -> messageOn = false
                    "defecto" -> { prefs.edit().remove("mensaje").apply(); messageOn = true; useVoice = false }
                    "voz" -> { useVoice = true; messageOn = true }
                    else -> { message = a; messageOn = true; useVoice = false }
                }
                notifyMoto("info", JSONObject().put("texto", "Mensaje a los ladrones " + (if (messageOn) "ACTIVO" else "apagado") + ": " +
                    if (useVoice) "tu grabación" else "\"$message\""))
            }
            // Sirena a todo volumen: arg = segundos (por omisión 60) u "off"
            "sirena" -> if (j.optString("arg") == "off") { Sirena.stop(); notifyMoto("info", JSONObject().put("texto", "Sirena apagada.")) }
                else { val sec = j.optString("arg").toIntOrNull() ?: 60
                    Sirena.start(ctx, sec, log)
                    notifyMoto("info", JSONObject().put("texto", "Sirena sonando a todo volumen por $sec s.")) }
            "decir" -> { warn(1); notifyMoto("info", JSONObject().put("texto", "Dije el mensaje por el parlante" + if (useVoice) " (tu grabación)." else ".")) }
            "voz" -> voicePart(j)
            else -> extra?.invoke((j.optString("t").removePrefix("cam") + " " + j.optString("arg")).trim())
                ?.let { notifyMoto("info", JSONObject().put("texto", it)) }
        }
    }

    /**
     * Reinicio a distancia (10-dic, pedido del usuario): "telefono" reinicia el G100 entero (es dueño del dispositivo);
     * cualquier otra cosa, solo la app. Antes avisa al Moto y sube su registro. La misma orden no se cumple dos veces
     * (queda guardada: al volver a prender no se repite) y una de hace más de 5 min se ignora.
     */
    private fun reiniciar(arg: String, ts: Long) {
        val sp = ctx.getSharedPreferences("reinicio", 0)
        if (ts > 0 && ts <= sp.getLong("hecho", 0L)) { log("reinicio ya hecho (orden repetida)"); return }
        if (ts > 0 && System.currentTimeMillis() - ts > 5 * 60_000L) { log("orden de reinicio vieja: se ignora"); return }
        sp.edit().putLong("hecho", if (ts > 0) ts else System.currentTimeMillis()).commit()
        val tel = arg.startsWith("tel")
        val owner = Kiosk.isOwner(ctx)
        val que = if (tel && owner) "el teléfono" else "la app"
        log("reinicio pedido por el Moto: $que")
        runCatching { notifyMoto("info", JSONObject().put("texto", "Sidekick: reiniciando $que" + (if (tel && !owner) " (no se puede reiniciar el teléfono: no es dueño del dispositivo)" else "") + ". Vuelve en ~${if (tel && owner) "1 min" else "10 s"}.")) }
        Thread {
            runCatching { val t = Thread { runCatching { uploadReports(true) } }; t.start(); t.join(20_000) }
            Thread.sleep(2_000)
            if (tel && owner) runCatching {
                val dpm = ctx.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                dpm.reboot(android.content.ComponentName(ctx, Admin::class.java)); return@Thread
            }
            // Solo la app: se programa abrirla en 3 s y se cierra el proceso (como pantalla de inicio, Android la vuelve a abrir igual)
            runCatching {
                val i = android.content.Intent(ctx, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                val pi = android.app.PendingIntent.getActivity(ctx, 77, i, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                ctx.getSystemService(android.app.AlarmManager::class.java).set(android.app.AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 3_000, pi)
            }
            android.os.Process.killProcess(android.os.Process.myPid())
        }.apply { name = "reinicio" }.start()
    }

    fun status(): String {
        val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val pct = b?.let { it.getIntExtra("level", 0) * 100 / maxOf(1, it.getIntExtra("scale", 100)) } ?: -1
        val plugged = (b?.getIntExtra("plugged", 0) ?: 0) != 0
        return "Batería $pct %${if (plugged) " (cargando)" else ""} · alarma ${if (detector.calibrated) "calibrada" else "SIN calibrar"}" +
            " · ${if (detector.listening) "escuchando" else "micrófono apagado"} · modo robo ${if (robbery) "ACTIVO" else "apagado"}" +
            " · mensaje a ladrones ${if (messageOn) "activo" else "apagado"}" +
            // 10-dic: diagnóstico del enlace con el Moto y de lo que ve en el tablero
            " · enlace en vivo: " + (live?.diag() ?: "apagado") + " · Bluetooth ${if (ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled == true) "encendido" else "APAGADO"}" +
            " · tablero: banderas ${Vision.flags} (16 lo ve, 32 lee, 64 anda)" +
            (sondaTexto?.let { " · sonda CAN: " + runCatching { it() }.getOrDefault("?") } ?: "")
    }
    /** Resumen de la sonda CAN para "estado" (22-dic). */
    @Volatile var sondaTexto: (() -> String)? = null
    /** Mensaje al Moto con su cola (22-dic: resumen de carga de la sonda). */
    fun toMoto(type: String, fields: JSONObject) { notifyMoto(type, fields) }

    // ---------- Modo robo ----------
    private var robberyThread: Thread? = null

    private fun startRobbery() {
        robbery = true; prefs.edit().putBoolean("robo", true).apply()
        if (robberyThread?.isAlive == true) return
        notifyMoto("info", JSONObject().put("texto", "Modo robo activado: ubicación y fotos cada 3 minutos."))
        robberyThread = Thread {
            while (robbery) {
                runCatching { evidence("Modo robo", withAudio = false) }.onFailure { log("modo robo: $it") }
                repeat(180) { if (robbery) Thread.sleep(1_000) }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun stopRobbery() {
        robbery = false; prefs.edit().putBoolean("robo", false).apply()
        notifyMoto("info", JSONObject().put("texto", "Modo robo desactivado."))
    }

    /** Ubicación + fotos de ambas cámaras (+ audio), subidas a Drive; un aviso con todo. */
    private fun evidence(title: String, withAudio: Boolean, photos: Boolean = true) {
        val stamp = fmt.format(Date())
        val links = mutableListOf<String>()
        val loc = location()
        if (photos) {
            backPhoto()?.let { upload("trasera_$stamp.jpg", "image/jpeg", it) }?.let { links += "Trasera: $it" }
            frontPhoto()?.let { upload("delantera_$stamp.jpg", "image/jpeg", it) }?.let { links += "Delantera: $it" }
        }
        detector.lastClip?.let { c -> detector.lastClip = null; upload("match_$stamp.wav", "audio/wav", c)?.let { links += "Sonido que hizo match: $it" } }
        if (withAudio) recordAudio(30_000)?.let { upload("audio_$stamp.m4a", "audio/mp4", it) }?.let { links += "Audio: $it" }
        val f = (loc?.let { locFields(it) } ?: JSONObject())
            .put("texto", title + (if (loc == null) " (sin ubicación)" else "") + if (links.isEmpty()) "" else "\n" + links.joinToString("\n"))
        links.firstOrNull()?.substringAfter(": ")?.let { f.put("url", it) }
        notifyMoto("info", f)
    }

    /**
     * Video del tablero (4-dic, como lo pidió el usuario): fotos completas seguidas, sin recortar, guardadas en el
     * Sidekick ($X/videos/<hora>/) para bajarlas por USB o Wi-Fi y procesarlas una vez en el PC. Antes de avisar
     * "listo" la luz y el foco se ajustan sobre la zona del tablero (la fija), con el auto encendido; después el usuario
     * lo apaga, lo prende (testigos de la autoprueba) y lo apaga otra vez (animación de apagado).
     */
    private fun video(sec: Int) {
        val stamp = fmt.format(Date())
        val dir = File(ctx.getExternalFilesDir(null), "videos/$stamp").apply { mkdirs() }
        notifyMoto("info", JSONObject().put("texto", "Video del tablero: ajustando luz y foco con el auto encendido…"))
        val zone = Tablero.saved(ctx)
        zone?.let { z -> runCatching { meter?.invoke(z) } }
        val prep = System.currentTimeMillis(); var prev = -1; var mean = -1
        while (System.currentTimeMillis() - prep < 15_000L) {
            val jpg = backPhoto() ?: break
            mean = brightness(jpg, zone)
            if (prev >= 0 && kotlin.math.abs(mean - prev) < 4 && System.currentTimeMillis() - prep > 3_000L) break
            prev = mean
        }
        val foco = runCatching { focus?.invoke(true) }.getOrNull() ?: "foco automático"
        log("video: luz $mean en el tablero, $foco")
        if (mean < 10) {
            runCatching { focus?.invoke(false) }; dir.delete()
            notifyMoto("info", JSONObject().put("texto", "No grabé el video: la cámara ve todo negro. ¿Está tapada o fuera del soporte?"))
            return
        }
        notifyMoto("info", JSONObject().put("texto", "✅ Listo, grabando $sec s: apaga el auto, préndelo y apágalo otra vez"))
        val t0 = System.currentTimeMillis(); var n = 0; var bytes = 0L
        while (System.currentTimeMillis() - t0 < sec * 1000L && dir.usableSpace > 1_000_000_000L) {
            val jpg = backPhoto() ?: break
            File(dir, "f_%05d.jpg".format(System.currentTimeMillis() - t0)).writeBytes(jpg); n++; bytes += jpg.size
        }
        runCatching { focus?.invoke(false) }
        val secs = (System.currentTimeMillis() - t0) / 1000
        log("video: $n fotos completas en $secs s (${bytes / 1_000_000} MB) en videos/$stamp")
        notifyMoto("info", JSONObject().put("texto", "Video del tablero listo: $n fotos en $secs s, guardadas en el Sidekick (videos/$stamp)"))
    }

    /**
     * Consola remota (4-dic, en vez de Bugjaeger): un comando de shell, como la app (con sus archivos en $F y $X), a
     * lo más 60 s. La salida va a Drive ("Sidekick consola/consola_<id>.txt") y, si no hay internet, al Moto por
     * Bluetooth para que él la suba. La manda el PC (tools/consola_g100.py), directo o a través del Moto.
     */
    private fun consola(cmd: String, id: String) = Thread {
        if (cmd.isBlank() || !id.matches(Regex("[A-Za-z0-9_-]{4,40}"))) return@Thread
        log("consola [$id]: $cmd")
        val t0 = System.currentTimeMillis()
        val out = StringBuilder()
        val code = try {
            val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).directory(ctx.filesDir).apply {
                environment()["F"] = ctx.filesDir.path
                environment()["X"] = ctx.getExternalFilesDir(null)?.path ?: ""
            }.start()
            val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { if (out.length < 400_000) out.append(it).append('\n') } } }.apply { start() }
            val done = p.waitFor(60, TimeUnit.SECONDS)
            if (!done) { p.destroyForcibly(); out.append("[cortado a los 60 s]\n") }
            reader.join(2_000)
            if (done) p.exitValue() else -1
        } catch (e: Exception) { out.append("error: $e\n"); -2 }
        val text = "$ $cmd\n$out[código $code · ${(System.currentTimeMillis() - t0) / 1000} s · Sidekick ${BuildConfig.VERSION_NAME}]\n"
        val url = upload("consola_$id.txt", "text/plain", text.toByteArray(), "Sidekick consola")
        if (url == null) notifyMoto("consola", JSONObject().put("id", id).put("texto", if (live?.connected == true) text.take(60_000) else text.take(3_000)))
    }.start()

    /** Brillo promedio (0..255) de una foto (o de la [zone] si se da), en miniatura. */
    private fun brightness(jpg: ByteArray, zone: android.graphics.RectF? = null): Int {
        val full = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = 16 }) ?: return -1
        val bmp = zone?.let { z -> runCatching { android.graphics.Bitmap.createBitmap(full, (z.left * full.width).toInt(), (z.top * full.height).toInt(),
            (z.width() * full.width).toInt().coerceAtLeast(1), (z.height() * full.height).toInt().coerceAtLeast(1)) }.getOrNull() } ?: full
        var sum = 0L; val px = IntArray(bmp.width * bmp.height); bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        for (c in px) sum += ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
        if (bmp !== full) bmp.recycle(); full.recycle(); return (sum / px.size.coerceAtLeast(1)).toInt()
    }

    /** zona=l,t,r,b (fracciones del cuadro) fija la zona del tablero desde el PC; zona=no la borra (video completo). */
    private fun videoZone(z: String) {
        val v = z.split(',').mapNotNull { it.toFloatOrNull() }
        if (v.size == 4 && v[0] < v[2] && v[1] < v[3]) android.graphics.RectF(v[0], v[1], v[2], v[3]).let { Tablero.pin(ctx, it); Encuadre.force(ctx, it) }
        else if (z == "no") { Tablero.pin(ctx, null); Tablero.lastGood = null; ctx.getSharedPreferences("camara", 0).edit().remove("zona_tablero").apply() }
    }

    private fun locFields(l: Location) = JSONObject().put("lat", l.latitude).put("lon", l.longitude).put("precision_m", l.accuracy.toInt())

    @SuppressLint("MissingPermission")
    private fun location(): Location? {
        val lm = ctx.getSystemService(LocationManager::class.java)
        val got = ArrayBlockingQueue<Location>(1)
        val looper = HandlerThread("gps").apply { start() }.looper
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) runCatching {
            @Suppress("DEPRECATION")
            lm.requestSingleUpdate(p, { got.offer(it) }, looper)
        }
        val l = got.poll(60, TimeUnit.SECONDS)
        looper.quitSafely()
        return l ?: runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
    }

    /** Foto con la cámara delantera (mira a quien maneja): suelta la trasera, saca y la devuelve. */
    @SuppressLint("MissingPermission")
    private fun frontPhoto(): ByteArray? {
        val mgr = ctx.getSystemService(CameraManager::class.java)
        val id = mgr.cameraIdList.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT } ?: return null
        releaseBack(true)
        Thread.sleep(700)
        val h = Handler(HandlerThread("delantera").apply { start() }.looper)
        val got = ArrayBlockingQueue<ByteArray>(1)
        var dev: CameraDevice? = null
        try {
            val size = mgr.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                .getOutputSizes(ImageFormat.JPEG).maxBy { it.width * it.height }
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
            reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.use { val b = it.planes[0].buffer; got.offer(ByteArray(b.remaining()).also { a -> b.get(a) }) } }, h)
            val dummy = Surface(SurfaceTexture(0).apply { setDefaultBufferSize(640, 480) })
            val opened = ArrayBlockingQueue<CameraDevice>(1)
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { opened.offer(d) }
                override fun onDisconnected(d: CameraDevice) { d.close() }
                override fun onError(d: CameraDevice, e: Int) { d.close() }
            }, h)
            dev = opened.poll(5, TimeUnit.SECONDS) ?: return null
            val ready = ArrayBlockingQueue<CameraCaptureSession>(1)
            @Suppress("DEPRECATION")
            dev.createCaptureSession(listOf(dummy, reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { ready.offer(s) }
                override fun onConfigureFailed(s: CameraCaptureSession) {}
            }, h)
            val s = ready.poll(5, TimeUnit.SECONDS) ?: return null
            // Un segundo de vista previa para que la exposición se acomode
            s.setRepeatingRequest(dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(dummy) }.build(), null, h)
            Thread.sleep(1_200)
            s.capture(dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface); set(CaptureRequest.JPEG_QUALITY, 85.toByte())
            }.build(), null, h)
            return got.poll(6, TimeUnit.SECONDS)
        } catch (e: Exception) {
            log("cámara delantera: $e"); return null
        } finally {
            runCatching { dev?.close() }
            h.looper.quitSafely()
            Thread.sleep(300)
            releaseBack(false)
        }
    }

    private fun recordAudio(ms: Long): ByteArray? {
        val f = File(ctx.cacheDir, "audio.m4a")
        detector.pause(true); Thread.sleep(600)
        return try {
            @Suppress("DEPRECATION")
            val r = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC); setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC); setAudioEncodingBitRate(64_000); setAudioSamplingRate(22_050)
                setOutputFile(f.path); prepare(); start()
            }
            Thread.sleep(ms); r.stop(); r.release()
            f.readBytes()
        } catch (e: Exception) { log("audio: $e"); null }
        finally { detector.pause(false); f.delete() }
    }

    /** Sube un archivo a Drive (carpeta "Auto vigilancia") por el web app; devuelve el enlace o null. */
    private fun upload(name: String, type: String, bytes: ByteArray, folder: String = "Auto vigilancia"): String? {
        if (BuildConfig.WEBAPP_URL.isEmpty()) return null
        return try {
            val body = JSONObject().put("clave", BuildConfig.WEBAPP_CLAVE).put("archivo", JSONObject()
                .put("nombre", name).put("carpeta", folder).put("tipo", type)
                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))).toString()
            var c = URL(BuildConfig.WEBAPP_URL).openConnection() as HttpURLConnection
            c.connectTimeout = 20_000; c.readTimeout = 90_000; c.instanceFollowRedirects = false
            c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
            // Apps Script responde con una redirección a la respuesta: se sigue con GET
            if (c.responseCode in 300..399) { val to = c.getHeaderField("Location"); c.disconnect(); c = URL(to).openConnection() as HttpURLConnection }
            val text = c.inputStream.bufferedReader().readText(); c.disconnect()
            JSONObject(text).optString("url").takeIf { it.isNotEmpty() }
        } catch (e: Exception) { log("subida $name: $e"); null }
    }

    companion object {
        const val CALL_AFTER_MS = 120_000L
        const val CALLS = 5
        @Volatile var instance: Guard? = null
        private val OUTBOX_LOCK = Any()
        const val DEFAULT_MSG = "Este vehículo está siendo vigilado por un sistema inteligente y tenemos fotos de sus rostros. Recomiendo desistir."
    }
}

/** Órdenes del Moto por Firebase (firmadas). */
class AyFcmService : FirebaseMessagingService() {
    override fun onMessageReceived(m: RemoteMessage) {
        val j = Fcm.unpack(m.data) ?: return
        Guard.instance?.onCommand(j)
    }
}
