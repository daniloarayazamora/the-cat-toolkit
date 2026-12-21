package cl.faith.thecat.toolkit

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/** Consumo de un viaje: kWh y % de batería, y si es medido (con % de salida y llegada) o estimado (km × Wh/km). */
/** [partial]: % de llegada leído pero el de salida estimado (no se usa para aprender el consumo). */
data class TripUse(val kwh: Double, val pct: Double, val measured: Boolean, val partial: Boolean = false)

object TripUseCalc {
    /** Lógica pura (probada). */
    fun of(t: JSONObject): TripUse? {
        val battery = Charger.BATTERY_KWH
        if (t.has("carga_usada") && !t.isNull("carga_usada")) {
            val pct = t.getDouble("carga_usada")
            val kwh = if (t.has("kwh") && !t.isNull("kwh")) t.getDouble("kwh") else pct / 100 * battery
            return TripUse(kwh, pct, true)
        }
        if (t.has("soc_salida") && !t.isNull("soc_salida") && t.has("soc_llegada") && !t.isNull("soc_llegada")) {
            val pct = t.getDouble("soc_salida") - t.getDouble("soc_llegada")
            // Salida estimada (sin lectura ni cargador que la respalde): "parcial", no medido
            val partial = t.optString("soc_salida_fuente") == "estimado"
            if (pct >= 0) return TripUse(pct / 100 * battery, pct, !partial, partial)
        }
        val km = t.optDouble("km", 0.0)
        if (km <= 0) return null
        val kwh = km * t.optDouble("wh_km", Store.WH_PER_KM) / 1000
        return TripUse(kwh, kwh / battery * 100, false)
    }

    /** Viajes que sirven para aprender el consumo: medidos de punta a punta y con al menos [MIN_LEARN_PCT] % usado. */
    const val MIN_LEARN_PCT = 5.0

    /** Consumo aprendido (Wh/km) con los últimos 40 viajes medidos de ≥ 5 % y ≥ 1 km; null si hay menos de 20 km. */
    fun learnedWhPerKm(trips: List<JSONObject>): Double? {
        val ok = trips.filter { it.optBoolean("terminado") }.sortedByDescending { it.optLong("inicio") }
            .mapNotNull { t -> of(t)?.takeIf { it.measured && it.pct >= MIN_LEARN_PCT && t.optDouble("km", 0.0) >= 1 }?.let { it.kwh to t.optDouble("km") } }
            .take(40)
        val km = ok.sumOf { it.second }
        return if (km >= 20) ok.sumOf { it.first } * 1000 / km else null
    }
}

/**
 * Registro de cargas: un archivo por carga en files/cargas. Campos: id (= inicio, ms), inicio, fin, lugar
 * ("casa" con datos del cargador, "fuera" leída en el tablero), kwh (entregados por el cargador; fuera: estimados
 * con el % ganado), pct_inicio, pct_fin (null si no se sabe), pct_cargado, en_curso.
 */
/**
 * Viajes y cargas que duran menos de 2 minutos (por error: un viaje que se activó y se detuvo al tiro, enchufar y
 * desenchufar) no se registran. Lógica pura, probada.
 */
object TooShort {
    const val MIN_MS = 2 * 60_000L

    private fun duration(j: JSONObject): Long {
        val ini = j.optLong("inicio", j.optLong("id")); val fin = j.optLong("fin", 0L)
        return if (fin > 0 && ini > 0) fin - ini else j.optLong("minutos", 99) * 60_000L
    }

    /** Viaje terminado que duró menos de 2 min. */
    fun trip(t: JSONObject) = t.optBoolean("terminado") && duration(t) < MIN_MS

    /** Carga cerrada sin energía, o de menos de 2 min sin energía (20-dic: las parciales cortas con kWh se guardan). */
    fun charge(j: JSONObject) = !j.optBoolean("en_curso") && (empty(j) || (duration(j) < MIN_MS && j.optDouble("kwh", 0.0) < 0.05))

    /** Carga cerrada sin energía ni cambio de % (7-dic: quedó una de 100 % a 100 % con 0 kWh): no es una carga. */
    fun empty(j: JSONObject) = !j.optBoolean("en_curso") && j.optDouble("kwh", 0.0) < 0.05 && j.optDouble("pct_cargado", 0.0) < 0.5
}

class ChargeLog(context: Context) {
    private val dir = File(context.filesDir, "cargas").apply { mkdirs() }

    /** Guarda; una carga que se cierra demasiado corta ([TooShort]) se borra en vez de guardarse. */
    fun save(j: JSONObject) {
        val f = File(dir, "${j.getLong("id")}.json")
        if (TooShort.charge(j)) {
            if (f.exists()) f.delete()
            Events.add(if (TooShort.empty(j)) "carga descartada: sin energía ni cambio de %" else "carga descartada: duró %d s".format((j.optLong("fin") - j.optLong("inicio")) / 1000))
            return
        }
        f.writeText(j.toString())
    }
    fun get(id: Long): JSONObject? = runCatching { JSONObject(File(dir, "$id.json").readText()) }.getOrNull()
    fun all(): List<JSONObject> = (dir.listFiles()?.toList() ?: emptyList())
        .mapNotNull { f -> runCatching { JSONObject(f.readText()) }.getOrNull()?.takeUnless { j ->
            // Las vacías que quedaron de antes (7-dic) se borran al verlas
            TooShort.empty(j).also { if (it) f.delete() } } }
        .sortedByDescending { it.optLong("inicio") }
    fun clear() { dir.listFiles()?.forEach { it.delete() } }

    companion object {
        fun record(id: Long, start: Long, end: Long, place: String, kwh: Double, pctAdded: Double,
                   pctEnd: Double?, open: Boolean, lat: Double? = null, lon: Double? = null): JSONObject = JSONObject()
            .put("lat", lat?.let { Places.round(it) } ?: JSONObject.NULL).put("lon", lon?.let { Places.round(it) } ?: JSONObject.NULL)
            .put("id", id).put("inicio", start).put("fin", end).put("lugar", place)
            .put("kwh", (kwh * 100).roundToInt() / 100.0)
            .put("pct_cargado", (pctAdded * 10).roundToInt() / 10.0)
            .put("pct_fin", pctEnd?.roundToInt() ?: JSONObject.NULL)
            .put("pct_inicio", pctEnd?.let { (it - pctAdded).roundToInt().coerceAtLeast(0) } ?: JSONObject.NULL)
            .put("en_curso", open)
    }
}

/** Ubicación aproximada para registrar dónde se cargó, y links a Google Maps. */
object Places {
    /** La ubicación conocida más reciente (GPS, red o pasiva), sin encender el GPS. */
    @SuppressLint("MissingPermission")
    fun lastKnown(c: Context): Location? {
        val lm = c.getSystemService(LocationManager::class.java) ?: return null
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    fun round(v: Double) = Math.round(v * 100_000) / 100_000.0

    fun pointUrl(lat: Double, lon: Double) = "https://www.google.com/maps/search/?api=1&query=$lat,$lon"
    fun routeUrl(lat0: Double, lon0: Double, lat1: Double, lon1: Double) =
        "https://www.google.com/maps/dir/?api=1&origin=$lat0,$lon0&destination=$lat1,$lon1"

    /** Lee "lat"/"lon" (o con prefijo) de un JSON; null si no están. */
    fun latLon(j: JSONObject, latKey: String, lonKey: String): Pair<Double, Double>? {
        if (!j.has(latKey) || j.isNull(latKey) || !j.has(lonKey) || j.isNull(lonKey)) return null
        return j.getDouble(latKey) to j.getDouble(lonKey)
    }
}
