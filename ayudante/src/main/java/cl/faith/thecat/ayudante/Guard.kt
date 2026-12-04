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
    val detector = AlarmDetector(ctx, log) { onAlarm() }
    private val prefs = ctx.getSharedPreferences("vigilancia", Context.MODE_PRIVATE)
    private val work = Executors.newSingleThreadExecutor()
    @Volatile var robbery = prefs.getBoolean("robo", false); private set
    @Volatile var lastSent: String = "—"; private set
    /** Recibe el estado para anunciarlo por Bluetooth (respaldo sin internet). */
    @Volatile var statusSink: ((ByteArray) -> Unit)? = null
    /** Órdenes de la cámara del tablero (verboso, camprueba, ves): las atiende la pantalla; la respuesta vuelve al Moto. */
    @Volatile var extra: ((String) -> String?)? = null
    @Volatile private var alarmAt = 0L
    private val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun start() {
        instance = this
        Fcm.init(ctx, Fcm.TOPIC_COMMANDS, log)
        detector.start()
        if (robbery) startRobbery()
        Thread { batteryWatch() }.apply { isDaemon = true; name = "bateria" }.start()
        Thread { while (true) { runCatching { if (outboxFile.exists()) flushOutbox() }; Thread.sleep(30_000) } }.apply { isDaemon = true; name = "pendientes" }.start()
        Thread { Thread.sleep(60_000); while (true) { runCatching { uploadReports(false) }; Thread.sleep(10 * 60_000L) } }.apply { isDaemon = true; name = "informes" }.start()
        // Estado en vivo al Moto por Bluetooth cada 10 s (y al tiro cuando cambia algo)
        Thread { Thread.sleep(8_000); while (true) { runCatching { live?.ensure(); publishStatus() }; Thread.sleep(10_000) } }.apply { isDaemon = true; name = "vivo" }.start()
    }

    /** Avisa al Moto cuando la batería del teléfono del auto baja de 20, 10 y 5 % sin estar cargando (una vez cada umbral). */
    private fun batteryWatch() {
        var warned = 101
        while (true) {
            runCatching {
                val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val pct = b?.let { it.getIntExtra("level", 0) * 100 / maxOf(1, it.getIntExtra("scale", 100)) } ?: 100
                val plugged = (b?.getIntExtra("plugged", 0) ?: 0) != 0
                publishStatus(pct, plugged)
                if (plugged) warned = 101
                else for (t in intArrayOf(20, 10, 5)) if (pct <= t && warned > t) {
                    warned = t
                    notifyMoto("info", JSONObject().put("texto", "Batería del teléfono del auto: $pct % y no está cargando." +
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
        // Byte 10 (3-dic): velocidad leída en el último minuto (255: no está leyendo), para la barrita del Moto
        val spd = dashSpeed?.takeIf { System.currentTimeMillis() - dashSpeedAt < 60_000L }?.coerceIn(0, 250) ?: 255
        val st = byteArrayOf(2, p.toByte(), f.toByte(), soc.toByte(), lo(dashAt), hi(dashAt),
            endSeq.toByte(), lo(endAt), hi(endAt), (tick++ and 0xFF).toByte(), spd.toByte())
        statusSink?.invoke(st)
        // El mismo estado por el enlace en vivo (Moto conectado): sin esperar el anuncio (que va cada 30 s)
        liveStatus = st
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

    @Volatile private var dashSpeed: Int? = null
    @Volatile private var dashSpeedAt = 0L
    fun noteSpeed(v: Int) { val changed = v != dashSpeed; dashSpeed = v; dashSpeedAt = System.currentTimeMillis(); if (changed) publishStatus() }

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

    private val outboxLock = Any()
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
    fun sendTripEnd() = work.execute {
        val ok = notifyMoto("fin_viaje", JSONObject().put("ts", System.currentTimeMillis()))
        log("fin del viaje al Moto (sacado del soporte)${if (ok) "" else " (falló)"}")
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
        File(ctx.getExternalFilesDir(null), "viajes").listFiles()?.sortedBy { it.name }?.takeLast(10)?.forEach { d ->
            val f = File(d, "lecturas.csv")
            if (!f.exists() || now - f.lastModified() < 5 * 60_000L) return@forEach   // viaje en curso
            val k = "informe_" + d.name
            if (prefs.getLong(k, 0L) >= f.lastModified()) return@forEach
            if (upload("sidekick-lecturas-${d.name}.csv", "text/csv", f.readBytes(), folder) != null) {
                prefs.edit().putLong(k, f.lastModified()).apply(); done += d.name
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
            "robo" -> if (j.optBoolean("on")) startRobbery() else stopRobbery()
            "fotos" -> evidence("Fotos pedidas", withAudio = false)
            "ubicacion" -> location()?.let { notifyMoto("info", locFields(it).put("texto", "Ubicación del auto")) }
                ?: notifyMoto("info", JSONObject().put("texto", "No pude obtener la ubicación (sin GPS)."))
            "audio" -> evidence("Audio pedido", withAudio = true, photos = false)
            "consola" -> consola(j.optString("arg"), j.optString("id"))
            "zona" -> { videoZone(j.optString("arg")); log("zona del tablero: " + (Tablero.pinned(ctx)?.toString() ?: "automática")) }
            "video" -> { videoZone(j.optString("zona")); video((j.optString("arg").toIntOrNull() ?: 60).coerceIn(5, 90)) }
            "estado" -> notifyMoto("info", JSONObject().put("texto", status()))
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

    fun status(): String {
        val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val pct = b?.let { it.getIntExtra("level", 0) * 100 / maxOf(1, it.getIntExtra("scale", 100)) } ?: -1
        val plugged = (b?.getIntExtra("plugged", 0) ?: 0) != 0
        return "Batería $pct %${if (plugged) " (cargando)" else ""} · alarma ${if (detector.calibrated) "calibrada" else "SIN calibrar"}" +
            " · ${if (detector.listening) "escuchando" else "micrófono apagado"} · modo robo ${if (robbery) "ACTIVO" else "apagado"}" +
            " · mensaje a ladrones ${if (messageOn) "activo" else "apagado"}"
    }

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
        if (withAudio) recordAudio(30_000)?.let { upload("audio_$stamp.m4a", "audio/mp4", it) }?.let { links += "Audio: $it" }
        val f = (loc?.let { locFields(it) } ?: JSONObject())
            .put("texto", title + (if (loc == null) " (sin ubicación)" else "") + if (links.isEmpty()) "" else "\n" + links.joinToString("\n"))
        links.firstOrNull()?.substringAfter(": ")?.let { f.put("url", it) }
        notifyMoto("info", f)
    }

    /**
     * "Video" del tablero (4-dic, pedido del usuario: para los testigos de la autoprueba al encender): fotos seguidas
     * por [sec] s, cada una recortada al tablero con margen amplio (los testigos están arriba de la pantalla), en un
     * zip a Drive. Llega al Moto el enlace.
     */
    private fun video(sec: Int) {
        val stamp = fmt.format(Date())
        // Con el auto encendido primero (pedido 4-dic): busca el tablero por su texto (velocidad, ODO, %), así no lo
        // confunde con la multimedia y la luz y el foco quedan ajustados al tablero. Recién ahí avisa "listo": el usuario
        // lo apaga, lo enciende (testigos de la autoprueba) y lo apaga otra vez (animación de apagado).
        notifyMoto("info", JSONObject().put("texto", "Video del tablero: con el auto encendido, espera que te diga que lo veo bien…"))
        val prep = System.currentTimeMillis(); var mean = -1; var found: android.graphics.RectF? = null
        while (System.currentTimeMillis() - prep < 90_000L && found == null) {
            val jpg = backPhoto() ?: break
            mean = brightness(jpg)
            Tablero.pinned(ctx)?.let { if (mean >= 10 && System.currentTimeMillis() - prep > 3_000L) found = it }
            if (found != null) break
            // Lo que vio el grabador con el auto encendido (los últimos 5 min) vale más que una lectura suelta
            if (System.currentTimeMillis() - Tablero.lastGoodAt < 5 * 60_000L) { found = Tablero.lastGood; break }
            found = runCatching { Tablero.byText(jpg)?.r }.getOrNull()?.takeIf { Tablero.plausible(it) }
        }
        log("video: tablero ${found ?: "no encontrado"}, brillo $mean")
        if (found == null) {
            notifyMoto("info", JSONObject().put("texto", if (mean < 10) "No grabé el video: la cámara ve todo negro. ¿Está tapada o fuera del soporte?"
                else "No grabé el video: no logré ver el tablero en 90 s. ¿Está encendido y la cámara en el soporte?"))
            return
        }
        Tablero.remember(ctx, found)
        notifyMoto("info", JSONObject().put("texto", "✅ Veo bien el tablero. Grabando $sec s: apaga el auto, préndelo y apágalo otra vez"))
        val bos = java.io.ByteArrayOutputStream()
        val zip = java.util.zip.ZipOutputStream(bos)
        val t0 = System.currentTimeMillis(); var n = 0
        // Zona donde se leyó el tablero (guardada); sin ella, el cuadro completo: con el auto apagado buscarla
        // eligió la multimedia (4-dic)
        val zone = Tablero.saved(ctx)
        while (System.currentTimeMillis() - t0 < sec * 1000L && bos.size() < 15_000_000) {
            val jpg = backPhoto() ?: break
            val t = System.currentTimeMillis() - t0
            val out = runCatching { videoFrame(jpg, zone) }.getOrNull() ?: continue
            zip.putNextEntry(java.util.zip.ZipEntry("cuadro_%05d.jpg".format(t))); zip.write(out); zip.closeEntry(); n++
        }
        zip.close()
        val secs = (System.currentTimeMillis() - t0) / 1000
        log("video: $n cuadros en $secs s (${bos.size() / 1024} KB)")
        val url = if (n > 0) upload("video_tablero_$stamp.zip", "application/zip", bos.toByteArray()) else null
        notifyMoto("info", JSONObject().put("texto", "Video del tablero: $n cuadros en $secs s" + (url?.let { "\nVideo: $it" } ?: " (no se pudo subir)"))
            .apply { url?.let { put("url", it) } })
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

    /** Brillo promedio (0..255) de una foto, en miniatura. */
    private fun brightness(jpg: ByteArray): Int {
        val bmp = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = 32 }) ?: return -1
        var sum = 0L; val px = IntArray(bmp.width * bmp.height); bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        for (c in px) sum += ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
        bmp.recycle(); return (sum / px.size.coerceAtLeast(1)).toInt()
    }

    /** zona=l,t,r,b (fracciones del cuadro) fija la zona del tablero desde el PC; zona=no la borra (video completo). */
    private fun videoZone(z: String) {
        val v = z.split(',').mapNotNull { it.toFloatOrNull() }
        if (v.size == 4 && v[0] < v[2] && v[1] < v[3]) Tablero.pin(ctx, android.graphics.RectF(v[0], v[1], v[2], v[3]))
        else if (z == "no") { Tablero.pin(ctx, null); Tablero.lastGood = null; ctx.getSharedPreferences("camara", 0).edit().remove("zona_tablero").apply() }
    }

    /** Un cuadro del video: el tablero con margen (o el cuadro completo), a lo más 1600 px de ancho. */
    private fun videoFrame(jpg: ByteArray, zone: android.graphics.RectF?): ByteArray? {
        val opts = android.graphics.BitmapFactory.Options()
        val bmp = if (zone != null) {
            val z = Tablero.margin(zone, 0.35f)
            val dec = android.graphics.BitmapRegionDecoder.newInstance(jpg, 0, jpg.size, false)
            val r = android.graphics.Rect((z.left * dec.width).toInt(), (z.top * dec.height).toInt(), (z.right * dec.width).toInt(), (z.bottom * dec.height).toInt())
            dec.decodeRegion(r, opts).also { dec.recycle() }
        } else android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size, opts.apply { inSampleSize = 2 })
        bmp ?: return null
        val out = if (bmp.width > 1600) android.graphics.Bitmap.createScaledBitmap(bmp, 1600, bmp.height * 1600 / bmp.width, true).also { bmp.recycle() } else bmp
        return java.io.ByteArrayOutputStream().also { out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it); out.recycle() }.toByteArray()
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
