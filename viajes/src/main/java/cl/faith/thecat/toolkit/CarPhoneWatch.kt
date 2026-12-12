package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import org.json.JSONObject

/**
 * Respaldo por Bluetooth de los avisos del teléfono cámara del auto (sirve sin internet, a 10–30 m):
 * el teléfono anuncia su estado en la señal "JAC-Cam" y aquí se lee sin conectarse, escaneando unos segundos
 * cada 2 minutos (cada 30 s con la barrita de la cámara a la vista). Estado: [versión, batería %, banderas: 1 cargando,
 * 2 alarma reciente, 4 modo robo, 8 calibrada, 16 ve el tablero, 32 lee sus números, 64 el auto anda].
 * Con 64 empieza el viaje (verlo por Bluetooth ya dice que el Moto va en el auto); mientras el teléfono ve el tablero
 * encendido (16) se escanea cada ~30 s para no atrasar ese inicio.
 * No repite lo que ya llegó por Firebase.
 */
object CarPhoneWatch {
    @Volatile private var running = false
    /** Escanear más seguido (la barrita de la cámara está a la vista, manejando). */
    @Volatile var fast = false
    /** Hasta cuándo escanear seguido porque el auto está encendido (se ve el tablero) y aún no hay viaje. */
    @Volatile private var nearUntil = 0L
    @Volatile private var afterTripUntil = 0L

    fun start(c: Context) {
        if (running || Edition.amigos) return
        running = true
        Thread {
            while (running) {
                // Con el enlace en vivo funcionando el estado llega solo: no hace falta escanear
                if (!SidekickLive.alive) runCatching { scanOnce(c.applicationContext) }
                var waited = 0
                // Manejando y 20 min después (para la lectura final y el fin de viaje): cada ~30 s
                if (Drive.active) afterTripUntil = System.currentTimeMillis() + 20 * 60_000L
                while (waited < 120_000 && !((fast || Drive.active || System.currentTimeMillis() < maxOf(nearUntil, afterTripUntil)) && waited >= 22_000)) {
                    Thread.sleep(2_000); waited += 2_000
                    // Enlace conectado pero sin estado: reconectar sin esperar el escaneo (el Sidekick conectado no se anuncia)
                    runCatching { SidekickLive.watchdog(c.applicationContext) }
                }
            }
        }.apply { isDaemon = true; name = "telefono-auto" }.start()
    }

    /** Respondió a una orden por Bluetooth: cuenta como visto ahora. */
    fun markSeen(c: Context) {
        val j = lastSeen(c) ?: JSONObject()
        c.getSharedPreferences("vigilancia", 0).edit().putString("ble", j.put("ts", System.currentTimeMillis()).toString()).apply()
    }

    /** El Sidekick (G100) se vio por Bluetooth hace poco: está en el auto. */
    fun sidekickNear(c: Context) = System.currentTimeMillis() - (lastSeen(c)?.optLong("ts") ?: 0L) < 10 * 60_000L

    fun lastSeen(c: Context): JSONObject? = c.getSharedPreferences("vigilancia", 0).getString("ble", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Minutos desde 1970 módulo 65536 (dos bytes) → hora absoluta, suponiendo que es del último mes y medio. */
    private fun minuteAt(lo: Int, hi: Int, now: Long): Long {
        val nowMin = now / 60_000L
        val back = (nowMin - (lo or (hi shl 8))) and 0xFFFF
        return (nowMin - back) * 60_000L
    }

    /**
     * Versión 2 del estado (3-dic, respaldo sin internet): [2, batería, banderas, % del tablero (255 nada, 254 "--"),
     * hora de la lectura (2 bytes, minutos), n° de fin de viaje (sacado del soporte), su hora (2 bytes), contador].
     * Se pasa por el mismo camino que los avisos de Firebase; lo que ya llegó por internet no cambia nada.
     */
    private fun dashOverBle(c: Context, d: ByteArray, now: Long) {
        val p = c.getSharedPreferences("vigilancia", 0)
        val soc = d[3].toInt() and 255
        val at = minuteAt(d[4].toInt() and 255, d[5].toInt() and 255, now)
        if (soc != 255 && at > p.getLong("ble_lectura_ms", 0L) && now - at < 12 * 3600_000L) {
            p.edit().putLong("ble_lectura_ms", at).apply()
            val low = soc == 254
            val v = if (low) -1 else soc.coerceIn(0, 100)
            Events.init(c); Events.add("Sidekick por Bluetooth: tablero ${if (low) "--" else "$v %"} (leído a las ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(at))})")
            if (Drive.active && at >= Drive.startedAt - 5 * 60_000L) {
                if (!low && !Drive.sidekickStart) Vigilancia.onMessage(c, JSONObject().put("t", "bateria").put("soc", v).put("lectura_ts", at).put("salida", true))
                Vigilancia.onMessage(c, JSONObject().put("t", "bateria_viaje").put("soc", v).put("bajo10", low).put("ts", at))
            } else if (!low && !Drive.active) Vigilancia.onMessage(c, JSONObject().put("t", "bateria").put("soc", v).put("lectura_ts", at))
        }
        val seq = d[6].toInt() and 255
        val last = p.getInt("ble_fin", -1)
        if (seq != last) {
            p.edit().putInt("ble_fin", seq).apply()
            val endAt = minuteAt(d[7].toInt() and 255, d[8].toInt() and 255, now)
            // El minuto se redondea hacia abajo: +59 s para no quedar antes del inicio del viaje
            if (last >= 0 && seq != 0) Vigilancia.onMessage(c, JSONObject().put("t", "fin_viaje").put("ts", endAt + 59_000L))
        }
    }

    @SuppressLint("MissingPermission")
    private fun scanOnce(c: Context) {
        val bt = c.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!bt.isEnabled) return
        val scanner = bt.bluetoothLeScanner ?: return
        val uuid = ParcelUuid.fromString(CamLink.SERVICE)
        var data: ByteArray? = null
        var device: android.bluetooth.BluetoothDevice? = null
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) { device = r.device; r.scanRecord?.getServiceData(uuid)?.let { data = it } }
        }
        scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(uuid).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), cb)
        Thread.sleep(8_000)
        runCatching { scanner.stopScan(cb) }
        // Visto: se queda conectado para recibir todo en vivo (si el Sidekick tiene el enlace)
        device?.let { dv -> runCatching { SidekickLive.ensure(c, dv) } }
        val d = data ?: return
        onStatus(c, d, System.currentTimeMillis())
    }

    /** Estado del Sidekick (del anuncio o del enlace en vivo): bandera, batería del tablero, fin de viaje, alarma… */
    fun onStatus(c: Context, d: ByteArray, now: Long) {
        if (d.size < 3 || d[0].toInt() !in 1..2) return
        val pct = d[1].toInt() and 255; val flags = d[2].toInt() and 255
        val j = JSONObject().put("ts", now).put("bateria", pct)
            .put("cargando", flags and 1 != 0).put("robo", flags and 4 != 0).put("calibrada", flags and 8 != 0)
            .put("tablero", flags and 16 != 0).put("lee", flags and 32 != 0).put("anda", flags and 64 != 0)
        // Para la barrita (3-dic): batería del tablero con la hora de su lectura (-1 = "--", bajo 10 %) y la velocidad leída en el último minuto
        if (d[0].toInt() == 2 && d.size >= 10) {
            val soc = d[3].toInt() and 255
            if (soc != 255) {
                val ms = minuteAt(d[4].toInt() and 255, d[5].toInt() and 255, now)
                j.put("tablero_soc", if (soc == 254) -1 else soc).put("tablero_ms", ms)
                // 10-dic (pedido del usuario): la última lectura recibida queda guardada aparte para la barrita, aunque
                // los estados siguientes no traigan lectura
                val pr = c.getSharedPreferences("vigilancia", 0)
                if (ms >= pr.getLong("ultima_soc_ms", 0L)) pr.edit().putInt("ultima_soc", if (soc == 254) -1 else soc).putLong("ultima_soc_ms", ms).apply()
            }
            if (d.size >= 11 && (d[10].toInt() and 255) != 255) j.put("vel", d[10].toInt() and 255)
            // Byte 11 (7-dic, solo por el enlace en vivo): anillo Power/Charge del tablero (0–100 Power, 101–201 Charge)
            if (d.size >= 12 && (d[11].toInt() and 255) != 255) (d[11].toInt() and 255).let { r ->
                if (r <= 100) j.put("anillo_power", r) else j.put("anillo_charge", r - 101)
            }
            // Bytes 12 y 13 (12-dic, enlace en vivo): marcha del tablero (P/R/N/D) y crucero (km/h, 0 = puesto sin número)
            if (d.size >= 13 && (d[12].toInt() and 255) != 255) j.put("marcha", (d[12].toInt() and 255).toChar().toString())
            if (d.size >= 14 && (d[13].toInt() and 255) != 255) j.put("crucero", d[13].toInt() and 255)
        }
        c.getSharedPreferences("vigilancia", 0).edit().putString("ble", j.toString()).apply()
        if (d[0].toInt() == 2 && d.size >= 10) runCatching { dashOverBle(c, d, now) }
        if (flags and 64 != 0) Drive.onCarPhoneMoving(c)
        else if (flags and 16 != 0 && !Drive.active) nearUntil = now + 5 * 60_000L

        val h = Vigilancia.history(c)
        fun recent(type: String, contains: String, ms: Long): Boolean {
            for (i in h.length() - 1 downTo 0) {
                val j = h.optJSONObject(i) ?: continue
                if (now - j.optLong("ts") > ms) break
                if (j.optString("t") == type && j.optString("texto").contains(contains)) return true
            }
            return false
        }
        // Alarma escuchada hace poco y no avisada por internet
        if (flags and 2 != 0 && !recent("alarma", "", 600_000))
            Vigilancia.onMessage(c, JSONObject().put("t", "alarma").put("ts", now)
                .put("texto", "El teléfono del auto escuchó la alarma (aviso por Bluetooth)."))
        // Batería baja sin cargar, una vez por umbral (si no llegó ya por internet en las últimas 2 h)
        if (flags and 1 == 0) {
            val prefs = c.getSharedPreferences("vigilancia", 0)
            val warned = prefs.getInt("ble_bat_avisado", 101)
            val t = intArrayOf(20, 10, 5).firstOrNull { pct <= it && warned > it && (it == 5 || pct > it - 10) }
            if (t != null) {
                prefs.edit().putInt("ble_bat_avisado", t).apply()
                if (!recent("info", "Batería del teléfono del auto", 2 * 3600_000L))
                    Vigilancia.onMessage(c, JSONObject().put("t", "info").put("ts", now)
                        .put("texto", "Batería del teléfono del auto: $pct % y no está cargando (visto por Bluetooth)."))
            }
        } else c.getSharedPreferences("vigilancia", 0).edit().putInt("ble_bat_avisado", 101).apply()
    }
}
