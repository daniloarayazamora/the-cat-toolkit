package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.Inflater

class DemFetchTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "datos").isDirectory || it.parentFile == null }
    private val tif = File(root, "datos/cop_tif/Copernicus_DSM_COG_10_S34_00_W071_00_DEM.tif")
    private val pcBlocks = File(root, "datos/dem")

    private fun read(f: File): ShortArray {
        val inf = Inflater(); inf.setInput(f.readBytes())
        val raw = ByteArray(Dem.N * Dem.N * 2); var n = 0
        while (n < raw.size && !inf.finished()) n += inf.inflate(raw, n, raw.size - n)
        return ShortArray(Dem.N * Dem.N) { i -> ((raw[2 * i].toInt() shl 8) or (raw[2 * i + 1].toInt() and 0xFF)).toShort() }
    }

    @Test fun names() {
        assertEquals("Copernicus_DSM_COG_10_S34_00_W071_00_DEM", DemFetch.cellName(-34, -71))
        assertEquals(-34 to -71, DemFetch.cellOf("-133_-284"))
        assertEquals(-34 to -71, DemFetch.cellOf("-136_-281"))
        assertEquals("-133_-282", DemFetch.blockKey(-33.2, -70.4))
    }

    /** Lo que convierte el teléfono debe ser igual a lo que hace dem_bloques.py en el computador. */
    @Test fun sameAsComputer() {
        assumeTrue(tif.exists() && pcBlocks.isDirectory)
        val out = File(System.getProperty("java.io.tmpdir"), "demfetch_test").apply { deleteRecursively(); mkdirs() }
        val kept = DemFetch(out).convert(tif, -34, -71)
        assertTrue(kept > 0)
        var compared = 0
        for (f in out.listFiles()!!.filter { it.name.endsWith(".dem") }) {
            val pc = File(pcBlocks, f.name); if (!pc.exists()) continue
            val a = read(f); val b = read(pc)
            val diff = a.indices.count { kotlin.math.abs(a[it] - b[it]) > 1 }
            assertEquals("bloque ${f.name}", 0, diff)
            compared++
        }
        assertTrue("ningún bloque para comparar", compared > 0)
    }
}

class DemPrefetchTest {
    @Test fun aroundStartsHereAndLooksAhead() {
        val keys = DemPrefetch.around(-33.45, -70.66, bearing = 0.0)
        assertEquals(DemFetch.blockKey(-33.45, -70.66), keys.first())
        // 60 km al norte (≈ 0,54°) está incluido; 60 km al sur no
        assertTrue(DemFetch.blockKey(-33.45 + 0.54, -70.66) in keys)
        assertTrue(DemFetch.blockKey(-33.45 - 0.54, -70.66) !in keys)
    }
}
