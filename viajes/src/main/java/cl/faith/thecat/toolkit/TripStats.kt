package cl.faith.thecat.toolkit

/**
 * Estadísticas del viaje en curso y perfil de altura del último kilómetro.
 * La altura se obtiene integrando la pendiente sobre la distancia (más estable que la altura del GPS).
 * Un viaje nuevo empieza al volver a moverse tras más de 10 minutos detenido.
 */
class TripStats(private val batteryKwh: Double = Charger.BATTERY_KWH, private val splitOnLongStop: Boolean = true) {
    var startMs = 0L; private set
    private var lastMs = 0L
    private var lastMovingMs = 0L
    var movingMs = 0L; private set
    var distanceM = 0.0; private set
    private var startOdo: Int? = null
    private var lastOdo: Int? = null
    private var startSoc: Int? = null
    private var lastSoc: Int? = null
    private var altitude = 0.0
    /** (distancia m, altura relativa m), un punto cada 10 m, últimos 1000 m. */
    val profile = ArrayDeque<Pair<Double, Double>>()

    fun update(tMs: Long, speedMs: Double?, gradePercent: Double?, odometer: Int?, soc: Int?) {
        val moving = (speedMs ?: 0.0) >= 1.0
        if (splitOnLongStop && moving && lastMovingMs > 0 && tMs - lastMovingMs > 10 * 60_000) reset(tMs, odometer, soc)
        if (startMs == 0L) reset(tMs, odometer, soc)
        val dt = if (lastMs == 0L) 0.0 else ((tMs - lastMs).coerceIn(0, 5_000)) / 1000.0
        lastMs = tMs
        if (moving) { lastMovingMs = tMs; movingMs += (dt * 1000).toLong() }

        if (speedMs != null && dt > 0) {
            val ds = speedMs * dt
            distanceM += ds
            if (gradePercent != null) altitude += ds * gradePercent / 100.0
            if (profile.isEmpty() || distanceM - profile.last().first >= 10) profile.addLast(distanceM to altitude)
            while (profile.isNotEmpty() && distanceM - profile.first().first > 1000) profile.removeFirst()
        }
        if (odometer != null) { if (startOdo == null) startOdo = odometer; lastOdo = odometer }
        if (soc != null) { if (startSoc == null) startSoc = soc; lastSoc = soc }
    }

    /** El viaje nuevo parte con los valores leídos ahora (o, si no hay, los últimos conocidos). */
    private fun reset(tMs: Long, odometer: Int?, soc: Int?) {
        startMs = tMs; movingMs = 0; distanceM = 0.0; altitude = 0.0; profile.clear()
        startOdo = odometer ?: lastOdo; startSoc = soc ?: lastSoc
    }

    /** Km del viaje: por odómetro del tablero si hay, si no por GPS. */
    fun km(): Double {
        val a = startOdo; val b = lastOdo
        return if (a != null && b != null && b > a) maxOf((b - a).toDouble(), distanceM / 1000) else distanceM / 1000
    }

    fun socStart(): Int? = startSoc
    fun socNow(): Int? = lastSoc

    fun socUsed(): Int? { val a = startSoc ?: return null; val b = lastSoc ?: return null; return a - b }

    fun kwhUsed(): Double? = socUsed()?.let { it * batteryKwh / 100 }

    /** Consumo promedio; solo con datos suficientes (la carga se lee de a 1 %). */
    fun kwhPer100(): Double? {
        val used = socUsed() ?: return null
        val km = km()
        if (used < 2 || km < 2) return null
        return used * batteryKwh / 100 / km * 100
    }

    fun minutes() = ((lastMs - startMs) / 60_000).toInt()
}


/**
 * Consumo real aprendido de tus viajes (la autonomía del tablero es NEDC, más optimista que la real).
 * Se acumulan km y kWh de cada viaje terminado.
 */
class LearnedConsumption(private val prefs: android.content.SharedPreferences) {
    fun add(km: Double, kwh: Double) {
        if (km < 1 || kwh <= 0) return
        prefs.edit().putFloat("cons_km", (totalKm + km).toFloat()).putFloat("cons_kwh", (totalKwh + kwh).toFloat()).apply()
    }
    val totalKm get() = prefs.getFloat("cons_km", 0f).toDouble()
    val totalKwh get() = prefs.getFloat("cons_kwh", 0f).toDouble()

    /** Wh por km, solo con al menos 20 km de datos. */
    fun whPerKm(): Double? = if (totalKm >= 20) totalKwh * 1000 / totalKm else null

    /** Autonomía real estimada con la carga actual. */
    fun realRangeKm(soc: Int): Int? = whPerKm()?.let { (soc / 100.0 * Charger.BATTERY_KWH * 1000 / it).toInt() }
}

