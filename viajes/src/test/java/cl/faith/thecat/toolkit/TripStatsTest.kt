package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TripStatsTest {
    @Test fun distanceProfileAndConsumption() {
        val t = TripStats(batteryKwh = 30.0)
        var ms = 0L
        // 10 km a 20 m/s (72 km/h): 500 s, bajando 2 % la primera mitad
        for (i in 0..500) {
            val grade = if (i < 250) -2.0 else 0.0
            val soc = 80 - i / 125         // baja 4 % en total
            t.update(ms, 20.0, grade, 1000 + i / 50, soc)
            ms += 1000
        }
        assertEquals(10.0, t.km(), 0.1)
        assertEquals(4, t.socUsed())
        assertEquals(12.0, t.kwhPer100()!!, 0.3)   // 4 % de 30 kWh = 1,2 kWh en 10 km (batería explícita)
        // El perfil guarda solo el último km, que es plano
        val p = t.profile
        assertEquals(1000.0, p.last().first - p.first().first, 15.0)
        assertEquals(0.0, p.last().second - p.first().second, 0.5)
    }

    /** Edición amigos: el viaje va de escaneo a escaneo; una parada larga no lo corta. */
    @Test fun noSplitWhenDisabled() {
        val t = TripStats(splitOnLongStop = false)
        t.update(1000, 10.0, 0.0, null, null)
        t.update(2000, 10.0, 0.0, null, null)
        t.update(30 * 60_000L, 10.0, 0.0, null, null)
        t.update(30 * 60_000L + 1000, 10.0, 0.0, null, null)
        assertEquals(1000L, t.startMs)
        assertEquals(0.07, t.km(), 0.001)   // 1 s + 5 s (tope de un salto) + 1 s a 10 m/s
    }

    @Test fun newTripAfterLongStop() {
        val t = TripStats()
        t.update(0, 10.0, 0.0, 100, 50)
        t.update(1000, 10.0, 0.0, 100, 50)
        t.update(2000, 0.0, 0.0, 101, 50)
        t.update(15 * 60_000L, 10.0, 0.0, 101, 49)   // vuelve a moverse tras 15 min
        assertEquals(0, t.socUsed())
        assertNull(t.kwhPer100())
    }
}
