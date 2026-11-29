package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AbrpTest {
    @Test fun tlmWithoutSoc() {
        val t = Abrp.buildTlm(1_764_000_000L, -33.0928123456, -71.5498, 52.34, 301.6, 320.4, soc = null)
        assertEquals(1_764_000_000L, t.getLong("utc"))
        assertEquals(-33.092812, t.getDouble("lat"), 1e-9)
        assertEquals(52.3, t.getDouble("speed"), 1e-9)
        assertEquals(302, t.getInt("elevation"))
        assertEquals(0, t.getInt("is_charging"))
        assertFalse(t.has("soc"))
    }

    @Test fun tlmWithSoc() {
        assertEquals(64, Abrp.buildTlm(1L, 0.0, 0.0, null, null, null, soc = 64).getInt("soc"))
    }
}
