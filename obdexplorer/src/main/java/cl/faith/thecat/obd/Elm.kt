package cl.faith.thecat.obd

import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Respuesta de una ECU ya reensamblada (sin byte PCI). */
class EcuResponse(val header: String, val data: IntArray, val complete: Boolean = true) {
    val hex: String get() = data.joinToString(" ") { "%02X".format(it) }
    val ascii: String
        get() = data.joinToString("") { if (it in 0x20..0x7E) it.toChar().toString() else "." }
}

/**
 * Capa de comandos del ELM327: envía un comando, espera el prompt '>' y
 * registra todo lo que va y viene.
 */
class Elm(val transport: Transport, private val log: (String) -> Unit) {

    /** true si el protocolo detectado es CAN (ISO 15765). */
    var isCan = true

    suspend fun cmd(command: String, timeoutMs: Long = 3_000, quiet: Boolean = false): String {
        transport.drain()
        transport.write((command + "\r").toByteArray(Charsets.US_ASCII))
        val sb = StringBuilder()
        val completed = try {
            withTimeoutOrNull(timeoutMs) {
                while ('>' !in sb) sb.append(String(transport.incoming.receive(), Charsets.ISO_8859_1))
            } != null
        } catch (_: ClosedReceiveChannelException) {
            throw IOException("Se perdió la conexión con el adaptador")
        }
        val resp = sb.toString()
            .replace(">", "")
            .replace("\u0000", "")
            .split('\r', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(command, ignoreCase = true) }
            .joinToString("\n")
        if (!quiet) {
            log("> $command\n${resp.ifEmpty { "(sin respuesta)" }}${if (completed) "" else "  [timeout]"}")
        }
        return resp
    }

    /** Envía un comando OBD/UDS en hexadecimal y devuelve las respuestas parseadas. */
    suspend fun request(hex: String, timeoutMs: Long = 3_000, quiet: Boolean = false): List<EcuResponse> =
        parse(cmd(hex, timeoutMs, quiet))

    suspend fun init() {
        cmd("ATZ", 5_000)
        cmd("ATE0")   // sin eco
        cmd("ATL0")   // sin saltos de línea extra
        cmd("ATS1")   // bytes separados por espacios
        cmd("ATH1")   // mostrar cabeceras (para saber qué ECU responde)
        cmd("ATAT1")  // tiempos adaptativos
        cmd("ATCAF1") // formato CAN automático (ISO-TP)
    }

    /**
     * Parsea líneas del ELM con cabeceras activas.
     * CAN 11 bits:  "7E8 06 41 0D 00 ..."   CAN 29 bits: "18 DA F1 10 06 41 ..."
     * Reensambla tramas múltiples ISO-TP (10 LL ... / 21 ... / 22 ...).
     */
    fun parse(resp: String): List<EcuResponse> {
        val out = mutableListOf<EcuResponse>()
        val pending = LinkedHashMap<String, Pair<Int, MutableList<Int>>>() // header -> (largo esperado, datos)
        val headerless = mutableListOf<Int>()

        for (raw in resp.lines()) {
            val tokens = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty() || tokens.any { !it.matches(Regex("[0-9A-Fa-f]+")) }) continue

            if (!isCan) {
                // Protocolos no CAN: sin cabeceras se reciben solo los datos
                if (tokens.all { it.length == 2 }) out += EcuResponse("?", tokens.map { it.toInt(16) }.toIntArray())
                continue
            }

            val header: String
            val bytes: List<Int>
            when {
                tokens[0].length == 3 && tokens.size >= 2 -> {
                    header = tokens[0].uppercase(); bytes = tokens.drop(1).map { it.toInt(16) }
                }
                tokens.size >= 5 && tokens.take(4).all { it.length == 2 } && tokens[0].uppercase() == "18" -> {
                    header = tokens.take(4).joinToString("").uppercase(); bytes = tokens.drop(4).map { it.toInt(16) }
                }
                tokens.all { it.length == 2 } -> {
                    headerless += tokens.map { it.toInt(16) }; continue
                }
                else -> continue
            }
            if (bytes.isEmpty()) continue
            val pci = bytes[0]
            when (pci shr 4) {
                0 -> {
                    val len = pci and 0x0F
                    out += EcuResponse(header, bytes.drop(1).take(len).toIntArray())
                }
                1 -> {
                    if (bytes.size < 2) continue
                    val len = ((pci and 0x0F) shl 8) or bytes[1]
                    pending[header] = len to bytes.drop(2).toMutableList()
                }
                2 -> {
                    val p = pending[header] ?: continue
                    p.second += bytes.drop(1)
                    if (p.second.size >= p.first) {
                        out += EcuResponse(header, p.second.take(p.first).toIntArray())
                        pending.remove(header)
                    }
                }
            }
        }
        // Tramas múltiples incompletas: se devuelven igual
        for ((h, p) in pending) out += EcuResponse(h, p.second.toIntArray(), complete = false)
        if (out.isEmpty() && headerless.isNotEmpty()) out += EcuResponse("?", headerless.toIntArray())
        return out
    }
}
