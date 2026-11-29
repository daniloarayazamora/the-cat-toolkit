package cl.faith.thecat.toolkit

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TooShortTest {
    private val t0 = 1_800_000_000_000L
    private fun trip(sec: Long, done: Boolean = true) = JSONObject().put("id", t0).put("inicio", t0).put("fin", t0 + sec * 1000).put("terminado", done)
    private fun charge(sec: Long, open: Boolean = false) = JSONObject().put("inicio", t0).put("fin", t0 + sec * 1000).put("en_curso", open)

    @Test fun viajes() {
        assertTrue(TooShort.trip(trip(40)))
        assertTrue(TooShort.trip(trip(119)))
        assertFalse(TooShort.trip(trip(120)))
        assertFalse(TooShort.trip(trip(420)))                   // 7 min: aunque sean pocos km, se registra
        assertFalse(TooShort.trip(trip(30, done = false)))      // en curso: todavía puede alargarse
        assertTrue(TooShort.trip(JSONObject().put("terminado", true).put("minutos", 1)))   // sin horas: por minutos
    }

    @Test fun cargas() {
        assertTrue(TooShort.charge(charge(60)))                 // el duplicado de 1 min
        assertFalse(TooShort.charge(charge(47 * 60)))           // 47 min con poca energía: se registra
        assertFalse(TooShort.charge(charge(30, open = true)))   // en curso: no se decide aún
    }
}
