package cl.faith.thecat.toolkit

import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.floor

/**
 * Baja del servidor público de Copernicus (AWS) los cuadros GLO-30 de 1°×1° que faltan y los guarda como los mismos
 * bloques de 0,25° que prepara tools/dem_bloques.py (enteros de 16 bits big-endian, fila 0 = norte, zlib).
 * Lo que es solo mar (bloque sin tierra, o cuadro que no existe: 404) queda anotado en mar.txt y no se vuelve a pedir.
 * Lógica sin Android (salvo la red) para poder probarla en el computador con un .tif real.
 */
class DemFetch(private val dir: File) {
    private val seaFile = File(dir, "mar.txt")
    private val sea: MutableSet<String> = HashSet<String>().apply {
        runCatching { if (seaFile.exists()) addAll(seaFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }) }
    }

    /** ¿Se sabe que en ese bloque no hay tierra (no hay datos de altura y no los habrá)? */
    @Synchronized fun isSea(key: String) = key in sea
    fun hasBlock(key: String) = File(dir, "$key.dem").exists()
    /** El bloque falta y vale la pena pedirlo. */
    fun missing(key: String) = !hasBlock(key) && !isSea(key)

    /**
     * Descarga y convierte el cuadro de 1° (esquina SO [lat],[lon] enteros). Devuelve cuántos bloques guardó;
     * 0 si es solo mar. Lanza una excepción si falla la red (se reintenta más tarde).
     */
    fun fetchCell(lat: Int, lon: Int): Int {
        dir.mkdirs()
        val name = cellName(lat, lon)
        val tmp = File(dir, "$name.part")
        val conn = URL("$BASE/$name/$name.tif").openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000; conn.readTimeout = 30_000
        try {
            if (conn.responseCode == 404) { markSea(cellBlocks(lat, lon)); return 0 }
            if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
            conn.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it, 64 * 1024) } }
        } finally { conn.disconnect() }
        return try { convert(tmp, lat, lon) } finally { tmp.delete() }
    }

    /** Convierte un .tif de Copernicus ya descargado en bloques; devuelve cuántos guardó. */
    fun convert(tif: File, lat: Int, lon: Int): Int {
        val grid = readCell(tif)
        var kept = 0
        val newSea = ArrayList<String>()
        for (bi in 0 until 4) for (bj in 0 until 4) {
            val fila = lat * 4 + (3 - bi); val col = lon * 4 + bj
            val key = "${fila}_$col"
            val out = ShortArray(Dem.N * Dem.N)
            var land = false
            for (y in 0 until Dem.N) {
                val src = (bi * Dem.N + y) * CELL
                for (x in 0 until Dem.N) {
                    val v = grid[src + bj * Dem.N + x]
                    out[y * Dem.N + x] = v
                    if (v >= 1) land = true
                }
            }
            if (!land) { newSea += key; continue }
            writeBlock(File(dir, "$key.dem"), out); kept++
        }
        markSea(newSea)
        return kept
    }

    @Synchronized private fun markSea(keys: List<String>) {
        if (keys.isEmpty()) return
        sea += keys
        runCatching { seaFile.appendText(keys.joinToString("\n", postfix = "\n")) }
    }

    companion object {
        const val BASE = "https://copernicus-dem-30m.s3.amazonaws.com"
        /** Puntos por lado del cuadro de 1° (1" de arco), igual que los bloques: 4 × 900. */
        const val CELL = 3600

        fun cellName(lat: Int, lon: Int): String {
            val ns = if (lat < 0) "S%02d".format(-lat) else "N%02d".format(lat)
            val ew = if (lon < 0) "W%03d".format(-lon) else "E%03d".format(lon)
            return "Copernicus_DSM_COG_10_${ns}_00_${ew}_00_DEM"
        }

        fun blockKey(lat: Double, lon: Double) = "${floor(lat / Dem.BLOCK).toInt()}_${floor(lon / Dem.BLOCK).toInt()}"
        /** Cuadro de 1° (esquina SO) al que pertenece un bloque. */
        fun cellOf(key: String): Pair<Int, Int> {
            val (f, c) = key.split("_").map { it.toInt() }
            return Math.floorDiv(f, 4) to Math.floorDiv(c, 4)
        }
        fun cellBlocks(lat: Int, lon: Int) = (0 until 4).flatMap { i -> (0 until 4).map { j -> "${lat * 4 + i}_${lon * 4 + j}" } }

        private fun writeBlock(f: File, v: ShortArray) {
            val raw = ByteBuffer.allocate(v.size * 2).order(ByteOrder.BIG_ENDIAN)
            raw.asShortBuffer().put(v)
            val def = Deflater(9); def.setInput(raw.array()); def.finish()
            val buf = ByteArray(64 * 1024)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.outputStream().use { o -> while (!def.finished()) { val n = def.deflate(buf); o.write(buf, 0, n) } }
            def.end()
            if (!tmp.renameTo(f)) { tmp.delete(); throw java.io.IOException("no se pudo guardar ${f.name}") }
        }

        /**
         * Lee un GeoTIFF Copernicus (float32 por mosaicos, deflate, predictor 3) y devuelve la altura en metros
         * redondeada a 3600×3600 (fila 0 = norte). Cuadros más angostos (sobre 50° de latitud) se estiran a 3600.
         */
        fun readCell(tif: File): ShortArray = RandomAccessFile(tif, "r").use { raf ->
            val head = ByteArray(8); raf.readFully(head)
            val order = if (head[0] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            fun buf(at: Long, n: Int): ByteBuffer { val b = ByteArray(n); raf.seek(at); raf.readFully(b); return ByteBuffer.wrap(b).order(order) }
            val ifd = ByteBuffer.wrap(head).order(order).getInt(4).toLong() and 0xFFFFFFFFL
            val count = buf(ifd, 2).short.toInt() and 0xFFFF
            val entries = buf(ifd + 2, count * 12)
            val tags = HashMap<Int, LongArray>()
            repeat(count) {
                val tag = entries.short.toInt() and 0xFFFF; val type = entries.short.toInt(); val n = entries.int
                val size = when (type) { 3 -> 2; 4 -> 4; 16 -> 8; else -> 1 }
                val inline = n * size <= 4
                val valueAt = entries.position().toLong(); val off = entries.int.toLong() and 0xFFFFFFFFL
                val vb = if (inline) buf(ifd + 2 + valueAt, 4) else buf(off, n * size)
                tags[tag] = LongArray(n) { when (type) { 3 -> (vb.short.toLong() and 0xFFFF); 4 -> (vb.int.toLong() and 0xFFFFFFFFL); 16 -> vb.long; else -> vb.get().toLong() and 0xFF } }
            }
            val w = tags[256]!![0].toInt(); val h = tags[257]!![0].toInt()
            val tw = tags[322]!![0].toInt(); val th = tags[323]!![0].toInt()
            val offs = tags[324]!!; val lens = tags[325]!!
            val predictor = tags[317]?.get(0)?.toInt() ?: 1
            require(tags[258]!![0] == 32L && (tags[339]?.get(0) ?: 3L) == 3L) { "formato no esperado" }
            require(tags[259]!![0] == 8L) { "compresión no esperada" }
            val src = FloatArray(w * h)
            val across = (w + tw - 1) / tw
            val raw = ByteArray(tw * th * 4); val row = ByteArray(tw * 4)
            for (t in offs.indices) {
                if (lens[t] == 0L) continue
                val comp = ByteArray(lens[t].toInt()); raf.seek(offs[t]); raf.readFully(comp)
                val inf = Inflater(); inf.setInput(comp); var n = 0
                while (n < raw.size && !inf.finished()) { val k = inf.inflate(raw, n, raw.size - n); if (k == 0 && inf.needsInput()) break; n += k }
                inf.end()
                val ty = t / across; val tx = t % across
                for (r in 0 until th) {
                    val base = r * tw * 4
                    val y = ty * th + r; if (y >= h) break
                    if (predictor == 3) {
                        // Predictor de punto flotante: diferencias byte a byte en la fila, con los bytes de cada valor
                        // separados en 4 planos (el primero es el más significativo)
                        for (i in 1 until tw * 4) raw[base + i] = (raw[base + i] + raw[base + i - 1]).toByte()
                        System.arraycopy(raw, base, row, 0, tw * 4)
                        for (x in 0 until tw) {
                            val bits = ((row[x].toInt() and 0xFF) shl 24) or ((row[tw + x].toInt() and 0xFF) shl 16) or
                                ((row[2 * tw + x].toInt() and 0xFF) shl 8) or (row[3 * tw + x].toInt() and 0xFF)
                            val xx = tx * tw + x; if (xx < w) src[y * w + xx] = java.lang.Float.intBitsToFloat(bits)
                        }
                    } else {
                        val bb = ByteBuffer.wrap(raw, base, tw * 4).order(order)
                        for (x in 0 until tw) { val v = bb.float; val xx = tx * tw + x; if (xx < w) src[y * w + xx] = v }
                    }
                }
            }
            val out = ShortArray(CELL * CELL)
            for (y in 0 until CELL) {
                val sy = (y.toLong() * h / CELL).toInt()
                for (x in 0 until CELL) {
                    val v = if (w == CELL) src[sy * w + x] else {
                        val fx = (x + 0.5) * w / CELL - 0.5; val x0 = floor(fx).toInt().coerceIn(0, w - 2); val f = (fx - x0).toFloat().coerceIn(0f, 1f)
                        src[sy * w + x0] * (1 - f) + src[sy * w + x0 + 1] * f
                    }
                    out[y * CELL + x] = Math.round(v).coerceIn(-500, 9000).toShort()
                }
            }
            out
        }
    }
}

/**
 * Baja por adelantado las alturas que faltan (pedido del usuario, 28-nov): mira [RADIUS_KM] km a la redonda y
 * [AHEAD_KM] km hacia donde vas, y pide en segundo plano los cuadros de 1° que falten, el más cercano primero.
 * Sin internet o con error, ese cuadro se reintenta a los [RETRY_MS]. Un cuadro pesa ~40 MB de descarga.
 */
class DemPrefetch(private val fetch: DemFetch, private val onNewBlocks: () -> Unit) {
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val pending = java.util.Collections.synchronizedSet(HashSet<Pair<Int, Int>>())
    private val failedUntil = java.util.concurrent.ConcurrentHashMap<Pair<Int, Int>, Long>()
    private var lastPlanMs = 0L
    @Volatile var lastError: String? = null; private set

    /** ¿Se está bajando (o está en cola) el bloque de [key]? */
    fun downloading(key: String) = DemFetch.cellOf(key) in pending

    /** Llamar con cada posición; planifica a lo más cada 30 s. */
    fun update(lat: Double, lon: Double, bearing: Double?, nowMs: Long) {
        if (nowMs - lastPlanMs < 30_000) return
        lastPlanMs = nowMs
        val cells = needed(lat, lon, bearing).map { DemFetch.cellOf(it) }.distinct()
        for (cell in cells) {
            if (cell in pending || (failedUntil[cell] ?: 0L) > nowMs) continue
            pending += cell
            worker.execute {
                try {
                    val n = fetch.fetchCell(cell.first, cell.second)
                    Events.add("alturas bajadas: cuadro ${cell.first}° ${cell.second}° ($n bloques)")
                    lastError = null
                    onNewBlocks()
                } catch (e: Exception) {
                    failedUntil[cell] = System.currentTimeMillis() + RETRY_MS
                    lastError = e.message
                    Events.add("alturas: no se pudo bajar ${cell.first}° ${cell.second}° (${e.message})")
                } finally { pending -= cell }
            }
        }
    }

    /** Bloques que faltan alrededor y por delante, del más cercano al más lejano. */
    fun needed(lat: Double, lon: Double, bearing: Double?): List<String> = Companion.around(lat, lon, bearing).filter { fetch.missing(it) }

    companion object {
        const val RADIUS_KM = 25.0
        const val AHEAD_KM = 60.0
        const val RETRY_MS = 5 * 60_000L

        fun around(lat: Double, lon: Double, bearing: Double?): List<String> {
            val kmLat = 1 / 111.0; val kmLon = 1 / (111.0 * kotlin.math.cos(Math.toRadians(lat)))
            val keys = LinkedHashMap<String, Double>()
            fun add(dxKm: Double, dyKm: Double) {
                val k = DemFetch.blockKey(lat + dyKm * kmLat, lon + dxKm * kmLon)
                val dist = kotlin.math.hypot(dxKm, dyKm)
                if ((keys[k] ?: Double.MAX_VALUE) > dist) keys[k] = dist
            }
            var dy = -RADIUS_KM
            while (dy <= RADIUS_KM) { var dx = -RADIUS_KM; while (dx <= RADIUS_KM) { if (kotlin.math.hypot(dx, dy) <= RADIUS_KM) add(dx, dy); dx += 5 }; dy += 5 }
            if (bearing != null) {
                val b = Math.toRadians(bearing)
                var d = 5.0
                while (d <= AHEAD_KM) {
                    for (side in listOf(-5.0, 0.0, 5.0)) {
                        add(d * kotlin.math.sin(b) + side * kotlin.math.cos(b), d * kotlin.math.cos(b) - side * kotlin.math.sin(b))
                    }
                    d += 2.5
                }
            }
            return keys.entries.sortedBy { it.value }.map { it.key }
        }
    }
}
