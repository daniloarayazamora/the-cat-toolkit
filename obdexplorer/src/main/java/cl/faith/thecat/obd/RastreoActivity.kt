package cl.faith.thecat.obd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Rastreo de Bluetooth (8-dic, pedido del usuario): ¿el auto expone algo más que el audio? (la app "JAC EV" no se
 * distribuye en Latinoamérica). Busca equipos por Bluetooth clásico y BLE, muestra lo que anuncian y, al tocar uno,
 * lista sus servicios: perfiles clásicos por SDP (audio, manos libres, agenda, puerto serie…) o servicios BLE (GATT),
 * leyendo las características que se dejan leer. Solo lee: nunca escribe nada en el equipo.
 */
@SuppressLint("MissingPermission", "SetTextI18n")
class RastreoActivity : Activity() {

    private val scope = MainScope()
    private var job: Job? = null
    private lateinit var adapter: BluetoothAdapter
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private lateinit var listScroll: ScrollView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private val logText = StringBuilder()
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    private lateinit var logFile: File

    private class Visto(val d: BluetoothDevice, var tipo: String, var rssi: Int, var detalle: String = "", var uuids: List<String> = emptyList())
    private val vistos = linkedMapOf<String, Visto>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        adapter = getSystemService(BluetoothManager::class.java).adapter
        val dir = getExternalFilesDir(null) ?: filesDir
        logFile = File(dir, "rastreo_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt")
        setContentView(buildUi())
        if (!hasPermissions()) requestPermissions(perms(), 1)
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun perms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    private fun hasPermissions() = perms().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun log(msg: String) {
        val line = "[${time.format(Date())}] $msg"
        runOnUiThread {
            logText.append(line).append('\n')
            logView.append(msg + "\n")
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
            runCatching { logFile.appendText(line + "\n") }
        }
    }

    // ------------------------------------------------------------ búsqueda

    private fun scan() {
        if (job?.isActive == true) return
        if (!hasPermissions()) { requestPermissions(perms(), 1); return }
        if (!adapter.isEnabled) { status.text = "Enciende el Bluetooth y vuelve a buscar."; return }
        job = scope.launch {
            status.text = "Buscando 20 s (clásico + BLE)…"; buscando = true
            log("=== Búsqueda — ${Build.MANUFACTURER} ${Build.MODEL} ===")
            for (d in adapter.bondedDevices) {
                vistos.getOrPut(d.address) { Visto(d, "emparejado", 0) }.detalle = clase(d)
            }
            val rx = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    @Suppress("DEPRECATION")
                    val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                    val v = vistos.getOrPut(d.address) { Visto(d, "clásico", rssi) }
                    if (v.tipo == "emparejado") v.tipo = "emparejado+visible"
                    v.rssi = rssi; v.detalle = clase(d)
                    render()
                }
            }
            registerReceiver(rx, IntentFilter(BluetoothDevice.ACTION_FOUND))
            val cb = object : ScanCallback() {
                override fun onScanResult(type: Int, r: ScanResult) {
                    val v = vistos.getOrPut(r.device.address) { Visto(r.device, "BLE", r.rssi) }
                    if (v.tipo == "clásico") v.tipo = "clásico+BLE"
                    v.rssi = r.rssi
                    val rec = r.scanRecord
                    val su = rec?.serviceUuids?.map { corto(it.uuid) } ?: emptyList()
                    val md = rec?.manufacturerSpecificData?.let { m ->
                        (0 until m.size()).joinToString(" ") { k -> "fab 0x%04X=%s".format(m.keyAt(k), hex(m.valueAt(k))) }
                    } ?: ""
                    v.uuids = su
                    v.detalle = listOfNotNull(
                        if (r.isConnectable) "conectable" else "solo anuncia",
                        rec?.deviceName?.takeIf { r.device.name == null }?.let { "nombre $it" },
                        su.takeIf { it.isNotEmpty() }?.joinToString(",")?.let { "servicios $it" },
                        md.takeIf { it.isNotEmpty() },
                    ).joinToString(" · ")
                    render()
                }
            }
            val scanner = adapter.bluetoothLeScanner
            runCatching { adapter.startDiscovery() }
            runCatching { scanner?.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb) }
            delay(20_000)
            runCatching { scanner?.stopScan(cb) }
            runCatching { adapter.cancelDiscovery() }
            unregisterReceiver(rx)
            for (v in ordenados()) log("${v.d.name ?: "(sin nombre)"} ${v.d.address} · ${v.tipo} · ${if (v.rssi != 0) "${v.rssi} dBm" else "-"} · ${v.detalle}")
            buscando = false
            val auto = vistos.values.any { prioridad(it) == 3 }
            status.text = "${vistos.size} equipos. Toca uno para ver sus servicios." +
                if (auto) "" else "\nNo apareció JAC EV: en la pantalla del auto abre Bluetooth → emparejar/agregar teléfono (queda visible) y busca de nuevo."
            render()
        }
    }

    private fun ordenados() = vistos.values.sortedWith(
        compareByDescending<Visto> { prioridad(it) }.thenByDescending { if (it.rssi == 0) -200 else it.rssi })

    /**
     * 3: el auto ("JAC EV", como se llama su Bluetooth); 2: parece de un auto (audio de auto, telemática);
     * 0: lo demás. La cámara JAC-Cam y los adaptadores de Android Auto son del usuario, no del auto.
     */
    private fun prioridad(v: Visto): Int {
        val n = (v.d.name ?: "").lowercase()
        if (n.startsWith("jac-cam") || n.startsWith("androidauto") || n.startsWith("smart")) return 0
        if (n.contains("jac ev") || n.contains("jacev") || n.contains("jac")) return 3
        if (Regex("""\bt-?box\b|e-?js|carkit|\bivi\b""").containsMatchIn(n)) return 2
        val c = v.d.bluetoothClass
        if (c?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO && c.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO) return 2
        return 0
    }

    private fun clase(d: BluetoothDevice): String {
        val c = d.bluetoothClass ?: return "clase ?"
        val mayor = when (c.majorDeviceClass) {
            BluetoothClass.Device.Major.AUDIO_VIDEO -> if (c.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO) "audio de auto" else "audio/video"
            BluetoothClass.Device.Major.PHONE -> "teléfono"
            BluetoothClass.Device.Major.COMPUTER -> "computador"
            BluetoothClass.Device.Major.WEARABLE -> "reloj/pulsera"
            BluetoothClass.Device.Major.PERIPHERAL -> "periférico"
            BluetoothClass.Device.Major.NETWORKING -> "red"
            BluetoothClass.Device.Major.UNCATEGORIZED -> "sin categoría"
            else -> "clase 0x%X".format(c.majorDeviceClass)
        }
        return mayor + " (0x%06X)".format(c.hashCode())
    }

    /** Botones por dirección: se actualizan en su lugar (si se rehace la lista, no se puede deslizar mientras busca). */
    private val botones = mutableMapOf<String, Button>()
    @Volatile private var buscando = false

    private fun texto(v: Visto) = (if (prioridad(v) == 3) "★★ " else if (prioridad(v) == 2) "★ " else "") +
        "${v.d.name ?: "(sin nombre)"}  ${if (v.rssi != 0) "${v.rssi} dBm" else ""}\n${v.d.address} · ${v.tipo} · ${v.detalle}"

    private fun render() = runOnUiThread {
        if (!buscando) {   // al terminar: ordenados, el auto primero
            list.removeAllViews()
            for (v in ordenados()) list.addView(boton(v))
            return@runOnUiThread
        }
        for (v in vistos.values) {
            val b = botones[v.d.address]
            if (b == null) list.addView(boton(v)) else b.text = texto(v)
        }
    }

    private fun boton(v: Visto): Button = (botones[v.d.address] ?: Button(this).apply {
        isAllCaps = false; textSize = 13f
        gravity = android.view.Gravity.START
        setOnClickListener { inspect(v) }
        botones[v.d.address] = this
    }).apply {
        text = texto(v)
        setTypeface(null, if (prioridad(v) > 0) Typeface.BOLD else Typeface.NORMAL)
        (parent as? ViewGroup)?.removeView(this)
    }

    // ------------------------------------------------------------ servicios de un equipo

    /** 8-dic (pedido del usuario): sin lista, directo al Bluetooth del auto, que se llama "JAC EV". */
    private fun esJac(n: String?) = n != null && n.lowercase().replace(" ", "").replace("-", "").contains("jacev")

    private fun conectarJac() {
        if (job?.isActive == true) { status.text = "Espera que termine lo anterior."; return }
        if (!hasPermissions()) { requestPermissions(perms(), 1); return }
        if (!adapter.isEnabled) { status.text = "Enciende el Bluetooth y vuelve a intentar."; return }
        listScroll.visibility = android.view.View.GONE
        job = scope.launch {
            log("=== Conectar a JAC EV — ${Build.MANUFACTURER} ${Build.MODEL} ===")
            var d: BluetoothDevice? = adapter.bondedDevices.firstOrNull { esJac(it.name) }
            if (d != null) log("JAC EV ya está emparejado con este teléfono: ${d.address}")
            else {
                status.text = "Buscando JAC EV (hasta 30 s)… deja la pantalla del auto en Bluetooth → emparejar teléfono."
                val found = CompletableDeferred<BluetoothDevice>()
                val rx = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        @Suppress("DEPRECATION")
                        val x = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                        if (esJac(x.name)) found.complete(x)
                    }
                }
                registerReceiver(rx, IntentFilter(BluetoothDevice.ACTION_FOUND).apply { addAction(BluetoothDevice.ACTION_NAME_CHANGED) })
                val cb = object : ScanCallback() {
                    override fun onScanResult(type: Int, r: ScanResult) {
                        if (esJac(r.device.name) || esJac(r.scanRecord?.deviceName)) found.complete(r.device)
                    }
                }
                val scanner = adapter.bluetoothLeScanner
                runCatching { adapter.startDiscovery() }
                runCatching { scanner?.startScan(cb) }
                d = withTimeoutOrNull(30_000) { found.await() }
                runCatching { scanner?.stopScan(cb) }
                runCatching { adapter.cancelDiscovery() }
                unregisterReceiver(rx)
            }
            if (d == null) {
                status.text = "No encontré JAC EV. En la pantalla del auto entra a Bluetooth → emparejar/agregar teléfono y vuelve a apretar."
                log("JAC EV no apareció en 30 s.")
                return@launch
            }
            log("JAC EV: ${d.address} · tipo ${when (d.type) { BluetoothDevice.DEVICE_TYPE_CLASSIC -> "clásico"; BluetoothDevice.DEVICE_TYPE_LE -> "BLE"; BluetoothDevice.DEVICE_TYPE_DUAL -> "clásico + BLE"; else -> "desconocido" }} · ${clase(d)}")
            if (d.type != BluetoothDevice.DEVICE_TYPE_LE) { sdp(d); escucharSpp(d) }
            if (d.type == BluetoothDevice.DEVICE_TYPE_LE || d.type == BluetoothDevice.DEVICE_TYPE_DUAL || d.type == BluetoothDevice.DEVICE_TYPE_UNKNOWN) gatt(d)
            status.text = "Listo. Aprieta Compartir y mándame el registro."
        }
    }

    private fun inspect(v: Visto) {
        if (job?.isActive == true) { status.text = "Espera que termine lo anterior."; return }
        job = scope.launch {
            log("=== ${v.d.name ?: "(sin nombre)"} ${v.d.address} (${v.tipo}) ===")
            if (v.tipo != "BLE") sdp(v.d)
            if (v.tipo.contains("BLE") || v.d.type == BluetoothDevice.DEVICE_TYPE_LE || v.d.type == BluetoothDevice.DEVICE_TYPE_DUAL) gatt(v.d)
            status.text = "Listo. Revisa el registro abajo o compártelo."
        }
    }

    /** Perfiles clásicos que anuncia el equipo (SDP). */
    private suspend fun sdp(d: BluetoothDevice) {
        status.text = "Preguntando perfiles clásicos (SDP)…"
        val got = CompletableDeferred<List<String>>()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                @Suppress("DEPRECATION")
                val dev = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                if (dev.address != d.address) return
                @Suppress("DEPRECATION")
                val arr = i.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                got.complete(arr?.map { (it as ParcelUuid).uuid.toString() } ?: emptyList())
            }
        }
        registerReceiver(rx, IntentFilter(BluetoothDevice.ACTION_UUID))
        adapter.cancelDiscovery()
        d.fetchUuidsWithSdp()
        val uuids = withTimeoutOrNull(15_000) { got.await() }
            ?: d.uuids?.map { it.uuid.toString() }?.also { log("(SDP no respondió; uso lo que Android ya sabía)") } ?: emptyList()
        unregisterReceiver(rx)
        if (uuids.isEmpty()) { log("Sin perfiles clásicos (o el equipo no está al alcance)."); return }
        val otros = mutableListOf<String>()
        for (u in uuids.distinct()) {
            val n = PERFILES[corto(UUID.fromString(u))]
            log("  perfil ${corto(UUID.fromString(u))}: ${n ?: "DESCONOCIDO (propio del fabricante)"}")
            if (n == null || !AUDIO.contains(corto(UUID.fromString(u)))) otros += n ?: u
        }
        log(if (otros.isEmpty()) "→ Solo audio, llamadas y agenda: nada más por Bluetooth clásico."
            else "→ Además del audio: ${otros.joinToString(", ")}")
    }

    /**
     * 8-dic: JAC EV anuncia un puerto serie (SPP, 1101) además del audio. Se conecta y SOLO escucha 45 s: registra
     * todo lo que mande el auto (hex y texto). No se envía ni un byte. Prueba el canal del SDP (seguro e inseguro) y,
     * si no, los canales RFCOMM 1–12 uno por uno, para saber en cuál está.
     */
    private suspend fun escucharSpp(d: BluetoothDevice) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val spp = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        adapter.cancelDiscovery()
        val intentos = mutableListOf<Pair<String, () -> android.bluetooth.BluetoothSocket>>(
            "SPP seguro" to { d.createRfcommSocketToServiceRecord(spp) },
            "SPP inseguro" to { d.createInsecureRfcommSocketToServiceRecord(spp) },
        )
        for (ch in 1..12) intentos += "canal $ch" to {
            d.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(d, ch) as android.bluetooth.BluetoothSocket
        }
        // 8-dic: el canal 1 resultó ser el manos libres (la radio saluda con AT+BRSF). Se prueban TODOS: cada uno que
        // abre se escucha 8 s (sin enviar nada) y se clasifica por lo que dice: AT+... = manos libres/auricular.
        val resumen = mutableListOf<String>()
        for ((nombre, hacer) in intentos) {
            runOnUiThread { status.text = "Puerto serie: probando $nombre…" }
            val so = runCatching { hacer() }.getOrNull() ?: continue
            val ok = runCatching { so.connect(); true }.getOrElse { log("  $nombre: no abre (${it.message})"); false }
            if (!ok) { runCatching { so.close() }; continue }
            log("  $nombre: ABRE — escucho 8 s, no envío nada…")
            val got = escuchar(so, 8_000)
            runCatching { so.close() }
            val txt = ascii(got)
            val que = when {
                got.isEmpty() -> "abre y no dice nada (posible puerto de datos que espera que le hablen)"
                txt.contains("AT+BRSF") || txt.contains("AT+CKPD") || txt.contains("AT+") -> "manos libres/auricular (comandos AT de llamada)"
                else -> "MANDA DATOS PROPIOS"
            }
            log("    → $nombre: $que")
            resumen += "$nombre: $que"
            kotlinx.coroutines.delay(1_500)   // que la radio suelte el canal antes del siguiente
        }
        log(if (resumen.isEmpty()) "→ Ningún canal abrió: el puerto serie no acepta conexiones (puede necesitar una app autorizada)."
            else "→ Resumen de canales:\n  " + resumen.joinToString("\n  "))
    }

    /** Lee lo que llegue durante [ms]; registra cada trozo. No escribe nada. */
    private fun escuchar(so: android.bluetooth.BluetoothSocket, ms: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val fin = System.currentTimeMillis() + ms
        val t = Thread {
            val buf = ByteArray(1024)
            try {
                while (System.currentTimeMillis() < fin) {
                    val n = so.inputStream.read(buf); if (n < 0) break
                    val b = buf.copyOf(n); synchronized(out) { out.write(b) }
                    log("    ← ${b.size} bytes: ${hex(b).take(300)}  \"${ascii(b).take(100)}\"")
                }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }
        while (System.currentTimeMillis() < fin && t.isAlive) Thread.sleep(200)
        return synchronized(out) { out.toByteArray() }
    }

    /** Servicios BLE (GATT): se conecta, lista todo y lee lo legible. */
    private suspend fun gatt(d: BluetoothDevice) {
        status.text = "Conectando por BLE…"
        val conn = CompletableDeferred<Boolean>(); val disc = CompletableDeferred<Boolean>()
        var lectura = CompletableDeferred<ByteArray?>()
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, st: Int, ns: Int) {
                if (ns == BluetoothProfile.STATE_CONNECTED) conn.complete(true)
                else { conn.complete(false); disc.complete(false); lectura.complete(null) }
            }
            override fun onServicesDiscovered(g: BluetoothGatt, st: Int) { disc.complete(st == BluetoothGatt.GATT_SUCCESS) }
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, st: Int) {
                lectura.complete(if (st == BluetoothGatt.GATT_SUCCESS) value else null)
            }
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < 33) lectura.complete(if (st == BluetoothGatt.GATT_SUCCESS) c.value else null)
            }
        }
        val g = d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE)
        try {
            if (withTimeoutOrNull(15_000) { conn.await() } != true) { log("BLE: no conectó (no acepta conexiones o está lejos)."); return }
            g.discoverServices()
            if (withTimeoutOrNull(15_000) { disc.await() } != true) { log("BLE: no entregó sus servicios."); return }
            var propios = 0
            for (s in g.services) {
                val sn = SERVICIOS_BLE[corto(s.uuid)]
                if (sn == null) propios++
                log("  servicio ${corto(s.uuid)}: ${sn ?: "PROPIO del fabricante"}")
                for (c in s.characteristics) {
                    val p = c.properties
                    val props = listOfNotNull(
                        "leer".takeIf { p and BluetoothGattCharacteristic.PROPERTY_READ != 0 },
                        "escribir".takeIf { p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 },
                        "avisa".takeIf { p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 },
                    ).joinToString("/")
                    var valor = ""
                    if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
                        lectura = CompletableDeferred()
                        val ok = g.readCharacteristic(c)
                        val b = if (ok) withTimeoutOrNull(4_000) { lectura.await() } else null
                        valor = b?.let { " = ${hex(it)}  \"${ascii(it)}\"" } ?: " (no se dejó leer)"
                    }
                    log("    car. ${corto(c.uuid)} [$props]$valor")
                }
            }
            log(if (propios > 0) "→ Tiene $propios servicio(s) BLE propios del fabricante: esto es lo interesante."
                else "→ Solo servicios BLE estándar.")
        } finally {
            runCatching { g.disconnect() }; delay(300); runCatching { g.close() }
        }
    }

    private fun share() {
        if (logText.isEmpty()) return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Rastreo Bluetooth del auto")
            putExtra(Intent.EXTRA_TEXT, logText.toString())
        }, "Compartir registro"))
    }

    // ------------------------------------------------------------ interfaz

    private fun buildUi() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        fitsSystemWindows = true
        addView(TextView(context).apply {
            textSize = 14f
            text = "Con el auto encendido aprieta el botón: se conecta a JAC EV y muestra lo que ofrece. Solo lee, no cambia nada."
        })
        addView(Button(context).apply { text = "Conectar a JAC EV"; textSize = 20f; setOnClickListener { conectarJac() } },
            LinearLayout.LayoutParams(MATCH, dp(72)))
        addView(LinearLayout(context).apply {
            addView(Button(context).apply { text = "Buscar todo"; setOnClickListener { listScroll.visibility = android.view.View.VISIBLE; scan() } }, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(Button(context).apply { text = "Compartir"; setOnClickListener { share() } }, LinearLayout.LayoutParams(0, WRAP, 1f))
        })
        status = TextView(context).apply { textSize = 15f; setTypeface(typeface, Typeface.BOLD); text = "Listo para buscar." }
        addView(status)
        list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        listScroll = ScrollView(context).apply { addView(list); visibility = android.view.View.GONE }
        addView(listScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        logView = TextView(context).apply { textSize = 12f; typeface = Typeface.MONOSPACE }
        logScroll = ScrollView(context).apply { addView(logView) }
        addView(logScroll, LinearLayout.LayoutParams(MATCH, 0, 2f))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }
        private fun ascii(b: ByteArray) = b.joinToString("") { val c = it.toInt() and 0xFF; if (c in 0x20..0x7E) c.toChar().toString() else "." }

        /** UUID de 16 bits si es de la base de Bluetooth, si no el UUID completo. */
        fun corto(u: UUID): String {
            val s = u.toString().lowercase()
            return if (s.endsWith("-0000-1000-8000-00805f9b34fb") && s.startsWith("0000")) s.substring(4, 8) else s
        }

        val AUDIO = setOf("110a", "110b", "110c", "110d", "110e", "110f", "111e", "111f", "1108", "1112", "112f", "1132", "1133", "1134", "1200", "1203", "1204", "1205", "1800", "1801")
        val PERFILES = mapOf(
            "1101" to "Puerto serie (SPP) — datos",
            "1103" to "Acceso telefónico (DUN)",
            "1105" to "Envío de archivos (OPP)",
            "1106" to "Transferencia de archivos (FTP)",
            "1108" to "Auricular (HSP)",
            "110a" to "Fuente de audio (A2DP)", "110b" to "Receptor de audio (A2DP)", "110d" to "Audio avanzado (A2DP)",
            "110c" to "Control remoto (AVRCP)", "110e" to "Control remoto (AVRCP)", "110f" to "Control remoto (AVRCP)",
            "1112" to "Auricular AG (HSP)",
            "1115" to "Red personal PANU", "1116" to "Red personal NAP (comparte internet)", "1117" to "Red personal GN",
            "111e" to "Manos libres (HFP)", "111f" to "Manos libres AG (HFP)",
            "112d" to "Acceso a SIM (SAP)",
            "112f" to "Agenda (PBAP)", "1132" to "Mensajes (MAP)", "1133" to "Mensajes (MAP)", "1134" to "Mensajes (MAP)",
            "1124" to "Teclado/mouse (HID)",
            "1200" to "Información del equipo (PnP)",
            "1203" to "Audio genérico", "1204" to "Telefonía genérica", "1205" to "Información del equipo",
            "1303" to "Video (VDP)",
            "1800" to "Acceso genérico", "1801" to "Atributos genéricos",
        )
        val SERVICIOS_BLE = mapOf(
            "1800" to "Acceso genérico (nombre)", "1801" to "Atributos genéricos", "180a" to "Información del equipo",
            "180f" to "Batería", "1805" to "Hora", "1812" to "Teclado/mouse (HID)", "fe2c" to "Google Fast Pair",
            "184e" to "Audio LE", "1844" to "Audio LE (volumen)", "1846" to "Audio LE (grupo)", "184f" to "Audio LE (difusión)",
        )
    }
}
