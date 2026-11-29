package cl.faith.thecat.obd

import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Rutinas de exploración. Todas usan solo servicios de LECTURA:
 * OBD 01/09, UDS 22 (ReadDataByIdentifier), KWP 21, 3E (TesterPresent) y escucha pasiva (ATMA).
 *
 * Lo encontrado y lo que ya falló se guarda en [cache] (por VIN) para no repetirlo.
 */
class Explorer(
    private val elm: Elm,
    private val cache: Cache,
    private val log: (String) -> Unit,
    private val fileOnly: (String) -> Unit,
) {
    private var protocolKnown = false
    private var protocol = -1
    private var carIdentified = false

    // ------------------------------------------------------------ conexión con el auto

    private fun failed(resp: String) = resp.isBlank() || resp.contains("UNABLE", true) ||
        resp.contains("NO DATA", true) || resp.contains("ERROR", true)

    /** El bus está bien (la velocidad es correcta) aunque nadie haya contestado: "NO DATA" sin errores de CAN. */
    private fun busOk(resp: String) = !failed(resp) ||
        (resp.contains("NO DATA", true) && !resp.contains("ERROR", true) && !resp.contains("UNABLE", true))

    /** true si en este puerto hay respuestas OBD estándar (modo 01/09). */
    var obdAvailable = false
        private set

    /** Olvida el estado de la conexión actual (al cambiar de puerto). */
    fun reset() {
        protocolKnown = false
        carIdentified = false
        obdAvailable = false
    }

    /**
     * Inicializa el ELM y detecta el protocolo. Si el auto no contesta OBD estándar (normal en un conector
     * secundario), igual se sigue si se encuentra un bus CAN activo, probando las velocidades típicas.
     * Devuelve false solo si no se encontró ningún bus.
     */
    suspend fun ensureCar(): Boolean {
        if (protocolKnown) return true
        elm.init()
        elm.cmd("ATI")
        elm.cmd("AT@1")
        elm.cmd("ATRV")

        var chosen = -1
        var obd = false
        fun check(p: Int, resp: String) {
            if (!failed(resp)) { chosen = p; obd = true } else if (busOk(resp)) chosen = p
        }

        // 1) El protocolo que funcionó la vez anterior en este puerto (más rápido que buscar)
        val last = cache.lastProtocol
        if (last in 1..0xC) {
            elm.cmd("ATSP%X".format(last))
            check(last, elm.cmd("0100", 10_000))
        }
        // 2) Búsqueda automática del ELM (solo encuentra autos que contestan OBD estándar)
        if (chosen < 0) {
            elm.cmd("ATSP0")
            check(0, elm.cmd("0100", 20_000))
        }
        // 3) Velocidades CAN típicas, aceptando un bus que no contesta OBD
        if (chosen < 0) {
            log("No hubo respuesta OBD estándar; probando buses CAN directamente…")
            for ((p, name) in listOf(6 to "11 bits/500k", 8 to "11 bits/250k", 7 to "29 bits/500k", 9 to "29 bits/250k")) {
                elm.cmd("ATSP$p")
                val r = elm.cmd("0100", 5_000)
                check(p, r)
                if (chosen >= 0) { log("  ✔ bus CAN $name activo"); break }
                log("  ✖ CAN $name: ${r.lines().lastOrNull() ?: "sin respuesta"}")
            }
        }
        if (chosen < 0) {
            log("⚠ No se encontró ningún bus. Revisa que el auto esté en READY y que el adaptador esté bien enchufado.")
            if (cache.port != Cache.MAIN_PORT) {
                log("  En un conector secundario puede que no haya 12 V en el pin 16 (¿se enciende la luz del adaptador?)")
                log("  o que la red CAN no esté en los pines 6 y 14, que son los únicos que usa el ELM327.")
            }
            return false
        }
        val dpn = elm.cmd("ATDPN").trim().removePrefix("A").removePrefix("a")
        protocol = dpn.lastOrNull()?.digitToIntOrNull(16) ?: chosen
        elm.isCan = protocol in 6..9 || protocol in 0xA..0xC
        elm.cmd("ATDP")
        if (!elm.isCan) elm.cmd("ATH0")
        obdAvailable = obd
        log("Protocolo $protocol (${if (elm.isCan) "CAN" else "no CAN"})" +
            if (obd) "" else " · sin OBD estándar en este puerto: usa 'Buscar ECUs' y 'Escanear DIDs'")
        cache.lastProtocol = protocol
        protocolKnown = true
        if (!carIdentified) identifyCar()
        return true
    }

    /** Lee el VIN para separar los resultados guardados por auto (y por puerto). */
    private suspend fun identifyCar() {
        carIdentified = true
        val vin = if (!obdAvailable) null else elm.request("0902", 5_000, quiet = true)
            .firstOrNull { it.data.size > 3 && it.data[0] == 0x49 && it.data[1] == 0x02 }
            ?.data?.drop(3)?.filter { it in 0x30..0x5A }?.joinToString("") { it.toChar().toString() }
            ?.takeIf { it.length == 17 }
        if (vin != null) cache.lastVin = vin
        // Sin VIN (p. ej. en el conector secundario) se asume el último auto visto
        cache.car = vin ?: cache.lastVin ?: "sin_vin"
        val saved = cache.summary()
        log("Auto: ${vin ?: "${cache.car} (VIN no leído aquí; se asume el último auto)"} · puerto ${cache.port}" +
            if (saved.isEmpty()) "" else "  ·  en memoria: $saved")
    }

    private suspend fun restoreDefaults() {
        elm.cmd("ATWS", 4_000) // reinicio en caliente: borra filtros y cabeceras
        protocolKnown = false
        ensureCar()
    }

    /** Configura el envío a una ECU concreta, incluido el control de flujo para respuestas largas (VIN, etc.). */
    private suspend fun target(tx: Int, rx: String, quiet: Boolean) {
        elm.cmd("ATSH%03X".format(tx), quiet = quiet)
        elm.cmd("ATCRA$rx", quiet = quiet)
        elm.cmd("ATFCSH%03X".format(tx), quiet = quiet)
        elm.cmd("ATFCSD300000", quiet = quiet)
        elm.cmd("ATFCSM1", quiet = quiet)
    }

    // ------------------------------------------------------------ exploración básica OBD

    suspend fun basic() {
        log("=== EXPLORACIÓN BÁSICA (OBD estándar) ===")
        if (!ensureCar()) return
        if (!obdAvailable) {
            log("En este puerto nadie contesta OBD estándar (normal en un conector secundario).")
            log("Usa 'Buscar ECUs' y luego 'Escanear DIDs'.")
            return
        }

        val sup01 = supportedPids("01")
        if (sup01.isEmpty()) log("Ninguna ECU informó PIDs soportados en modo 01.")
        for ((ecu, pids) in sup01) {
            log("ECU $ecu soporta ${pids.size} PIDs modo 01: ${pids.sorted().joinToString(" ") { "%02X".format(it) }}")
        }

        // PIDs que dicen estar soportados pero que ya contestaron NO DATA (incluso esperando 1 s): no se repiten
        val dead = cache.obj("pidsSinRespuesta2")
        val found = mutableMapOf<Int, String>()
        val all = sup01.values.flatten().toSortedSet().filter { it % 0x20 != 0 }
        val skipped = all.filter { dead.has("%02X".format(it)) }
        var slow = false
        var slowFails = 0
        suspend fun ask(pid: Int) = elm.request("01%02X".format(pid)).filter {
            it.data.size >= 2 && it.data[0] == 0x41 && it.data[1] == pid
        }
        for (pid in all - skipped.toSet()) {
            var resps = ask(pid)
            if (resps.isEmpty() && !slow && slowFails < 3) {
                // Los tiempos adaptativos pueden cortar antes de que la ECU conteste: se reintenta esperando hasta 1 s
                elm.cmd("ATAT0")
                elm.cmd("ATSTFF")
                resps = ask(pid)
                if (resps.isNotEmpty()) {
                    slow = true
                    log("  (la ECU responde lento: se sigue esperando hasta 1 s por PID)")
                } else {
                    slowFails++
                    elm.cmd("ATAT1")
                    elm.cmd("ATST32")
                }
            }
            for (r in resps) {
                val payload = r.data.copyOfRange(2, r.data.size)
                val decoded = decode01(pid, payload)
                log("  [${r.header}] PID %02X %s = %s".format(pid, PID_NAMES[pid] ?: "", decoded ?: r.hex))
                if (decoded != null) found[pid] = decoded
            }
            if (resps.isEmpty()) dead.put("%02X".format(pid), true)
        }
        if (slow) { elm.cmd("ATAT1"); elm.cmd("ATST32") }
        cache.save()
        if (skipped.isNotEmpty()) {
            log("  (omitidos ${skipped.size} PIDs que no respondieron antes: ${skipped.joinToString(" ") { "%02X".format(it) }})")
        }
        val okCount = all.size - skipped.size - (all - skipped.toSet()).count { dead.has("%02X".format(it)) }
        if (okCount <= 1 && all.size > 5) {
            log("⚠ La ECU anuncia ${all.size} PIDs pero casi ninguno entrega datos. Es común en autos eléctricos/híbridos:")
            log("  los datos útiles (batería, odómetro) suelen estar en otra ECU con identificadores propios del fabricante.")
        }

        log("--- Modo 09 (información del vehículo) ---")
        val info = cache.obj("modo09")
        val sup09 = supportedPids("09").values.flatten().toSet()
        for (pid in listOf(0x02, 0x04, 0x06, 0x0A)) {
            if (pid !in sup09) continue
            val key = "09%02X".format(pid)
            if (info.has(key)) {
                log("  $key ${MODE09_NAMES[pid]} = ${info.getString(key)}  (memoria)")
                continue
            }
            for (r in elm.request(key, 5_000)) {
                if (r.data.size > 3 && r.data[0] == 0x49) {
                    val text = r.data.drop(3).filter { it in 0x20..0x7E }.joinToString("") { it.toChar().toString() }
                    log("  [${r.header}] $key ${MODE09_NAMES[pid]} = \"$text\"  (${r.hex})")
                    info.put(key, "[${r.header}] \"$text\"")
                }
            }
        }
        cache.save()

        log("--- RESUMEN de lo que pediste ---")
        log("  Velocidad (PID 0D):            ${found[0x0D] ?: "NO disponible"}")
        log("  Odómetro (PID A6):             ${found[0xA6] ?: "NO disponible"}")
        log("  Batería híbrida/EV (PID 5B):   ${found[0x5B] ?: "NO disponible"}")
        log("  Nivel combustible (PID 2F):    ${found[0x2F] ?: "NO disponible"}")
        log("  Tipo de combustible (PID 51):  ${found[0x51] ?: "NO disponible"}")
        log("  Voltaje módulo (PID 42):       ${found[0x42] ?: "NO disponible"}")
        log("Si la batería no aparece aquí, prueba 'Buscar ECUs' y luego 'Escanear DIDs' en la ECU de la batería.")
    }

    /** PIDs soportados por cabecera de ECU. Se piden al auto solo la primera vez; después salen de memoria. */
    private suspend fun supportedPids(mode: String): Map<String, Set<Int>> {
        val saved = cache.obj("soportados").optJSONObject(mode)
        if (saved != null) {
            return saved.keys().asSequence().associateWith { h ->
                val a = saved.getJSONArray(h); (0 until a.length()).map { a.getInt(it) }.toSet()
            }.toSortedMap()
        }
        val result = sortedMapOf<String, MutableSet<Int>>()
        val positive = mode.toInt(16) + 0x40
        var base = 0
        while (base <= 0xE0) {
            if (base != 0 && result.values.none { base in it }) break
            for (r in elm.request("%s%02X".format(mode, base), 5_000)) {
                if (r.data.size >= 6 && r.data[0] == positive && r.data[1] == base) {
                    for (i in 0 until 32) {
                        val byte = r.data[2 + i / 8]
                        if ((byte shr (7 - i % 8)) and 1 == 1) result.getOrPut(r.header) { mutableSetOf() } += base + i + 1
                    }
                }
            }
            base += 0x20
        }
        if (result.isNotEmpty()) {
            cache.obj("soportados").put(mode, JSONObject(result.mapValues { JSONArray(it.value.sorted()) }))
            cache.save()
        }
        return result
    }

    // ------------------------------------------------------------ búsqueda de ECUs

    /**
     * Recorre las direcciones CAN 0x700–0x7FF con TesterPresent.
     * Guarda el avance: si se detiene, la próxima vez continúa donde quedó; si ya terminó, usa lo guardado.
     * Devuelve las ECUs como cabecera de respuesta -> dirección a la que se le pregunta.
     */
    suspend fun discoverEcus(): Map<String, Int> {
        log("=== BÚSQUEDA DE ECUs (CAN 11 bits, 0x700–0x7FF) ===")
        if (!ensureCar()) return emptyMap()
        if (protocol != 6 && protocol != 8) {
            log("⚠ El protocolo $protocol no es CAN de 11 bits; esta búsqueda no aplica. Usa la terminal.")
            if (protocol == 7 || protocol == 9) log("  (bus CAN de 29 bits: las ECUs se direccionan como 18DAxxF1; pruébalo en la terminal con ATSH18DA__F1)")
            return emptyMap()
        }
        val scan = cache.obj("busquedaEcus")
        val hits = scan.optJSONObject("hits") ?: JSONObject().also { scan.put("hits", it) }

        if (scan.optBoolean("terminada")) {
            log("Búsqueda ya hecha antes: se usa el resultado guardado (pulsa 'Olvidar' para repetirla).")
        } else {
            val start = scan.optInt("next", 0x700)
            if (start > 0x700) log("Continuando desde 0x%03X; lo anterior ya está guardado.".format(start))
            log("Hazlo con el auto DETENIDO. Solo se envía TesterPresent (3E 00), que no cambia nada.")
            elm.cmd("ATAT0")
            elm.cmd("ATST19")   // espera máx. ~100 ms por dirección
            elm.cmd("ATCF700")  // aceptar respuestas de cualquier 0x7xx
            elm.cmd("ATCM700")
            val seen = hits.keys().asSequence().map { hits.getJSONArray(it).toString() }.toMutableSet()
            for (tx in start..0x7FF) {
                if (tx == 0x7DF) continue
                if (tx % 0x40 == 0) log("  … probando 0x%03X".format(tx))
                elm.cmd("ATSH%03X".format(tx), quiet = true)
                val resp = elm.cmd("3E00", quiet = true)
                val headers = elm.parse(resp).map { it.header }.filter { it != "?" }.distinct().sorted()
                if (headers.isNotEmpty()) {
                    val arr = JSONArray(headers)
                    hits.put("%03X".format(tx), arr)
                    // En pantalla solo se muestra la primera vez que aparece cada combinación de módulos
                    if (seen.add(arr.toString())) log("  ✔ 0x%03X → responde %s".format(tx, headers.joinToString(",")))
                }
                fileOnly("  0x%03X: %s".format(tx, resp.replace("\n", " | ")))
                if (tx % 16 == 15) { scan.put("next", tx + 1); cache.save() }

                if (tx == 0x71F && addressIgnored(hits)) {
                    log("⚠ Las 32 primeras direcciones reciben respuesta de los mismos módulos (${headers.joinToString(", ")}).")
                    log("  El adaptador o el auto no distinguen la dirección de destino (común en clones ELM327),")
                    log("  así que no sirve probar las demás. Se toma una ECU por cada módulo que respondió.")
                    break
                }
            }
            scan.put("terminada", true)
            scan.put("next", 0x800)
            cache.save()
            restoreDefaults()
        }

        val ecus = groupEcus(hits.keys().asSequence().associate { k ->
            k.toInt(16) to hits.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) } }
        })
        if (ecus.isEmpty()) {
            log("Ninguna ECU respondió en 0x700–0x7FF. Puede que el puerto OBD tenga un gateway que solo deja pasar OBD estándar.")
            return ecus
        }
        log("--- ${ecus.size} ECU(s): " + ecus.entries.joinToString(", ") { "%s (pedir a 0x%03X)".format(it.key, it.value) })
        log("Leyendo identificadores estándar")
        var changed = false
        for ((rx, tx) in ecus) changed = readStandardDids(tx, rx) || changed
        if (changed) restoreDefaults()
        log("Para explorar una ECU: pon su dirección en 'ECU' (ya quedó puesta la primera) y pulsa 'Escanear DIDs'.")
        return ecus
    }

    /** Devuelve true si tuvo que hablar con el auto (y por lo tanto cambió la configuración del ELM). */
    private suspend fun readStandardDids(tx: Int, rx: String): Boolean {
        log("ECU 0x%03X → %s".format(tx, rx))
        val all = cache.obj("didsEstandar2")
        val saved = all.optJSONObject(rx)
        if (saved != null) {
            if (saved.length() == 0) log("    (sin datos estándar; ya probado)")
            for (k in saved.keys()) log("    $k = ${saved.getString(k)}  (memoria)")
            return false
        }
        target(tx, rx, quiet = true)
        val out = JSONObject()
        for ((did, name) in STANDARD_DIDS) {
            val r = elm.request("22%04X".format(did), quiet = true).firstOrNull()
            if (r != null && r.data.size >= 3 && r.data[0] == 0x62) {
                val v = EcuResponse(r.header, r.data.copyOfRange(3, r.data.size))
                val cut = if (r.complete) "" else "  [incompleto: la ECU mandó solo la 1.ª parte]"
                val text = "%-20s \"%s\"  (%s)%s".format(name, v.ascii, v.hex, cut)
                log("    %04X %s".format(did, text))
                out.put("%04X".format(did), text)
            }
        }
        all.put(rx, out)
        cache.save()
        return true
    }

    // ------------------------------------------------------------ barrido de identificadores

    /**
     * Lee identificadores uno por uno en una ECU.
     * service 0x22: UDS ReadDataByIdentifier (2 bytes).  service 0x21: KWP ReadDataByLocalIdentifier (1 byte).
     * Las partes del rango ya recorridas se omiten y sus hallazgos se muestran desde memoria.
     */
    suspend fun scanDids(tx: Int, rx: Int, from: Int, to: Int, service: Int) {
        val width = if (service == 0x21) 2 else 4
        fun id(v: Int) = "%0${width}X".format(v)
        log("=== BARRIDO servicio %02X en ECU 0x%03X (resp. 0x%03X), %s a %s ===".format(service, tx, rx, id(from), id(to)))
        if (!ensureCar()) return

        val all = cache.obj("barridos")
        val key = "%03X/%03X/%02X".format(tx, rx, service)
        val o = all.optJSONObject(key) ?: JSONObject().also { all.put(key, it) }
        val hits = o.optJSONObject("hits") ?: JSONObject().also { o.put("hits", it) }

        when (o.optString("estado")) {
            "sin_respuesta" -> {
                log("⚠ Esta ECU no respondió la vez anterior; no se repite. Revisa TX/RX o pulsa 'Olvidar' para reintentar.")
                return
            }
            "no_soportado" -> {
                log("⚠ Esta ECU ya rechazó el servicio %02X antes. Prueba con %s.".format(service, if (service == 0x22) "21" else "22"))
                return
            }
        }
        val prior = hits.keys().asSequence().map { it.toInt(16) }.filter { it in from..to }.sorted().toList()
        if (prior.isNotEmpty()) {
            log("Encontrados antes (memoria):")
            for (p in prior) log("  ✔ %s = %s".format(id(p), hits.getString(id(p))))
        }
        val todo = Cache.missing(from..to, cache.ranges(o))
        if (todo.isEmpty()) {
            log("--- Este rango ya estaba escaneado completo: ${prior.size} identificadores con datos ---")
            return
        }
        if (todo != listOf(from..to)) {
            log("Se omite lo ya escaneado; falta: " + todo.joinToString(", ") { "${id(it.first)}–${id(it.last)}" })
        }

        elm.cmd("ATAT0")
        elm.cmd("ATST32")
        target(tx, "%03X".format(rx), quiet = false)

        val nrcs = sortedMapOf<Int, Int>()
        var noResponse = 0
        var positives = 0
        var tried = 0
        val firstEver = cache.ranges(o).isEmpty()
        scan@ for (seg in todo) {
            var segStart = seg.first
            for (did in seg) {
                val req = "%02X%s".format(service, id(did))
                val resp = elm.cmd(req, quiet = true)
                val r = elm.parse(resp).firstOrNull()
                when {
                    r == null -> { noResponse++; fileOnly("  $req: $resp") }
                    r.data.isNotEmpty() && r.data[0] == service + 0x40 -> {
                        positives++
                        val v = EcuResponse(r.header, r.data.copyOfRange(1 + width / 2, r.data.size))
                        val text = "${v.hex}   \"${v.ascii}\"" + if (r.complete) "" else "  [incompleto]"
                        log("  ✔ %s = %s".format(id(did), text))
                        hits.put(id(did), text)
                    }
                    r.data.size >= 3 && r.data[0] == 0x7F -> {
                        nrcs.merge(r.data[2], 1, Int::plus)
                        fileOnly("  $req: NRC %02X".format(r.data[2]))
                    }
                    else -> fileOnly("  $req: $resp")
                }
                tried++
                if (did == seg.last || (did - segStart) % 16 == 15) {
                    cache.addRange(o, segStart..did)
                    segStart = did + 1
                }
                if (tried == 32 && firstEver && positives == 0) {
                    if (nrcs.isEmpty()) {
                        log("⚠ La ECU no respondió a nada en los primeros 32 intentos. Revisa la dirección TX/RX.")
                        o.put("estado", "sin_respuesta"); cache.save()
                        break@scan
                    }
                    if (nrcs.keys == setOf(0x11)) {
                        o.put("estado", "no_soportado"); cache.save()
                        break@scan
                    }
                }
                if (tried % 64 == 0) log("  … %s (válidos: $positives, rechazados: ${nrcs.values.sum()}, sin resp.: $noResponse)".format(id(did)))
            }
        }
        log("--- Fin del barrido: $positives identificadores nuevos con datos (${prior.size + positives} en total) ---")
        for ((nrc, n) in nrcs) log("  rechazos NRC %02X (%s): %d".format(nrc, NRC_NAMES[nrc] ?: "?", n))
        if (nrcs.keys == setOf(0x11)) {
            log("La ECU no soporta el servicio %02X. Prueba con %s.".format(service, if (service == 0x22) "21" else "22"))
        }
        restoreDefaults()
    }

    // ------------------------------------------------------------ escucha pasiva del bus

    suspend fun sniff(seconds: Int) {
        log("=== ESCUCHA PASIVA DEL BUS durante $seconds s (no se envía nada al auto) ===")
        if (!ensureCar()) return
        elm.cmd("ATCAF0")
        elm.cmd("ATH1")
        elm.cmd("ATS1")

        val t = elm.transport
        t.drain()
        t.write("ATMA\r".toByteArray())
        val sb = StringBuilder()
        try {
            withTimeoutOrNull(seconds * 1000L) {
                while (true) sb.append(String(t.incoming.receive(), Charsets.ISO_8859_1))
            }
            t.write("\r".toByteArray()) // cualquier carácter detiene ATMA
            withTimeoutOrNull(3_000) {
                while ('>' !in sb) sb.append(String(t.incoming.receive(), Charsets.ISO_8859_1))
            }
        } catch (_: ClosedReceiveChannelException) {
            throw IOException("Se perdió la conexión con el adaptador")
        }

        class Stat(var count: Int, val first: List<String>, var last: List<String>, val changed: MutableSet<Int>)
        val stats = sortedMapOf<String, Stat>()
        var bufferFull = 0
        for (line in sb.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() }) {
            fileOnly("  ATMA $line")
            if (line.contains("BUFFER FULL")) { bufferFull++; continue }
            val tok = line.split(Regex("\\s+"))
            if (tok.isEmpty() || tok.any { !it.matches(Regex("[0-9A-Fa-f]+")) }) continue
            val (id, data) = when {
                tok[0].length == 3 -> tok[0] to tok.drop(1)
                tok.size >= 5 && tok.take(4).all { it.length == 2 } -> tok.take(4).joinToString("") to tok.drop(4)
                else -> continue
            }
            val s = stats[id]
            if (s == null) stats[id] = Stat(1, data, data, mutableSetOf())
            else {
                s.count++
                for (i in data.indices) if (data[i] != s.first.getOrNull(i)) s.changed += i
                s.last = data
            }
        }
        elm.cmd("ATCAF1")
        val firstLine = sb.split('\r', '\n').map { it.trim() }.firstOrNull { it.isNotEmpty() }

        if (firstLine == "?") {
            log("✖ Tu adaptador no soporta la escucha del bus (respondió '?' a ATMA). Esta función no sirve con él.")
        } else if (stats.isEmpty()) {
            log("No se vio tráfico. Lo más probable es que el puerto OBD esté detrás de un gateway que no reenvía los mensajes internos.")
        } else {
            log("--- ${stats.size} IDs vistos (ID: cantidad · último dato · bytes que cambiaron) ---")
            for ((id, s) in stats) {
                log("  %-8s ×%-5d %-24s cambian: %s".format(id, s.count, s.last.joinToString(" "),
                    if (s.changed.isEmpty()) "-" else s.changed.sorted().joinToString(",")))
            }
        }
        if (bufferFull > 0) log("⚠ El adaptador se saturó $bufferFull veces (BUFFER FULL): hay más tráfico del que puede mostrar.")
    }

    // ------------------------------------------------------------ terminal

    suspend fun terminal(command: String) {
        val c = command.replace(" ", "").uppercase()
        val problem = when {
            c.isEmpty() -> "Comando vacío"
            c.startsWith("AT") || c.startsWith("ST") -> null
            !c.matches(Regex("[0-9A-F]+")) || c.length % 2 != 0 -> "Comando no reconocido (usa AT… o bytes hex, ej. 0100)"
            c.take(2).toInt(16) !in SAFE_SERVICES ->
                "Servicio 0x${c.take(2)} bloqueado: podría modificar el auto (borrar códigos, reprogramar, activar actuadores…)"
            else -> null
        }
        if (problem != null) { log("✖ $problem"); return }
        val resp = elm.cmd(c, 10_000)
        for (r in elm.parse(resp)) log("  [${r.header}] ${r.hex}   \"${r.ascii}\"")
    }

    // ------------------------------------------------------------ tablas

    private fun addressIgnored(hits: JSONObject) = addressIgnored(
        hits.keys().asSequence().associate { k ->
            k.toInt(16) to hits.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) } }
        })

    companion object {
        /** Una ECU por cabecera de respuesta. Se prefiere la dirección estándar (cabecera − 8, ej. 7EA → 7E2). */
        fun groupEcus(hits: Map<Int, List<String>>): Map<String, Int> {
            val byHeader = sortedMapOf<String, MutableList<Int>>()
            for ((tx, hs) in hits.toSortedMap()) for (h in hs) byHeader.getOrPut(h) { mutableListOf() } += tx
            return byHeader.mapValues { (h, txs) ->
                val std = if (h.length == 3) h.toIntOrNull(16)?.minus(8) else null
                if (std != null && (std in txs || txs.size > 3)) std else txs.first()
            }
        }

        /** true si las direcciones 0x700–0x71F respondieron todas igual: la dirección de destino no se respeta. */
        fun addressIgnored(hits: Map<Int, List<String>>): Boolean {
            val first = (0x700..0x71F).map { hits[it] }
            return first.all { it != null && it == first[0] }
        }

        val SAFE_SERVICES = setOf(0x01, 0x02, 0x03, 0x05, 0x06, 0x07, 0x09, 0x0A, 0x19, 0x1A, 0x21, 0x22, 0x3E)

        val PID_NAMES = mapOf(
            0x01 to "estado monitores", 0x04 to "carga", 0x05 to "temp. refrigerante", 0x0C to "RPM",
            0x0D to "velocidad", 0x0F to "temp. admisión", 0x11 to "acelerador", 0x1C to "norma OBD",
            0x1F to "tiempo en marcha", 0x21 to "distancia con MIL", 0x2F to "nivel combustible",
            0x31 to "distancia desde borrado", 0x33 to "presión barométrica", 0x42 to "voltaje módulo",
            0x46 to "temp. ambiente", 0x49 to "pedal acelerador", 0x51 to "tipo combustible",
            0x5B to "batería híbrida/EV", 0x5C to "temp. aceite", 0x5E to "consumo", 0x9A to "datos sistema EV/híbrido",
            0xA6 to "odómetro",
        )
        val MODE09_NAMES = mapOf(0x02 to "VIN", 0x04 to "calibración", 0x06 to "CVN", 0x0A to "nombre ECU")

        val STANDARD_DIDS = listOf(
            0xF187 to "n.º de parte", 0xF18A to "proveedor", 0xF18C to "n.º de serie", 0xF190 to "VIN",
            0xF191 to "hardware", 0xF192 to "hw proveedor", 0xF193 to "versión hw", 0xF194 to "sw proveedor",
            0xF195 to "versión sw", 0xF197 to "nombre del sistema", 0xF19E to "ODX", 0xF1A0 to "dato fabricante",
        )

        val NRC_NAMES = mapOf(
            0x10 to "rechazo general", 0x11 to "servicio no soportado", 0x12 to "subfunción no soportada",
            0x13 to "largo incorrecto", 0x14 to "respuesta muy larga", 0x22 to "condiciones no cumplidas",
            0x31 to "identificador no existe", 0x33 to "requiere acceso de seguridad",
            0x78 to "respuesta pendiente", 0x7F to "servicio no soportado en esta sesión",
        )

        private val FUEL_TYPES = mapOf(
            1 to "gasolina", 4 to "diésel", 8 to "eléctrico", 0x0F to "híbrido gasolina",
            0x10 to "híbrido etanol", 0x11 to "híbrido diésel", 0x12 to "híbrido eléctrico",
        )

        fun decode01(pid: Int, d: IntArray): String? {
            fun a() = d[0]
            fun ab() = d[0] * 256 + d[1]
            return runCatching {
                when (pid) {
                    0x04, 0x11, 0x2F, 0x49 -> "%.1f %%".format(a() * 100 / 255.0)
                    0x5B -> "%.1f %% (vida/carga restante de la batería)".format(a() * 100 / 255.0)
                    0x05, 0x0F, 0x46, 0x5C -> "${a() - 40} °C"
                    0x0C -> "%.0f rpm".format(ab() / 4.0)
                    0x0D -> "${a()} km/h"
                    0x1F -> "${ab()} s"
                    0x21, 0x31 -> "${ab()} km"
                    0x33 -> "${a()} kPa"
                    0x42 -> "%.2f V".format(ab() / 1000.0)
                    0x51 -> "${a()} (${FUEL_TYPES[a()] ?: "otro"})"
                    0x5E -> "%.2f L/h".format(ab() / 20.0)
                    0xA6 -> "%.1f km".format(((d[0].toLong() shl 24) or (d[1].toLong() shl 16) or
                        (d[2].toLong() shl 8) or d[3].toLong()) / 10.0)
                    else -> null
                }
            }.getOrNull()
        }
    }
}
