package cl.faith.thecat.toolkit

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** ☰ → Cámara BLE: prueba de la cámara del tablero por Bluetooth (velocidad, recorte, ajustes). */
class CamTestActivity : Activity() {
    private val link by lazy { CamLink(applicationContext) }
    private lateinit var info: TextView
    private lateinit var img: ImageView
    @Volatile private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (12 * resources.displayMetrics.density).toInt()
        info = TextView(this).apply { textSize = 14f; setTextIsSelectable(true) }
        img = ImageView(this).apply { adjustViewBounds = true }
        fun row(vararg b: Pair<String, () -> Unit>) = LinearLayout(this).apply {
            b.forEach { (t, f) -> addView(Button(context).apply { text = t; isAllCaps = false; setOnClickListener { f() } },
                LinearLayout.LayoutParams(0, -2, 1f)) }
        }
        setContentView(ScrollView(this).apply {
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad)
                addView(row("Conectar" to { run("conectar") { link.connect(); "Conectada · MTU ${link.mtu}" } },
                            "Estado" to { cmd("status") }))
                addView(row("Foto" to { cmd("snap") }, "Recorte centro" to { cmd("crop 250 250 500 500 12") }, "×5 fotos" to { bench() }))
                addView(row("800×600" to { cmd("set size 9") }, "1024" to { cmd("set size 10") },
                            "1600" to { cmd("set size 13") }, "2048" to { cmd("set size 17") }))
                addView(row("Wi‑Fi cámara off" to { cmd("wifi 0") }, "on" to { cmd("wifi 1") }, "Enfocar" to { cmd("set af 2") }))
                addView(row("⏺ Grabar fotos cada 10 s" to { toggleRec() }))
                addView(info); addView(img)
            })
        })
        if (android.os.Build.VERSION.SDK_INT >= 31) requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT), 1)
    }

    private fun run(label: String, block: () -> String) {
        if (busy) return
        busy = true; info.text = "$label…"
        Thread {
            val msg = runCatching(block).getOrElse { "Error: ${it.message}" }
            busy = false
            runOnUiThread { info.text = msg }
        }.start()
    }

    private fun ensure() { if (!link.connected) link.connect() }

    private fun cmd(c: String) = run(c) {
        ensure()
        val t0 = System.currentTimeMillis()
        val r = link.request(c)
        val ms = System.currentTimeMillis() - t0
        if (r.type == 'J') {
            val bmp = BitmapFactory.decodeByteArray(r.data, 0, r.data.size)
            runOnUiThread { img.setImageBitmap(bmp) }
            "%s: %d×%d, %.1f KB en %d ms → %.0f KB/s".format(c, bmp?.width ?: 0, bmp?.height ?: 0, r.data.size / 1024.0, ms, r.data.size / 1.024 / ms)
        } else "$c (${ms} ms): ${r.text}"
    }

    private fun bench() = run("5 fotos") {
        ensure()
        val t0 = System.currentTimeMillis(); var bytes = 0L; var last: ByteArray? = null
        repeat(5) { val r = link.request("snap"); bytes += r.data.size; last = r.data }
        val ms = System.currentTimeMillis() - t0
        last?.let { d -> BitmapFactory.decodeByteArray(d, 0, d.size)?.let { b -> runOnUiThread { img.setImageBitmap(b) } } }
        "5 fotos: %.1f KB promedio, %.2f s cada una, %.0f KB/s".format(bytes / 5 / 1024.0, ms / 5000.0, bytes / 1.024 / ms)
    }

    // ------------------------------------------------ grabación para calibrar: una foto cada 10 s en files/camara/
    @Volatile private var rec: Thread? = null

    private fun toggleRec() {
        rec?.let { it.interrupt(); rec = null; window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); info.text = "Grabación detenida"; return }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)   // la pantalla no se apaga mientras graba
        val dir = java.io.File(getExternalFilesDir(null), "camara").apply { mkdirs() }
        val fmt = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
        rec = Thread {
            var n = 0; var errors = 0
            while (!Thread.currentThread().isInterrupted) {
                val t0 = System.currentTimeMillis()
                val msg = runCatching {
                    synchronized(link) { if (!link.connected) link.connect() }
                    val r = link.request("snap")
                    if (r.type != 'J') error(r.text)
                    java.io.File(dir, fmt.format(java.util.Date()) + ".jpg").writeBytes(r.data)
                    n++; errors = 0
                    BitmapFactory.decodeByteArray(r.data, 0, r.data.size)?.let { b -> runOnUiThread { img.setImageBitmap(b) } }
                    "⏺ Grabando: $n fotos (toca de nuevo para detener)"
                }.getOrElse { errors++; runCatching { link.close() }; "⏺ Grabando: $n fotos · error: ${it.message}" }
                runOnUiThread { info.text = msg }
                try { Thread.sleep(maxOf(1000L, 10_000L - (System.currentTimeMillis() - t0))) } catch (e: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }
    }

    override fun onDestroy() { super.onDestroy(); rec?.interrupt(); Thread { link.close() }.start() }
}
