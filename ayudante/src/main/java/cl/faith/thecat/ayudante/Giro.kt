package cl.faith.thecat.ayudante

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Cómo está puesto el teléfono (horizontal, vertical o de cabeza), según la gravedad. Las fotos salen tal como las ve
 * el sensor (las zonas y la medición de luz usan esas coordenadas). [turn] son los grados, en el sentido del reloj, que
 * hay que girar una foto para que el tablero quede derecho; con eso se busca el tablero (apaisado, a la izquierda) y se lee.
 * Con el teléfono casi plano la gravedad no lo dice: se mantiene lo último. Se puede fijar a mano (comando giro).
 */
object Giro : SensorEventListener {
    /** Grados (0, 90, 180, 270) para enderezar las fotos. */
    @Volatile var turn = 0; private set
    /** Giro fijado a mano (nulo = según la gravedad). */
    @Volatile var fixed: Int? = null
    private var sensorDeg = 90
    private val g = FloatArray(3)
    private var started = false

    fun start(c: Context, sensorOrientation: Int) {
        sensorDeg = sensorOrientation
        fixed = c.getSharedPreferences("camara", 0).getInt("giro", -1).takeIf { it >= 0 }
        fixed?.let { turn = it }
        if (started) return
        started = true
        val sm = c.getSystemService(SensorManager::class.java)
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

    fun fix(c: Context, deg: Int?) {
        fixed = deg?.let { ((it / 90) * 90 + 360) % 360 }
        c.getSharedPreferences("camara", 0).edit().putInt("giro", fixed ?: -1).apply()
        fixed?.let { turn = it }
    }

    override fun onSensorChanged(e: SensorEvent) {
        for (i in 0..2) g[i] = g[i] * 0.9f + e.values[i] * 0.1f
        if (fixed != null) return
        val xy = sqrt(g[0] * g[0] + g[1] * g[1])
        if (xy < 3f) return   // casi plano: no se sabe
        // Ángulo de "arriba" en la pantalla: 0° = el costado derecho del teléfono (vertical) apunta arriba, o sea
        // horizontal con la parte de arriba hacia la izquierda; 90° = vertical derecho.
        val a = Math.toDegrees(atan2(g[1], g[0]).toDouble())
        val q = ((a / 90).roundToInt() * 90 + 360) % 360
        if (kotlin.math.abs(((a - q + 540) % 360) - 180) > 30) return   // entre dos posiciones: no cambiar
        turn = (q + sensorDeg - 90 + 360) % 360
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    val label get() = when (turn) { 0 -> "horizontal"; 180 -> "horizontal de cabeza"; 90 -> "vertical"; else -> "vertical de cabeza" } +
        if (fixed != null) " (fijado)" else ""

    /** La imagen enderezada (la misma si no hay que girar). */
    fun upright(b: Bitmap, deg: Int = turn): Bitmap =
        if (deg % 360 == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)

    /** Rectángulo (fracciones) de la foto del sensor a la foto enderezada. */
    fun toUpright(r: RectF, deg: Int = turn): RectF = when ((deg + 360) % 360) {
        90 -> RectF(1 - r.bottom, r.left, 1 - r.top, r.right)
        180 -> RectF(1 - r.right, 1 - r.bottom, 1 - r.left, 1 - r.top)
        270 -> RectF(r.top, 1 - r.right, r.bottom, 1 - r.left)
        else -> RectF(r)
    }

    /** Al revés: de la foto enderezada a la del sensor. */
    fun toSensor(r: RectF, deg: Int = turn): RectF = toUpright(r, 360 - (deg + 360) % 360)
}
