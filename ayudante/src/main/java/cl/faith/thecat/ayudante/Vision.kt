package cl.faith.thecat.ayudante

import android.graphics.Bitmap
import android.graphics.Matrix
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * Qué tan bien ve la cámara el tablero, para el indicador "veo bien" del Moto (va en la señal Bluetooth):
 * bandera 16 = vio el tablero hace poco, 32 = además leyó sus números (textos propios del tablero: km/h, ODO,
 * Power, Charge o un %), 64 = el auto anda (vibración sostenida o velocidad leída en el tablero): con eso el Moto
 * empieza el viaje. Lo actualizan el grabador y el modo prueba.
 */
object Vision {
    @Volatile var tableroAt = 0L; private set
    @Volatile var leeAt = 0L; private set
    @Volatile var andaAt = 0L; private set
    /** Se llama cuando cambian las banderas (para volver a anunciar el estado). */
    @Volatile var onChange: (() -> Unit)? = null
    private var lastFlags = 0
    private const val FRESH_MS = 90_000L

    val flags: Int get() {
        val now = System.currentTimeMillis()
        return (if (now - tableroAt < FRESH_MS) 16 else 0) or (if (now - leeAt < FRESH_MS) 32 else 0) or
            (if (now - andaAt < ANDA_FRESH_MS) 64 else 0)
    }

    /** El auto anda (vibración sostenida o velocidad en el tablero). */
    fun anda() { andaAt = System.currentTimeMillis(); check() }
    /** Ya no anda (detenido en el tablero, pausa o grabador apagado): se borra al tiro, sin esperar que se venza. */
    fun quieto() { if (andaAt != 0L) { andaAt = 0L; check() } }
    private const val ANDA_FRESH_MS = 45_000L

    fun saw(tablero: Boolean, reads: Boolean) {
        val now = System.currentTimeMillis()
        if (tablero) tableroAt = now
        if (reads) { leeAt = now; tableroAt = now }
        check()
    }

    /** Revisa si las banderas cambiaron (también al vencerse). */
    @Synchronized fun check() {
        val f = flags
        if (f != lastFlags) { lastFlags = f; onChange?.invoke() }
    }

    private val ocr by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Líneas de texto de la imagen (sin internet). */
    fun read(b: Bitmap): List<String> = runCatching {
        val r = Tasks.await(ocr.process(InputImage.fromBitmap(Giro.upright(b), 0)), 10, java.util.concurrent.TimeUnit.SECONDS)
        r.textBlocks.flatMap { bl -> bl.lines.map { it.text } }
    }.getOrDefault(emptyList())

    /** Palabra leída con su posición en la imagen. */
    class Word(val t: String, val r: android.graphics.Rect)
    class Ocr(val lines: List<String>, val words: List<Word>)

    /** Texto con posiciones (sin internet), sobre la imagen enderezada según cómo está el teléfono ([Giro]). */
    fun ocr(b: Bitmap): Ocr = runCatching {
        val r = Tasks.await(ocr.process(InputImage.fromBitmap(Giro.upright(b), 0)), 10, java.util.concurrent.TimeUnit.SECONDS)
        Ocr(r.textBlocks.flatMap { bl -> bl.lines.map { it.text } },
            r.textBlocks.flatMap { bl -> bl.lines.flatMap { l -> l.elements.mapNotNull { e -> e.boundingBox?.let { Word(e.text, it) } } } })
    }.getOrDefault(Ocr(emptyList(), emptyList()))

    /** Lee derecha y, si no reconoce el tablero, girada 180°. Devuelve la lectura y si estaba girada. */
    fun ocrEitherWay(b: Bitmap): Pair<Ocr, Boolean> {
        val o = ocr(b)
        if (isDashboard(o.lines)) return o to false
        val rot = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(180f) }, true)
        val o2 = ocr(rot); rot.recycle()
        return if (isDashboard(o2.lines)) o2 to true else o to false
    }

    /**
     * Lo que muestra el tablero del JAC (pantalla de manejo): fila de abajo, de izquierda a derecha,
     * "ODO 45948km · 23:42 · [pila] 89% · [surtidor] 266km"; al centro la velocidad sobre "km/h"; a la derecha el anillo
     * Power/Charge con su "100%" (no es la batería); a la izquierda "It will take 135 minutes to fill it up" al cargar.
     */
    data class Dash(val bat: Int? = null, val rangeKm: Int? = null, val odo: Int? = null, val speed: Int? = null,
                    val minutes: Int? = null, val clock: String? = null,
                    /** Crucero: velocidad fijada (km/h), [CRUCERO_SIN_VEL] si está activado sin velocidad ("--"), null si no se ve. */
                    val cruise: Int? = null,
                    /** El tablero muestra "--" en vez del %: batería bajo 10 % (manual del e-JS1). */
                    val lowBat: Boolean = false,
                    /** Marcha que muestra el tablero (P, R, N, D) y si dice READY. */
                    val gear: Char? = null, val ready: Boolean = false,
                    /** Mensaje del tablero que importa (ver [MESSAGES]), su clave. */
                    val msg: String? = null) {
        val empty get() = bat == null && rangeKm == null && odo == null && speed == null
    }

    /** Crucero activado pero aún sin velocidad (el círculo muestra "--"). */
    const val CRUCERO_SIN_VEL = 0

    private fun digits(s: String) = s.replace('B', '8').replace('O', '0').replace('o', '0').replace('D', '0').replace('l', '1').replace('I', '1')

    /** La última imagen interpretada estaba de cabeza (ML Kit lee igual el texto invertido, pero las posiciones se dan vuelta). */
    @Volatile var lastFlipped = false; private set

    fun parse(words: List<Word>): Dash {
        if (words.isEmpty()) return Dash()
        // ¿De cabeza? En el tablero el ODO y el % de batería van ABAJO de "km/h"; si aparecen arriba, se dan vuelta las posiciones.
        val kmhW = words.firstOrNull { Regex("""k[mr]n?\s*/?\s*h""", RegexOption.IGNORE_CASE).matches(it.t) }
        val lowW = words.firstOrNull { Regex("""^[O0][D0][O0]""", RegexOption.IGNORE_CASE).containsMatchIn(it.t) }
            ?: words.firstOrNull { it.t.contains('%') && !it.t.startsWith("100") }
        val flipped = kmhW != null && lowW != null && lowW.r.centerY() < kmhW.r.top
        lastFlipped = flipped
        val ws = if (!flipped) words else {
            val mx = words.maxOf { it.r.right }; val my = words.maxOf { it.r.bottom }
            words.map { Word(it.t, android.graphics.Rect(mx - it.r.right, my - it.r.bottom, mx - it.r.left, my - it.r.top)) }
        }
        val all = ws.joinToString(" ") { it.t }
        // Solo la frase de carga ("It will take 135 minutes to fill it up"): la cámara también ve la navegación de la
        // multimedia ("29 min · 30 km"), que no es tiempo de carga
        val minutes = (Regex("""ta?ke\D{0,6}(\d{1,3})\s*m[il1]n""", RegexOption.IGNORE_CASE).find(all)
            ?: Regex("""(\d{1,3})\s*m[il1]nu?t?e?s?\s*t[o0]\s*f""", RegexOption.IGNORE_CASE).find(all))?.groupValues?.get(1)?.toIntOrNull()
        // Filas: palabras con el centro a la misma altura (tolerancia: 0,6 de la altura de letra típica)
        val h = ws.map { it.r.height() }.sorted()[ws.size / 2].coerceAtLeast(1)
        val rows = mutableListOf<MutableList<Word>>()
        for (w in ws.sortedBy { it.r.centerY() }) {
            val row = rows.lastOrNull()
            if (row != null && kotlin.math.abs(row.map { it.r.centerY() }.average() - w.r.centerY()) < 0.6 * h) row += w else rows += mutableListOf(w)
        }
        fun text(row: List<Word>) = row.sortedBy { it.r.left }.joinToString(" ") { it.t }
        val odoRx = Regex("""[O0][D0][O0]\s*([0-9BOD ]{4,8}?)\s*k""", RegexOption.IGNORE_CASE)
        val ringRx = Regex("""Power|Charg""", RegexOption.IGNORE_CASE)
        // La fila de abajo: la del ODO; si no se leyó, la más baja que tenga un % y "km" (y no sea el anillo)
        val bottom = rows.firstOrNull { odoRx.containsMatchIn(text(it)) || Regex("""^[O0][D0][O0]$""").matches(it.minByOrNull { w -> w.r.left }!!.t) }
            ?: rows.lastOrNull { val t = text(it); t.contains('%') && Regex("""\d\s*km(?!\s*/)""", RegexOption.IGNORE_CASE).containsMatchIn(t) && !ringRx.containsMatchIn(t) }
        var bat: Int? = null; var range: Int? = null; var odo: Int? = null; var clock: String? = null; var lowBat = false
        if (bottom != null) {
            // La fila puede verse inclinada (perspectiva): se toma todo lo que está a su altura o más abajo, menos el anillo
            val top = bottom.minOf { it.r.centerY() } - 0.8 * h
            val row = ws.filter { it.r.centerY() >= top && !ringRx.containsMatchIn(it.t) }.sortedBy { it.r.left }
            // Orden fijo de izquierda a derecha: ODO · hora · batería % · autonomía. El ODO es lo que está antes de la hora
            // y la autonomía lo que está después del %; así un ODO cortado ("ODO594km") no pasa por autonomía.
            val iClock = row.indexOfFirst { Regex("""^\d{1,2}[:.]\d{2}$""").matches(it.t) }
            val iPct = row.indexOfFirst { it.t.contains('%') }
            if (iClock >= 0) clock = row[iClock].t.replace('.', ':')
            val leftPart = text(if (iClock >= 0) row.take(iClock) else row.takeWhile { !it.t.contains('%') })
            odoRx.find(leftPart)?.let { m -> odo = digits(m.groupValues[1]).filter(Char::isDigit).toIntOrNull()?.takeIf { it >= 10000 } }
            if (iPct >= 0) bat = Regex("""(?<!\d)(\d{1,3})\s*%""").find(row[iPct].t)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(\d{1,3})\s*$""").find(row.getOrNull(iPct - 1)?.t ?: "")?.groupValues?.get(1)?.toIntOrNull()
            bat = bat?.takeIf { it in 0..100 }
            // Bajo 10 % el tablero muestra "--" donde iba el número (entre la hora y la autonomía)
            if (bat == null) lowBat = row.drop((iClock + 1).coerceAtLeast(0)).take(3)
                .any { Regex("""^[-—–_=~]{1,2}\s*[-—–_=~]{0,2}\s*%?$""").matches(it.t) && it.t.count { c -> c in "-—–_=~" } >= 2 }
            val rightPart = text(when { iPct >= 0 -> row.drop(iPct + 1); iClock >= 0 -> row.drop(iClock + 1); else -> emptyList() })
            range = Regex("""(\d{1,3})\s*k""", RegexOption.IGNORE_CASE).findAll(rightPart).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { it in 0..450 }
            // 12-dic: la autonomía tiene que cuadrar con el % (~3 km por 1 %; se acepta de 1,5 a 4,5): "14 km" con 62 % era de otra pantalla
            val b = bat
            if (range != null && b != null && b >= 10 && (range!! < b * 1.5 || range!! > b * 4.5)) range = null
        }
        // Velocidad: el número justo encima de "km/h"
        val kmh = ws.firstOrNull { Regex("""k[mr]n?\s*/?\s*h""", RegexOption.IGNORE_CASE).matches(it.t) }
        val speed = kmh?.let { k ->
            ws.filter { it !== k && it.t.all(Char::isDigit) && it.t.length <= 3 && it.r.bottom <= k.r.centerY() &&
                    it.r.centerX() in (k.r.left - k.r.width())..(k.r.right + k.r.width()) }
                .minByOrNull { k.r.top - it.r.bottom }?.t?.toIntOrNull()
                ?.takeIf { it <= 180 }   // 7-dic: se oyó "746 kilómetros por hora"; el auto no pasa de ~130
        }
        // Crucero: el circulito arriba a la izquierda del anillo Power/Charge: "--" al activarlo, luego la velocidad fijada
        val power = ws.firstOrNull { Regex("""^P[o0]?[wvn]+[e3]r$""", RegexOption.IGNORE_CASE).matches(it.t) }
        val cruise = power?.let { p ->
            val pw = p.r.width().coerceAtLeast(1); val ph = p.r.height().coerceAtLeast(1)
            ws.filter { w -> w !== p && w.r.centerX() in (p.r.left - 2 * pw)..(p.r.right) &&
                    w.r.centerY() in (p.r.top - 7 * ph)..(p.r.top) && w.r.height() < 2 * ph &&
                    (Regex("""^\d{2,3}$""").matches(w.t) || Regex("""^[-—–_=~]{1,3}$""").matches(w.t)) }
                .minByOrNull { p.r.top - it.r.centerY() }
                ?.let { w -> w.t.toIntOrNull()?.takeIf { it in 20..140 } ?: if (w.t.first().isDigit()) null else CRUCERO_SIN_VEL }
        }
        // READY (letras verdes arriba al centro) y la marcha justo encima ("DE" = D + modo E; "P" estacionado)
        val readyW = ws.firstOrNull { Regex("""^R[EF]A[DO0]Y$""", RegexOption.IGNORE_CASE).matches(it.t) }
        val gear = readyW?.let { r ->
            // Pegada a READY por arriba (o por abajo si la orientación no se pudo saber), centrada sobre ella
            ws.filter { w -> w !== r && kotlin.math.abs(w.r.centerY() - r.r.centerY()).toDouble() in r.r.height() * 0.6..r.r.height() * 3.0 &&
                    w.r.centerX() in r.r.left..r.r.right && w.t.length in 1..2 && w.t[0].uppercaseChar() in "PRND" &&
                    (w.t.length == 1 || w.t[1].uppercaseChar() in "E3S") }
                .minByOrNull { kotlin.math.abs(it.r.centerY() - r.r.centerY()) }?.t?.get(0)?.uppercaseChar()
        }
        val msg = MESSAGES.entries.firstOrNull { it.value.containsMatchIn(all) }?.key
        // 12-dic: si no salió por READY / "Power" (suelen leerse mal: "RADY", "Puwer"), se buscan respecto de "km/h"
        val (gear2, cruise2) = gearCruiseByKmh(words)
        return Dash(bat, range, odo, speed, minutes, clock, cruise ?: cruise2, lowBat, gear ?: gear2, readyW != null, msg)
    }

    /**
     * Marcha y crucero tomando "km/h" como referencia, sirva o no la orientación de la foto (12-dic, medido en fotos de
     * viajes): la velocidad grande queda a un lado de "km/h"; la marcha, alineada con "km/h" al otro lado del número
     * (3 a 12 alturas de letra); el crucero, un número chico a 1,7-4 anchos de "km/h" hacia el anillo Power/Charge,
     * a 2-7 alturas hacia el mismo lado que la marcha. "002)" (102 mal leído) = crucero puesto sin número.
     */
    internal fun gearCruiseByKmh(words: List<Word>): Pair<Char?, Int?> {
        val k = words.firstOrNull { Regex("""^k[mrni]{1,2}\s*[/i]?\s*h$""", RegexOption.IGNORE_CASE).matches(it.t) } ?: return null to null
        val kh = k.r.height().coerceAtLeast(1).toDouble(); val kw = k.r.width().coerceAtLeast(1).toDouble()
        val kx = k.r.exactCenterX().toDouble(); val ky = k.r.exactCenterY().toDouble()
        // Hacia dónde está el número grande (o READY si la velocidad no salió como cifras)
        val big = words.filter { it !== k && it.t.all(Char::isDigit) && it.r.height() > 2 * kh && kotlin.math.abs(it.r.exactCenterX() - kx) < 2 * kw }
            .maxByOrNull { it.r.height() }
        val ready = words.firstOrNull { Regex("""^R?[EF]?A[DO0]?[YV]$|^RE?ADY$""", RegexOption.IGNORE_CASE).matches(it.t) }
        val u = when {
            big != null -> if (big.r.exactCenterY() > ky) 1.0 else -1.0
            ready != null -> if (ready.r.exactCenterY() > ky) 1.0 else -1.0
            else -> 0.0
        }
        fun along(w: Word) = (w.r.exactCenterY() - ky) / kh * (if (u == 0.0) 1.0 else u)
        val gear = words.filter { w -> w !== k && w.t.length in 1..2 && w.t[0].uppercaseChar() in "PRND" &&
                (w.t.length == 1 || w.t[1].uppercaseChar() in "E3S") && w.r.height() >= 0.5 * kh &&
                kotlin.math.abs(w.r.exactCenterX() - kx) < 1.5 * kw &&
                (if (u == 0.0) kotlin.math.abs(along(w)) else along(w)) in 3.0..12.0 }
            .minByOrNull { kotlin.math.abs(it.r.exactCenterX() - kx) }?.t?.get(0)?.uppercaseChar()
        if (u == 0.0) return gear to null
        val ring = words.firstOrNull { Regex("""harg|har[gy]e|Pow|P[uo]?[wvx]er|wer$""", RegexOption.IGNORE_CASE).containsMatchIn(it.t) }
        val side = ring?.let { if (it.r.exactCenterX() > kx) 1.0 else -1.0 }
        val cruise = words.filter { w -> w !== k && w !== big && Regex("""^\(?\d{2,3}\)?$""").matches(w.t) &&
                w.r.height() in (0.5 * kh).toInt()..(1.6 * kh).toInt() &&
                ((w.r.exactCenterX() - kx) / kw).let { dx -> kotlin.math.abs(dx) in 1.7..4.0 && (side == null || dx * side > 0) } &&
                along(w) in 2.0..7.0 }
            .minByOrNull { kotlin.math.abs(along(it) - 4.5) }
            ?.let { w -> w.t.filter(Char::isDigit).toInt().takeIf { it in 20..140 } ?: CRUCERO_SIN_VEL }
        return gear to cruise
    }

    /** Mensajes del tablero (en inglés) que vale la pena avisar al Moto. */
    val MESSAGES = linkedMapOf(
        "encendido" to Regex("""power\s*switch\s*o[fF]{1,2}|before\s*leaving\s*the""", RegexOption.IGNORE_CASE),
        "llave_adentro" to Regex("""for\s*g?otten\s*inside|forgotten|key\s*was\s*for""", RegexOption.IGNORE_CASE),
        "no_estaciona" to Regex("""unable\s*to\s*park""", RegexOption.IGNORE_CASE),
    )
    val MESSAGE_TEXT = mapOf(
        "encendido" to "El tablero dice que el auto quedó ENCENDIDO al bajarte: apágalo.",
        "llave_adentro" to "El tablero dice que la LLAVE quedó adentro del auto.",
        "no_estaciona" to "El tablero dice \"Unable to park\": no quedó en P.",
    )

    /** ¿Es texto del tablero? (no de la multimedia ni de otro teléfono) */
    fun isDashboard(words: List<String>): Boolean {
        val all = words.joinToString(" ")
        return Regex("""km\s*/?\s*[hH]|kmvh|ODO|O[D0]O|Power|Charg|\d\s*%""", RegexOption.IGNORE_CASE).containsMatchIn(all)
    }

    /** Lee la imagen derecha y, si no reconoce el tablero, girada (el teléfono puede ir de cabeza en el techo). */
    fun readEitherWay(b: Bitmap): Pair<List<String>, Boolean> {
        val w = read(b)
        if (isDashboard(w)) return w to false
        val rot = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(180f) }, true)
        val w2 = read(rot); rot.recycle()
        return if (isDashboard(w2)) w2 to true else w to false
    }
}
