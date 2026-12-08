package cl.faith.thecat.obd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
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

/**
 * Prueba mínima de un enchufe OBD: ¿el adaptador prende?, ¿conecta por
 * Bluetooth?, ¿qué voltaje recibe?, ¿hay bus y responde alguna ECU?
 * Un botón, un veredicto y el registro listo para compartir.
 */
@SuppressLint("MissingPermission", "SetTextI18n")
class ProbarActivity : Activity() {

    private val scope = MainScope()
    private var job: Job? = null
    private var transport: Transport? = null
    private lateinit var adapter: BluetoothAdapter
    private lateinit var verdict: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var startBtn: Button
    private val logText = StringBuilder()
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var logFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        adapter = getSystemService(BluetoothManager::class.java).adapter
        setContentView(buildUi())
        if (!hasPermissions()) requestPermissions(perms(), 1)
    }

    override fun onDestroy() {
        scope.cancel()
        transport?.close()
        super.onDestroy()
    }

    // ------------------------------------------------------------ permisos

    private fun perms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = perms().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    // ------------------------------------------------------------ registro

    private fun log(msg: String) {
        val line = "[${time.format(Date())}] $msg"
        runOnUiThread {
            logText.append(line).append('\n')
            logView.append(msg + "\n")
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
            runCatching { logFile?.appendText(line + "\n") }
        }
    }

    private fun show(text: String, color: Int) = runOnUiThread {
        verdict.text = text
        verdict.setTextColor(color)
    }

    // ------------------------------------------------------------ prueba

    private fun start() {
        if (job?.isActive == true) return
        if (!hasPermissions()) { requestPermissions(perms(), 1); return }
        if (!adapter.isEnabled) { show("Enciende el Bluetooth del teléfono y vuelve a probar.", AMARILLO); return }
        logText.clear(); logView.text = ""
        val dir = getExternalFilesDir(null) ?: filesDir
        logFile = File(dir, "prueba_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt")
        startBtn.isEnabled = false
        job = scope.launch {
            try {
                run()
            } catch (e: Exception) {
                log("✖ ${e.message ?: e.javaClass.simpleName}")
                show("Error inesperado: ${e.message}", ROJO)
            } finally {
                transport?.close(); transport = null
                startBtn.isEnabled = true
                startBtn.text = "Probar de nuevo"
            }
        }
    }

    private suspend fun run() {
        log("Prueba de enchufe OBD — ${Build.MANUFACTURER} ${Build.MODEL}")
        show("1/4 Buscando el adaptador…", BLANCO)

        // 1. ¿El adaptador está prendido? (emparejados con nombre OBD + búsqueda)
        val bonded = adapter.bondedDevices.filter { looksLikeObd(it.name) }
        bonded.forEach { log("Emparejado: ${it.name} ${it.address}") }
        val seen = discover(10_000)
        val seenObd = seen.filter { looksLikeObd(it.value.first.name) || it.key in bonded.map { b -> b.address } }
        if (seenObd.isEmpty()) log("Ningún adaptador OBD visible en la búsqueda.")
        else seenObd.values.forEach { (d, how) -> log("Visible ($how): ${d.name} ${d.address}") }

        // 2. Conectar: primero los visibles, luego los emparejados
        show("2/4 Conectando por Bluetooth…", BLANCO)
        val candidates = (seenObd.values.map { it } + bonded.map { it to "emparejado" })
            .distinctBy { it.first.address to (it.second == "BLE") }
        var t: Transport? = null
        var who: BluetoothDevice? = null
        for ((d, how) in candidates) {
            log("Intentando ${d.name} (${if (how == "BLE") "BLE" else "clásico"})…")
            t = runCatching {
                if (how == "BLE") BleTransport.connect(this, d, ::log)
                else ClassicTransport.connect(adapter, d, ::log)
            }.onFailure { log("  no conectó: ${it.message}") }.getOrNull()
            if (t != null) { who = d; break }
        }
        if (t == null) {
            show(
                if (candidates.isEmpty())
                    "✖ No se encontró ningún adaptador.\n\nLo más probable: el enchufe no da corriente (pin 16) y el adaptador no prende. ¿Se encendió su luz?"
                else
                    "✖ El adaptador aparece pero no conecta.\n\nSi su luz está apagada, el enchufe no da corriente y el teléfono solo lo recuerda de antes.",
                ROJO,
            )
            return
        }
        transport = t
        log("✔ Conectado a ${who?.name}")

        // 3. Hablar con el ELM y medir el voltaje que le llega
        show("3/4 Hablando con el adaptador…", BLANCO)
        val elm = Elm(t, ::log)
        val atz = elm.cmd("ATZ", 5_000)
        elm.cmd("ATE0"); elm.cmd("ATS1"); elm.cmd("ATH1")
        val volts = Regex("(\\d+[.,]\\d+)").find(elm.cmd("ATRV"))?.value?.replace(',', '.')?.toDoubleOrNull()
        log("Voltaje en el adaptador: ${volts?.let { "%.1f V".format(it) } ?: "no se pudo leer"}")

        // 4. ¿Hay bus? Búsqueda automática de protocolo y pedido OBD estándar
        show("4/4 Buscando bus y ECUs…", BLANCO)
        elm.cmd("ATSP0")
        val r0100 = elm.cmd("0100", 15_000)
        val proto = elm.cmd("ATDP")
        val ecus = elm.parse(r0100).filter { it.data.firstOrNull() == 0x41 }.map { it.header }.distinct()
        var vin: String? = null
        if (ecus.isNotEmpty()) {
            vin = elm.parse(elm.cmd("0902", 5_000)).firstOrNull { it.data.firstOrNull() == 0x49 }
                ?.data?.drop(3)?.filter { it in 0x30..0x5A }?.joinToString("") { it.toChar().toString() }
            if (vin != null) log("VIN: $vin")
        }
        // Escucha pasiva corta (el clon anterior no la soportaba, se deja registrado)
        val sniff = listen(elm, 3_000)

        val v = volts?.let { "%.1f V".format(it) } ?: "?"
        val up = r0100.uppercase()
        when {
            ecus.isNotEmpty() -> show(
                "✔ FUNCIONA\nAdaptador prendido ($v), Bluetooth OK.\nResponden ${ecus.size} ECU: ${ecus.joinToString(", ")}\nProtocolo: $proto" +
                    (vin?.let { "\nVIN: $it" } ?: ""),
                VERDE,
            )
            sniff > 0 -> show(
                "◐ Hay tráfico en el bus ($sniff tramas escuchadas) pero nadie responde al OBD estándar.\nAdaptador $v. Este enchufe sirve para escuchar.",
                AMARILLO,
            )
            "CAN ERROR" in up || "BUS" in up -> show(
                "◐ Adaptador prendido ($v) y conectado, pero hay error en el bus CAN.\nPuede que el enchufe tenga corriente y no tenga CAN en pines 6/14, o que use otra velocidad.",
                AMARILLO,
            )
            else -> show(
                "◐ Adaptador prendido ($v) y conectado, pero ninguna ECU respondió (${up.lines().lastOrNull { it.isNotBlank() } ?: "sin respuesta"}).\nPrueba con el auto en ON (READY).",
                AMARILLO,
            )
        }
        log("Adaptador: ${atz.lines().lastOrNull() ?: "?"}")
        log("Fin de la prueba.")
    }

    /** Escucha pasiva con ATMA; devuelve cuántas tramas llegaron (0 si no soporta). */
    private suspend fun listen(elm: Elm, ms: Long): Int {
        val t = elm.transport
        t.drain()
        t.write("ATMA\r".toByteArray())
        val sb = StringBuilder()
        withTimeoutOrNull(ms) { while (true) sb.append(String(t.incoming.receive(), Charsets.ISO_8859_1)) }
        t.write("\r".toByteArray())
        delay(300)
        t.drain()
        val lines = sb.split('\r', '\n').map { it.trim().removePrefix(">") }.filter { it.isNotEmpty() && it != "ATMA" }
        return when {
            lines.any { it == "?" } -> { log("Escucha pasiva (ATMA): no soportada por este adaptador"); 0 }
            else -> {
                val frames = lines.filter { it.matches(Regex("[0-9A-Fa-f ]{5,}")) }
                log("Escucha pasiva 3 s: ${frames.size} tramas" + if (frames.isNotEmpty()) "\n  " + frames.take(10).joinToString("\n  ") else "")
                frames.size
            }
        }
    }

    /** Búsqueda clásica + BLE simultánea. Devuelve dirección → (dispositivo, "clásico"/"BLE"). */
    private suspend fun discover(ms: Long): Map<String, Pair<BluetoothDevice, String>> {
        val found = linkedMapOf<String, Pair<BluetoothDevice, String>>()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                @Suppress("DEPRECATION")
                val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                synchronized(found) { found.putIfAbsent(d.address, d to "clásico") }
            }
        }
        registerReceiver(rx, IntentFilter(BluetoothDevice.ACTION_FOUND))
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                synchronized(found) { found.putIfAbsent(r.device.address, r.device to "BLE") }
            }
        }
        val scanner = adapter.bluetoothLeScanner
        runCatching { adapter.startDiscovery() }
        runCatching { scanner?.startScan(cb) }
        delay(ms)
        runCatching { scanner?.stopScan(cb) }
        runCatching { adapter.cancelDiscovery() }
        unregisterReceiver(rx)
        log("Búsqueda: ${found.size} dispositivos Bluetooth cerca")
        return synchronized(found) { LinkedHashMap(found) }
    }

    private fun looksLikeObd(name: String?) =
        name != null && listOf("obd", "elm", "v-link", "vlink", "vgate", "icar", "konnwei", "obdii", "obd2")
            .any { name.contains(it, ignoreCase = true) }

    private fun share() {
        if (logText.isEmpty()) return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Prueba enchufe OBD")
            putExtra(Intent.EXTRA_TEXT, verdict.text.toString() + "\n\n" + logText)
        }, "Compartir registro"))
    }

    // ------------------------------------------------------------ interfaz

    private fun buildUi() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        fitsSystemWindows = true
        addView(TextView(context).apply {
            text = "Enchufa el adaptador, pon el auto en ON y pulsa el botón."
            textSize = 15f
        })
        startBtn = Button(context).apply {
            text = "Probar enchufe"
            textSize = 22f
            setOnClickListener { start() }
        }
        addView(startBtn, LinearLayout.LayoutParams(MATCH, dp(90)).apply { topMargin = dp(12) })
        verdict = TextView(context).apply {
            textSize = 19f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.START
            setPadding(0, dp(16), 0, dp(16))
        }
        addView(verdict)
        addView(Button(context).apply { text = "Compartir registro"; setOnClickListener { share() } })
        logView = TextView(context).apply { textSize = 12f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
        logScroll = ScrollView(context).apply { addView(logView) }
        addView(logScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private val VERDE = Color.rgb(67, 196, 99)
        private val ROJO = Color.rgb(229, 57, 53)
        private val AMARILLO = Color.rgb(255, 193, 7)
        private const val BLANCO = Color.WHITE
    }
}
