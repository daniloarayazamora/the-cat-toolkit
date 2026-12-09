package cl.faith.thecat.toolkit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unir viajes (9-dic, pedido del usuario: una ida y vuelta a Viña quedó en 3 viajes, uno porque la app se reinició a
 * mitad de camino y otro por la parada en Viña). Junta un viaje con el siguiente en uno solo:
 *  - el resumen (sumas, promedios ponderados por km, lo del inicio del primero y lo del final del segundo),
 *  - el recorrido (rutas/<id>.csv) y el registro por segundo (viajes_moto/viaje_*.csv) en el archivo del primero,
 *  - y anota la unión en viajes_moto/unidos.json para que el copiloto del PC rehaga la nota y el resumen del viaje
 *    completo y borre los de los tramos sueltos. Los resúmenes de los tramos en el Moto también se borran.
 */
object Unir {
    private val SUMA = setOf("km", "minutos", "carga_usada", "kwh", "ahorro_wh", "perdido_wh", "seguidos", "no_seguidos",
        "litros_morning", "anillo_s")
    private val PONDERADO = setOf("wh_km", "temp_c", "viento_kmh", "viento_frente_kmh")
    private val DEL_FINAL = setOf("fin", "terminado", "carga_final", "soc_llegada", "fin_lat", "fin_lon")
    private val stamp get() = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US)

    /** El viaje que sigue a [t] (el más cercano que empezó después), si lo hay. */
    fun siguiente(trips: List<JSONObject>, t: JSONObject): JSONObject? =
        trips.filter { it.optLong("inicio") > t.optLong("inicio") && it.optString("origen") == t.optString("origen") }
            .minByOrNull { it.optLong("inicio") }

    /** Se puede unir si los dos terminaron y son del Moto (los de la Cronología o Mini Cat no tienen registro propio). */
    fun sePuede(a: JSONObject, b: JSONObject) = TripRoute.ended(a) && TripRoute.ended(b) &&
        a.optString("origen") == "moto" && b.optString("origen") == "moto" &&
        !(Drive.active && (Drive.currentTripId == a.optLong("id") || Drive.currentTripId == b.optLong("id")))

    /** Une [b] (el siguiente) dentro de [a]. Devuelve el viaje unido (ya guardado) o null si no se pudo. */
    fun unir(c: Context, a0: JSONObject, b0: JSONObject): JSONObject? {
        val (a, b) = if (a0.optLong("inicio") <= b0.optLong("inicio")) a0 to b0 else b0 to a0
        if (!sePuede(a, b)) return null
        val idA = a.optLong("id"); val idB = b.optLong("id")
        val u = combinar(a, b)
        // Recorrido: el del segundo va detrás del primero
        val ra = TripRoute.file(c, idA); val rb = TripRoute.file(c, idB)
        runCatching {
            if (rb.exists()) {
                val filas = rb.readLines().drop(1).joinToString("\n").let { if (it.isEmpty()) it else it + "\n" }
                if (!ra.exists()) ra.writeText(TripRoute.HEADER)
                ra.appendText(filas); rb.delete()
            }
        }
        // Registro por segundo: los archivos de b pasan al archivo de a (en orden de hora)
        val dir = File(c.getExternalFilesDir(null) ?: c.filesDir, "viajes_moto")
        val fa = registro(dir, a); val absorbidos = mutableListOf<String>()
        if (fa != null) registros(dir, b).filter { it != fa }.forEach { fb ->
            runCatching {
                fb.bufferedReader().use { r -> r.readLine(); fa.appendText(r.readText()) }
                absorbidos += fb.name; fb.delete()
            }
        }
        // Aviso al copiloto del PC
        runCatching {
            val fu = File(dir, "unidos.json")
            val arr = if (fu.exists()) JSONArray(fu.readText()) else JSONArray()
            arr.put(JSONObject().put("en", fa?.name ?: JSONObject.NULL).put("absorbidos", JSONArray(absorbidos))
                .put("viajes", JSONArray().put(idA).put(idB)).put("t", System.currentTimeMillis()))
            fu.writeText(arr.toString())
        }
        // Los resúmenes ya hechos de los tramos (y el del día) quedan viejos: se borran; el PC manda los nuevos
        runCatching {
            val claves = listOf(a, b).map { "viaje_" + stamp.format(Date(it.optLong("inicio"))) }
            val dia = "dia_" + stamp.format(Date(a.optLong("inicio"))).substring(0, 8)
            Resumen.carpeta(c).listFiles()?.forEach { f ->
                val n = f.nameWithoutExtension
                if (n == dia || claves.any { k -> cerca(n, k) }) f.delete()
            }
        }
        val store = Store(c)
        store.save(u)
        File(File(c.filesDir, "viajes"), "$idB.json").delete()
        Events.add("viajes unidos: ${stamp.format(Date(a.optLong("inicio")))} + ${stamp.format(Date(b.optLong("inicio")))} → %.1f km".format(Locale("es", "CL"), u.optDouble("km")))
        return u
    }

    /** "viaje_20261209_1307" y "viaje_20261209_1308[_algo]": mismo viaje si empiezan a menos de 15 min. */
    private fun cerca(nombre: String, clave: String): Boolean {
        if (!nombre.startsWith("viaje_") || nombre.length < 19) return false
        val t1 = runCatching { stamp.parse(nombre.substring(6, 19))!!.time }.getOrNull() ?: return false
        val t2 = runCatching { stamp.parse(clave.substring(6, 19))!!.time }.getOrNull() ?: return false
        return kotlin.math.abs(t1 - t2) < 15 * 60_000L
    }

    private fun registros(dir: File, t: JSONObject): List<File> {
        val t0 = t.optLong("inicio") - 2 * 60_000; val t1 = t.optLong("fin") + 60_000
        return (dir.listFiles() ?: return emptyList()).filter { it.name.startsWith("viaje_") && it.name.endsWith(".csv") }
            .mapNotNull { f -> runCatching { stamp.parse(f.name.substring(6, 19))!!.time to f }.getOrNull() }
            .filter { (ms, _) -> ms in t0..t1 }.sortedBy { it.first }.map { it.second }
    }

    private fun registro(dir: File, t: JSONObject) = registros(dir, t).firstOrNull()

    /** El resumen del viaje unido. */
    fun combinar(a: JSONObject, b: JSONObject): JSONObject {
        val u = JSONObject(a.toString())
        val kmA = a.optDouble("km", 0.0); val kmB = b.optDouble("km", 0.0); val km = kmA + kmB
        b.keys().forEach { k ->
            val va = a.opt(k); val vb = b.opt(k)
            when {
                k in DEL_FINAL -> u.put(k, vb)
                k in SUMA -> u.put(k, if (va is Number && vb is Number) redondo(va.toDouble() + vb.toDouble(), va, vb) else (if (va is Number) va else vb))
                k in PONDERADO && va is Number && vb is Number && km > 0 ->
                    u.put(k, Math.round((va.toDouble() * kmA + vb.toDouble() * kmB) / km * 10) / 10.0)
                va is JSONArray && vb is JSONArray -> u.put(k, JSONArray().apply { for (i in 0 until va.length()) put(va.get(i)); for (i in 0 until vb.length()) put(vb.get(i)) })
                va is JSONObject && vb is JSONObject -> u.put(k, sumarObj(va, vb))
                k == "completado" || k == "bajo_10" -> u.put(k, a.optBoolean(k) || b.optBoolean(k))
                va == null || va == JSONObject.NULL -> u.put(k, vb)
            }
        }
        u.put("km", Math.round(km * 10) / 10.0)
        u.optDouble("kwh").takeIf { !it.isNaN() && km > 0 }?.let { u.put("kwh_100km", Math.round(it / km * 1000) / 10.0) }
        val ids = JSONArray(); listOf(a, b).forEach { t -> t.optJSONArray("unidos")?.let { for (i in 0 until it.length()) ids.put(it.get(i)) } }
        ids.put(b.optLong("id")); u.put("unidos", ids)
        val pausas = a.optJSONArray("pausas") ?: JSONArray()
        pausas.put(JSONArray().put(a.optLong("fin")).put(b.optLong("inicio"))); b.optJSONArray("pausas")?.let { for (i in 0 until it.length()) pausas.put(it.get(i)) }
        u.put("pausas", pausas)
        return u
    }

    private fun redondo(v: Double, a: Any, b: Any): Any = if (a is Int && b is Int) v.toInt() else Math.round(v * 100) / 100.0

    private fun sumarObj(a: JSONObject, b: JSONObject): JSONObject {
        val u = JSONObject(a.toString())
        b.keys().forEach { k ->
            val va = a.opt(k); val vb = b.opt(k)
            u.put(k, if (va is Number && vb is Number) redondo(va.toDouble() + vb.toDouble(), va, vb) else va ?: vb)
        }
        return u
    }
}
