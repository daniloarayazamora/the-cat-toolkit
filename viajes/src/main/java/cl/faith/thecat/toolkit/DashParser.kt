package cl.faith.thecat.toolkit

/** Una línea de texto reconocida por la cámara, con su alto en píxeles (sirve para hallar el número grande). */
data class TextLine(val text: String, val height: Int)

/** Lo que se pudo leer en UNA imagen del tablero. null = no se vio en esta imagen. */
data class DashReading(
    val soc: Int? = null,
    val speed: Int? = null,
    val odometer: Int? = null,
    val range: Int? = null,
    val charging: Boolean = false,
    /** Minutos que el auto dice que faltan para llenarse ("It will take 575 minutes to fill it up"). */
    val minutesToFull: Int? = null,
)

/**
 * Interpreta el texto del tablero del JAC e-JS1:
 *   "51%" (carga)   "0" grande + "km/h" (velocidad)   "ODO 45078km"   "151km" (autonomía)
 *   "It will take 575 minutes to fill it up" (cargando, encendido).
 *   Auto apagado cargando: "48%" sobre el auto, "Remain Charging Time 10 h 20 min", "Range 144km", "TRIP 797.4km".
 * El indicador redondo tiene una etiqueta fija "100%" que no es la carga.
 */
object DashParser {
    /** "Remain Charging Time 10 h 20 min" → 620; "… 45 min" → 45; "… 3 h" → 180. */
    fun remainingMinutes(all: String): Int? {
        val m = remainLabel.find(all) ?: return null
        val after = all.substring(m.range.last + 1).replace('\n', ' ').take(24)
        val h = hours.find(after)?.groupValues?.get(1)?.toInt()
        val mi = mins.find(after)?.groupValues?.get(1)?.toInt()
        if (h == null && mi == null) return null
        return (h ?: 0) * 60 + (mi ?: 0)
    }

    private val percent = Regex("""(\d{1,3})\s*%""")
    private val odo = Regex("""[O0]\s*D\s*[O0]\D{0,3}(\d{3,7})""", RegexOption.IGNORE_CASE)
    private val km = Regex("""(?<![\d.])(\d{1,3})\s*km(?!\s*/)""", RegexOption.IGNORE_CASE)
    private val takeMin = Regex("""take\D{0,3}(\d{1,4})\s*min""", RegexOption.IGNORE_CASE)
    // Auto apagado cargando: "Remain Charging Time 10 h 20 min" (a veces el lector separa las palabras en líneas)
    private val remainLabel = Regex("""charg\w*\s*time""", RegexOption.IGNORE_CASE)
    private val hours = Regex("""(\d{1,2})\s*h(?![a-z])""", RegexOption.IGNORE_CASE)
    private val mins = Regex("""(\d{1,3})\s*min""", RegexOption.IGNORE_CASE)
    private val number = Regex("""^\d{1,3}$""")
    // Tableros con números de segmentos: "6 1%" (el lector separa los dígitos) → "61%"
    private val spaced = Regex("""(?<![\d.,])(\d{1,2})\s(\d)(?=\s*%)""")
    fun joinDigits(t: String) = spaced.replace(t) { it.groupValues[1] + it.groupValues[2] }

    fun parse(lines: List<TextLine>): DashReading {
        val all = lines.joinToString("\n") { it.text }

        // Carga: los "NN%" que no son la etiqueta fija 100%. Un 100% solo cuenta si aparece dos veces.
        val pcts = lines.flatMap { l -> percent.findAll(joinDigits(l.text)).map { it.groupValues[1].toInt() } }.filter { it in 0..100 }
        val soc = pcts.firstOrNull { it != 100 } ?: if (pcts.count { it == 100 } >= 2) 100 else null

        // Velocidad: la línea solo-número más alta, y claramente más alta que el texto normal
        val heights = lines.map { it.height }.sorted()
        val median = heights.getOrNull(heights.size / 2) ?: 0
        val speed = lines.filter { number.matches(it.text.trim()) }
            .maxByOrNull { it.height }
            ?.takeIf { median > 0 && it.height >= median * 2 }
            ?.text?.trim()?.toInt()?.takeIf { it <= 200 }

        val odometer = odo.find(all)?.groupValues?.get(1)?.toInt()

        val range = lines.filter { !odo.containsMatchIn(it.text) }
            .flatMap { l -> km.findAll(l.text).map { it.groupValues[1].toInt() } }
            .firstOrNull { it in 1..700 }

        val charging = all.contains("fill it up", true) || all.contains("minutes to fill", true)

        val minutes = takeMin.find(all)?.groupValues?.get(1)?.toInt() ?: remainingMinutes(all)
        return DashReading(soc, speed, odometer, range, charging || minutes != null, minutes)
    }
}

/**
 * Filtro contra lecturas erróneas: un valor se acepta solo si se repite en varias imágenes seguidas.
 * Para la carga, un salto grande respecto al último valor aceptado exige más confirmaciones.
 */
class Stabilizer(private val window: Int = 5, private val needed: Int = 3) {
    private val history = mutableMapOf<String, ArrayDeque<Int?>>()
    private val accepted = mutableMapOf<String, Int>()

    fun push(field: String, value: Int?, bigJump: Int = Int.MAX_VALUE): Int? {
        val h = history.getOrPut(field) { ArrayDeque() }
        h.addLast(value)
        while (h.size > window) h.removeFirst()
        val (cand, count) = h.filterNotNull().groupingBy { it }.eachCount().maxByOrNull { it.value }?.toPair() ?: return accepted[field]
        val prev = accepted[field]
        val required = if (prev != null && kotlin.math.abs(cand - prev) > bigJump) window else needed
        if (count >= required) accepted[field] = cand
        return accepted[field]
    }

    fun current(field: String): Int? = accepted[field]
}
