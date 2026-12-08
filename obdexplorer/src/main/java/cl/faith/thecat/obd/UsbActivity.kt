package cl.faith.thecat.obd

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Prueba de un puerto USB del auto (8-dic, pedido del usuario: hay uno para Android Auto y otro "de carga"). Con el
 * teléfono enchufado mide 30 s: si la radio lo reconoce como equipo de datos (USB configurado) o solo le da corriente,
 * qué funciones USB pide, cuánta potencia entrega (voltaje y corriente de carga) y si la radio se presenta como
 * accesorio (Android Open Accessory: fabricante, modelo, versión). Solo mira: no cambia el modo USB ni abre nada.
 */
@SuppressLint("SetTextI18n")
class UsbActivity : Activity() {

    private val scope = MainScope()
    private var job: Job? = null
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private val logText = StringBuilder()
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    private lateinit var logFile: File
    @Volatile private var usb: Intent? = null

    private val usbRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            usb = i
            if (job?.isActive == true) log("cambio USB: ${usbTxt(i)}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val dir = getExternalFilesDir(null) ?: filesDir
        logFile = File(dir, "usb_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt")
        setContentView(buildUi())
        usb = if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbRx, IntentFilter(USB_STATE), RECEIVER_EXPORTED)
              else registerReceiver(usbRx, IntentFilter(USB_STATE))
    }

    override fun onDestroy() { runCatching { unregisterReceiver(usbRx) }; scope.cancel(); super.onDestroy() }

    private fun log(msg: String) {
        val line = "[${time.format(Date())}] $msg"
        runOnUiThread {
            logText.append(line).append('\n')
            logView.append(msg + "\n")
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
            runCatching { logFile.appendText(line + "\n") }
        }
    }

    /** Estado USB del intent pegajoso del sistema: conectado, configurado por la radio y funciones pedidas. */
    private fun usbTxt(i: Intent?): String {
        if (i == null) return "sin datos USB del sistema"
        val ex = i.extras ?: return "sin datos"
        val conn = ex.getBoolean("connected"); val conf = ex.getBoolean("configured")
        val funcs = ex.keySet().filter { k -> k !in setOf("connected", "configured", "host_connected", "unlocked", "data_unlocked") && ex.get(k) == true }
        return "conectado=${si(conn)} · reconocido por la radio (configurado)=${si(conf)}" +
            (if (funcs.isNotEmpty()) " · funciones: ${funcs.joinToString(",")}" else "") +
            (if (ex.containsKey("unlocked")) " · datos desbloqueados=${si(ex.getBoolean("unlocked"))}" else "")
    }
    private fun si(b: Boolean) = if (b) "sí" else "no"

    private fun bateria(): Triple<String, Double?, Double?> {
        val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plug = when (b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_USB -> "USB de datos (computador/radio)"
            BatteryManager.BATTERY_PLUGGED_AC -> "cargador (AC/carga rápida)"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "inalámbrico"
            BatteryManager.BATTERY_PLUGGED_DOCK -> "base"
            0 -> "NO está cargando"
            else -> "otro"
        }
        val v = b?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)?.takeIf { it > 0 }?.div(1000.0)
        val bm = getSystemService(BatteryManager::class.java)
        val ua = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        // Unos teléfonos informan µA y otros mA; positivo = entrando (en Motorola suele venir en µA, signo variable)
        val ma = if (ua == Int.MIN_VALUE || ua == 0) null else (if (kotlin.math.abs(ua) > 20_000) ua / 1000.0 else ua.toDouble())
        return Triple(plug, v, ma)
    }

    private fun probar() {
        if (job?.isActive == true) return
        job = scope.launch {
            log("=== Prueba USB — ${Build.MANUFACTURER} ${Build.MODEL} ===")
            status.text = "Midiendo 30 s… no desenchufes."
            log("Estado USB: ${usbTxt(usb)}")
            val um = getSystemService(UsbManager::class.java)
            val acc = runCatching { um.accessoryList }.getOrNull()
            if (acc.isNullOrEmpty()) log("Accesorio USB (Android Open Accessory): ninguno — la radio no se presenta como accesorio en este puerto")
            else for (a in acc) log("Accesorio USB: fabricante=${a.manufacturer} · modelo=${a.model} · descripción=${a.description} · versión=${a.version} · uri=${a.uri}")
            val ps = mutableListOf<Double>(); var plugTxt = ""
            for (k in 1..10) {
                val (plug, v, ma) = bateria(); plugTxt = plug
                val w = if (v != null && ma != null) v * ma / 1000.0 else null
                if (w != null && ma!! > 0) ps += w
                log("  carga: $plug · batería ${v?.let { "%.2f V".format(it) } ?: "?"} · corriente ${ma?.let { "%.0f mA".format(it) } ?: "?"}" +
                    (w?.let { " · ≈ %.1f W hacia la batería".format(it) } ?: ""))
                delay(3_000)
            }
            val ex = usb?.extras
            val conf = ex?.getBoolean("configured") == true
            val datos = conf || plugTxt.startsWith("USB de datos")
            val pmax = ps.maxOrNull()
            val sb = StringBuilder()
            sb.append(if (datos) "✔ Puerto CON DATOS: la radio reconoce al teléfono." else "✖ Puerto SOLO DE CARGA: la radio no ve al teléfono como equipo.")
            sb.append("\nTipo de carga: $plugTxt")
            pmax?.let { sb.append("\nPotencia máxima medida hacia la batería: ≈ %.1f W".format(it)) }
            if (!acc.isNullOrEmpty()) sb.append("\nLa radio se presenta como accesorio: ${acc.first().manufacturer} ${acc.first().model}")
            if (datos) sb.append("\nPara ver si la radio lee archivos (música, fotos): en la notificación \"USB\" del teléfono elige \"Transferencia de archivos\" y vuelve a probar.")
            log(sb.toString())
            status.text = sb.toString()
        }
    }

    private fun share() {
        if (logText.isEmpty()) return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_SUBJECT, "Prueba USB del auto"); putExtra(Intent.EXTRA_TEXT, logText.toString())
        }, "Compartir registro"))
    }

    private fun buildUi() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        fitsSystemWindows = true
        addView(TextView(context).apply {
            textSize = 14f
            text = "Enchufa el teléfono a un USB del auto (encendido) con un cable de datos y aprieta Probar. Mide 30 s. Haz la prueba en cada puerto."
        })
        addView(Button(context).apply { text = "Probar este USB"; textSize = 20f; setOnClickListener { probar() } }, LinearLayout.LayoutParams(MATCH, dp(72)))
        addView(Button(context).apply { text = "Compartir"; setOnClickListener { share() } })
        status = TextView(context).apply { textSize = 16f; setTypeface(typeface, Typeface.BOLD) }
        addView(status)
        logView = TextView(context).apply { textSize = 12f; typeface = Typeface.MONOSPACE }
        logScroll = ScrollView(context).apply { addView(logView) }
        addView(logScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val USB_STATE = "android.hardware.usb.action.USB_STATE"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    }
}
