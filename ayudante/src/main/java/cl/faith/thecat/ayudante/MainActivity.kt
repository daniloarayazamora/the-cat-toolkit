package cl.faith.thecat.ayudante

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Ayudante: pantalla con la cámara y un registro. Se maneja desde el PC:
 *   adb shell am broadcast -p cl.faith.thecat.ayudante -a cl.faith.thecat.ayudante.CMD --es c "<comando>"
 * Comandos:
 *   decir texto                     lo dice en voz alta (instrucciones para quien tiene el otro teléfono)
 *   serie seg n [exp iso foco]      n fotos, una cada seg segundos, guardadas en files/serie/ (para probar sin conexión)
 *   foto [exp_ms iso foco_m zoom]   (sin números = automática; "-" deja ese valor en automático)
 *   ble                             teclado/mouse Bluetooth de bajo consumo (por defecto; el otro teléfono lo vincula)
 *   hid [mouse|toque|todo]          teclado/mouse Bluetooth clásico (si el teléfono tiene el perfil HID activo)
 *   visible | buscar | vinculados | vincular MAC | conectar MAC | desconectar
 *   mover dx dy | esquina | clic | derecho | rueda n | arrastrar dx dy
 *   toque x y | deslizar x1 y1 x2 y2 [ms]   (x, y en fracción 0..1 de la pantalla)
 *   tecla código [mod] | escribir texto | inicio | atras | enter | tab
 * El registro va a logcat con la etiqueta "Ayudante".
 */
class MainActivity : Activity() {
    private lateinit var logView: TextView
    private lateinit var cam: Cam
    private lateinit var hid: Hid
    private lateinit var ble: BleHid
    private lateinit var jac: JacCamServer
    private lateinit var rec: Recorder

    /** Saca una foto y espera el JPEG (bloqueante; de a una, la piden el Bluetooth y el grabador). */
    @Synchronized private fun takePhoto(): ByteArray? {
        val got = java.util.concurrent.ArrayBlockingQueue<ByteArray>(1)
        cam.onPhoto = { got.offer(it) }
        runOnUiThread { cam.shoot(null, null, null, 1f) }
        return got.poll(12, java.util.concurrent.TimeUnit.SECONDS)
    }
    private var act: Actions? = null   // sobre el BLE o el clásico, según cuál se activó
    private fun inp() = act ?: Actions(ble).also { act = it }
    private val worker = Executors.newSingleThreadExecutor()
    private val lines = ArrayDeque<String>()
    private var tts: android.speech.tts.TextToSpeech? = null
    // Ajustes de la última foto pedida por el PC (los usa el toque en pantalla)
    private var lastExp: Double? = 220.0
    private var lastIso: Int? = 3200
    private var lastFocus: Double? = 0.12

    fun log(s: String) {
        Log.i("Ayudante", s)
        runOnUiThread {
            lines.addLast(s); while (lines.size > 14) lines.removeFirst()
            logView.text = lines.joinToString("\n")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val tv = TextureView(this)
        logView = TextView(this).apply { setTextColor(Color.YELLOW); setShadowLayer(4f, 0f, 0f, Color.BLACK); textSize = 12f; setPadding(24, 120, 24, 24) }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK); addView(tv); addView(logView)
            // Tocar la pantalla = "listo": confirma por voz, saca la foto y deja TOQUE en el registro (el PC lo espera)
            setOnClickListener {
                log("TOQUE")
                cam.keepAs = "TOQUE_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".jpg"
                tts?.speak("Listo, miro.", android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "t")
                cam.shoot(lastExp, lastIso, lastFocus, 1f)
            }
        })
        tts = android.speech.tts.TextToSpeech(this) { st -> if (st == 0) tts?.language = java.util.Locale("es", "CL") }
        cam = Cam(this, tv, ::log)
        hid = Hid(this, ::log)
        ble = BleHid(this, ::log)
        // Cámara del tablero por Bluetooth, con el protocolo de la XIAO JAC-Cam (el Moto la usa tal cual)
        jac = JacCamServer(this, ::log, cam) { takePhoto() }
        rec = Recorder(this, cam, ::log, { tts?.speak(it, android.speech.tts.TextToSpeech.QUEUE_ADD, null, "r") }) { takePhoto() }
        registerReceiver(cmd, IntentFilter(ACTION), Context.RECEIVER_EXPORTED)
        // Los permisos de Bluetooth "cercano" existen desde Android 12; antes basta con el del manifiesto
        val missing = (listOf(android.Manifest.permission.CAMERA) + if (android.os.Build.VERSION.SDK_INT >= 31) listOf(
            android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_ADVERTISE) else emptyList())
            .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1) else jac.start()
        startForegroundService(Intent(this, KeepAlive::class.java))
        rec.startAuto()   // graba solo cuando ve el tablero encendido
        log("Ayudante listo")
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) { cam.open(); jac.start() }
    override fun onResume() { super.onResume(); if (checkSelfPermission(android.Manifest.permission.CAMERA) == 0) cam.open() }
    override fun onPause() { super.onPause(); cam.close() }
    override fun onDestroy() { stopService(Intent(this, KeepAlive::class.java)); unregisterReceiver(cmd); tts?.shutdown(); ble.stop(); jac.stop(); rec.stopAuto(); super.onDestroy() }

    private val cmd = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val line = i.getStringExtra("c") ?: return
            worker.execute { try { run(line) } catch (e: Exception) { log("error en '$line': $e") } }
        }
    }

    private fun run(line: String) {
        val a = line.trim().split(Regex("\\s+"))
        fun d(n: Int) = a.getOrNull(n)?.takeIf { it != "-" }?.toDouble()
        when (a[0]) {
            "decir" -> tts?.speak(line.trim().substringAfter(' '), android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "d")
            "foto" -> runOnUiThread {
                if (a.size > 1) { lastExp = d(1); lastIso = d(2)?.toInt(); lastFocus = d(3) }
                cam.shoot(d(1), d(2)?.toInt(), d(3), d(4)?.toFloat() ?: 1f)
            }
            // serie seg n [exp iso foco]: una foto cada "seg" segundos, "n" veces, guardadas en files/serie/ con la hora
            "serie" -> {
                val every = a[1].toLong(); val n = a[2].toInt()
                val fmt = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                Thread {
                    for (k in 1..n) {
                        cam.keepAs = "IMG_${fmt.format(java.util.Date())}.jpg"
                        runOnUiThread { cam.shoot(d(3), d(4)?.toInt(), d(5), 1f) }
                        Thread.sleep(every * 1000)
                    }
                    log("serie terminada ($n fotos)")
                }.start()
            }
            "frente" -> startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            "ble" -> { ble.start(); act = Actions(ble) }
            "jaccam" -> jac.start()
            "grabar" -> when (a.getOrNull(1)) { "off" -> rec.stopAuto(); "ya" -> rec.forceStart(); else -> rec.startAuto() }
            "buscar" -> log(jac.find())
            "zona" -> { val p = a.drop(1).mapNotNull { it.toIntOrNull() }
                cam.setZone(if (p.size >= 4) android.graphics.RectF(p[0] / 1000f, p[1] / 1000f, (p[0] + p[2]) / 1000f, (p[1] + p[3]) / 1000f) else null) }
            "ev" -> cam.setEv(a.getOrNull(1)?.toIntOrNull() ?: 0)
            "hid" -> { hid.start(a.getOrElse(1) { "mouse" }); act = Actions(hid) }
            "visible" -> startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300))
            "buscar" -> hid.scan()
            "vinculados" -> hid.bonded()
            "vincular" -> hid.pair(a[1])
            "conectar" -> hid.connect(a[1])
            "desconectar" -> hid.disconnect()
            "mover" -> inp().move(a[1].toInt(), a[2].toInt(), a.getOrNull(3)?.toInt() ?: 20)
            "esquina" -> inp().move(-4000, -4000, 60)          // lleva el puntero arriba a la izquierda
            "clic" -> inp().click(1)
            "derecho" -> inp().click(2)
            "rueda" -> inp().scroll(a[1].toInt())
            "arrastrar" -> inp().drag(a[1].toInt(), a[2].toInt())
            "toque" -> hid.tap(a[1].toDouble(), a[2].toDouble())
            "tecla" -> inp().key(Integer.decode(a[1]), a.getOrNull(2)?.let { Integer.decode(it) } ?: 0)
            "escribir" -> inp().type(line.trim().substringAfter(' '))
            "enter" -> inp().key(0x28)
            "tab" -> inp().key(0x2B)
            "arriba" -> inp().key(0x52)
            "abajo" -> inp().key(0x51)
            "atras" -> inp().key(0x29)                 // Esc = atrás en Android
            "inicio" -> inp().key(0x28, 0x08)           // Meta+Enter = inicio en Android
            else -> log("comando desconocido: ${a[0]}")
        }
        log("ok: $line")
    }

    companion object { const val ACTION = "cl.faith.thecat.ayudante.CMD" }
}
