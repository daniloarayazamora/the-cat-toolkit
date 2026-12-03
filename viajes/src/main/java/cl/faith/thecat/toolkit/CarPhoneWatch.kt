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

    fun start(c: Context) {
        if (running || Edition.amigos) return
        running = true
        Thread {
            while (running) {
                runCatching { scanOnce(c.applicationContext) }
                var waited = 0
                while (waited < 120_000 && !((fast || System.currentTimeMillis() < nearUntil) && waited >= 22_000)) { Thread.sleep(2_000); waited += 2_000 }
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

    @SuppressLint("MissingPermission")
    private fun scanOnce(c: Context) {
        val bt = c.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!bt.isEnabled) return
        val scanner = bt.bluetoothLeScanner ?: return
        val uuid = ParcelUuid.fromString(CamLink.SERVICE)
        var data: ByteArray? = null
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) { r.scanRecord?.getServiceData(uuid)?.let { data = it } }
        }
        scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(uuid).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), cb)
        Thread.sleep(8_000)
        runCatching { scanner.stopScan(cb) }
        val d = data ?: return
        if (d.size < 3 || d[0].toInt() != 1) return
        val pct = d[1].toInt() and 255; val flags = d[2].toInt() and 255
        val now = System.currentTimeMillis()
        c.getSharedPreferences("vigilancia", 0).edit().putString("ble", JSONObject().put("ts", now).put("bateria", pct)
            .put("cargando", flags and 1 != 0).put("robo", flags and 4 != 0).put("calibrada", flags and 8 != 0)
            .put("tablero", flags and 16 != 0).put("lee", flags and 32 != 0).put("anda", flags and 64 != 0).toString()).apply()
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
