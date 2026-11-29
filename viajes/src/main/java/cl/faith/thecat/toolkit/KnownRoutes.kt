package cl.faith.thecat.toolkit

import java.io.File
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Caminos conocidos: por dónde y en qué sentido sueles pasar, en cuadritos de ~[CELL_M] m y 8 rumbos.
 * Sirve para que la montañita (y con ella los números) siga tu ruta habitual en cada bifurcación, en vez de
 * adivinar "la más derecha" (pedido del usuario, 29-nov: "sabes qué sugerirme sabiendo que no me desviaré").
 *  - [HISTORY]: armado en el computador desde la cronología de Google Maps (tools/rutas_conocidas.py) y copiado.
 *  - [OWN]: lo agrega el teléfono al terminar cada viaje grabado.
 * Lógica sin Android para poder probarla.
 */
class KnownRoutes {
    private val cells = HashMap<Long, Int>()
    val size get() = cells.size

    /** Suma un recorrido (lat, lon) con puntos seguidos; los tramos sin señal (saltos > [MAX_GAP_M] m) no se unen. */
    fun addTrack(pts: List<Pair<Double, Double>>) {
        for (k in 1 until pts.size) {
            val a = pts[k - 1]; val b = pts[k]
            val dist = meters(a, b)
            if (dist < 1 || dist > MAX_GAP_M) continue
            val oct = octant(bearing(a, b))
            val n = maxOf(1, (dist / (CELL_M / 2)).toInt())
            var last = Long.MIN_VALUE
            for (i in 0..n) {
                val f = i.toDouble() / n
                val key = key(a.first + (b.first - a.first) * f, a.second + (b.second - a.second) * f, oct)
                if (key != last) { cells[key] = (cells[key] ?: 0) + 1; last = key }
            }
        }
    }

    /** ¿Cuántas veces pasaste por aquí en ese rumbo? (mira el cuadrito y los vecinos, y el rumbo ±1). */
    fun count(lat: Double, lon: Double, bearingDeg: Double): Int {
        val o = octant(bearingDeg)
        val (i, j) = cell(lat, lon)
        var best = 0
        for (di in -1..1) for (dj in -1..1) for (dk in -1..1)
            best = maxOf(best, cells[pack(i + di, j + dj, (o + dk + 8) % 8)] ?: 0)
        return best
    }

    /** Qué tan conocido es un camino (lat, lon en orden de avance): fracción 0–1 de sus primeros [lookM] m ya recorridos. */
    fun familiarity(path: List<Pair<Double, Double>>, lookM: Double = 400.0): Double {
        var acc = 0.0; var seen = 0; var total = 0; var nextAt = 0.0
        for (k in 1 until path.size) {
            val a = path[k - 1]; val b = path[k]
            val seg = meters(a, b); if (seg <= 0) continue
            val br = bearing(a, b)
            while (nextAt <= acc + seg && nextAt <= lookM) {
                val f = (nextAt - acc) / seg
                total++
                if (count(a.first + (b.first - a.first) * f, a.second + (b.second - a.second) * f, br) > 0) seen++
                nextAt += STEP_M
            }
            acc += seg
            if (acc > lookM) break
        }
        return if (total < 2) 0.0 else seen.toDouble() / total
    }

    fun save(f: File) = f.bufferedWriter().use { w -> for ((k, n) in cells) w.write("$k $n\n") }

    fun load(f: File) {
        if (!f.isFile) return
        f.forEachLine { line ->
            val sp = line.indexOf(' '); if (sp <= 0) return@forEachLine
            val k = line.substring(0, sp).toLongOrNull() ?: return@forEachLine
            val n = line.substring(sp + 1).trim().toIntOrNull() ?: return@forEachLine
            cells[k] = (cells[k] ?: 0) + n
        }
    }

    companion object {
        const val HISTORY = "rutas_conocidas.txt"
        const val OWN = "rutas_propias.txt"
        const val CELL_M = 60.0
        const val MAX_GAP_M = 3_000.0
        private const val STEP_M = 50.0
        private const val DLAT = CELL_M / 110_540.0
        /** Ancho fijo para Chile central (~33° S): mantiene los cuadritos iguales en el teléfono y en el computador. */
        private val DLON = CELL_M / (111_320.0 * cos(Math.toRadians(33.0)))

        fun cell(lat: Double, lon: Double) = floor(lat / DLAT).toInt() to floor(lon / DLON).toInt()
        fun key(lat: Double, lon: Double, oct: Int): Long { val (i, j) = cell(lat, lon); return pack(i, j, oct) }
        /** Clave: fila y columna (21 bits c/u con signo) y rumbo (3 bits). Igual en tools/rutas_conocidas.py. */
        fun pack(i: Int, j: Int, oct: Int): Long =
            ((i.toLong() and 0x1FFFFF) shl 24) or ((j.toLong() and 0x1FFFFF) shl 3) or (oct.toLong() and 7)
        fun octant(bearingDeg: Double) = (Math.floorMod(Math.round(bearingDeg / 45.0).toInt(), 8))
        fun meters(a: Pair<Double, Double>, b: Pair<Double, Double>): Double {
            val kx = 111_320.0 * cos(Math.toRadians(a.first))
            return hypot((b.second - a.second) * kx, (b.first - a.first) * 110_540.0)
        }
        fun bearing(a: Pair<Double, Double>, b: Pair<Double, Double>): Double {
            val kx = 111_320.0 * cos(Math.toRadians(a.first))
            return (Math.toDegrees(atan2((b.second - a.second) * kx, (b.first - a.first) * 110_540.0)) + 360) % 360
        }
    }
}
