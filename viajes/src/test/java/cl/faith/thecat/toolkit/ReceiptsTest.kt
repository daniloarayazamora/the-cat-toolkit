package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class ReceiptsTest {
    private val tz = TimeZone.getTimeZone("America/Santiago")
    private fun t(s: String) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = tz }.parse(s)!!.time
    private val head = listOf("Proveedor", "Tipo", "Inicio", "kWh", "Precio kWh", "Total", "Lugar", "Boleta", "ID",
        "Periodo desde", "Periodo hasta", "kWh base", "Precio marginal")

    private fun rows() = listOf(head,
        listOf("Copec", "carga", "2026-11-21 11:31", "10.432", "440", "4590", "Troncal Sur 3290", "https://drive/a", "copec:A", "", "", "", ""),
        listOf("Enex", "carga", "2026-11-22 12:00", "1.489", "450", "670", "Enex", "https://drive/b", "enex:1", "", "", "", ""),
        listOf("Copec", "carga", "2025-12-09 21:21", "4.866", "315", "1533", "Ruta 68", "https://drive/c", "copec:C", "", "", "", ""),
        listOf("Chilquinta", "casa", "2026-04-15 23:59", "477", "284", "137985", "Casa", "https://drive/d", "chilquinta:2026-04-15",
            "2026-03-13", "2026-04-15", "113", "284"),
        listOf("Chilquinta", "casa", "2026-11-20 23:59", "400", "290", "120000", "Casa", "https://drive/e", "chilquinta:2026-11-20",
            "2026-10-20", "2026-11-20", "90", "290"),
    )

    @Test fun parsesSheet() {
        val r = Receipts.parse(rows(), tz)
        assertEquals(5, r.size)
        assertEquals(t("2026-11-21 11:31"), r[0].startMs)
        assertEquals(10.432, r[0].kwh!!, 1e-9)
        assertEquals(113.0, r[3].baseKwh!!, 0.0)
        assertTrue(r[3].toMs!! > t("2026-04-15 23:59"))
    }

    @Test fun matchesAwayChargesAndAddsReceiptOnlyRows() {
        val charges = listOf(
            Receipts.Charge(t("2026-11-21 11:40"), t("2026-11-21 12:20"), home = false, kwh = 10.0),  // Copec, 9 min de diferencia
            Receipts.Charge(t("2026-11-22 18:00"), t("2026-11-22 18:30"), home = false, kwh = 1.5),   // Enex: mismo día
        )
        val r = Receipts.merge(charges, Receipts.parse(rows(), tz))
        assertEquals(4590, r.costs[0]!!.total); assertEquals(440, r.costs[0]!!.pricePerKwh); assertEquals("Copec", r.costs[0]!!.provider)
        assertEquals(670, r.costs[1]!!.total)
        // La de dic-2025 no tiene carga en la app: fila propia
        val only = r.extras.single { it.place.startsWith("fuera") }
        assertEquals(1533, only.cost.total); assertEquals(t("2025-12-09 21:21"), only.startMs)
    }

    @Test fun farChargeDoesNotMatch() {
        val charges = listOf(Receipts.Charge(t("2026-11-21 15:00"), t("2026-11-21 16:00"), home = false, kwh = 10.0))
        val r = Receipts.merge(charges, Receipts.parse(rows(), tz))
        assertNull(r.costs[0])
    }

    @Test fun homeChargeUsesMarginalPriceOfItsBill() {
        val charges = listOf(Receipts.Charge(t("2026-11-01 20:00"), t("2026-11-02 02:00"), home = true, kwh = 10.0))
        val r = Receipts.merge(charges, Receipts.parse(rows(), tz))
        assertEquals(2900, r.costs[0]!!.total); assertEquals(290, r.costs[0]!!.pricePerKwh)
        // Después de la última boleta (mes en curso): la más reciente
        val later = Receipts.merge(listOf(Receipts.Charge(t("2026-11-28 20:00"), t("2026-11-28 23:00"), true, 5.0)), Receipts.parse(rows(), tz))
        assertEquals(1450, later.costs[0]!!.total)
    }

    @Test fun estimatesHomeChargingBeforeTheApp() {
        // App midiendo en casa desde el 2026-11-01: la boleta de abril se estima completa; la de noviembre resta lo medido
        val charges = listOf(Receipts.Charge(t("2026-11-01 20:00"), t("2026-11-02 02:00"), home = true, kwh = 60.0))
        val r = Receipts.merge(charges, Receipts.parse(rows(), tz))
        val est = r.extras.filter { it.place.startsWith("casa") }
        assertEquals(2, est.size)
        assertEquals(477.0 - 113, est[0].kwh!!, 0.01)                   // abril: consumo − base
        assertEquals(Math.round((477 - 113) * 284.0).toInt(), est[0].cost.total)
        assertEquals(400.0 - 90 - 60, est[1].kwh!!, 0.01)              // noviembre: − base − lo medido por la app
        assertEquals(t("2026-04-15 23:59"), est[0].startMs)             // en la fecha de término de la boleta
    }

    @Test fun periodFullyMeasuredByAppIsNotEstimated() {
        val charges = listOf(Receipts.Charge(t("2026-10-01 20:00"), t("2026-10-01 23:00"), home = true, kwh = 5.0))
        val r = Receipts.merge(charges, Receipts.parse(rows(), tz))
        assertTrue(r.extras.none { it.place.startsWith("casa") && it.startMs > t("2026-11-01 00:00") })
    }

    @Test fun noHomeEstimateBeforeInstallation() {
        val tz = java.util.TimeZone.getTimeZone("America/Santiago")
        val f = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = tz }
        fun bill(from: String, to: String) = Receipts.Receipt("Chilquinta", "casa", f.parse(to)!!.time, 300.0, 284, null, "Casa", null,
            "chilquinta:" + to, f.parse(from)!!.time, f.parse(to)!!.time + 86_399_000L, 100.0, 284)
        val bills = listOf(bill("2025-08-15", "2025-09-15"), bill("2025-09-15", "2025-10-15"))
        assertEquals(2, Receipts.merge(emptyList(), bills).extras.size)
        val r = Receipts.merge(emptyList(), bills, homeSinceMs = f.parse("2025-10-01")!!.time)
        assertEquals(1, r.extras.size)                       // la de septiembre era consumo de la casa
    }
}
