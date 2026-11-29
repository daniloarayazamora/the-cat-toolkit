package cl.faith.thecat.obd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@SuppressLint("MissingPermission", "SetTextI18n")
class MainActivity : Activity() {

    private val scope = MainScope()
    private var job: Job? = null
    private var transport: Transport? = null
    private var elm: Elm? = null
    private var explorer: Explorer? = null
    private lateinit var cache: Cache

    private lateinit var adapter: BluetoothAdapter
    private lateinit var status: TextView
    private lateinit var devices: LinearLayout
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var ecuTx: EditText
    private lateinit var ecuRx: EditText
    private lateinit var didFrom: EditText
    private lateinit var didTo: EditText
    private lateinit var service: EditText
    private lateinit var terminalInput: EditText
    private lateinit var portButton: Button

    private lateinit var logFile: File
    private lateinit var writer: FileWriter
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // ------------------------------------------------------------ ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        adapter = getSystemService(BluetoothManager::class.java).adapter

        val dir = getExternalFilesDir(null) ?: filesDir
        logFile = File(dir, "obd_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt")
        writer = FileWriter(logFile, true)
        cache = Cache(File(dir, "memoria.json"))

        setContentView(buildUi())
        log("Registro: ${logFile.absolutePath}")
        log("Solo se envían comandos de lectura. Haz las pruebas con el auto detenido.")
        requestBtPermissions()
    }

    override fun onDestroy() {
        scope.cancel()
        transport?.close()
        runCatching { writer.close() }
        super.onDestroy()
    }

    // ------------------------------------------------------------ registro

    private fun log(msg: String) {
        fileOnly(msg)
        runOnUiThread {
            logView.append(msg + "\n")
            if (logView.length() > 150_000) logView.text = logView.text.takeLast(80_000)
            logScroll.post { logScroll.scrollTo(0, logView.bottom) }
        }
    }

    private fun fileOnly(msg: String) {
        synchronized(this) {
            runCatching {
                writer.write("[${time.format(Date())}] $msg\n")
                writer.flush()
            }
        }
        for (line in msg.lines()) Log.i("OBDX", line)
    }

    // ------------------------------------------------------------ permisos y dispositivos

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasPermissions() =
        requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun requestBtPermissions() {
        if (hasPermissions()) listBonded() else requestPermissions(requiredPermissions(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasPermissions()) listBonded() else log("✖ Sin permiso de Bluetooth la app no puede funcionar.")
    }

    private fun listBonded() {
        devices.removeAllViews()
        if (!adapter.isEnabled) {
            devices.addView(hint("Bluetooth está apagado. Enciéndelo y pulsa 'Actualizar'."))
            return
        }
        val bonded = adapter.bondedDevices.sortedByDescending { looksLikeObd(it.name) }
        if (bonded.isEmpty()) devices.addView(hint("No hay dispositivos emparejados."))
        for (d in bonded) {
            devices.addView(button("Clásico: ${d.name ?: "?"}  (${d.address})") { connect(d, ble = false) }.apply {
                if (looksLikeObd(d.name)) setTypeface(typeface, Typeface.BOLD)
            })
        }
        devices.addView(hint("¿No aparece el ELM327? Emparéjalo en Ajustes → Bluetooth (PIN 1234 o 0000), o pulsa 'Buscar BLE'."))
    }

    private fun looksLikeObd(name: String?) =
        name != null && listOf("obd", "elm", "v-link", "vlink", "vgate", "icar", "konnwei", "car")
            .any { name.contains(it, ignoreCase = true) }

    private fun scanBle() {
        if (!hasPermissions()) { requestBtPermissions(); return }
        val scanner = adapter.bluetoothLeScanner ?: run { log("✖ BLE no disponible"); return }
        val found = linkedMapOf<String, Pair<BluetoothDevice, Int>>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                found[r.device.address] = r.device to r.rssi
            }
        }
        status.text = "Buscando dispositivos BLE (8 s)…"
        scanner.startScan(cb)
        scope.launch {
            delay(8_000)
            scanner.stopScan(cb)
            status.text = "Búsqueda BLE terminada: ${found.size} dispositivos"
            listBonded()
            val sorted = found.values
                .sortedWith(compareByDescending<Pair<BluetoothDevice, Int>> { looksLikeObd(it.first.name) }
                    .thenByDescending { it.first.name != null }
                    .thenByDescending { it.second })
                .take(15)
            for ((d, rssi) in sorted) {
                devices.addView(button("BLE: ${d.name ?: "(sin nombre)"}  ${d.address}  $rssi dBm") { connect(d, ble = true) })
            }
        }
    }

    // ------------------------------------------------------------ conexión

    private fun connect(device: BluetoothDevice, ble: Boolean) = runJob("Conectando") {
        transport?.close()
        transport = null; elm = null; explorer = null
        log("=== Conectando a ${device.name} (${device.address}) por ${if (ble) "BLE" else "Bluetooth clásico"} ===")
        val t = if (ble) BleTransport.connect(this, device, ::log) else ClassicTransport.connect(adapter, device, ::log)
        transport = t
        val e = Elm(t, ::log)
        elm = e
        explorer = Explorer(e, cache, ::log, ::fileOnly)
        e.init()
        e.cmd("ATI")
        e.cmd("ATRV")
        status.text = "Conectado a ${device.name}"
        log("Listo. Pulsa 'Exploración básica' con el auto encendido.")
    }

    // ------------------------------------------------------------ tareas

    private fun runJob(name: String, block: suspend () -> Unit) {
        if (job?.isActive == true) {
            Toast.makeText(this, "Espera a que termine la tarea actual o pulsa Detener", Toast.LENGTH_SHORT).show()
            return
        }
        job = scope.launch {
            status.text = "$name…"
            try {
                block()
                if (status.text.endsWith("…")) status.text = "$name: terminado"
            } catch (e: CancellationException) {
                log("■ Detenido")
                status.text = "Detenido"
                withContext(NonCancellable) {
                    // Interrumpe cualquier comando pendiente del adaptador
                    runCatching { transport?.write("\r".toByteArray()); delay(500); transport?.drain() }
                }
                throw e
            } catch (e: Exception) {
                log("✖ ERROR: ${e.message ?: e.javaClass.simpleName}")
                status.text = "Error: ${e.message}"
            }
        }
    }

    private fun withExplorer(name: String, block: suspend (Explorer) -> Unit) {
        val ex = explorer
        if (ex == null) {
            Toast.makeText(this, "Primero conéctate al adaptador", Toast.LENGTH_SHORT).show()
            return
        }
        runJob(name) { block(ex) }
    }

    private fun hex(e: EditText, default: Int): Int =
        e.text.toString().trim().removePrefix("0x").toIntOrNull(16) ?: default

    // ------------------------------------------------------------ interfaz

    private fun buildUi(): View {
        val pad = dp(8)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            fitsSystemWindows = true
        }

        status = TextView(this).apply { text = "Desconectado"; textSize = 16f; setTypeface(typeface, Typeface.BOLD) }
        root.addView(status)

        // Dispositivos
        root.addView(row(
            button("Actualizar") { requestBtPermissions() },
            button("Buscar BLE") { scanBle() },
            button("Desconectar") {
                job?.cancel(); transport?.close(); transport = null; elm = null; explorer = null
                status.text = "Desconectado"; log("Desconectado")
            },
            button("Ayuda") { showHelp() },
        ))
        devices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(devices) }, LinearLayout.LayoutParams(MATCH, dp(130)))

        // Exploración
        portButton = button("Puerto: ${cache.port}") { switchPort() }
        root.addView(row(portButton))
        root.addView(row(
            button("Exploración básica") { withExplorer("Exploración básica") { it.basic() } },
            button("Buscar ECUs") {
                withExplorer("Buscando ECUs") { ex ->
                    // Deja lista la primera ECU para 'Escanear DIDs'
                    ex.discoverEcus().entries.firstOrNull()?.let { (rx, tx) ->
                        ecuTx.setText("%03X".format(tx)); ecuRx.setText(rx)
                    }
                }
            },
        ))
        root.addView(row(
            button("Escuchar bus 15 s") { withExplorer("Escuchando bus") { it.sniff(15) } },
            button("Detener") { job?.cancel() },
            button("Olvidar") { confirmForget() },
        ))

        // Barrido de DIDs
        ecuTx = field("7E4", "ECU TX")
        ecuRx = field("", "RX (auto)")
        service = field("22", "Serv.")
        didFrom = field("0000", "Desde")
        didTo = field("01FF", "Hasta")
        root.addView(row(label("ECU"), ecuTx, ecuRx, label("Serv"), service))
        root.addView(row(label("DID"), didFrom, didTo, button("Escanear DIDs") {
            val tx = hex(ecuTx, 0x7E4)
            val rx = hex(ecuRx, tx + 8)
            val svc = hex(service, 0x22)
            if (svc != 0x22 && svc != 0x21) { log("✖ Servicio debe ser 22 (UDS) o 21 (KWP)"); return@button }
            val max = if (svc == 0x21) 0xFF else 0xFFFF
            val from = hex(didFrom, 0).coerceIn(0, max)
            val to = hex(didTo, 0xFF).coerceIn(from, max)
            withExplorer("Escaneando DIDs") { it.scanDids(tx, rx, from, to, svc) }
        }))

        // Terminal
        terminalInput = field("", "Comando (ej. 0100, ATRV, 22F190)").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        root.addView(row(terminalInput, button("Enviar") {
            val c = terminalInput.text.toString()
            withExplorer("Terminal") { it.terminal(c) }
        }))

        // Registro
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        logScroll = ScrollView(this).apply {
            addView(logView)  // sin scroll horizontal: las líneas largas se ajustan al ancho de la pantalla
        }
        root.addView(logScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return root
    }

    private fun confirmForget() {
        if (job?.isActive == true) {
            Toast.makeText(this, "Primero detén la tarea actual", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Olvidar resultados")
            .setMessage("Se borra lo que la app recuerda del puerto ${cache.port} (ECUs encontradas, barridos de DIDs hechos y lo que no respondió), " +
                "para volver a probar todo desde cero. Los archivos de registro no se borran.")
            .setPositiveButton("Olvidar") { _, _ ->
                cache.forgetPort(); explorer?.reset()
                log("Memoria del puerto ${cache.port} borrada: las próximas búsquedas parten de cero.")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun switchPort() {
        if (job?.isActive == true) {
            Toast.makeText(this, "Primero detén la tarea actual", Toast.LENGTH_SHORT).show()
            return
        }
        cache.port = if (cache.port == Cache.MAIN_PORT) Cache.SECOND_PORT else Cache.MAIN_PORT
        portButton.text = "Puerto: ${cache.port}"
        explorer?.reset()
        log("Puerto cambiado a ${cache.port} (memoria separada). Si moviste el adaptador, vuelve a conectarte con él.")
    }

    // ------------------------------------------------------------ ayuda

    private fun showHelp() {
        val text = TextView(this).apply {
            text = HELP_TEXT
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("Cómo usar OBD Explorer")
            .setView(ScrollView(this).apply { addView(text) })
            .setPositiveButton("Entendido", null)
            .show()
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for (v in views) {
            val weight = if (v is TextView && v !is Button && v !is EditText) 0f else 1f
            addView(v, LinearLayout.LayoutParams(if (weight == 0f) WRAP else 0, WRAP, weight))
        }
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 13f
        setOnClickListener { onClick() }
    }

    private fun field(value: String, hint: String) = EditText(this).apply {
        setText(value)
        this.hint = hint
        isSingleLine = true
        textSize = 14f
        typeface = Typeface.MONOSPACE
    }

    private fun label(text: String) = TextView(this).apply { this.text = text; setPadding(dp(4), 0, dp(4), 0) }

    private fun hint(text: String) = TextView(this).apply { this.text = text; textSize = 12f; alpha = 0.7f }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        private val HELP_TEXT = """
            SEGURIDAD
            • La app solo envía comandos de LECTURA. No borra códigos ni modifica nada.
            • Haz las pruebas con el auto detenido y estacionado.

            1. PREPARAR
            • Enchufa el adaptador ELM327 en el puerto OBD (bajo el volante).
            • Enciende el auto (READY, o al menos el contacto).
            • Si tu adaptador es Bluetooth clásico, emparéjalo antes en Ajustes → Bluetooth (PIN 1234 o 0000).
            • Acepta el permiso de Bluetooth cuando la app lo pida.

            2. CONECTAR
            • Pulsa 'Actualizar' para ver los dispositivos emparejados. Los que parecen OBD salen en negrita y primero.
            • Toca el adaptador ("Clásico: …").
            • Si no aparece, pulsa 'Buscar BLE' (8 s) y toca el que diga "BLE: …".
            • Arriba debe decir "Conectado a …".

            3. EXPLORACIÓN BÁSICA
            • Pulsa 'Exploración básica'. Detecta el protocolo y lee los datos OBD estándar (modo 01) y la info del vehículo (modo 09: VIN, etc.).
            • Al final verás un RESUMEN: velocidad, odómetro, batería híbrida/EV, combustible y voltaje. "NO disponible" significa que el auto no lo entrega por OBD estándar.

            4. BUSCAR ECUs (opcional)
            • Pulsa 'Buscar ECUs'. Prueba las direcciones CAN 0x700–0x7FF y muestra los módulos que responden.
            • Se lista una ECU por módulo, y de cada una se lee su VIN, n.º de parte, versión de software, etc.
            • La primera ECU encontrada queda escrita en los campos 'ECU' y 'RX', lista para el paso 5.
            • Si el adaptador contesta igual a todas las direcciones (pasa con algunos clones), la búsqueda se detiene sola a las 32 direcciones.

            5. ESCANEAR DIDs (opcional, avanzado)
            • En 'ECU' escribe la dirección TX de una ECU encontrada (ej. 7E4). Deja 'RX' vacío: se calcula solo (TX + 8).
            • 'Serv': 22 (UDS, la mayoría de autos modernos) o 21 (KWP, autos más antiguos).
            • 'DID Desde/Hasta': rango a revisar en hex (ej. 0000 a 01FF; con servicio 21 el máximo es FF).
            • Pulsa 'Escanear DIDs'. Los identificadores con datos aparecen con ✔. Si la ECU rechaza el servicio, la app te sugiere probar el otro.

            6. ESCUCHAR BUS (opcional)
            • 'Escuchar bus 15 s' solo escucha, no envía nada. Muestra qué IDs circulan y qué bytes cambian.
            • Si no ve tráfico, el auto tiene un gateway que bloquea los mensajes internos (es normal).

            7. TERMINAL
            • Escribe un comando y pulsa 'Enviar'. Ejemplos:
                ATRV    voltaje de la batería de 12 V
                0100    PIDs soportados
                010D    velocidad
                0902    VIN
                22F190  VIN por UDS
            • Los servicios que podrían modificar el auto están bloqueados.

            PUERTO PRINCIPAL O SECUNDARIO
            • El botón 'Puerto' indica dónde está enchufado el adaptador: el OBD bajo el volante (principal) u otro conector (secundario, p. ej. bajo el asiento).
            • Cámbialo ANTES de conectarte en el otro puerto. Cada puerto tiene su propia memoria.
            • Al mover el adaptador se corta la conexión: vuelve a tocar el adaptador en la lista.
            • Si en un puerto no hay OBD estándar, la app prueba los buses CAN (500k y 250k) y sigue igual; usa 'Buscar ECUs' y 'Escanear DIDs'.
            • Precaución al buscar el conector: no toques cables naranjos (alto voltaje) ni desconectes conectores amarillos (airbags).

            MEMORIA (no repetir lo ya hecho)
            • La app recuerda, por auto (VIN), lo que encontró y lo que no respondió.
            • Si detienes una búsqueda o un barrido, la próxima vez continúa donde quedó.
            • Lo ya encontrado se muestra con "(memoria)" sin volver a preguntarlo al auto.
            • Los PIDs o ECUs que no respondieron no se vuelven a probar.
            • 'Olvidar' borra la memoria del puerto elegido para repetir todo desde cero.

            DETENER Y DESCONECTAR
            • 'Detener' cancela la tarea en curso. Solo puede correr una tarea a la vez.
            • 'Desconectar' cierra la conexión con el adaptador.

            REGISTRO
            • Todo lo que ves abajo se guarda en un archivo .txt (la ruta aparece en la primera línea del registro). Puedes copiar texto del registro manteniéndolo presionado.

            PROBLEMAS FRECUENTES
            • "El auto no respondió": revisa que esté encendido y el adaptador bien enchufado; desconecta y vuelve a conectar.
            • No aparece el adaptador: verifica que Bluetooth esté encendido, emparéjalo o usa 'Buscar BLE'.
            • "Ninguna ECU respondió": el puerto OBD probablemente tiene un gateway; usa la Exploración básica.
        """.trimIndent()
    }
}
