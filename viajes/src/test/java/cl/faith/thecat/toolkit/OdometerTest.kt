package cl.faith.thecat.toolkit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OdometerTest {
    private val day = 86_400_000L
    private val last = Odometer.Reading(0L, 45_232)

    @Test fun acceptsNormalProgress() {
        assertTrue(Odometer.plausible(null, 45_232, 0))
        assertTrue(Odometer.plausible(last, 45_232, day))           // misma lectura
        assertTrue(Odometer.plausible(last, 45_400, day))
    }

    @Test fun rejectsMisreads() {
        assertFalse(Odometer.plausible(last, 45_132, day))           // retrocede
        assertFalse(Odometer.plausible(last, 452_320, day))          // un dígito de más
        assertFalse(Odometer.plausible(last, 4_523, day))            // uno de menos
        assertFalse(Odometer.plausible(null, 3, 0))
    }
}
