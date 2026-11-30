package cl.faith.thecat.minicat

import org.junit.Assert.assertEquals
import org.junit.Test

class TripChainTest {
    private val casa = -33.0 to -71.5
    private val colegio = -33.05 to -71.55
    private val mall = -33.08 to -71.6
    private fun t(h0: Int, h1: Int, a: Pair<Double, Double>, b: Pair<Double, Double>, km: Double) =
        Trip(h0 * 3_600_000L, h1 * 3_600_000L, km, a.first, a.second, b.first, b.second)

    @Test fun chainEndingAtHome() {
        val ida = t(8, 9, casa, colegio, 7.0); val paseo = t(14, 15, colegio, mall, 5.0); val vuelta = t(18, 19, mall, casa, 9.0)
        assertEquals(listOf(ida, paseo, vuelta), TripChain.toSend(listOf(ida, paseo, vuelta), vuelta))
    }

    @Test fun busRideElsewhereBreaksTheChain() {
        // En la mañana fue en bus a otro lado (termina lejos de donde parte la vuelta en auto): no entra
        val bus = t(8, 9, casa, -33.2 to -71.7, 20.0); val vuelta = t(18, 19, mall, casa, 9.0)
        assertEquals(listOf(vuelta), TripChain.toSend(listOf(bus, vuelta), vuelta))
    }

    @Test fun tooOldBreaksTheChain() {
        val viejo = t(0, 1, casa, mall, 9.0); val vuelta = t(20, 21, mall, casa, 9.0)
        assertEquals(listOf(vuelta), TripChain.toSend(listOf(viejo, vuelta), vuelta))
    }
}
