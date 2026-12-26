package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.location.LocationManager
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Coordinación con la sonda CAN (22-dic, pedido del usuario: "si me alejo del auto, que el Sidekick tome el control").
 *
 * La sonda pone un resumen en su anuncio Bluetooth (datos de fabricante 0xFFFF: 'J', versión 1, estado, %, kW, V, A,
 * 12 V, carga en curso o la última). El Sidekick no se conecta: deja un escaneo filtrado que Android pasa al chip
 * Bluetooth y que solo despierta a la app cuando aparece la sonda (con el auto apagado la sonda duerme y no anuncia:
 * el Sidekick no gasta nada esperando).
 *
 * Si el anuncio dice que el Moto está conectado, el Toolkit hace todo y aquí no se hace nada. Si no, al terminar una
 * carga, el resumen (inicio, fin, kWh, % de entrada y salida, lugar) va al Moto, que la registra
 *    (evita duplicados si él también vio parte de la carga).
 * A ABRP no se manda nada (22-dic, pedido del usuario: solo manejando, lo hace el Toolkit).
 * Hibernado: nada (el ahorro apaga el Bluetooth).
 */
class SondaEscucha(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val toMoto: (String, JSONObject) -> Unit,
) {
    data class Resumen(
        val bus: Boolean, val cargando: Boolean, val moto: Boolean, val cargaFin: Boolean, val fresco: Boolean,
        val soc: Double?, val kw: Double, val v: Double, val a: Double, val v12: Double?,
        val kwh: Double, val min: Int, val soc0: Double?, val seq: Int, val edadS: Int, val ms: Long,
    )

    @Volatile var ultimo: Resumen? = null; private set
    @Volatile private var escaneando = false
    @Volatile private var activo = false
    private val prefs = ctx.getSharedPreferences("sonda", 0)

    private val cb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) { leer(r) }
        override fun onBatchScanResults(l: MutableList<ScanResult>) { l.forEach { leer(it) } }
        override fun onScanFailed(code: Int) { escaneando = false; log("sonda: escaneo falló ($code)") }
    }

    private fun leer(r: ScanResult) {
        val d = r.scanRecord?.getManufacturerSpecificData(0xFFFF) ?: return
        if (d.size < 18 || d[0] != 'J'.code.toByte() || d[1].toInt() != 1) return
        fun u(i: Int) = d[i].toInt() and 0xFF
        fun s16(i: Int) = (u(i) or (u(i + 1) shl 8)).toShort().toInt()
        fun u16(i: Int) = u(i) or (u(i + 1) shl 8)
        val f = u(2)
        val nuevo = Resumen(
            bus = f and 1 != 0, cargando = f and 2 != 0, moto = f and 4 != 0, cargaFin = f and 8 != 0, fresco = f and 16 != 0,
            soc = u(3).takeIf { it != 255 }?.let { it / 2.0 }, kw = s16(4) / 10.0, v = u16(6) / 10.0, a = s16(8) / 10.0,
            v12 = u(10).takeIf { it > 50 }?.let { it / 10.0 }, kwh = u16(11) / 100.0, min = u16(13),
            soc0 = u(15).takeIf { it != 255 }?.let { it / 2.0 }, seq = u(16), edadS = u(17), ms = System.currentTimeMillis(),
        )
        val antes = ultimo
        ultimo = nuevo
        if (antes == null || System.currentTimeMillis() - antes.ms > 5 * 60_000L) log("sonda: a la vista (%s)".format(texto(nuevo)))
    }

    fun texto(r: Resumen? = ultimo): String {
        r ?: return "sonda: nunca vista"
        val hace = (System.currentTimeMillis() - r.ms) / 1000
        return buildString {
            append(r.soc?.let { "%.1f %%".format(it) } ?: "sin %")
            if (r.cargando) append(", cargando %.1f kW (%.2f kWh en %d min)".format(-r.kw, r.kwh, r.min))
            r.v12?.let { append(", 12 V: %.1f".format(it)) }
            if (r.moto) append(", Moto conectado")
            append(", hace ${if (hace < 120) "$hace s" else "${hace / 60} min"}")
        }
    }

    fun start() {
        if (activo) return
        activo = true
        thread(name = "sonda-escucha", isDaemon = true) {
            while (activo) {
                runCatching { asegurarEscaneo() }.onFailure { log("sonda: $it") }
                runCatching { revisar() }.onFailure { log("sonda: $it") }
                runCatching { Thread.sleep(30_000) }
            }
        }
    }

    fun stop() { activo = false; detener() }

    @SuppressLint("MissingPermission")
    private fun asegurarEscaneo() {
        val bt = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!bt.isEnabled) { escaneando = false; return }   // Bluetooth apagado (hibernado): al volver se reanuda
        if (escaneando) return
        val sc = bt.bluetoothLeScanner ?: return
        val filtro = ScanFilter.Builder().setManufacturerData(0xFFFF, byteArrayOf('J'.code.toByte(), 1), byteArrayOf(-1, -1)).build()
        val ajustes = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        sc.startScan(listOf(filtro), ajustes, cb)
        escaneando = true
        log("sonda: escuchando su anuncio (escaneo filtrado)")
    }

    @SuppressLint("MissingPermission")
    private fun detener() {
        runCatching { ctx.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(cb) }
        escaneando = false
    }

    private fun revisar() {
        val r = ultimo ?: return
        val ahora = System.currentTimeMillis()
        if (ahora - r.ms > 90_000 || r.moto) return            // sin anuncio reciente, o el Moto está a cargo
        // 25-dic (pedido del usuario: "ver el SOC en línea transmitiéndolo por Sidekick"): el % al Moto al cambiar o cada 5 min
        r.soc?.let { s ->
            if (Math.abs(s - prefs.getFloat("soc_enviado", -10f)) >= 0.5 || ahora - prefs.getLong("soc_enviado_ms", 0L) > 5 * 60_000L) {
                prefs.edit().putFloat("soc_enviado", s.toFloat()).putLong("soc_enviado_ms", ahora).apply()
                toMoto("sonda_soc", JSONObject().put("soc", s).put("kw", r.kw).put("cargando", r.cargando)
                    .put("v12", r.v12 ?: JSONObject.NULL).put("ms", r.ms - r.edadS * 1000L))
            }
        }
        // Fin de carga: el resumen al Moto (una vez por carga)
        if (r.cargaFin && r.min > 0) {
            val fin = r.ms - 120_000L                           // la sonda la da por terminada a los 2 min sin cargar
            val ini = fin - r.min * 60_000L
            val clave = ini / (10 * 60_000L)
            if (prefs.getLong("carga_avisada", -1) != clave) {
                prefs.edit().putLong("carga_avisada", clave).apply()
                val l = ubicacion()
                val j = JSONObject().put("inicio", ini).put("fin", fin).put("kwh", r.kwh).put("min", r.min)
                    .put("soc0", r.soc0 ?: JSONObject.NULL).put("soc1", r.soc ?: JSONObject.NULL)
                l?.let { j.put("lat", it.first).put("lon", it.second) }
                toMoto("sonda_carga", j)
                log("sonda: carga terminada sin el Moto: %.2f kWh, %s → %s %%, aviso al Moto".format(r.kwh, r.soc0, r.soc))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun ubicacion(): Pair<Double, Double>? = runCatching {
        val lm = ctx.getSystemService(LocationManager::class.java)
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
            ?.let { it.latitude to it.longitude }
    }.getOrNull()
}
