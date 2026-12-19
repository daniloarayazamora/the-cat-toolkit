package cl.faith.thecat.can

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Pantalla (18-dic): Grabar / Detener, estado, y cada ID con su cantidad, frecuencia y los 8 bytes de la última trama.
 * Los bytes que cambiaron hace menos de 1 s van en naranjo (así se ve qué se mueve al acelerar, frenar, etc.).
 */
class MainActivity : Activity() {
    private lateinit var boton: Button
    private lateinit var info: TextView
    private lateinit var tabla: TextView
    private val h = Handler(Looper.getMainLooper())

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val dp = resources.displayMetrics.density
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((16 * dp).toInt(), (40 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt()); setBackgroundColor(Color.BLACK) }
        boton = Button(this).apply { textSize = 22f; setOnClickListener { alternar() } }
        info = TextView(this).apply { textSize = 17f; setTextColor(Color.LTGRAY); setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt()) }
        tabla = TextView(this).apply { textSize = 17f; typeface = Typeface.MONOSPACE; setTextColor(Color.WHITE) }
        col.addView(TextView(this).apply { text = "The Cat CAN"; textSize = 26f; setTextColor(Color.WHITE); gravity = Gravity.START })
        col.addView(boton); col.addView(info)
        col.addView(controles(dp))
        col.addView(ScrollView(this).apply { addView(tabla) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(col)
        val faltan = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (faltan.isNotEmpty()) requestPermissions(faltan.toTypedArray(), 1)
        remoto(intent)
    }

    /** Control desde el PC (18-dic, para dejarla en el Sidekick toda la noche):
     *  adb shell am start -n cl.faith.thecat.can/.MainActivity --es grabar si|no */
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); remoto(i) }
    private fun remoto(i: Intent?) {
        when (i?.getStringExtra("grabar")) {
            "si" -> if (!Grabador.activo) alternar()
            "no" -> if (Grabador.activo) alternar()
        }
    }

    private fun alternar() {
        if (Grabador.activo) startService(Intent(this, Grabador::class.java).setAction("parar"))
        else startForegroundService(Intent(this, Grabador::class.java))
        h.postDelayed({ pintar() }, 300)
    }

    override fun onResume() { super.onResume(); h.post(ciclo) }
    override fun onPause() { super.onPause(); h.removeCallbacks(ciclo) }
    private val ciclo = object : Runnable { override fun run() { pintar(); h.postDelayed(this, 500) } }

    /**
     * Prueba de controles con el auto detenido (19-dic, pedido del usuario): cada toque deja una marca con la hora en la
     * grabación ("M,ms,etiqueta"), para cruzar con los bytes que cambian (tools/can_analizar.py --eventos).
     * Interruptores (prendido/apagado), la marcha (P R N D) y controles propios que se agregan con el campo de texto.
     */
    private val fijos = listOf("Contacto", "Freno", "Freno de mano", "Intermitente izq", "Intermitente der", "Balizas",
        "Luces posición", "Luces bajas", "Luces altas",
        "Puerta conductor", "Puerta copiloto", "Puerta trasera izq", "Puerta trasera der", "Portalón", "Seguro puertas",
        "Ventana conductor", "Ventana copiloto", "Ventana tras. izq", "Ventana tras. der",
        "Panel: vent. copiloto", "Panel: vent. tras. izq", "Panel: vent. tras. der",
        "Cinturón conductor", "Limpiaparabrisas", "Aire acondicionado", "Bocina")
    private val estadoCtl = HashMap<String, Boolean>()
    private lateinit var filas: LinearLayout

    private fun controles(dp: Float): LinearLayout {
        val caja = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        caja.addView(TextView(this).apply { text = "Controles (auto detenido; toca al prender y al apagar)"; textSize = 15f; setTextColor(Color.rgb(255, 170, 60)) })
        val marcha = LinearLayout(this)
        listOf("P", "R", "N", "D").forEach { m ->
            marcha.addView(Button(this).apply { text = m; textSize = 16f; setOnClickListener { marcar("marcha $m") } }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        caja.addView(marcha)
        filas = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        caja.addView(filas)
        val nuevo = LinearLayout(this)
        val campo = EditText(this).apply { hint = "otro control (ej. ventana)"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); textSize = 15f; isSingleLine = true }
        nuevo.addView(campo, LinearLayout.LayoutParams(0, -2, 1f))
        nuevo.addView(Button(this).apply { text = "Agregar"; setOnClickListener {
            val n = campo.text.toString().trim(); if (n.isEmpty()) return@setOnClickListener
            val p = getSharedPreferences("can", 0); val l = p.getString("propios", "").orEmpty().split('|').filter { it.isNotEmpty() }
            if (n !in l && n !in fijos) p.edit().putString("propios", (l + n).joinToString("|")).apply()
            campo.setText(""); armarFilas()
        } })
        caja.addView(nuevo)
        armarFilas()
        return caja
    }

    private fun armarFilas() {
        filas.removeAllViews()
        val propios = getSharedPreferences("can", 0).getString("propios", "").orEmpty().split('|').filter { it.isNotEmpty() }
        (fijos + propios).chunked(3).forEach { fila ->
            val f = LinearLayout(this)
            fila.forEach { n ->
                f.addView(Button(this).apply {
                    textSize = 12f; isAllCaps = false
                    fun pinta() { text = (if (estadoCtl[n] == true) "● " else "") + n; setTextColor(if (estadoCtl[n] == true) Color.rgb(255, 170, 60) else Color.BLACK) }
                    pinta()
                    setOnClickListener { val on = estadoCtl[n] != true
                        if (marcar("$n ${if (on) "on" else "off"}")) { estadoCtl[n] = on; pinta() } }
                    if (n in propios) setOnLongClickListener {
                        val p = getSharedPreferences("can", 0)
                        p.edit().putString("propios", propios.filter { it != n }.joinToString("|")).apply(); armarFilas(); true }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            repeat(3 - fila.size) { f.addView(TextView(this), LinearLayout.LayoutParams(0, -2, 1f)) }
            filas.addView(f)
        }
    }

    private fun marcar(t: String): Boolean {
        val ok = Grabador.marca(t)
        Toast.makeText(this, if (ok) t else "Primero aprieta Grabar", Toast.LENGTH_SHORT).show()
        return ok
    }

    private fun pintar() {
        boton.text = if (Grabador.activo) "⏹  Detener" else "⏺  Grabar"
        val g = Grabador.gps
        val mb = Grabador.archivo?.takeIf { it.exists() }?.length()?.div(1e6)
        info.text = "${Grabador.estado}\n${Grabador.tramas} tramas · ${Grabador.ids.size} IDs" +
            (if (g != null) " · GPS %.0f km/h".format(g.speed * 3.6f) else " · sin GPS") +
            (if (mb != null) " · %.1f MB".format(mb) else "") +
            (if (Grabador.cortes > 0) "\n${Grabador.cortes} cortes de Bluetooth · ${Grabador.perdidas} tramas perdidas" else "")
        val ahora = System.currentTimeMillis()
        val s = SpannableStringBuilder()
        if (Grabador.registro.isNotEmpty() && (Grabador.ids.isEmpty() || Grabador.cortes > 0)) {
            val i0 = s.length
            s.append("Conexión:\n"); Grabador.registro.forEach { s.append(it).append('\n') }; s.append('\n')
            s.setSpan(ForegroundColorSpan(Color.rgb(150, 200, 255)), i0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        s.append("ID    /s   bytes\n")
        for (e in Grabador.ids.values.sortedBy { it.id }) {
            val seg = ((ahora - e.t0) / 1000.0).coerceAtLeast(1.0)
            s.append(e.id.padEnd(5)).append("%4.0f ".format(e.n / seg))
            for (k in 0 until e.bytes.length / 2) {
                val i0 = s.length
                s.append(e.bytes.substring(2 * k, 2 * k + 2)).append(' ')
                if (ahora - e.cambio[k] < 1000) s.setSpan(ForegroundColorSpan(Color.rgb(255, 140, 0)), i0, i0 + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            s.append('\n')
        }
        tabla.text = s
    }
}
