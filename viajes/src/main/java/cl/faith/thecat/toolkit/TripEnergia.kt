package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Significado del anillo del tablero (8-dic). Los viajes guardan cuántos segundos pasó el anillo en cada % ("anillo_charge_s",
 * "anillo_power_s"), no los kWh: si se ajusta esta escala, los kWh y las barras de todos los viajes se recalculan solos.
 * 7-dic: 100 % del arco Power ≈ 42 kW de batería (firme); 100 % del arco Charge ≈ 18 kW a la batería (provisorio).
 */
object Anillo {
    const val KW_POWER = 42.0
    const val KW_CHARGE = 18.0
    /** Colores del anillo: Power azul, Charge verde. */
    val AZUL = android.graphics.Color.rgb(30, 136, 229)
    val VERDE = android.graphics.Color.rgb(67, 196, 99)

    fun kwPower(pct: Int) = pct * KW_POWER / 100
    fun kwCharge(pct: Int) = pct * KW_CHARGE / 100

    /** kWh de un histograma {"%": segundos} con la escala [kw]. */
    fun kwh(h: JSONObject?, kw: (Int) -> Double): Double {
        h ?: return 0.0
        var s = 0.0
        for (k in h.keys()) s += kw(k.toIntOrNull() ?: continue) * h.optInt(k) / 3600.0
        return s
    }

    /** Lo regenerado en el viaje (kWh a la batería), null si no hay lectura del anillo. */
    fun generado(t: JSONObject): Double? = if (t.optInt("anillo_s") > 0) kwh(t.optJSONObject("anillo_charge_s"), ::kwCharge) else null

    /** Fracción del viaje con el anillo leído (para saber si lo regenerado está completo). */
    fun cobertura(t: JSONObject): Double {
        val s = t.optInt("minutos") * 60
        return if (s > 0) (t.optInt("anillo_s").toDouble() / s).coerceIn(0.0, 1.0) else 0.0
    }

    /** Acumulador en vivo: un segundo por llamada. */
    class Hist {
        val power = IntArray(101); val charge = IntArray(101); var n = 0
        fun add(p: Int?, c: Int?) {
            when { c != null -> charge[c.coerceIn(0, 100)]++; p != null -> power[p.coerceIn(0, 100)]++; else -> return }
            n++
        }
        fun clear() { power.fill(0); charge.fill(0); n = 0 }
        fun put(t: JSONObject): JSONObject = t.put("anillo_s", n).put("anillo_power_s", json(power)).put("anillo_charge_s", json(charge))
        private fun json(a: IntArray) = JSONObject().apply { a.forEachIndexed { i, v -> if (v > 0) put("$i", v) } }
    }
}

/**
 * Todos los puntos GPS del viaje (8-dic, pedido del usuario): files/rutas/<id>.csv (t_ms,lat,lon,alt_m,vel_kmh), uno por
 * fix. Los viajes de antes se completan con el registro por segundo (viajes_moto/viaje_*.csv), junto con el anillo.
 */
object TripRoute {
    /**
     * Terminado: marcado así o sin guardarse hace más de 15 min (8-dic: los viajes que se cortaban al apagar o al
     * detenerse a mano quedaban "en curso" para siempre y no se completaban).
     */
    fun ended(t: JSONObject) = t.optBoolean("terminado") ||
        (System.currentTimeMillis() - t.optLong("fin") > 15 * 60_000L && !(Drive.active && Drive.currentTripId == t.optLong("id")))

    fun file(c: Context, id: Long) = File(File(c.filesDir, "rutas").apply { mkdirs() }, "$id.csv")
    const val HEADER = "t_ms,lat,lon,alt_m,vel_kmh\n"

    fun append(c: Context, id: Long, rows: CharSequence) {
        if (rows.isEmpty()) return
        val f = file(c, id)
        runCatching { if (!f.exists()) f.writeText(HEADER); f.appendText(rows.toString()) }
    }

    fun points(c: Context, id: Long): List<Pair<Double, Double>> = runCatching {
        file(c, id).readLines().drop(1).mapNotNull { l -> l.split(',').let { p -> p.getOrNull(1)?.toDoubleOrNull()?.let { a -> p.getOrNull(2)?.toDoubleOrNull()?.let { a to it } } } }
    }.getOrDefault(emptyList())

    /** Link de Maps que sigue el recorrido: origen, destino y hasta 8 puntos intermedios repartidos por distancia. */
    fun mapsUrl(c: Context, t: JSONObject): String? {
        val pts = points(c, t.optLong("id"))
        val a = Places.latLon(t, "ini_lat", "ini_lon") ?: pts.firstOrNull()
        val b = Places.latLon(t, "fin_lat", "fin_lon") ?: pts.lastOrNull()
        if (a == null || b == null) return null
        val base = Places.routeUrl(a.first, a.second, b.first, b.second) + "&travelmode=driving"
        if (pts.size < 10) return base
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + dist(pts[i - 1], pts[i])
        val total = cum.last(); if (total < 500) return base
        val way = (1..8).map { k -> val target = total * k / 9; pts[cum.indexOfFirst { it >= target }.coerceAtLeast(0)] }
        return base + "&waypoints=" + way.joinToString("%7C") { "%.5f,%.5f".format(Locale.US, it.first, it.second) }
    }

    private fun dist(a: Pair<Double, Double>, b: Pair<Double, Double>): Double {
        val r = 6371000.0; val la = Math.toRadians(a.first); val lb = Math.toRadians(b.first)
        val dla = lb - la; val dlo = Math.toRadians(b.second - a.second)
        val h = Math.sin(dla / 2).let { it * it } + Math.cos(la) * Math.cos(lb) * Math.sin(dlo / 2).let { it * it }
        return 2 * r * Math.asin(Math.sqrt(h))
    }

    /**
     * Viajes terminados sin ruta o sin anillo: los completa con el registro por segundo del Moto (una sola vez por viaje).
     * Devuelve los viajes que cambiaron (ya guardados). Lento: llamar fuera del hilo de la pantalla.
     */
    fun completar(c: Context, store: Store): Int {
        val dir = File(c.getExternalFilesDir(null) ?: c.filesDir, "viajes_moto")
        val logs = (dir.listFiles() ?: return 0).filter { it.name.startsWith("viaje_") && it.name.endsWith(".csv") }
            .mapNotNull { f -> runCatching { SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).parse(f.name.substring(6, 19))!!.time to f }.getOrNull() }
            .sortedBy { it.first }
        var changed = 0
        for (t in store.all()) {
            if (!ended(t) || t.optBoolean("completado") || t.optString("origen") == "minicat") continue
            val id = t.optLong("id"); val t0 = t.optLong("inicio") - 60_000; val t1 = t.optLong("fin") + 60_000
            val needRoute = !file(c, id).exists(); val needRing = !t.has("anillo_s")
            val hist = Anillo.Hist(); val rows = StringBuilder()
            // El registro que empezó antes del viaje (hasta 12 h) o durante él
            for ((start, f) in logs) {
                if (start > t1 || start < t0 - 12 * 3600_000L) continue
                runCatching {
                    f.bufferedReader().use { r ->
                        val h = r.readLine()?.split(',') ?: return@use
                        val iu = h.indexOf("utc"); val ila = h.indexOf("lat"); val ilo = h.indexOf("lon"); val ial = h.indexOf("alt_gps_m")
                        val iv = h.indexOf("vel_gps_kmh"); val ip = h.indexOf("anillo_power_pct"); val ic = h.indexOf("anillo_charge_pct")
                        r.forEachLine { l ->
                            val p = l.split(',')
                            val ms = (p.getOrNull(iu)?.toLongOrNull() ?: return@forEachLine) * 1000
                            if (ms < t0 || ms > t1) return@forEachLine
                            if (needRing && ip >= 0) hist.add(p.getOrNull(ip)?.toDoubleOrNull()?.toInt(), p.getOrNull(ic)?.toDoubleOrNull()?.toInt())
                            if (needRoute) p.getOrNull(ila)?.takeIf { it.isNotEmpty() }?.let { la ->
                                rows.append(ms).append(',').append(la).append(',').append(p.getOrNull(ilo)).append(',')
                                    .append(p.getOrNull(ial) ?: "").append(',').append(p.getOrNull(iv) ?: "").append('\n')
                            }
                        }
                    }
                }
            }
            if (needRoute) append(c, id, rows)
            if (needRing && hist.n > 0) hist.put(t)
            store.save(t.put("completado", true)); changed++
        }
        return changed
    }
}
