package cl.faith.thecat.minicat

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Números con coma decimal, como en Chile ("2,0 kW"). */
fun String.fmt(vararg args: Any?) = String.format(java.util.Locale("es", "CL"), this, *args)

/** Lectura del cargador por la red local (DP de Tuya). */
data class Status(val state: String, val switchOn: Boolean, val amps: Int, val powerKw: Double, val atMs: Long) {
    val charging get() = state == "charger_charging"
    fun fresh(now: Long = System.currentTimeMillis()) = now - atMs < 120_000

    companion object {
        fun parse(json: String): Status {
            val d = JSONObject(json).let { it.optJSONObject("dps") ?: it.optJSONObject("data")?.optJSONObject("dps") ?: JSONObject() }
            return Status(d.optString("3"), d.optBoolean("18"), d.optInt("4"), d.optInt("9").toDouble(), System.currentTimeMillis())
        }
        val STATES = mapOf(
            "charger_free" to "libre (sin auto)", "charger_insert" to "auto conectado", "charger_free_fault" to "libre con falla",
            "charger_wait" to "esperando", "charger_charging" to "cargando", "charger_pause" to "en pausa",
            "charger_end" to "carga terminada", "charger_fault" to "FALLA",
        )
    }
}

/** Lo que publica The Cat Toolkit (Moto del papá) en Drive: % estimado, si carga, eficiencia… */
data class Shared(val soc: Double?, val charging: Boolean, val efficiency: Double, val fullUnverified: Boolean, val atMs: Long,
                  val exact: Boolean = false, val arrival: Int? = null, val doneMs: Long? = null,
                  /** Pausa de carga programada (en el Moto o desde aquí): hasta cuándo. */
                  val pauseUntil: Long? = null) {
    companion object {
        fun parse(json: String): Shared {
            val j = JSONObject(json)
            return Shared(if (j.isNull("soc")) null else j.optDouble("soc"), j.optBoolean("cargando"),
                j.optDouble("eficiencia", 0.9), j.optBoolean("lleno_sin_validar"), j.optLong("hora"), j.optBoolean("exacto"),
                if (j.isNull("llegada") || !j.has("llegada")) null else j.optInt("llegada"),
                j.optLong("lleno_a", 0L).takeIf { it > 0 }, j.optLong("pausa_hasta", 0L).takeIf { it > 0 })
        }
    }
}

/**
 * % del auto: parte del último % publicado por el Moto y le suma lo que el cargador entregó desde entonces
 * (amperes × 205 V × tiempo, los contadores del equipo no avanzan en vivo). Lógica pura, probada.
 */
class SocEstimator(var baseSoc: Double? = null, var baseMs: Long = 0, var kwh: Double = 0.0, var efficiency: Double = 0.9,
                   var lastPollMs: Long = 0, var lastCharging: Boolean = false, var lastAmps: Int = 0) {
    /** Llega un estado del Moto: si es más nuevo, manda (más lo cargado entre su hora y nuestra última lectura). */
    fun onShared(s: Shared) {
        if (s.soc == null || (baseSoc != null && s.atMs <= baseMs)) return
        baseSoc = s.soc; baseMs = s.atMs; efficiency = s.efficiency
        kwh = if (lastCharging && lastPollMs > s.atMs) lastAmps * VOLTS * (lastPollMs - s.atMs).coerceAtMost(5 * 60_000L) / 3_600_000_000.0 else 0.0
    }

    /** Lectura local del cargador: integra la energía mientras carga. */
    fun onStatus(st: Status) {
        val from = maxOf(lastPollMs, baseMs)
        if (lastCharging && st.charging && lastPollMs > 0 && st.atMs > from) {
            val dt = (st.atMs - from).coerceAtMost(5 * 60_000L)
            kwh += st.amps * VOLTS * dt / 3_600_000_000.0
        }
        lastPollMs = st.atMs; lastCharging = st.charging; lastAmps = st.amps
    }

    val soc: Double? get() = baseSoc?.let { (it + kwh * efficiency / BATTERY_KWH * 100).coerceAtMost(100.0) }

    companion object { const val VOLTS = 205.0; const val BATTERY_KWH = 31.4 }
}

/** Todo lo del cargador para Mini Cat: lectura cada 30 s por el Wi-Fi de la casa, % compartido, meta y avisos. */
object Mini {
    private const val TAG = "MiniCat"
    const val MOTO_PORT = 47622
    private val exec = Executors.newSingleThreadScheduledExecutor()
    @Volatile var last: Status? = null; private set
    @Volatile var shared: Shared? = null; private set
    @Volatile var error: String? = null; private set
    /** Por qué no llega el % del Moto (sin internet, enlace malo, clave distinta…); null si llegó bien. */
    @Volatile var sharedError: String? = null; private set
    val estimator = SocEstimator()
    var listener: (() -> Unit)? = null
    var serviceListener: (() -> Unit)? = null
    /** Aviso para el usuario (título, texto): lo muestra el servicio. */
    var onEvent: ((String, String) -> Unit)? = null
    private var started = false
    private var failures = 0
    private var lastSharedFetch = 0L
    private var stoppedByMeMs = 0L
    private var lostNotified = false

    private fun prefs(c: Context) = c.getSharedPreferences("mini", Context.MODE_PRIVATE)
    fun target(c: Context) = prefs(c).getInt("meta", 0)
    fun setTarget(c: Context, v: Int) = prefs(c).edit().putInt("meta", v).apply()
    fun sharedId(c: Context) = prefs(c).getString("shared_id", null) ?: BuildConfig.SHARED_ID.ifEmpty { null }
    fun setSharedLink(c: Context, link: String): Boolean {
        val id = Regex("/d/([A-Za-z0-9_-]{20,})").find(link)?.groupValues?.get(1)
            ?: Regex("id=([A-Za-z0-9_-]{20,})").find(link)?.groupValues?.get(1)
            ?: link.trim().takeIf { it.matches(Regex("[A-Za-z0-9_-]{20,}")) } ?: return false
        prefs(c).edit().putString("shared_id", id).apply()
        lastSharedFetch = 0
        refreshNow(c)
        return true
    }
    private fun ip(c: Context) = prefs(c).getString("ip", null) ?: BuildConfig.CHARGER_IP
    /** Clave local del cargador: la del QR de vinculación o, en versiones compiladas con datos, la de BuildConfig. */
    fun chargerKey(c: Context) = prefs(c).getString("clave", null) ?: BuildConfig.CHARGER_KEY
    fun paired(c: Context) = chargerKey(c).isNotEmpty()
    fun carName(c: Context) = prefs(c).getString("auto", null) ?: "el auto"

    /** Datos del QR que muestra The Cat Toolkit (☰ → Vincular Mini Cat). Devuelve null si está bien, o el error. */
    fun pair(c: Context, text: String): String? {
        val j = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return "Ese código no es de The Cat Toolkit"
        if (j.optString("app") != "minicat") return "Ese código no es de The Cat Toolkit"
        val key = j.optString("clave"); val share = j.optString("cifrado")
        if (key.length != 16) return "El código no trae la clave del cargador"
        prefs(c).edit()
            .putString("clave", key).putString("ip", j.optString("ip").ifEmpty { null })
            .putString("cifrado", share.ifEmpty { null }).putString("auto", j.optString("auto").ifEmpty { null })
            .apply { j.optString("compartido").takeIf { it.length >= 20 }?.let { putString("shared_id", it) } }
            .apply()
        applyKeys(c)
        lastSharedFetch = 0; failures = 0; error = null
        refreshNow(c)
        return null
    }

    /** Clave del % compartido: la del QR o la de BuildConfig. */
    fun applyKeys(c: Context) { ShareCrypto.keyB64 = prefs(c).getString("cifrado", null) ?: BuildConfig.SHARE_KEY }
    fun soc(): Double? = estimator.soc

    /** El % es un dato (el Moto lo leyó, lo indicaste o el lleno está validado) y no se le ha sumado nada estimado: sin "≈". */
    fun exact(): Boolean {
        val s = shared ?: return false
        val b = estimator.baseSoc ?: return false
        return s.exact && s.soc != null && kotlin.math.abs(b - s.soc) < 0.5 && estimator.kwh < 0.05
    }

    /** "≈ " si el % es estimado, nada si es un dato. */
    fun approx() = if (exact()) "" else "≈ "

    fun start(c: Context) {
        if (started) return
        started = true
        val app = c.applicationContext
        applyKeys(app)
        loadEstimator(app)
        exec.scheduleWithFixedDelay({ tick(app) }, 0, 30, TimeUnit.SECONDS)
        // 11-dic: con la cocina o la secadora en uso, el cargador se revisa cada 5 s: al enchufar el auto se apaga al tiro
        exec.scheduleWithFixedDelay({
            runCatching {
                if (Enchufes.plugs.any { it.inUse } && paired(app) && onWifi(app)) {
                    poll(app)
                    if (last?.charging == true) { plugs(app); listener?.invoke(); serviceListener?.invoke() }
                }
            }.onFailure { Log.w(TAG, "enchufes rápido", it) }
        }, 5, 5, TimeUnit.SECONDS)
    }

    fun refreshNow(c: Context) = exec.execute { tick(c.applicationContext) }

    private fun tick(c: Context) {
        runCatching { fetchShared(c) }.onFailure {
            Log.w(TAG, "compartido", it)
            sharedError = if (it is javax.crypto.AEADBadTagException || it is IllegalArgumentException)
                "no se pudo descifrar el % (¿app de otra versión?)" else "no se pudo leer el % del teléfono principal"
        }
        runCatching { poll(c) }.onFailure { Log.w(TAG, "cargador", it) }
        runCatching { checkPause(c) }.onFailure { Log.w(TAG, "pausa", it) }
        runCatching { plugs(c) }.onFailure { Log.w(TAG, "enchufes", it) }
        runCatching { Update.check(c) }.onFailure { Log.w(TAG, "versión", it) }
        runCatching { presencia(c) }.onFailure { Log.w(TAG, "presencia", it) }
        saveEstimator(c)
        listener?.invoke(); serviceListener?.invoke()
    }

    /**
     * Presencia para la vigilancia de la casa (17-dic, pedido del usuario: que no vigile si hay alguien con Mini Cat en
     * casa). Cada 2 min, en el wifi, un latido firmado al puerto 8090 de toda la red ("presente" + nombre); el teléfono de
     * la casa (casa/vigilancia.py) lo recibe y además le hace ping a esa IP si los latidos se cortan (teléfono dormido).
     */
    @Volatile private var ultimaPresencia = 0L
    private fun presencia(c: Context) {
        val now = System.currentTimeMillis()
        if (now - ultimaPresencia < 115_000 || !onWifi(c)) return
        ultimaPresencia = now
        val m = org.json.JSONObject().put("t", "presente").put("ts", now).put("quien", Trips.driver(c) ?: "").toString()
        val body = org.json.JSONObject().put("m", m).put("s", ShareCrypto.sign(m)).toString().toByteArray()
        val base = localAddress(c) ?: return
        DatagramSocket().use { s ->
            for (i in 1..254) {
                val ip = InetAddress.getByAddress(byteArrayOf(base[0], base[1], base[2], i.toByte()))
                runCatching { s.send(DatagramPacket(body, body.size, ip, 8090)) }
            }
        }
    }

    fun onWifi(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    // ------------------------------------------------------------ cargador

    private fun poll(c: Context) {
        if (!paired(c)) { error = "falta vincular con el teléfono principal"; return }
        if (!onWifi(c)) { error = "fuera del Wi-Fi de la casa"; checkLost(c); return }
        val st = try {
            Status.parse(TuyaLocal(ip(c), chargerKey(c)).use { it.connect().status() })
        } catch (e: Exception) {
            failures++
            error = "el cargador no responde"
            if (failures % 4 == 3) rediscover(c)
            checkLost(c)
            return
        }
        failures = 0; error = null; lostNotified = false
        // Se ve el cargador = está en la casa: si recién terminó un viaje, se manda al Moto
        runCatching { Trips.onChargerSeen(c, st.atMs); Trips.resend(c) }
        val prev = last
        estimator.onStatus(st)
        last = st
        events(c, prev, st)
        checkTarget(c, st)
    }

    /** Cuándo empezó la carga en curso y si ya se avisó (solo se avisa si dura al menos [MIN_CHARGE_MS]). */
    private var chargeStartMs = 0L
    private var startNotified = false
    const val MIN_CHARGE_MS = 2 * 60_000L

    /**
     * Avisos: empezó a cargar / se detuvo (por la meta, porque se llenó o por otro motivo). Como en The Cat Toolkit,
     * una carga de menos de 2 minutos no cuenta: no avisa que empezó ni que se detuvo.
     */
    private fun events(c: Context, prev: Status?, st: Status) {
        val now = System.currentTimeMillis()
        if (st.charging && chargeStartMs == 0L) { chargeStartMs = now; startNotified = false }
        if (st.charging && !startNotified && now - chargeStartMs >= MIN_CHARGE_MS) {
            startNotified = true
            onEvent?.invoke("Empezó la carga", "Cargando %.1f kW · %d A".fmt(st.powerKw, st.amps) + socText())
        }
        if (!st.charging && st.state != "charger_pause" && prev?.charging != true) chargeStartMs = 0L
        if (prev == null || !prev.fresh(st.atMs)) return
        if (prev.charging && !st.charging && st.state != "charger_pause") {
            val short = now - chargeStartMs < MIN_CHARGE_MS
            chargeStartMs = 0L
            when {
                short -> {}                                // duró menos de 2 min: no se avisa nada
                now - stoppedByMeMs < 5 * 60_000L -> {}   // ya se avisó al detenerla
                st.state == "charger_end" -> onEvent?.invoke("La carga terminó", "El cargador cortó la carga" + socText() +
                    ". Si el auto se llenó, el teléfono principal lo confirma.")
                else -> onEvent?.invoke("Se detuvo la carga", "Cargador: " + (Status.STATES[st.state] ?: st.state) + socText())
            }
        }
    }

    private fun socText() = soc()?.let { " · auto ${approx()}%.0f %%".fmt(it) } ?: ""

    /** Estaba cargando y el cargador dejó de responder 5 min (¿saltó el automático?). */
    private fun checkLost(c: Context) {
        val st = last ?: return
        if (st.charging && !lostNotified && System.currentTimeMillis() - st.atMs > 5 * 60_000L && onWifi(c)) {
            lostNotified = true
            onEvent?.invoke("Sin conexión con el cargador", "Estaba cargando y dejó de responder hace 5 min. ¿Saltó el automático?")
        }
    }

    private fun checkTarget(c: Context, st: Status) {
        val t = target(c)
        val s = soc() ?: return
        if (t !in 1..99 || !st.charging || s < t) return
        command(c, false) { err ->
            if (err == null) onEvent?.invoke("Meta alcanzada", "Detuve la carga: el auto llegó a ≈ %.0f %%".fmt(s))
        }
    }

    /** Enchufes medidores: detiene la carga mientras la secadora o la cocina están en uso ([Enchufes]). */
    private fun plugs(c: Context) {
        if (!paired(c) || !onWifi(c)) return
        fun set(on: Boolean): String? {
            val err = runCatching { TuyaLocal(ip(c), chargerKey(c)).use { it.connect().set(18, if (on) "true" else "false") }; null }
                .getOrElse { it.message ?: "error" }
            if (err == null && !on) { stoppedByMeMs = System.currentTimeMillis(); announceStop(c, stoppedByMeMs) }
            if (err == null) runCatching { poll(c) }
            return err
        }
        Enchufes.tick(c, last?.takeIf { it.fresh() }, { key -> scanFor(c, key) }, { set(false) }, { set(true) },
            { log(c, it) }, { t, x -> onEvent?.invoke(t, x) })
    }

    /** Encender o apagar el cargador (DP 18). Al apagar se avisa al Moto para que no lo tome como "auto lleno". */
    fun command(c: Context, on: Boolean, done: (String?) -> Unit) = exec.execute {
        val app = c.applicationContext
        val err = runCatching {
            TuyaLocal(ip(app), chargerKey(app)).use { it.connect().set(18, if (on) "true" else "false") }; null
        }.getOrElse { it.message ?: "error" }
        if (err == null && !on) { stoppedByMeMs = System.currentTimeMillis(); announceStop(app, stoppedByMeMs) }
        runCatching { poll(app) }
        done(err)
        listener?.invoke(); serviceListener?.invoke()
    }

    // ------------------------------------------------------------ corriente y pausas (4-dic, como en el Toolkit)

    /** Escalones que acepta el cargador; sobre [SAFE_AMPS] se pide confirmar (el automático de la casa corta). */
    val AMP_STEPS = listOf(6, 8, 10, 13, 16)
    const val SAFE_AMPS = 10

    /** Corriente del cargador (DP 4). */
    fun setAmps(c: Context, amps: Int, done: (String?) -> Unit) = exec.execute {
        val app = c.applicationContext
        val err = runCatching { TuyaLocal(ip(app), chargerKey(app)).use { it.connect().set(4, "$amps") }; null }.getOrElse { it.message ?: "error" }
        runCatching { poll(app) }
        done(err)
        listener?.invoke(); serviceListener?.invoke()
    }

    /** Hasta cuándo está en pausa la carga: la de este teléfono o la que publica el Moto. */
    fun pauseUntil(c: Context): Long? {
        val now = System.currentTimeMillis()
        return prefs(c).getLong("pausa_hasta", 0L).takeIf { it > now } ?: shared?.pauseUntil?.takeIf { it > now }
    }

    /** Detiene ahora y reanuda sola en [minutes]; se avisa al Moto ("minicat-pausa <hasta> <hora> <firma>"). */
    fun pause(c: Context, minutes: Int, done: (String?) -> Unit) {
        val app = c.applicationContext
        command(app, false) { err ->
            if (err == null) {
                val until = System.currentTimeMillis() + minutes * 60_000L
                prefs(app).edit().putLong("pausa_hasta", until).apply()
                announcePause(app, until)
            }
            done(err)
        }
    }

    /** Sin pausa (al encender o apagar a mano, o con "Reanudar ahora"). */
    fun cancelPause(c: Context) {
        val app = c.applicationContext
        val mine = prefs(app).getLong("pausa_hasta", 0L) > 0
        prefs(app).edit().remove("pausa_hasta").apply()
        if (mine || pauseUntil(app) != null) announcePause(app, 0L)
    }

    private fun announcePause(c: Context, until: Long) {
        val body = "minicat-pausa $until ${System.currentTimeMillis()}"
        broadcast(c, body + " " + ShareCrypto.sign(body))
    }

    /** Se acabó la pausa puesta aquí: encender (el Moto también lo hace, por si este teléfono no está). */
    private fun checkPause(c: Context) {
        val until = prefs(c).getLong("pausa_hasta", 0L)
        if (until <= 0 || System.currentTimeMillis() < until || !onWifi(c)) return
        val err = runCatching { TuyaLocal(ip(c), chargerKey(c)).use { it.connect().set(18, "true") }; null }.getOrElse { it.message ?: "error" }
        if (err == null) { prefs(c).edit().remove("pausa_hasta").apply(); runCatching { poll(c) } }
    }

    /**
     * El % que marca el tablero AHORA (pedido del usuario, 30-nov): se usa al tiro aquí y se manda al Moto
     * ("minicat-soc <%> <hora> <firma>"), que lo toma como lectura (si ya estaba cargando, la llegada la calcula hacia
     * atrás con lo cargado) y lo vuelve a publicar para todos.
     */
    fun setSoc(c: Context, soc: Int) {
        val t = System.currentTimeMillis()
        estimator.baseSoc = soc.toDouble(); estimator.baseMs = t; estimator.kwh = 0.0
        saveEstimator(c.applicationContext)
        val body = "minicat-soc $soc $t"
        broadcast(c.applicationContext, body + " " + ShareCrypto.sign(body))
        listener?.invoke(); serviceListener?.invoke()
    }

    /** Un mensaje por UDP a toda la red de la casa, dos veces (el router no deja pasar broadcasts). */
    fun broadcastToMoto(c: Context, text: String) = broadcast(c, text)

    /** Registro corto para la pantalla (los últimos avisos de Mini Cat). */
    fun log(c: Context, msg: String) {
        val p = prefs(c)
        val t = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date())
        p.edit().putString("registro", ("$t  $msg\n" + p.getString("registro", "")!!).lines().take(20).joinToString("\n")).apply()
    }

    private fun broadcast(c: Context, text: String) = Thread {
        runCatching {
            val base = localAddress(c) ?: return@Thread
            val msg = text.toByteArray()
            DatagramSocket().use { s ->
                repeat(2) {
                    for (i in 1..254) {
                        val ip = InetAddress.getByAddress(byteArrayOf(base[0], base[1], base[2], i.toByte()))
                        runCatching { s.send(DatagramPacket(msg, msg.size, ip, MOTO_PORT)) }
                    }
                    Thread.sleep(500)
                }
            }
        }
    }.start()

    /** "minicat-stop <hora>" por UDP a toda la red de la casa (el router no deja pasar broadcasts). */
    private fun announceStop(c: Context, t: Long) = Thread {
        runCatching {
            val base = localAddress(c) ?: return@Thread
            val msg = "minicat-stop $t".toByteArray()
            DatagramSocket().use { s ->
                repeat(2) {
                    for (i in 1..254) {
                        val ip = InetAddress.getByAddress(byteArrayOf(base[0], base[1], base[2], i.toByte()))
                        runCatching { s.send(DatagramPacket(msg, msg.size, ip, MOTO_PORT)) }
                    }
                    Thread.sleep(500)
                }
            }
        }
    }.start()

    private fun localAddress(c: Context): ByteArray? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        return cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.firstOrNull { it.address is Inet4Address }?.address?.address
    }

    /** ¿Cambió la IP del cargador? Se busca en la red de la casa. */
    private fun rediscover(c: Context) {
        scanFor(c, BuildConfig.CHARGER_KEY)?.let { prefs(c).edit().putString("ip", it).apply() }
    }

    /** El equipo Tuya de la red de la casa que responde con esa clave local (~10 s). */
    private fun scanFor(c: Context, key: String): String? {
        val base = localAddress(c) ?: return null
        val pool = Executors.newFixedThreadPool(24)
        val found = (1..254).map { i ->
            val ip = "%d.%d.%d.%d".fmt(base[0].toInt() and 255, base[1].toInt() and 255, base[2].toInt() and 255, i)
            pool.submit<String?> {
                runCatching {
                    Socket().use { it.connect(InetSocketAddress(ip, 6668), 400) }
                    TuyaLocal(ip, key).use { t -> t.connect().status() }
                    ip
                }.getOrNull()
            }
        }.firstNotNullOfOrNull { runCatching { it.get() }.getOrNull() }
        pool.shutdownNow()
        return found
    }

    // ------------------------------------------------------------ % compartido por el Moto

    private fun fetchShared(c: Context) {
        val id = sharedId(c) ?: return
        val now = System.currentTimeMillis()
        if (now - lastSharedFetch < 60_000L) return
        lastSharedFetch = now
        val conn = URL("https://drive.google.com/uc?export=download&id=$id").openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000; conn.readTimeout = 10_000
        conn.instanceFollowRedirects = true
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val plain = ShareCrypto.decrypt(text)
        val s = Shared.parse(plain)
        shared = s
        sharedError = null
        estimator.onShared(s)
        Enchufes.onShared(c, JSONObject(plain).optJSONArray("enchufes"))
    }

    private fun loadEstimator(c: Context) = prefs(c).let { p ->
        if (p.contains("base_soc")) estimator.baseSoc = p.getFloat("base_soc", 0f).toDouble()
        estimator.baseMs = p.getLong("base_ms", 0L)
        estimator.kwh = p.getFloat("kwh", 0f).toDouble()
        estimator.efficiency = p.getFloat("eff", 0.9f).toDouble()
    }

    private fun saveEstimator(c: Context) = prefs(c).edit().apply {
        estimator.baseSoc?.let { putFloat("base_soc", it.toFloat()) }
        putLong("base_ms", estimator.baseMs).putFloat("kwh", estimator.kwh.toFloat()).putFloat("eff", estimator.efficiency.toFloat())
    }.apply()

    /** Minutos para llegar a la meta (o 100 %) con la potencia actual; null si no carga. En pausa: a la corriente fijada. */
    private fun etaMin(c: Context): Int? {
        val s = soc() ?: return null
        val goal = goal(c)
        if (s >= goal) return null
        val kw = if (pauseUntil(c) != null) (last?.amps?.takeIf { it > 0 } ?: SAFE_AMPS) * SocEstimator.VOLTS / 1000
            else last?.takeIf { it.fresh() && it.charging }?.powerKw ?: return null
        if (kw <= 0.3) return null
        return ((goal - s) / 100 * SocEstimator.BATTERY_KWH / estimator.efficiency / kw * 60).toInt()
    }

    /** Cuándo estará llena (o en la meta): en pausa, desde que se reanuda. */
    private fun fullAtMs(c: Context): Long? = etaMin(c)?.let { (pauseUntil(c) ?: System.currentTimeMillis()) + it * 60_000L }

    fun goal(c: Context) = target(c).takeIf { it in 1..99 } ?: 100

    /** Tiempo para llegar a la meta (o 100 %): "8:35 → 🔋" (o "→ 80 %"); null si no carga. */
    fun eta(c: Context): String? = etaMin(c)?.let { min ->
        val p = pauseUntil(c)?.let { "⏸ hasta las " + java.text.SimpleDateFormat("HH:mm", java.util.Locale("es", "CL")).format(java.util.Date(it)) + " · luego " } ?: ""
        p + "%d:%02d → ".format(min / 60, min % 60) + (if (goal(c) >= 100) "🔋" else "${goal(c)} %")
    }

    /** Hora a la que estará llena (o en la meta), "07:10", para la pilita de la pila. */
    fun fullAt(c: Context): String? = (fullAtMs(c) ?: doneAt())?.let {
        java.text.SimpleDateFormat("HH:mm", java.util.Locale("es", "CL")).format(java.util.Date(it))
    }

    /** Ya se llenó: a qué hora (lo publica el Moto mientras siga lleno y sin moverse), para la pilita verde (4-dic). */
    private fun doneAt(): Long? = shared?.doneMs?.takeIf { (soc() ?: 0.0) >= 99 }

    /** El % con que llegó el auto (lo publica el Moto), si desde entonces se cargó algo: la pila va en dos tonos. */
    fun chargeBase(): Double? {
        val a = shared?.arrival ?: return null
        val s = soc() ?: return null
        return a.toDouble().takeIf { s >= a + 1 }
    }

    /** Pone en la pila lo de la carga: lo que tenía, kWh y hora de llenado (3-dic, igual que en el Toolkit). */
    fun decorate(c: Context, v: BatteryView) {
        v.base = chargeBase()
        v.kwhPerPct = SocEstimator.BATTERY_KWH / 100
        v.fullAt = fullAt(c); v.fullAtPct = goal(c)
        v.pauseUntil = pauseUntil(c)
    }
}
