package cl.faith.thecat.minicat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SocEstimatorTest {
    private val t0 = 1_800_000_000_000L
    private fun st(state: String, atMs: Long, amps: Int = 10) = Status(state, true, amps, 2.0, atMs)
    private fun sh(soc: Double?, at: Long) = Shared(soc, true, 0.9, false, at)
    /** kWh a 10 A × 205 V durante [ms]. */
    private fun kwh(ms: Long) = 10 * 205.0 * ms / 3_600_000_000.0
    private fun pct(ms: Long) = kwh(ms) * 0.9 / 31.4 * 100

    /** Lecturas cada 30 s desde [from] hasta [to] (incluido). */
    private fun SocEstimator.polls(state: String, from: Long, to: Long) { var t = from; while (t <= to) { onStatus(st(state, t)); t += 30_000 } }

    @Test fun sinPorcentajeDelMoto() {
        val e = SocEstimator()
        e.polls("charger_charging", t0, t0 + 60_000)
        assertNull(e.soc)
    }

    @Test fun sumaLoCargadoDesdeElUltimoPorcentaje() {
        val e = SocEstimator()
        e.onShared(sh(50.0, t0))
        e.polls("charger_charging", t0, t0 + 3_600_000)
        assertEquals(50 + pct(3_600_000), e.soc!!, 0.01)
    }

    @Test fun unPorcentajeNuevoDelMotoMandaYSeSumaLoPosterior() {
        val e = SocEstimator()
        e.onShared(sh(50.0, t0))
        e.polls("charger_charging", t0, t0 + 600_000)
        // El Moto publica 57 % con hora 1 min antes de nuestra última lectura
        e.onShared(sh(57.0, t0 + 540_000))
        assertEquals(57 + pct(60_000), e.soc!!, 0.001)
        e.polls("charger_charging", t0 + 630_000, t0 + 900_000)
        assertEquals(57 + pct(360_000), e.soc!!, 0.01)
    }

    @Test fun unPorcentajeViejoNoPisa() {
        val e = SocEstimator()
        e.onShared(sh(60.0, t0))
        e.onShared(sh(40.0, t0 - 60_000))
        assertEquals(60.0, e.soc!!, 0.001)
    }

    @Test fun noSumaSinCargarNiPasaDe100() {
        val e = SocEstimator()
        e.onShared(sh(99.0, t0))
        e.polls("charger_end", t0, t0 + 3_600_000)
        assertEquals(99.0, e.soc!!, 0.001)
        e.polls("charger_charging", t0 + 3_630_000, t0 + 10_800_000)
        assertEquals(100.0, e.soc!!, 0.001)
    }

    @Test fun unHuecoLargoSinLecturasCuentaComoMaximo5Min() {
        val e = SocEstimator()
        e.onShared(sh(50.0, t0))
        e.onStatus(st("charger_charging", t0))
        e.onStatus(st("charger_charging", t0 + 3_600_000))
        assertEquals(50 + pct(300_000), e.soc!!, 0.001)
    }
}
