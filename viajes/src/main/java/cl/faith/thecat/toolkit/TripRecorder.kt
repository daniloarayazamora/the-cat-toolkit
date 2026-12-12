package cl.faith.thecat.toolkit

import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Graba cada viaje en un CSV (una fila por segundo) para analizar rutas repetidas después.
 * Se abre un archivo nuevo si pasan más de 10 minutos sin grabar.
 */
class TripRecorder(private val dir: File) {
    private var writer: FileWriter? = null
    private var lastRow = 0L
    var currentFile: File? = null
        private set

    data class Row(
        val utcMs: Long, val lat: Double?, val lon: Double?, val gpsAlt: Double?, val gpsSpeedKmh: Double?,
        val gpsAccuracy: Float?, val dashSpeed: Int?, val soc: Int?, val odometer: Int?, val range: Int?,
        val charging: Boolean, val gradePercent: Double?, val pressureHpa: Float?, val cruise: Boolean = false,
        val tempC: Double? = null, val windKmh: Double? = null, val windFromDeg: Double? = null, val headwindKmh: Double? = null,
        /** Sugerencia vigente donde va el auto (para saber después si se siguió): velocidad, si era con crucero, sube/baja. */
        val hintKmh: Int? = null, val hintCruise: Boolean? = null, val hintUp: Boolean? = null,
        /** Velocidad máxima del tramo (mapa) y batería estimada por el Moto (bajo 10 % el tablero muestra "--"). */
        val limitKmh: Int? = null, val socEst: Double? = null,
        /** Anillo del tablero que midió el Sidekick (7-dic): % del arco Power o Charge, y la potencia estimada (solo tracción). */
        val ringPower: Int? = null, val ringCharge: Int? = null, val powerKwEst: Double? = null,
        /** Marcha (P/R/N/D) y crucero fijado (km/h; 0 = puesto sin número) leídos por el Sidekick (12-dic). */
        val gear: String? = null, val cruiseKmh: Int? = null,
    )

    fun write(r: Row) {
        if (writer == null || r.utcMs - lastRow > 10 * 60_000) open(r.utcMs)
        lastRow = r.utcMs
        fun n(v: Any?) = when (v) {
            null -> ""
            is Double -> "%.6f".format(Locale.US, v).trimEnd('0').trimEnd('.')
            is Float -> "%.2f".format(Locale.US, v)
            else -> v.toString()
        }
        writer?.apply {
            write(listOf(r.utcMs / 1000, n(r.lat), n(r.lon), n(r.gpsAlt), n(r.gpsSpeedKmh), n(r.gpsAccuracy),
                n(r.dashSpeed), n(r.soc), n(r.odometer), n(r.range), if (r.charging) 1 else 0,
                r.gradePercent?.let { "%.2f".format(Locale.US, it) } ?: "", n(r.pressureHpa), if (r.cruise) 1 else 0,
                n(r.tempC), n(r.windKmh), n(r.windFromDeg), r.headwindKmh?.let { "%.1f".format(Locale.US, it) } ?: "",
                n(r.hintKmh), r.hintCruise?.let { if (it) 1 else 0 } ?: "", r.hintUp?.let { if (it) "sube" else "baja" } ?: "",
                n(r.limitKmh), r.socEst?.let { "%.1f".format(Locale.US, it) } ?: "",
                n(r.ringPower), n(r.ringCharge), r.powerKwEst?.let { "%.1f".format(Locale.US, it) } ?: "", r.gear ?: "", n(r.cruiseKmh)).joinToString(",") + "\n")
            flush()
        }
    }

    private fun open(utcMs: Long) {
        close()
        dir.mkdirs()
        val f = File(dir, "viaje_" + SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date(utcMs)) + ".csv")
        val isNew = !f.exists()
        writer = FileWriter(f, true).apply {
            if (isNew) write("utc,lat,lon,alt_gps_m,vel_gps_kmh,precision_gps_m,vel_tablero_kmh,carga_pct,odometro_km,autonomia_km,cargando,pendiente_pct,presion_hpa,crucero,temp_c,viento_kmh,viento_desde_grados,viento_frente_kmh,sugerida_kmh,sugerida_crucero,sugerida_tramo,limite_kmh,bateria_estimada,anillo_power_pct,anillo_charge_pct,potencia_kw_est,marcha,crucero_tablero_kmh\n")
        }
        currentFile = f
    }

    fun close() { runCatching { writer?.close() }; writer = null }
}
