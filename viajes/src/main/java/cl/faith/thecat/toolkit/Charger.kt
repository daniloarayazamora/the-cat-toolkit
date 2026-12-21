package cl.faith.thecat.toolkit

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Estado leído del cargador. */
data class ChargerStatus(
    val state: String, val switchOn: Boolean, val amps: Int, val powerKw: Double,
    val sessionKwh: Double, val totalKwh: Double, val tempC: Int, val mode: String, val atMs: Long,
    /** Dato que llegó por la nube de Tuya (no por el Wi-Fi local): se consulta con menos frecuencia. */
    val cloud: Boolean = false,
) {
    val charging get() = state == "charger_charging"
    /** Dato reciente: local < 2 min; por la nube < 2 min cargando, < 6 min si no (se consulta más espaciado). */
    fun fresh(now: Long = System.currentTimeMillis()) = now - atMs < if (cloud && !charging) 360_000 else 120_000

    companion object {
        fun parse(json: String, cloud: Boolean = false): ChargerStatus {
            val d = JSONObject(json).let { it.optJSONObject("dps") ?: it.optJSONObject("data")?.optJSONObject("dps") ?: JSONObject() }
            return ChargerStatus(
                state = d.optString("3"), switchOn = d.optBoolean("18"), amps = d.optInt("4"),
                powerKw = d.optInt("9").toDouble() /* kW enteros en este equipo */, sessionKwh = d.optInt("25") / 100.0, totalKwh = d.optInt("1") / 100.0,
                tempC = d.optInt("24"), mode = d.optString("14"), atMs = System.currentTimeMillis(), cloud = cloud,
            )
        }

        val STATES = mapOf(
            "charger_free" to "libre (sin auto)", "charger_insert" to "auto conectado", "charger_free_fault" to "libre con falla",
            "charger_wait" to "esperando", "charger_charging" to "cargando", "charger_pause" to "en pausa",
            "charger_end" to "carga terminada", "charger_fault" to "FALLA",
        )
    }
}

/**
 * Lógica del cargador en el celular: lectura periódica por la red local, % estimado del auto,
 * detener al llegar a un % objetivo y aprendizaje de la eficiencia de carga.
 *
 * % estimado = % al llegar (lo envía The Cat eye for ABRP) + kWh entregados desde la llegada × eficiencia / 31,4 kWh.
 * La eficiencia (pérdidas entre el cargador y la batería) se ajusta sola: al volver a manejar,
 * The Cat eye for ABRP lee el % real y se compara con lo estimado.
 */
object Charger {
    /** Capacidad de la batería (kWh): la pone [Config.apply] según el auto configurado. */
    @Volatile var BATTERY_KWH = 31.4
    /** Una lectura del % de hace menos de esto vale como % de llegada del viaje que termina. */
    const val RECENT_READING_MS = 20 * 60_000L
    const val VOLTS_UNDER_LOAD = 205.0
    private const val TAG = "Viajes"
    private val exec = Executors.newSingleThreadScheduledExecutor()

    @Volatile var last: ChargerStatus? = null; private set
    @Volatile var lastError: String? = null; private set
    @Volatile var estimatedSoc: Double? = null; private set
    var listener: (() -> Unit)? = null
    /** Aviso para el servicio (notificación de carga y widget); independiente del de la pantalla. */
    @Volatile var serviceListener: (() -> Unit)? = null
    private fun notifyListeners() { listener?.invoke(); serviceListener?.invoke() }
    /** Avisos para el usuario (protección actuó, falla del cargador…), los muestra el servicio. */
    var onAlert: ((String, String) -> Unit)? = null
    @Volatile var phase: PhaseA? = null; private set
    private var lastPollMs = 0L
    @Volatile private var liveThread: Thread? = null
    private var lastFault = 0
    private var started = false
    private var failures = 0
    private val fullDetector = FullChargeDetector()
    private val fullVerifier = FullChargeVerifier()
    /** El auto terminó de cargar porque se llenó (lo muestra el servicio). */
    var onFull: (() -> Unit)? = null

    private fun prefs(c: Context) = c.getSharedPreferences("cargador", Context.MODE_PRIVATE)
    fun configured(c: Context) = prefs(c).getString("key", null) != null
    fun target(c: Context) = prefs(c).getInt("target", 0)
    fun setTarget(c: Context, v: Int) = prefs(c).edit().putInt("target", v).apply()
    /** Sobre esta corriente la app pide confirmación: la instalación de la casa corta con 10 A continuos. */
    fun safeAmps(c: Context) = prefs(c).getInt("max_amps", 10)
    /** Corrientes que el cargador acepta (probado en el equipo: los valores intermedios los baja al escalón anterior). */
    val AMP_STEPS = listOf(6, 8, 10, 13, 16)
    fun efficiency(c: Context) = prefs(c).getFloat("eff", 0.90f).toDouble()

    /** Arranca la lectura periódica (desde el servicio). */
    fun start(c: Context, onUpdate: (ChargerStatus?) -> Unit) {
        if (started) return
        started = true
        val app = c.applicationContext
        // Al reiniciar la app: el último % estimado mientras llega la primera lectura del cargador
        prefs(app).let { p ->
            // Una carga de afuera cerrada después del último punto de partida manda (antes no se tomaba en cuenta);
            // las de casa ya están dentro de la estimación
            val charge = lastChargeEnd(app, System.currentTimeMillis(), outsideOnly = true)
            val stale = charge != null && charge.first > p.getLong("arrival_ms", 0L) && p.getLong("ext_t0", 0L) <= 0
            if (p.getInt("arrival_soc", -1) >= 0 && p.contains("last_estimate") && !stale) estimatedSoc = p.getFloat("last_estimate", 0f).toDouble()
            // Sin % (quedó "? %") o con una carga más nueva: lo más reciente entre el último viaje y la última carga
            else runCatching { estimateFromHistory(app, p) }
        }
        exec.scheduleWithFixedDelay({
            runCatching { poll(app) }.onFailure { Log.w(TAG, "cargador", it) }
            runCatching { plugs(app) }.onFailure { Log.w(TAG, "enchufes", it) }
            onUpdate(last)
            notifyListeners()
        }, 1, 30, TimeUnit.SECONDS)
        // 11-dic (pedido del usuario): con la cocina o la secadora en uso, el cargador se revisa cada 5 s: al enchufar
        // el auto se apaga al tiro (antes hasta ~1 min cargando)
        exec.scheduleWithFixedDelay({
            runCatching {
                if (Enchufes.plugs.any { it.inUse } && configured(app) && onWifi(app)) {
                    poll(app)
                    if (last?.charging == true) { plugs(app); onUpdate(last); notifyListeners() }
                }
            }.onFailure { Log.w(TAG, "enchufes rápido", it) }
        }, 5, 5, TimeUnit.SECONDS)
    }

    /** Lectura inmediata (al abrir la app o tras un comando). */
    fun refreshNow(c: Context) = exec.execute {
        // 20-dic (pedido del usuario): fuera de casa, al abrir la app se lee por la nube al tiro (máx. una vez por 30 s)
        val app = c.applicationContext
        if (!onWifi(app) && System.currentTimeMillis() - lastCloudMs > 30_000L) { lastCloudMs = 0L; Enchufes.forzarNube = true }
        runCatching { poll(app) }; runCatching { plugs(app) }; notifyListeners()
    }

    /** Comando al cargador en segundo plano; [done] recibe null si salió bien o el mensaje de error. */
    fun command(c: Context, dp: Int, jsonValue: String, done: (String?) -> Unit) = exec.execute {
        val err = send(c, dp, jsonValue)
        runCatching { poll(c.applicationContext) }
        done(err)
        notifyListeners()
    }

    /** Enchufes medidores: detienen la carga mientras la secadora o la cocina están en uso ([Enchufes]). */
    private fun plugs(c: Context) {
        if (!configured(c)) return
        Enchufes.tick(c, last?.takeIf { it.fresh() }, onWifi(c), cloud(c), prefs(c).getString("id", "")!!,
            stop = { send(c, 18, "false").also { if (it == null) runCatching { poll(c) } } },
            start = { send(c, 18, "true").also { if (it == null) runCatching { poll(c) } } })
    }

    /** Comando en el hilo del cargador (local y, si falla, por la nube); null si salió bien. */
    private fun send(c: Context, dp: Int, jsonValue: String): String? {
        if (dp == 18 && jsonValue == "false") { fullDetector.onStopCommand(System.currentTimeMillis()); fullVerifier.abort() }
        var err = if (onWifi(c)) runCatching { client(c).use { it.connect().set(dp, jsonValue) }; null }.getOrElse { it.message ?: "error" } else "fuera del Wi-Fi"
        // Sin red local: por la nube de Tuya
        if (err != null) cloud(c)?.let { cl ->
            val code = TuyaCloud.CODES[dp]
            if (code != null) err = runCatching {
                cl.command(prefs(c).getString("id", "")!!, code, JSONObject("{\"v\":$jsonValue}").get("v")); lastCloudMs = 0L; null
            }.getOrElse { "local: $err · nube: ${it.message}" }
        }
        return err
    }

    /**
     * Mini Cat for Charge (teléfonos de los hijos) detuvo la carga: no es un llenado, así que no hay que
     * validar con los 2 encendidos (si no, se volvería a encender lo que ellos apagaron).
     */
    fun onMiniCatStop() = exec.execute {
        fullDetector.onStopCommand(System.currentTimeMillis())
        if (fullVerifier.active) fullVerifier.abort()
        Events.add("Mini Cat detuvo la carga (no se valida el llenado)")
    }

    /**
     * De dónde sale el % estimado de ahora: "lectura + cargador" si parte de una lectura real (cámara, a mano, Mini Cat)
     * más lo que midió el cargador; "estimado" si parte de una estimación (p. ej. el gasto calculado de un viaje).
     */
    fun estimateSource(c: Context): String {
        val p = prefs(c)
        val a = p.getInt("arrival_soc", -1)
        return when {
            a >= 0 && p.getBoolean("arrival_est", false) -> "estimado"
            a == 100 -> "lleno verificado"                 // el 100 % solo se da por hecho después de verificarlo
            a >= 0 -> "lectura + cargador"
            else -> "estimado"
        }
    }

    /**
     * Un viaje en el auto que registró Mini Cat en otro teléfono (GPS; aproximado). Se guarda como viaje estimado
     * (origen "minicat") y, si nadie leyó el tablero después, baja el % estimado con el consumo aprendido.
     * No se cuenta dos veces: si el Moto (u otro teléfono) ya tiene un viaje que se solapa, se descarta.
     */
    fun onMiniCatTrip(c: Context, ini: Long, fin: Long, km: Double, who: String? = null) = exec.execute {
        val tag = "Mini Cat" + (who?.let { " ($it)" } ?: "")
        val store = Store(c)
        val trips = store.all()
        if (trips.any { it.optLong("id") == ini }) return@execute
        val overlap = trips.any { t ->
            val a = t.optLong("inicio", t.optLong("id")); val b = t.optLong("fin", a)
            minOf(b, fin) - maxOf(a, ini) > 0.5 * (fin - ini)
        }
        if (overlap) { Events.add("$tag: viaje de %.1f km ya registrado (se descarta)".format(km)); return@execute }
        val p = prefs(c)
        val wh = TripUseCalc.learnedWhPerKm(trips) ?: 130.0
        // Con cuánto salió: lo estimado ahora menos lo cargado desde que empezó el viaje (si está cargando)
        val sess = if (homeCharging()) p.getFloat("sess_kwh", 0f).toDouble() else 0.0
        val salida = estimatedSoc?.let { (it - sess * efficiency(c) / BATTERY_KWH * 100).coerceIn(0.0, 100.0) }
        val trip = JSONObject().put("id", ini).put("inicio", ini).put("fin", fin).put("terminado", true)
            .put("km", Math.round(km * 10) / 10.0).put("minutos", ((fin - ini) / 60_000).toInt()).put("wh_km", Math.round(wh))
            .put("soc_salida", salida?.let { Math.round(it).toInt() } ?: JSONObject.NULL).put("soc_salida_fuente", "estimado")
            .put("origen", "minicat").put("conductor", who ?: JSONObject.NULL)
        store.save(trip)
        // Si alguien leyó el tablero después de llegar, esa lectura manda: solo se guarda el viaje
        val readAfter = !p.getBoolean("arrival_est", false) && p.getLong("arrival_ms", 0L) > fin
        val before = estimatedSoc
        if (!readAfter && salida != null) {
            onTrip(c, trip)
            last?.takeIf { it.fresh() }?.let { updateEstimate(c, it) }
        }
        Events.add("$tag: viaje de %.1f km".format(km) + (if (readAfter) " (ya había lectura del tablero)" else
            before?.let { " ⇒ auto ≈ %.0f %% (antes %.0f %%)".format(estimatedSoc ?: it, it) } ?: ""))
        notifyListeners()
    }

    /** Mini Cat indicó con cuánto % llegó el auto (lo enchufó otra persona): vale como lectura de llegada. */
    fun onMiniCatSoc(c: Context, soc: Int) = exec.execute {
        setArrival(c.applicationContext, soc, 0L)
        Events.add("Mini Cat: el auto llegó con $soc %")
    }

    private fun client(c: Context): TuyaLocal {
        val p = prefs(c)
        return TuyaLocal(p.getString("ip", "")!!, p.getString("key", "")!!)
    }

    /** Cliente de la nube de Tuya si están las claves (cloud_key, cloud_secret); si no, null. */
    /** La nube de Tuya (o null si no está configurada), para los enchufes desde la pantalla. */
    fun nube(c: Context): TuyaCloud? = cloud(c)
    private fun cloud(c: Context): TuyaCloud? {
        val p = prefs(c)
        val k = p.getString("cloud_key", null) ?: return null
        val s = p.getString("cloud_secret", null) ?: return null
        return TuyaCloud(k, s, p.getString("cloud_region", "us")!!)
    }
    private var lastCloudMs = 0L

    /**
     * Respaldo por la nube cuando la red local falla: cada 1 min si estaba cargando, cada 5 min si no
     * (para no gastar las consultas del plan gratis de Tuya).
     */
    private fun pollCloud(c: Context, localError: String): Boolean {
        val cl = cloud(c) ?: return false
        val now = System.currentTimeMillis()
        val every = if (last?.let { it.charging || it.state == "charger_pause" } == true) 60_000 else 300_000
        if (now - lastCloudMs < every) return last?.cloud == true && last!!.fresh(now)
        lastCloudMs = now
        val json = try { cl.status(prefs(c).getString("id", "")!!) } catch (e: Exception) {
            lastError = "$localError; nube: ${e.message}"; return false
        }
        if (json == null) { lastError = "el cargador no está conectado (ni Wi-Fi local ni nube de Tuya)"; return false }
        val st = ChargerStatus.parse(json, cloud = true)
        lastError = null
        runCatching { JSONObject(json).optJSONObject("dps")?.let { if (it.has("10")) checkFault(it.optInt("10")) } }
        integrateWithoutLive(c, st)
        last = st
        updateEstimate(c, st)
        checkTarget(c, st)
        logHomeCharge(c, st)
        // Sin validación de lleno ni casa aprendida: necesitan la red local
        return true
    }

    fun onWifi(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun poll(c: Context) {
        if (!configured(c)) { lastError = "cargador no configurado"; return }
        ChargePause.check(c)
        if (!onWifi(c)) { lastError = "fuera del Wi-Fi de la casa"; pollCloud(c, lastError!!); return }
        var json = ""
        val st = try {
            json = client(c).use { it.connect().status() }
            ChargerStatus.parse(json)
        } catch (e: Exception) {
            failures++
            lastError = "el cargador no responde"
            fullDetector.onOffline()
            if (fullVerifier.active) { fullVerifier.abort(); Events.add("validación de lleno cancelada: el cargador no responde") }
            if (failures % 4 == 3) rediscover(c)   // ¿cambió su dirección IP?
            pollCloud(c, "Wi-Fi local: no responde")
            return
        }
        failures = 0
        lastError = null
        rememberHome(c)
        runCatching { JSONObject(json).optJSONObject("dps")?.let { if (it.has("10")) checkFault(it.optInt("10")) } }
        integrateWithoutLive(c, st)
        last = st
        updateEstimate(c, st)
        checkTarget(c, st)
        checkFull(c, st)
        logHomeCharge(c, st)
        if (st.charging) ensureLive(c)
    }

    // ------------------------------------------------------------ conexión permanente mientras carga

    private fun ensureLive(c: Context) {
        if (liveThread?.isAlive == true) return
        liveThread = Thread({ live(c) }, "cargador-vivo").apply { isDaemon = true; start() }
    }

    /**
     * Mientras carga: conexión abierta y se muestra el voltaje (DP 6). Solo informa: no cambia la corriente
     * ni detiene la carga. El equipo envía el voltaje solo cuando cambia y con 10–60 s de atraso, así que no
     * sirve para anticipar un corte. Cada lectura queda en voltaje.csv para analizarla después.
     */
    private fun live(c: Context) {
        val log = java.io.File(c.getExternalFilesDir(null) ?: c.filesDir, "voltaje.csv")
        if (!log.exists()) log.writeText("hora,voltios,amperes,watts,amperes_fijados,accion\n")
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        var amps = last?.amps ?: 10
        var lastP: PhaseA? = null
        var lastIntegrate = System.currentTimeMillis()
        try {
            client(c).use { t ->
                t.connect()
                var lastReq = 0L; var lastBeat = 0L
                while (true) {
                    val now = System.currentTimeMillis()
                    if (now - lastReq >= 3_000) { t.requestUpdate(listOf(6)); lastReq = now }
                    if (now - lastBeat >= 10_000) { t.heartbeat(); lastBeat = now }
                    // Energía entregada: los watts en vivo integrados en el tiempo (los contadores del equipo no avanzan en vivo)
                    lastP?.let { lp -> addKwh(c, lp.watts * (now - lastIntegrate) / 3_600_000_000.0) }
                    lastIntegrate = now
                    val m = t.receiveOrNull(1_500)
                    val dps = m?.let { runCatching { JSONObject(it.text).let { j -> j.optJSONObject("dps") ?: j.optJSONObject("data")?.optJSONObject("dps") } }.getOrNull() }
                    if (dps != null) {
                        if (dps.has("4")) amps = dps.getInt("4")
                        if (dps.has("10")) checkFault(dps.optInt("10"))
                        if (dps.has("3") && dps.getString("3") !in setOf("charger_charging", "charger_pause")) break
                    }
                    val pushed = dps?.let { PhaseA.decode(it.optString("6", null)) }?.takeIf { it.volts > 100 }
                    if (pushed != null) lastP = pushed
                    // El equipo solo envía el voltaje cuando cambia: entre envíos vale el último
                    val p = pushed ?: lastP ?: continue
                    phase = p
                    if (pushed != null) log.appendText("%s,%.1f,%.2f,%d,%d,\n".format(java.util.Locale.US, fmt.format(java.util.Date(now)), p.volts, p.amps, p.watts, amps))
                    notifyListeners()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "conexión permanente terminada: ${e.message}")
        } finally {
            phase = null
        }
    }

    private val FAULTS = listOf("sobrecorriente", "sobrecorriente 2", "sobrevoltaje", "BAJO VOLTAJE", "contactor pegado",
        "falla de contactor", "falla de tierra", "medidor", "parada de emergencia", "señal CP", "comunicación del medidor",
        "lector de tarjeta", "cortocircuito", "adherencia", "autodiagnóstico", "fuga de corriente", "emergencia", "urgente",
        "sobretemperatura", "sobrecorriente")

    private fun checkFault(bits: Int) {
        if (bits == lastFault) return
        lastFault = bits
        if (bits == 0) return
        val names = FAULTS.indices.filter { bits and (1 shl it) != 0 }.map { FAULTS[it] }
        onAlert?.invoke("Falla del cargador", names.joinToString(", "))
    }

    // ------------------------------------------------------------ % estimado del auto

    /** Llamar cuando llega un viaje: fija el punto de partida (al terminar) y aprende la eficiencia (al empezar el siguiente). */
    fun onTrip(c: Context, trip: JSONObject) {
        val p = prefs(c)
        // Viaje terminado: la próxima carga parte de cero (una sola vez por viaje)
        if (trip.optBoolean("terminado") && trip.optLong("id") != p.getLong("sess_trip_id", 0)) {
            p.edit().putLong("sess_trip_id", trip.optLong("id")).apply()
            resetSession(c)
        }
        val arrivalId = p.getLong("arrival_id", 0)
        // Viaje nuevo que empezó después de la llegada anterior: comparar el % real con el estimado
        if (trip.optLong("id") != arrivalId && arrivalId != 0L && trip.has("carga_inicial") && !trip.isNull("carga_inicial")) {
            val delivered = p.getFloat("kwh_since_arrival", 0f).toDouble()
            val arrivalSoc = p.getInt("arrival_soc", -1)
            val real = trip.getInt("carga_inicial")
            if (delivered >= 2 && arrivalSoc >= 0 && real > arrivalSoc && !p.getBoolean("arrival_est", false) && !p.getBoolean("learned_$arrivalId", false)) {
                val observed = (real - arrivalSoc) / 100.0 * BATTERY_KWH / delivered
                if (observed in 0.6..1.0) {
                    val eff = 0.7 * efficiency(c) + 0.3 * observed
                    p.edit().putFloat("eff", eff.toFloat()).putBoolean("learned_$arrivalId", true).apply()
                    Log.i(TAG, "eficiencia de carga aprendida: %.3f (observada %.3f)".format(eff, observed))
                }
            }
        }
        // Leíste el % (cámara o a mano) durante el viaje o poco antes de que terminara (p. ej. antes de bajarte):
        // ese es el % de llegada de este viaje; no se reemplaza por una estimación
        val confirmedAt = p.getLong("arrival_ms", 0L)
        if (trip.optBoolean("terminado") && trip.optLong("id") != arrivalId && (!trip.has("carga_final") || trip.isNull("carga_final")) &&
            !p.getBoolean("arrival_est", false) && p.getInt("arrival_soc", -1) >= 0 &&
            confirmedAt >= minOf(trip.optLong("inicio", trip.optLong("id")), trip.optLong("fin") - RECENT_READING_MS)) {
            val soc = p.getInt("arrival_soc", -1)
            p.edit().putLong("arrival_id", trip.optLong("id")).apply()
            runCatching { Store(c).setArrival(trip.optLong("id"), soc) }
            Log.i(TAG, "llegada del viaje ${trip.optLong("id")}: $soc % (leído antes de terminar)")
            return
        }
        // Viaje terminado sin % final: se sigue con una estimación (% de salida − lo gastado en el viaje), marcada
        // como estimada para no aprender de ella; la cámara o "Indicar %" la reemplazan por el dato exacto
        if (trip.optBoolean("terminado") && (!trip.has("carga_final") || trip.isNull("carga_final")) && trip.optLong("id") != arrivalId) {
            if (!estimateArrival(c, p, trip)) {
                p.edit().putInt("arrival_soc", -1).apply()
                estimatedSoc = null
            }
        }
        // Llegada: viaje terminado con % final conocido
        if (trip.optBoolean("terminado") && trip.has("carga_final") && !trip.isNull("carga_final") && trip.optLong("id") != arrivalId) {
            p.edit().putLong("arrival_id", trip.optLong("id")).putInt("arrival_soc", trip.getInt("carga_final")).putBoolean("arrival_est", false)
                .putLong("arrival_ms", trip.optLong("fin")).putFloat("baseline_total", -1f).putFloat("kwh_since_arrival", 0f)
                .putFloat("kwh_live", 0f).apply()
        }
    }

    /** Llegada estimada de un viaje sin % final: % de salida − lo gastado. false si no se sabe con cuánto salió. */
    private fun estimateArrival(c: Context, p: android.content.SharedPreferences, trip: JSONObject): Boolean {
        // Con cuánto salió: lo que sabía la app al partir; si no, el % final de la última carga antes del viaje
        val start = trip.optDouble("soc_salida").takeIf { !it.isNaN() }
            ?: lastChargeEnd(c, trip.optLong("inicio", trip.optLong("id")))?.second?.toDouble()
            ?: return false
        val est = Arrival.suggest(start, trip.optDouble("km", 0.0), trip.optDouble("wh_km", 130.0), null)
        setEstimated(p, trip.optLong("id"), est, trip.optLong("fin", System.currentTimeMillis()))
        Log.i(TAG, "llegada estimada: $est %% (salió con %.0f %%)".format(start))
        return true
    }

    /** Punto de partida estimado (no confirmado: no se aprende de él). */
    private fun setEstimated(p: android.content.SharedPreferences, id: Long, soc: Int, atMs: Long) {
        p.edit().putLong("arrival_id", id).putInt("arrival_soc", soc).putBoolean("arrival_est", true)
            .putLong("arrival_ms", atMs)
            .putFloat("baseline_total", -1f).putFloat("kwh_since_arrival", 0f).putFloat("kwh_live", 0f)
            .putFloat("last_estimate", soc.toFloat()).apply()
        estimatedSoc = soc.toDouble()
    }

    /** Última carga cerrada con % final conocido que terminó antes de [beforeMs]: (fin ms, %). */
    private fun lastChargeEnd(c: Context, beforeMs: Long, outsideOnly: Boolean = false): Pair<Long, Int>? = runCatching {
        ChargeLog(c).all().filter { !it.optBoolean("en_curso") && !it.isNull("pct_fin") && it.optLong("fin") <= beforeMs &&
            (!outsideOnly || it.optString("lugar") != "casa") }
            .maxByOrNull { it.optLong("fin") }?.let { it.optLong("fin") to it.getInt("pct_fin") }
    }.getOrNull()

    /**
     * ¿Una lectura del tablero hecha a las [at] sirve como % actual? (3-dic) Sí si es más nueva que el último % confirmado
     * (llegada, Indicar %, lectura anterior), no se ha cargado desde entonces y no está cargando ahora en la casa.
     */
    fun readingStillValid(c: Context, at: Long): Boolean = readingProblem(c, at) == null

    /**
     * Por qué una lectura del tablero de las [at] NO sirve como % actual (null = sirve). 10-dic (pedido del usuario: la
     * lectura del Sidekick es exacta y manda): solo la invalida una carga que empezó después (con la carga en curso vale).
     * Una carga que quedó "en curso" sin respuesta del cargador (fuera del Wi-Fi, nunca se cerró) no la bloquea.
     */
    fun readingProblem(c: Context, at: Long): String? {
        // Con el cargador cargando la lectura también vale (10-dic, pedido del usuario: el Sidekick queda puesto mientras
        // carga y a ratos lee el tablero): setArrival la toma como % de ahora y lo cargado se suma desde ella
        if (at <= prefs(c).getLong("arrival_ms", 0L)) return "hay un % confirmado más nuevo"
        val after = runCatching { ChargeLog(c).all().any { it.optLong("inicio") > at } }.getOrDefault(false)
        return if (after) "hubo una carga después" else null
    }

    /** Si no hay % estimado, sacarlo del historial (al partir un viaje, para saber con cuánto sale). */
    fun ensureEstimate(c: Context) {
        val p = prefs(c)
        if (estimatedSoc == null && p.getInt("arrival_soc", -1) < 0) runCatching { estimateFromHistory(c, p) }
    }

    /** Sin % conocido: lo más reciente entre el último viaje (estimado) y la última carga (su % final). */
    private fun estimateFromHistory(c: Context, p: android.content.SharedPreferences) {
        val trip = runCatching { Store(c).all().filter { it.optBoolean("terminado") && !Store.imported(it) }.maxByOrNull { it.optLong("fin") } }.getOrNull()
        val charge = lastChargeEnd(c, System.currentTimeMillis())
        if (charge != null && (trip == null || charge.first > trip.optLong("fin"))) {
            setEstimated(p, 0L, charge.second, charge.first)
            Log.i(TAG, "% desde la última carga: ${charge.second} %")
        } else if (trip != null) {
            val final = trip.optInt("carga_final", -1).takeIf { !trip.isNull("carga_final") && it >= 0 }
            if (final != null) setEstimated(p, trip.optLong("id"), final, trip.optLong("fin")) else estimateArrival(c, p, trip)
        }
    }

    /** Suma energía entregada desde la llegada (medida por los watts en vivo). */
    private fun addKwh(c: Context, kwh: Double) {
        if (kwh <= 0) return
        val p = prefs(c)
        val total = p.getFloat("kwh_live", 0f) + kwh.toFloat()
        p.edit().putFloat("kwh_live", total).putFloat("sess_live", p.getFloat("sess_live", 0f) + kwh.toFloat()).apply()
        last?.let { updateEstimate(c, it) }
    }

    private fun updateEstimate(c: Context, st: ChargerStatus) {
        val p = prefs(c)
        updateSession(p, st)
        val arrivalSoc = p.getInt("arrival_soc", -1)
        if (arrivalSoc < 0) { estimatedSoc = null; return }
        var base = p.getFloat("baseline_total", -1f).toDouble()
        if (base < 0) {
            // Primera lectura tras llegar: si ya está cargando, la sesión actual empezó después de la llegada
            base = st.totalKwh - if (st.charging || st.state == "charger_pause") st.sessionKwh else 0.0
            p.edit().putFloat("baseline_total", base.toFloat()).apply()
        }
        // Lo mayor entre el contador del equipo (si avanza) y lo medido en vivo con los watts
        val delivered = maxOf((st.totalKwh - base).coerceAtLeast(0.0), p.getFloat("kwh_live", 0f).toDouble())
        p.edit().putFloat("kwh_since_arrival", delivered.toFloat()).apply()
        estimatedSoc = (arrivalSoc + delivered * efficiency(c) / BATTERY_KWH * 100).coerceAtMost(100.0)
        p.edit().putFloat("last_estimate", estimatedSoc!!.toFloat()).apply()
    }

    // ------------------------------------------------------------ esta carga (desde que se enchufó)

    /**
     * Energía de la carga actual: se reinicia al desenchufar el auto (estado "libre") o al terminar un viaje
     * (una vez por viaje). Si el viaje termina con el auto ya cargando se pierden a lo más unos minutos.
     */
    private fun updateSession(p: android.content.SharedPreferences, st: ChargerStatus) {
        if (st.state == "charger_free") {
            if (p.getFloat("sess_base", -1f) >= 0 || p.getFloat("sess_live", 0f) > 0)
                p.edit().putFloat("sess_base", -1f).putFloat("sess_live", 0f).putFloat("sess_kwh", 0f).apply()
            return
        }
        var base = p.getFloat("sess_base", -1f).toDouble()
        if (base < 0) {
            base = st.totalKwh - if (st.charging || st.state == "charger_pause") st.sessionKwh else 0.0
            p.edit().putFloat("sess_base", base.toFloat()).apply()
        }
        val kwh = maxOf((st.totalKwh - base).coerceAtLeast(0.0), p.getFloat("sess_live", 0f).toDouble())
        p.edit().putFloat("sess_kwh", kwh.toFloat()).apply()
    }

    private fun resetSession(c: Context) =
        prefs(c).edit().putFloat("sess_base", -1f).putFloat("sess_live", 0f).putFloat("sess_kwh", 0f).apply()

    /** kWh entregados en esta carga. */
    fun sessionKwh(c: Context) = prefs(c).getFloat("sess_kwh", 0f).toDouble()
    /** % de batería que aportó esta carga (kWh × eficiencia / 31,4 kWh). */
    fun sessionPct(c: Context) = sessionKwh(c) * efficiency(c) / BATTERY_KWH * 100

    /**
     * % de llegada indicado por ti (panel al bajarte). Si la carga ya empezó después del viaje, lo cargado hasta
     * ahora cuenta desde la llegada. También se envía a ABRP.
     */
    /**
     * % con que llegó el auto, a partir de una lectura hecha con la carga ya en curso (pedido del usuario, 30-nov):
     * la lectura vale para ese momento; antes de enchufar tenía [soc] menos lo que entregó el cargador desde entonces.
     */
    fun preChargeSoc(soc: Int, kwhSincePlug: Double, efficiency: Double, batteryKwh: Double = BATTERY_KWH): Int =
        Math.round(soc - kwhSincePlug * efficiency / batteryKwh * 100).toInt().coerceIn(0, soc)

    /** ¿El cargador de la casa está cargando el auto ahora (dato fresco)? */
    fun chargingAtHomeNow() = homeCharging()

    /** El % estimado viene del cargador de la casa: está cargando o ya cargó algo desde la llegada (12-dic). */
    fun homeEstimate(c: Context) = estimatedSoc != null && external(c) == null &&
        (homeCharging() || prefs(c).getFloat("kwh_since_arrival", 0f) >= 0.05f)

    fun setArrival(c: Context, soc: Int, tripId: Long) {
        val p = prefs(c)
        // Lectura con la carga ya en curso (enchufado hace rato): es el % de AHORA, no el de llegada. Si se tomara como
        // llegada, lo ya cargado se sumaría dos veces. Se corrige el estimado desde ahora y la llegada se calcula hacia atrás.
        val sess = p.getFloat("sess_kwh", 0f).toDouble()
        if (homeCharging() && sess >= 0.1) {
            val pre = preChargeSoc(soc, sess, efficiency(c))
            p.edit().putLong("arrival_id", tripId).putLong("arrival_ms", System.currentTimeMillis()).apply()
            setChargingReading(c, soc, null)
            runCatching { Store(c).setArrival(tripId, pre) }
            Events.add("lectura con la carga en curso: $soc %% ahora (llegó con ≈ $pre %%, ya se habían cargado %.1f kWh)".format(sess))
            return
        }
        // Lo cargado en esta sesión cuenta desde la llegada SOLO si el cargador está respondiendo y cargando ahora.
        // Con un dato viejo (sin conexión) no se sabe nada: se parte de cero (28-nov: un dato de las 08:52 sumó
        // 16,7 kWh de la carga de la noche a la lectura de las 11:28 y la pila mostró 100 % en vez de 65 %).
        val st = last?.takeIf { it.fresh() }
        val carry = st != null && (st.charging || st.state == "charger_pause")
        if (!carry) resetSession(c)
        p.edit().putLong("arrival_id", tripId).putInt("arrival_soc", soc).putBoolean("arrival_est", false).putInt("confirmed_soc", soc).putLong("ext_t0", 0L).putLong("arrival_ms", System.currentTimeMillis())
            .putFloat("baseline_total", if (carry) p.getFloat("sess_base", -1f) else -1f).putFloat("kwh_live", if (carry) p.getFloat("sess_live", 0f) else 0f)
            .putFloat("kwh_since_arrival", if (carry) p.getFloat("sess_kwh", 0f) else 0f).apply()
        // Guardado también sin cargador a la vista: si no, al reiniciar la app volvía el estimado anterior (8-dic: la
        // lectura de 98 % del Sidekick se perdió al actualizar la app y la pila volvió al 100 % de la carga de la mañana)
        if (st != null) updateEstimate(c, st) else { estimatedSoc = soc.toDouble(); p.edit().putFloat("last_estimate", soc.toFloat()).apply() }
        runCatching { Store(c).setArrival(tripId, soc) }
        notifyListeners()
        // El widget (también en la pantalla bloqueada) se refresca con el cargador; sin cargador quedaba con "≈" viejo
        runCatching { ChargeWidget.updateAll(c) }
        sendSoc(soc, charging = false, label = "llegada")
    }

    /**
     * Si no hay potencia en vivo (el cargador no ha enviado el DP 6 en esta conexión), la energía se suma entre lecturas con
     * los amperes × el voltaje típico bajo carga (205 V medido en esta casa). Con potencia 0 (el auto ya no pide) no suma.
     */
    private fun integrateWithoutLive(c: Context, st: ChargerStatus) {
        val prev = lastPollMs
        lastPollMs = st.atMs
        if (prev == 0L || !st.charging || st.powerKw <= 0) return
        if (phase != null) return   // la conexión en vivo ya suma con los watts (vale el último aunque no cambie)
        val dt = (st.atMs - prev).coerceAtMost(5 * 60_000L)
        if (dt > 0) addKwh(c, st.amps * VOLTS_UNDER_LOAD * dt / 3_600_000_000.0)
    }

    // ------------------------------------------------------------ registro de cargas (menú Cargas)

    private var lastLogMs = 0L

    /** Cargando en casa: abre o actualiza el registro (cada ≥ 2 min); al dejar de cargar lo cierra. */
    private fun logHomeCharge(c: Context, st: ChargerStatus) {
        val p = prefs(c)
        val id = p.getLong("log_id", 0L)
        val charging = st.charging || st.state == "charger_pause"
        val now = st.atMs
        if (!charging) {
            if (id != 0L) { writeHomeLog(c, id, now, open = false); p.edit().putLong("log_id", 0L).apply() }
            return
        }
        if (id == 0L) {
            p.edit().putLong("log_id", now).apply()
            writeHomeLog(c, now, now, open = true); lastLogMs = now
        } else if (now - lastLogMs >= 120_000) { writeHomeLog(c, id, now, open = true); lastLogMs = now }
    }

    private fun writeHomeLog(c: Context, id: Long, now: Long, open: Boolean) = runCatching {
        val log = ChargeLog(c)
        val old = log.get(id)
        // Dónde: la del registro si ya la tiene; si no, la última ubicación conocida del teléfono
        val ll = old?.let { Places.latLon(it, "lat", "lon") } ?: home(c) ?: Places.lastKnown(c)?.let { it.latitude to it.longitude }
        val start = old?.optLong("inicio", id) ?: id
        // 20-dic (pedido del usuario: información de las cargas parciales): % final de la sonda si está; "parcial" si se
        // cerró sin llenarse (pausa de los enchufes, corte, desenchufe antes de tiempo)
        val fin = Sonda.reciente(c) ?: estimatedSoc
        val j = ChargeLog.record(id, start, now, "casa", sessionKwh(c), sessionPct(c), fin, open, ll?.first, ll?.second)
        if (!open && (fin ?: 100.0) < 93) j.put("parcial", true)
        log.save(j)
    }

    private fun logExternal(c: Context, open: Boolean) = runCatching {
        val e = external(c) ?: return@runCatching
        val now = System.currentTimeMillis()
        val end = minOf(now, e.fullMs)
        val pct = e.socAt(end) - e.soc0
        val p = prefs(c)
        val lat = p.getString("ext_lat", null)?.toDoubleOrNull(); val lon = p.getString("ext_lon", null)?.toDoubleOrNull()
        ChargeLog(c).save(ChargeLog.record(e.t0Ms, e.t0Ms, end, "fuera", pct / 100 * BATTERY_KWH, pct, e.socAt(end), open && now < e.fullMs, lat, lon)
            .put("kw", e.batteryKw?.let { Math.round(it * 100) / 100.0 } ?: org.json.JSONObject.NULL)
            .put("fuente", e.source.name.lowercase()).put("lecturas", e.points.size))
    }

    // ------------------------------------------------------------ lectura del tablero mientras carga

    /** Carga sin datos del cargador (fuera de casa): lo leído en el tablero; null si no hay. */
    fun external(c: Context): ExternalCharge? {
        val p = prefs(c)
        if (p.getLong("ext_t0", 0L) <= 0) return null
        val pts = DashPoint.listFromJson(p.getString("ext_points", null)).ifEmpty { return null }
        val lat = p.getString("ext_lat", null)?.toDoubleOrNull(); val lon = p.getString("ext_lon", null)?.toDoubleOrNull()
        val known = if (lat != null && lon != null) ChargerSpots(c).near(lat, lon)?.let { it.kw * 100 / BATTERY_KWH } else null
        return ExternalCharge(pts, known)
    }

    /** Cargador conocido donde está la carga fuera de casa (para mostrar "este cargador ≈ X kW"). */
    fun externalSpot(c: Context): ChargerSpots.Spot? {
        val p = prefs(c)
        val lat = p.getString("ext_lat", null)?.toDoubleOrNull() ?: return null
        val lon = p.getString("ext_lon", null)?.toDoubleOrNull() ?: return null
        return ChargerSpots(c).near(lat, lon)
    }

    /** km por % del tablero aprendido (para descartar lecturas erróneas). */
    fun kmPerPct(c: Context): Double? = prefs(c).getFloat("km_por_pct", -1f).takeIf { it > 0 }?.toDouble()
    fun learnKmPerPct(c: Context, soc: Int, range: Int?) {
        range ?: return
        DashCheck.learn(kmPerPct(c), soc, range)?.let { prefs(c).edit().putFloat("km_por_pct", it.toFloat()).apply() }
    }


    private fun homeCharging(): Boolean {
        val st = last ?: return false
        return st.fresh() && (st.charging || st.state == "charger_pause")
    }

    /**
     * Leíste el tablero con el auto cargando: [soc] % y faltan [minutes] min.
     * En casa (el cargador está cargando): corrige el % estimado y aprende la eficiencia con lo entregado.
     * Fuera: el % se estima con la hora de lleno que dio el auto. En ambos casos se envía a ABRP como cargando.
     */
    fun setChargingReading(c: Context, soc: Int, minutes: Int?, range: Int? = null) {
        val p = prefs(c)
        val now = System.currentTimeMillis()
        learnKmPerPct(c, soc, range)
        if (homeCharging()) {
            val arrival = p.getInt("arrival_soc", -1)
            val delivered = p.getFloat("kwh_since_arrival", 0f).toDouble()
            val real = !p.getBoolean("arrival_est", false)
            if (real && arrival >= 0) recordHealth(c, arrival, soc, delivered)
            if (real && arrival >= 0 && delivered >= 1.5 && soc > arrival) {
                val observed = (soc - arrival) / 100.0 * BATTERY_KWH / delivered
                if (observed in 0.6..1.0) {
                    val eff = 0.7 * efficiency(c) + 0.3 * observed
                    p.edit().putFloat("eff", eff.toFloat()).apply()
                    Log.i(TAG, "eficiencia aprendida con el tablero: %.3f (observada %.3f)".format(eff, observed))
                }
            }
            p.edit().putInt("arrival_soc", soc).putBoolean("arrival_est", false).putInt("confirmed_soc", soc)
                .putFloat("baseline_total", last?.totalKwh?.toFloat() ?: -1f).putFloat("kwh_live", 0f)
                .putFloat("kwh_since_arrival", 0f).putLong("ext_t0", 0L).apply()
            last?.let { updateEstimate(c, it) }
        } else {
            // Carga fuera: si ya hay una en curso (sin manejar entremedio) la lectura se suma; si no, empieza una nueva
            val cur = external(c)?.takeIf { it.showing(now) }
            val point = DashPoint(now, soc.coerceIn(0, 100), minutes, range)
            val ed = p.edit()
            if (cur == null) {
                val here = Places.lastKnown(c)
                ed.putString("ext_lat", here?.latitude?.toString()).putString("ext_lon", here?.longitude?.toString())
                    .putLong("ext_t0", now).putString("ext_points", DashPoint.listToJson(listOf(point)))
            } else ed.putString("ext_points", DashPoint.listToJson(cur.points + point))
            ed.putInt("confirmed_soc", soc).apply()
            lastExtAbrp = 0L
            logExternal(c, open = true)
        }
        notifyListeners()
        sendSoc(soc, charging = true, label = "tablero")
    }

    private var lastExtAbrp = 0L

    /** Cada 30 s (servicio): con carga fuera de casa, envía el % estimado a ABRP cada 10 min hasta llenarse. */
    fun tickExternal(c: Context) {
        val e = external(c) ?: return
        val now = System.currentTimeMillis()
        if (now > e.fullMs + 10 * 60_000L || now - lastExtAbrp < 10 * 60_000L) return
        lastExtAbrp = now
        logExternal(c, open = true)
        // 12-dic: el % proyectado de la carga fuera ya no va a ABRP (solo lecturas reales)
    }

    /** Empezaste a manejar: termina la carga fuera y su % queda como último conocido. Devuelve ese %. */
    fun endExternal(c: Context): Double? {
        val e = external(c) ?: return null
        logExternal(c, open = false)
        rememberSpot(c, e)
        val now = System.currentTimeMillis()
        val soc = e.socAt(now)
        val p = prefs(c)
        p.edit().putLong("ext_t0", 0L).putInt("confirmed_soc", Math.round(soc).toInt()).apply()
        // La carga pasa a ser el último dato del % (por sobre la estimación del viaje anterior); si la última lectura
        // es de recién (la diste al terminar), es un dato real y no una estimación
        setEstimated(p, 0L, Math.round(soc).toInt(), now)
        if (now - e.last.tMs < 5 * 60_000L) p.edit().putBoolean("arrival_est", false).apply()
        notifyListeners()
        return soc
    }

    /**
     * Terminaste a mano una carga fuera de casa (desenchufaste antes de manejar): [soc] es el % con que quedó
     * (o null para usar el estimado). Se guarda como última lectura, se cierra la carga y se avisa a ABRP.
     */
    fun finishExternal(c: Context, soc: Int?): Int? {
        val e = external(c) ?: return null
        val now = System.currentTimeMillis()
        if (soc != null) prefs(c).edit()
            .putString("ext_points", DashPoint.listToJson(e.points + DashPoint(now, soc.coerceIn(0, 100), null, null))).apply()
        val end = Math.round(endExternal(c) ?: return null).toInt()
        if (soc != null) sendSoc(soc, charging = false, label = "fin carga fuera")   // solo si lo diste tú (dato real)
        return end
    }

    /** Al terminar una carga fuera con velocidad medida: queda guardada la potencia de ese cargador. */
    private fun rememberSpot(c: Context, e: ExternalCharge) {
        val r = e.measuredRate ?: return
        val p = prefs(c)
        val lat = p.getString("ext_lat", null)?.toDoubleOrNull() ?: return
        val lon = p.getString("ext_lon", null)?.toDoubleOrNull() ?: return
        // Si la última lectura ya estaba en la parte lenta (≥ 90 %), la velocidad medida subestima al cargador
        if (e.last.soc > ExternalCharge.TAPER_FROM) return
        runCatching { ChargerSpots(c).record(lat, lon, r * BATTERY_KWH / 100, System.currentTimeMillis()) }
        Log.i(TAG, "cargador recordado: %.2f kW".format(r * BATTERY_KWH / 100))
    }

    private fun sendSoc(soc: Int, charging: Boolean, label: String) = Thread({
        repeat(3) { i ->
            val r = Abrp.send(Abrp.buildTlm(System.currentTimeMillis() / 1000, null, null, null, null, null, soc = soc, charging = charging))
            Log.i(TAG, "ABRP $label $soc %: $r")
            if (r == "ok") return@Thread
            Thread.sleep(30_000L * (i + 1))
        }
    }, "abrp-soc").apply { isDaemon = true; start() }

    /**
     * Carga no registrada, deducida (7-dic: el 6-dic llegó al Copec Voltex con 21 % y salió con 73 %, y no quedó en Cargas):
     * el % de salida leído en el tablero supera en 5 o más al de la llegada anterior, pasaron 10 min o más y ninguna carga
     * registrada cubre ese tiempo. Se guarda como carga (fuera o en casa según dónde estás) con los kWh de la batería.
     */
    fun detectCharge(c: Context, soc: Int, atMs: Long) {
        val p = prefs(c)
        val from = p.getInt("arrival_soc", -1).takeIf { it in 0..100 } ?: return
        val arrivedMs = p.getLong("arrival_ms", 0L).takeIf { it > 0 } ?: return
        if (soc < from + 5 || atMs - arrivedMs < 10 * 60_000L || atMs - arrivedMs > 3 * 24 * 3_600_000L) return
        if (ChargeLog(c).all().any { it.optLong("fin") > arrivedMs && it.optLong("inicio") < atMs }) return
        val err = registerManualCharge(c, from, soc, arrivedMs, atMs, null, "detectada")
        Events.add(if (err == null) "carga deducida: llegaste con $from %% y sales con $soc %% (%.1f kWh)".format((soc - from) / 100.0 * BATTERY_KWH)
                   else "carga deducida no guardada: $err")
    }

    /**
     * Carga registrada a mano (sin cargador conectado a la app, o en una electrolinera): queda en Cargas y en la planilla,
     * su % final pasa a ser el punto de partida del próximo viaje y se envía a ABRP. [kwh] null = se calcula con la batería.
     * Devuelve null si quedó guardada, o por qué no.
     */
    fun registerManualCharge(c: Context, fromSoc: Int, toSoc: Int, startMs: Long, endMs: Long, kwh: Double?, source: String = "manual"): String? {
        if (toSoc !in 1..100 || fromSoc !in 0..99 || toSoc <= fromSoc) return "El % final tiene que ser mayor que el inicial"
        if (endMs - startMs < TooShort.MIN_MS) return "Las cargas de menos de 2 minutos no se registran"
        val pct = (toSoc - fromSoc).toDouble()
        val energy = kwh ?: (pct / 100 * BATTERY_KWH)
        val loc = Places.lastKnown(c)?.takeIf { System.currentTimeMillis() - it.time < 60 * 60_000L }
        val home = loc?.let { l -> (home(c) ?: Config.home(c))?.let { h -> distanceM(h.first, h.second, l.latitude, l.longitude) < 150 } } == true
        ChargeLog(c).save(ChargeLog.record(startMs, startMs, endMs, if (home) "casa" else "fuera", energy, pct, toSoc.toDouble(),
            open = false, lat = loc?.latitude, lon = loc?.longitude).put("fuente", source))
        // Potencia que llegó a la batería en ese lugar (para estimar la próxima vez que cargues ahí)
        if (loc != null && !home) runCatching {
            ChargerSpots(c).record(loc.latitude, loc.longitude, pct / 100 * BATTERY_KWH / ((endMs - startMs) / 3_600_000.0), endMs)
        }
        // Si la carga terminó ahora (o hace poco), su % final es el punto de partida
        if (System.currentTimeMillis() - endMs < 6 * 3_600_000L) {
            val st = last?.takeIf { it.fresh() }
            if (st == null || !st.charging) {
                resetSession(c)
                prefs(c).edit().putInt("arrival_soc", toSoc).putBoolean("arrival_est", false).putInt("confirmed_soc", toSoc)
                    .putLong("ext_t0", 0L).putLong("arrival_ms", endMs)
                    .putFloat("baseline_total", -1f).putFloat("kwh_live", 0f).putFloat("kwh_since_arrival", 0f)
                    .putFloat("last_estimate", toSoc.toFloat()).apply()
                estimatedSoc = toSoc.toDouble()
                notifyListeners()
                sendSoc(toSoc, charging = false, label = "carga manual")
            }
        }
        if (source == "manual") Events.add("carga registrada a mano: $fromSoc → $toSoc %")
        return null
    }

    /** ¿Hay algún % del auto conocido (estimado, indicado a mano o leído)? Sirve para mostrar la pila sin cargador. */
    fun socKnown(c: Context) = estimatedSoc != null || external(c) != null || lastConfirmed(c) != null

    /** Último % que confirmaste (o 100 si el auto se llenó). */
    fun lastConfirmed(c: Context) = prefs(c).getInt("confirmed_soc", -1).takeIf { it >= 0 }

    /**
     * En casa el % estimado llegó a 100 pero aún no se valida el lleno (2 encendidos sin que el auto vuelva a cargar):
     * la pila parpadea. Tras markFull, o si tú indicaste/leíste 100 %, el punto de partida es 100 y ya no parpadea.
     */
    /**
     * El % que se muestra es un dato, no una estimación: el lleno ya validado, o un % leído (cámara) o indicado por ti
     * sin nada estimado sumado después (carga en curso o viaje sin % final). Entonces la pila va sin "≈".
     */
    fun socExact(c: Context): Boolean {
        val s = estimatedSoc ?: return false
        val p = prefs(c)
        val a = p.getInt("arrival_soc", -1)
        if (a < 0 || p.getBoolean("arrival_est", false)) return false
        if (s >= 99.5 && a >= 100) return true
        return p.getFloat("kwh_since_arrival", 0f) < 0.05f && kotlin.math.abs(s - a) < 0.5
    }

    fun fullUnverified(c: Context): Boolean {
        val s = estimatedSoc ?: return false
        return s >= 99.5 && prefs(c).getInt("arrival_soc", -1) < 100
    }

    private var lastHomeMs = 0L

    /**
     * El cargador respondió por el Wi‑Fi de la casa: el Moto está en casa. Se guarda la ubicación (como mucho cada
     * 10 min, solo con buena precisión) para saber cuándo llegas ([home]).
     */
    private fun rememberHome(c: Context) {
        val now = System.currentTimeMillis()
        if (now - lastHomeMs < 10 * 60_000L) return
        val l = Places.lastKnown(c) ?: return
        if (now - l.time > 10 * 60_000L || !l.hasAccuracy() || l.accuracy > 50) return
        lastHomeMs = now
        val p = prefs(c)
        val old = home(c)
        val (la, lo) = if (old == null || distanceM(old.first, old.second, l.latitude, l.longitude) > 300) l.latitude to l.longitude
            else (old.first * 0.8 + l.latitude * 0.2) to (old.second * 0.8 + l.longitude * 0.2)
        p.edit().putString("home_lat", la.toString()).putString("home_lon", lo.toString()).apply()
    }

    /** Ubicación de la casa (aprendida cuando el cargador responde), o null si aún no se sabe. */
    fun home(c: Context): Pair<Double, Double>? {
        val p = prefs(c)
        val la = p.getString("home_lat", null)?.toDoubleOrNull() ?: return null
        val lo = p.getString("home_lon", null)?.toDoubleOrNull() ?: return null
        return la to lo
    }

    fun distanceM(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val r = FloatArray(1); android.location.Location.distanceBetween(la1, lo1, la2, lo2, r); return r[0].toDouble()
    }

    /** Leíste el % hace menos de [RECENT_READING_MS]: al terminar el viaje no se vuelve a preguntar. */
    fun readRecently(c: Context): Boolean {
        val p = prefs(c)
        return !p.getBoolean("arrival_est", false) && p.getInt("arrival_soc", -1) >= 0 &&
            System.currentTimeMillis() - p.getLong("arrival_ms", 0L) < RECENT_READING_MS
    }

    fun arrivalSoc(c: Context) = prefs(c).getInt("arrival_soc", -1).takeIf { it >= 0 }
    fun deliveredKwh(c: Context) = prefs(c).getFloat("kwh_since_arrival", 0f).toDouble()

    /** Para la pila en dos tonos: el % con que llegó, si desde entonces el cargador le agregó algo (≥ 1 %). */
    fun chargeBase(c: Context): Double? {
        val a = arrivalSoc(c) ?: return null
        val soc = estimatedSoc ?: return null
        a.toDouble().takeIf { deliveredKwh(c) > 0.05 && soc >= a + 1 }?.let { return it }
        return doneFrom(c)?.toDouble()
    }

    /**
     * Carga que terminó llenándolo (4-dic, pedido del usuario: la última pila mantiene toda la información): con qué %
     * llegó. Vale mientras siga lleno y sin moverse (un viaje nuevo cambia la llegada y esto deja de valer).
     */
    private fun doneFrom(c: Context): Int? {
        val p = prefs(c)
        val from = p.getInt("done_from", -1).takeIf { it in 0..98 } ?: return null
        val soc = estimatedSoc ?: return null
        return from.takeIf { p.getInt("arrival_soc", -1) == 100 && p.getFloat("kwh_since_arrival", 0f) < 0.05f && soc >= 99 }
    }

    /** Hora a la que se llenó (la de [doneFrom]), para la pilita verde. */
    fun doneAtMs(c: Context): Long? = doneFrom(c)?.let { prefs(c).getLong("done_ms", 0L).takeIf { it > 0 } }

    // ------------------------------------------------------------ detener al llegar al % objetivo

    var onTargetReached: ((Int) -> Unit)? = null

    private fun checkTarget(c: Context, st: ChargerStatus) {
        val target = target(c)
        val soc = estimatedSoc ?: return
        if (target in 1..99 && st.charging && soc >= target) {
            fullDetector.onStopCommand(System.currentTimeMillis())
            runCatching { client(c).use { it.connect().set(18, "false") } }
                .onSuccess { Log.i(TAG, "carga detenida al llegar a $target %"); onTargetReached?.invoke(target) }
        }
    }

    // ------------------------------------------------------------ auto lleno: 100 % a ABRP

    private var lastLoggedState: String? = null

    /**
     * Cada lectura pasa por el detector; cada cambio de estado queda en estados_carga.csv (para revisar si se
     * equivoca). Al detectar el llenado: % estimado = 100, se envía soc 100 a ABRP y se avisa al usuario.
     */
    private fun checkFull(c: Context, st: ChargerStatus) {
        val candidate = fullDetector.onStatus(st.atMs, st.state, st.switchOn, estimatedSoc)
        val action = when {
            fullVerifier.active -> fullVerifier.onStatus(st.atMs, st.state)
            candidate -> fullVerifier.begin(st.atMs)
            else -> FullChargeVerifier.Action.NONE
        }
        val full = action == FullChargeVerifier.Action.FULL
        val note = when (action) {
            FullChargeVerifier.Action.RESTART -> "reinicio ${fullVerifier.attempt}/${FullChargeVerifier.ATTEMPTS}"
            FullChargeVerifier.Action.NOT_FULL -> "no estaba lleno"
            else -> ""
        }
        if (note.isNotEmpty()) Events.add("validación de lleno: $note")
        if (action == FullChargeVerifier.Action.RESTART) restartForCheck(c)
        if (st.state != lastLoggedState || full || note.isNotEmpty()) {
            lastLoggedState = st.state
            runCatching {
                val f = java.io.File(c.getExternalFilesDir(null) ?: c.filesDir, "estados_carga.csv")
                if (!f.exists()) f.writeText("hora,estado,interruptor,amperes,kW,pct_estimado,lleno,validacion\n")
                val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                f.appendText("%s,%s,%s,%d,%.1f,%s,%s\n".format(java.util.Locale.US, fmt.format(java.util.Date(st.atMs)), st.state,
                    st.switchOn, st.amps, st.powerKw, estimatedSoc?.let { "%.0f".format(java.util.Locale.US, it) } ?: "", if (full) "SI" else "", note))
            }
        }
        if (!full) return
        // 20-dic (pedido del usuario: "la pila quedó verde" en una carga parcial): si la sonda CAN dice que la batería no
        // está llena (bajo 93 %; el auto corta cerca de 95), fue una pausa o un corte, no "lleno": se queda con el % real
        Sonda.reciente(c)?.takeIf { it < 93 }?.let { s ->
            Events.add("el cargador dejó de entregar con la batería en %.1f %% (sonda): carga parcial, no lleno".format(s))
            estimatedSoc = s; return }
        Log.i(TAG, "auto lleno: carga terminada por el auto")
        markFull(c)
        Thread({
            // Hasta 5 intentos (sin internet un rato, por ejemplo)
            repeat(5) { i ->
                val r = Abrp.send(Abrp.buildTlm(System.currentTimeMillis() / 1000, null, null, null, null, null, soc = 100))
                Log.i(TAG, "ABRP 100 %: $r")
                if (r == "ok") { onFull?.invoke(); return@Thread }
                Thread.sleep(60_000L * (i + 1))
            }
            onAlert?.invoke("ABRP sin el 100 %", "El auto se llenó pero no se pudo avisar a ABRP (sin internet o error).")
        }, "abrp-lleno").apply { isDaemon = true; start() }
    }

    /** Vuelve a iniciar la carga para comprobar el llenado: apagar y encender el interruptor (DP 18). */
    private fun restartForCheck(c: Context) {
        runCatching {
            client(c).use { t -> t.connect(); t.set(18, "false"); Thread.sleep(5_000); t.set(18, "true") }
        }.onSuccess { fullVerifier.restarted(System.currentTimeMillis()); Log.i(TAG, "carga reiniciada para validar lleno (${fullVerifier.attempt})") }
         .onFailure { fullVerifier.abort(); Events.add("validación de lleno cancelada: no se pudo reiniciar (${it.message})") }
    }

    /** Desde ahora el % estimado parte de 100 (como si hubiera llegado con 100 %). */
    /** Muestra de salud de la batería (solo cargas largas con % reales en ambos extremos). */
    private fun recordHealth(c: Context, from: Int, to: Int, kwh: Double) {
        val cap = runCatching { BatteryHealth(c).record(System.currentTimeMillis(), from, to, kwh) }.getOrNull() ?: return
        Events.add("salud de batería: $from→$to %% con %.1f kWh ⇒ ≈ %.1f kWh".format(kwh, cap))
    }

    private fun markFull(c: Context) {
        val st = last
        // Aprender la eficiencia: llegó con X %, se entregaron N kWh y quedó en 100 %
        val p = prefs(c)
        val arrival = p.getInt("arrival_soc", -1)
        val delivered = p.getFloat("kwh_since_arrival", 0f).toDouble()
        if (arrival >= 0 && !p.getBoolean("arrival_est", false)) recordHealth(c, arrival, 100, delivered)
        if (arrival in 0..90 && delivered >= 2 && !p.getBoolean("arrival_est", false)) {
            val observed = (100 - arrival) / 100.0 * BATTERY_KWH / delivered
            if (observed in 0.6..1.0) {
                val eff = 0.7 * efficiency(c) + 0.3 * observed
                p.edit().putFloat("eff", eff.toFloat()).apply()
                Log.i(TAG, "eficiencia aprendida al llenarse: %.3f (observada %.3f)".format(eff, observed))
            }
        }
        val real = Sonda.reciente(c)
        prefs(c).edit().putInt("arrival_soc", real?.let { Math.round(it).toInt() } ?: 100).putBoolean("arrival_est", false).putInt("confirmed_soc", 100).putFloat("kwh_live", 0f).putFloat("kwh_since_arrival", 0f)
            .putInt("done_from", if (arrival in 0..99 && delivered > 0.05) arrival else -1).putLong("done_ms", System.currentTimeMillis()).putInt("done_soc", real?.let { Math.round(it).toInt() } ?: 100)
            .putFloat("baseline_total", st?.totalKwh?.toFloat() ?: -1f).putFloat("last_estimate", (real ?: 100.0).toFloat()).apply()
        estimatedSoc = real ?: 100.0
    }

    // ------------------------------------------------------------ si cambia la IP del cargador

    private fun rediscover(c: Context) {
        val found = scan(c, prefs(c).getString("key", "")!!)
        if (found != null) {
            prefs(c).edit().putString("ip", found).apply()
            Log.i(TAG, "cargador encontrado en $found")
        }
    }

    /** Busca en la red Wi‑Fi actual (/24) el cargador que responde con esa clave local. Bloqueante (~10 s). */
    fun scan(c: Context, key: String): String? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val la = cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.firstOrNull { it.address is Inet4Address } ?: return null
        if (la.prefixLength < 24) return null
        val base = la.address.address
        val pool = Executors.newFixedThreadPool(24)
        val found = (1..254).map { i ->
            val ip = "%d.%d.%d.%d".format(base[0].toInt() and 255, base[1].toInt() and 255, base[2].toInt() and 255, i)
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
}
