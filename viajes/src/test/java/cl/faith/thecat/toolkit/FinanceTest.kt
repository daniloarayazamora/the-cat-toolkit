package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class FinanceTest {
    private fun ms(y: Int, m: Int, d: Int) = Calendar.getInstance().apply { set(y, m - 1, d, 12, 0, 0) }.timeInMillis

    @Test fun totalsAndLastSixMonths() {
        val now = ms(2026, 11, 30)
        val inc = listOf(Finance.Entry(ms(2025, 4, 10), 10_000), Finance.Entry(ms(2026, 6, 3), 100_000), Finance.Entry(ms(2026, 9, 2), 30_000))
        val sp = listOf(Finance.Entry(ms(2025, 12, 15), 50_000), Finance.Entry(ms(2026, 10, 10), 7_405))
        val b = Finance.summarize(inc, sp, now, listOf(Finance.Entry(ms(2026, 10, 1), 100_000), Finance.Entry(ms(2025, 6, 1), 50_000)))
        assertEquals(140_000L, b.total.income); assertEquals(57_405L, b.total.spent); assertEquals(82_595L, b.total.net)
        // Desde el 30-may-2026: junio y septiembre entran, abril 2025 no; de gastos solo octubre
        assertEquals(130_000L, b.recent.income); assertEquals(7_405L, b.recent.spent)
        // Ahorro vs bencina = bencina equivalente − energía
        assertEquals(150_000L - 57_405L, b.total.saving); assertEquals(100_000L - 7_405L, b.recent.saving)
    }

    @Test fun pesosChileanFormat() {
        assertEquals("$1.234.567", Finance.pesos(1_234_567)); assertEquals("−$2.500", Finance.pesos(-2_500))
    }
}
