package cl.faith.thecat.obd

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Memoria de resultados entre sesiones, separada por auto (VIN).
 * Guarda lo encontrado y lo que ya se probó sin éxito, para no repetirlo.
 */
class Cache(private val file: File) {

    private val root: JSONObject = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }

    /** Clave del auto actual (VIN, o "sin_vin" si no se pudo leer). */
    var car: String = "sin_vin"

    /** Puerto donde está enchufado el adaptador; cada puerto tiene su propia memoria. Se recuerda entre sesiones. */
    var port: String
        get() = root.optString("_puerto", MAIN_PORT)
        set(v) { root.put("_puerto", v); save() }

    /** Último VIN leído (para asociar el puerto secundario, donde no se puede leer, al mismo auto). */
    var lastVin: String?
        get() = root.optString("_vin").ifEmpty { null }
        set(v) { root.put("_vin", v); save() }

    private fun key() = if (port == MAIN_PORT) car else "$car|$port"

    private fun carObj(): JSONObject = root.optJSONObject(key()) ?: JSONObject().also { root.put(key(), it) }

    fun obj(key: String): JSONObject = carObj().optJSONObject(key) ?: JSONObject().also { carObj().put(key, it) }

    fun save() {
        runCatching {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(root.toString(1))
            tmp.renameTo(file)
        }
    }

    /** Último protocolo que funcionó (vale para cualquier auto; se prueba antes de la búsqueda automática). */
    var lastProtocol: Int
        get() = root.optInt("_protocolo_$port", -1)
        set(v) { root.put("_protocolo_$port", v); save() }

    /** Resumen corto de lo que hay guardado para el auto actual. */
    fun summary(): String {
        val c = root.optJSONObject(key()) ?: return ""
        val parts = mutableListOf<String>()
        c.optJSONObject("busquedaEcus")?.let {
            parts += if (it.optBoolean("terminada")) "búsqueda de ECUs" else "búsqueda de ECUs parcial"
        }
        c.optJSONObject("barridos")?.let { if (it.length() > 0) parts += "${it.length()} barrido(s) de DIDs" }
        if (c.has("soportados")) parts += "PIDs soportados"
        return parts.joinToString(", ")
    }

    /** Borra lo guardado del puerto actual (se mantienen el puerto elegido y el último VIN). */
    fun forgetPort() {
        root.remove(key())
        root.remove("_protocolo_$port")
        save()
    }

    // ------------------------------------------------------------ rangos ya escaneados

    /** Rangos [desde, hasta] ya recorridos, guardados como JSONArray de pares. */
    fun ranges(o: JSONObject): MutableList<IntRange> {
        val a = o.optJSONArray("done") ?: return mutableListOf()
        return (0 until a.length()).map { val p = a.getJSONArray(it); p.getInt(0)..p.getInt(1) }.toMutableList()
    }

    fun addRange(o: JSONObject, r: IntRange) {
        val merged = mergeRanges(ranges(o) + listOf(r))
        o.put("done", JSONArray(merged.map { JSONArray(listOf(it.first, it.last)) }))
        save()
    }

    companion object {
        const val MAIN_PORT = "principal"
        const val SECOND_PORT = "secundario"

        fun mergeRanges(list: List<IntRange>): List<IntRange> {
            val out = mutableListOf<IntRange>()
            for (r in list.filter { !it.isEmpty() }.sortedBy { it.first }) {
                val last = out.lastOrNull()
                if (last != null && r.first <= last.last + 1) out[out.size - 1] = last.first..maxOf(last.last, r.last)
                else out += r
            }
            return out
        }

        /** Partes de [want] que todavía no están en [done]. */
        fun missing(want: IntRange, done: List<IntRange>): List<IntRange> {
            val out = mutableListOf<IntRange>()
            var start = want.first
            for (d in mergeRanges(done)) {
                if (d.last < start) continue
                if (d.first > want.last) break
                if (d.first > start) out += start..minOf(d.first - 1, want.last)
                start = maxOf(start, d.last + 1)
                if (start > want.last) break
            }
            if (start <= want.last) out += start..want.last
            return out
        }
    }
}
