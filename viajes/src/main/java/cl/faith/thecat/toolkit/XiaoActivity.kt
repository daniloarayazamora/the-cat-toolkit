package cl.faith.thecat.toolkit

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/** Prueba de los sensores de la XIAO por Bluetooth (10-dic): muestra en vivo lo que llega. */
class XiaoActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var txt: TextView
    private var altBase: Double? = null
    private companion object { const val OFFSET_HPA = 9.2 }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        txt = TextView(this).apply { textSize = 18f; typeface = android.graphics.Typeface.MONOSPACE }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 3, pad, pad)
            addView(TextView(context).apply { textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD); text = "Sensores XIAO" })
            addView(txt)
            val bips = android.widget.Button(context).apply { isAllCaps = false }
            fun pintar() { bips.text = if (Proximidad.activo(context)) "🔊 Bips de proximidad: sí" else "🔇 Bips de proximidad: no" }
            pintar(); bips.setOnClickListener { Proximidad.setActivo(context, !Proximidad.activo(context)); pintar() }
            addView(bips)
            val off = TextView(context).apply { textSize = 16f }
            fun pintarOff() { off.text = "Del sensor a la punta del parachoques: ${Proximidad.offset(context)} cm" }
            pintarOff()
            addView(off)
            addView(LinearLayout(context).apply {
                listOf(-5, -1, 1, 5).forEach { dlt -> addView(android.widget.Button(context).apply {
                    text = if (dlt > 0) "+$dlt" else "$dlt"
                    setOnClickListener { Proximidad.setOffset(context, Proximidad.offset(context) + dlt); pintarOff() } }) }
            })
        })
    }

    private val tick = object : Runnable {
        override fun run() {
            val es = Locale("es", "CL")
            val l = XiaoSensores.ultima
            val edad = l?.let { (System.currentTimeMillis() - it.wall) / 1000.0 }
            txt.text = buildString {
                append("Enlace: ${XiaoSensores.estado}\n")
                if (l == null) { append("\nSin datos todavía."); return@buildString }
                append(String.format(es, "Último dato: hace %.1f s\n\n", edad))
                append(l.hpa?.let { String.format(es, "Presión: %.2f hPa\n", it) } ?: "Presión: —\n")
                l.hpa?.let { hpa ->
                    // 10-dic: este BMP280 lee 9,2 hPa de menos (casa a 32 m con 1012,4 hPa a nivel del mar); base 1013,25
                    val alt = 44330.0 * (1 - Math.pow((hpa + OFFSET_HPA) / 1013.25, 1 / 5.255))
                    val base = altBase ?: alt.also { altBase = it }
                    append(String.format(es, "Altura estimada: %.0f m (±50 m según el clima)\n", alt))
                    append(String.format(es, "Cambio desde que abriste: %+.1f m\n", alt - base))
                }
                append(l.tempC?.let { String.format(es, "Temperatura del módulo: %.1f °C\n", it) } ?: "")
                append(l.acel?.let { (x, y, z) -> String.format(es, "\nAceleración: %.2f  %.2f  %.2f m/s²\n", x, y, z) } ?: "\nAceleración: —\n")
                append(l.inclinacion?.let { (f, s) -> String.format(es, "Inclinación: %.1f° adelante · %.1f° al lado\n", f, s) } ?: "")
                append(l.giro?.let { (x, y, z) -> String.format(es, "Giro: %.1f  %.1f  %.1f °/s\n", x, y, z) } ?: "Giro: —\n")
                append(l.cm?.let { String.format(es, "\nDistancia del sensor: %.0f cm\n", it) } ?: "\nDistancia: — (nada al frente o sin sensor)\n")
                Proximidad.distancia()?.let { append(String.format(es, "Al parachoques: %.0f cm%s\n", it, if (Proximidad.callado) " (callado: no cambia)" else "")) }
            }
            h.postDelayed(this, 250)
        }
    }

    override fun onResume() { super.onResume(); XiaoSensores.usar(this, "pantalla", true); h.post(tick) }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick); XiaoSensores.usar(this, "pantalla", false) }
}
