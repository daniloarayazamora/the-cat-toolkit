package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * Salud de la batería medida en casa: en cada carga larga con % de inicio y de fin reales (no estimados),
 * capacidad ≈ kWh entregados por el cargador × [EFFICIENCY] ÷ % cargado.
 * La eficiencia es FIJA a propósito: la aprendida se ajusta con la misma capacidad supuesta y escondería el desgaste.
 * Lo que vale es la tendencia en el tiempo, no el valor absoluto. Guarda files/capacidad.json.
 */
class BatteryHealth(context: Context) {
    private val file = File(context.filesDir, "capacidad.json")

    data class Sample(val tMs: Long, val fromSoc: Int, val toSoc: Int, val kwh: Double) {
        val capacityKwh get() = capacity(fromSoc, toSoc, kwh)
        fun toJson() = JSONObject().put("t", tMs).put("desde", fromSoc).put("hasta", toSoc).put("kwh", kwh)
    }

    fun all(): List<Sample> = runCatching {
        val a = JSONArray(file.readText())
        (0 until a.length()).map { a.getJSONObject(it) }
            .map { Sample(it.getLong("t"), it.getInt("desde"), it.getInt("hasta"), it.getDouble("kwh")) }
    }.getOrDefault(emptyList())

    /** Guarda la muestra si sirve (ver [usable]); devuelve la capacidad estimada o null. */
    fun record(tMs: Long, fromSoc: Int, toSoc: Int, kwh: Double): Double? {
        if (!usable(fromSoc, toSoc, kwh)) return null
        val s = Sample(tMs, fromSoc, toSoc, (kwh * 100).roundToInt() / 100.0)
        val list = all() + s
        runCatching { file.writeText(JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()) }
        return s.capacityKwh
    }

    fun clear() { file.delete() }

    companion object {
        /** Eficiencia típica de carga AC (pared → batería). */
        const val EFFICIENCY = 0.90
        /** Solo cargas de al menos 30 %: con menos, ±1 % de error en el tablero pesa demasiado. */
        const val MIN_PCT = 30

        fun capacity(fromSoc: Int, toSoc: Int, kwh: Double) = kwh * EFFICIENCY / ((toSoc - fromSoc) / 100.0)

        fun usable(fromSoc: Int, toSoc: Int, kwh: Double): Boolean {
            if (toSoc - fromSoc < MIN_PCT || kwh <= 0) return false
            // Descarta mediciones imposibles (corte del contador, % mal leído): ±35 % de la nominal
            return capacity(fromSoc, toSoc, kwh) in Charger.BATTERY_KWH * 0.65..Charger.BATTERY_KWH * 1.35
        }

        /**
         * Resumen: promedio de las últimas 5 y, si hay historia de al menos 30 días, cambio entre el promedio de las 3
         * primeras y el de las 3 últimas (en %). null si no hay muestras.
         */
        fun summary(s: List<Sample>): Pair<Double, Double?>? {
            if (s.isEmpty()) return null
            val sorted = s.sortedBy { it.tMs }
            val recent = sorted.takeLast(5).map { it.capacityKwh }.average()
            val change = if (sorted.size >= 4 && sorted.last().tMs - sorted.first().tMs >= 30L * 86_400_000) {
                val first = sorted.take(3).map { it.capacityKwh }.average()
                val last = sorted.takeLast(3).map { it.capacityKwh }.average()
                (last - first) / first * 100
            } else null
            return recent to change
        }
    }
}
