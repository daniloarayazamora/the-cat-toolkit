package cl.faith.thecat.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTest {
    @Test fun ecoAdapterGivesOneEcuPerHeader() {
        // Caso real del registro: las 255 direcciones respondieron 7EA y 7EB
        val hits = (0x700..0x71F).associateWith { listOf("7EA", "7EB") }
        assertTrue(Explorer.addressIgnored(hits))
        assertEquals(mapOf("7EA" to 0x7E2, "7EB" to 0x7E3), Explorer.groupEcus(hits))
    }

    @Test fun normalCarKeepsRealAddresses() {
        val hits = mapOf(0x7E0 to listOf("7E8"), 0x7E4 to listOf("7EC"), 0x740 to listOf("760"))
        assertFalse(Explorer.addressIgnored(hits))
        assertEquals(mapOf("760" to 0x740, "7E8" to 0x7E0, "7EC" to 0x7E4), Explorer.groupEcus(hits))
    }

    @Test fun missingRanges() {
        assertEquals(listOf(0..0x1FF), Cache.missing(0..0x1FF, emptyList()))
        assertEquals(listOf(0x40..0x1FF), Cache.missing(0..0x1FF, listOf(0..0x3F)))
        assertEquals(listOf(0x10..0x1F, 0x30..0x40), Cache.missing(0..0x40, listOf(0..0xF, 0x20..0x2F)))
        assertEquals(emptyList<IntRange>(), Cache.missing(0x10..0x20, listOf(0..0xFF)))
        assertEquals(listOf(0..0x2F), Cache.mergeRanges(listOf(0x10..0x2F, 0..0xF)))
    }
}
