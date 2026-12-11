package cl.faith.thecat.toolkit

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

/**
 * Sensor de proximidad adelante (10-dic, pedido del usuario: "no he encontrado ninguna heurística para acercarme"): el
 * Moto pita según la distancia que mide la XIAO (HC-SR04 hoy, JSN-SR04T en el parachoques después), como un sensor de
 * estacionamiento de fábrica:
 *  - más de 1,5 m: nada; 1,5 m–60 cm: bips espaciados (700 → 200 ms); 60–30 cm: seguidos; menos de 30 cm: continuo.
 * La distancia es al parachoques: se resta [offset] (lo que hay entre el sensor y la punta del auto).
 * Solo bajo 8 km/h (con el GPS del viaje; sin viaje se asume detenido). Si la distancia no cambia en 10 s (estacionado
 * frente a una pared) se calla hasta que cambie más de 5 cm. Sin datos por 1 s, silencio.
 */
object Proximidad {
    private const val LEJOS = 150.0
    private const val CERCA = 60.0
    private const val MUY_CERCA = 30.0

    private val hilo = HandlerThread("proximidad").apply { start() }
    private val h = Handler(hilo.looper)
    private var tono: ToneGenerator? = null
    private var app: Context? = null

    @Volatile private var cm: Double? = null
    @Volatile private var cmAt = 0L
    private var quietoRef: Double? = null
    private var quietoDesde = 0L
    @Volatile var callado = false; private set
    private var proximoBip = 0L
    private var corriendo = false

    fun activo(c: Context) = c.getSharedPreferences("proximidad", 0).getBoolean("bips", true)
    fun setActivo(c: Context, v: Boolean) = c.getSharedPreferences("proximidad", 0).edit().putBoolean("bips", v).apply()
    fun offset(c: Context) = c.getSharedPreferences("proximidad", 0).getInt("offset_cm", 0)
    fun setOffset(c: Context, v: Int) = c.getSharedPreferences("proximidad", 0).edit().putInt("offset_cm", v.coerceIn(0, 100)).apply()

    /** Distancia al parachoques (cm), o null. */
    fun distancia(): Double? {
        val c = app ?: return null
        val d = cm ?: return null
        if (SystemClock.elapsedRealtime() - cmAt > 1_000) return null
        return (d - offset(c)).coerceAtLeast(0.0)
    }

    /** Cada lectura de la XIAO. */
    fun lectura(c: Context, nuevo: Double?) {
        app = c.applicationContext
        val ahora = SystemClock.elapsedRealtime()
        cm = nuevo; cmAt = ahora
        if (nuevo != null) {
            val ref = quietoRef
            if (ref == null || kotlin.math.abs(nuevo - ref) > (if (callado) 5.0 else 3.0)) { quietoRef = nuevo; quietoDesde = ahora; callado = false }
            else if (ahora - quietoDesde > 10_000) callado = true
        }
        if (!corriendo) { corriendo = true; h.post(ciclo) }
    }

    fun detener() { h.removeCallbacks(ciclo); corriendo = false; runCatching { tono?.stopTone() } }

    private val ciclo = object : Runnable {
        override fun run() {
            val c = app
            val d = distancia()
            val lento = (Drive.velocidadKmh() ?: 0.0) < 8.0
            if (c == null || d == null || !activo(c) || callado || !lento || d > LEJOS) {
                runCatching { tono?.stopTone() }
                if (c == null || SystemClock.elapsedRealtime() - cmAt > 5_000) { corriendo = false; return }
                h.postDelayed(this, 100); return
            }
            val t = tono ?: runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }.getOrNull().also { tono = it }
            val ahora = SystemClock.elapsedRealtime()
            if (d < MUY_CERCA) {
                // Continuo: tonos largos encadenados
                if (ahora >= proximoBip) { t?.startTone(ToneGenerator.TONE_DTMF_9, 400); proximoBip = ahora + 380 }
            } else if (ahora >= proximoBip) {
                val gap = if (d < CERCA) 120L else (200 + (d - CERCA) / (LEJOS - CERCA) * 500).toLong()
                t?.startTone(ToneGenerator.TONE_DTMF_9, 70)
                proximoBip = ahora + 70 + gap
            }
            h.postDelayed(this, 20)
        }
    }
}
