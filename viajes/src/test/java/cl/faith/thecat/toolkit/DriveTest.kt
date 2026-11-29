package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin

class DriveTest {
    private val g = SlopeEstimator.G

    /** Gravedad vista por un teléfono con "arriba" [up] y "adelante" [fwd], en una calle con pendiente [gradePct]. */
    private fun gravity(up: Vec, fwd: Vec, gradePct: Double, a: Double = 0.0): Vec {
        val th = atan(gradePct / 100)
        return (up * cos(th) + fwd * sin(th)) * g + fwd * a
    }

    private fun still(w: MountWatcher, t0: Long, ms: Long, a: Vec, speed: Double?, haveUp: Boolean): Pair<Long, MountWatcher.Event?> {
        var t = t0; var ev: MountWatcher.Event? = null
        while (t < t0 + ms) { w.onAccel(t, a, speed, haveUp)?.let { ev = it }; t += 20 }
        return t to ev
    }

    private fun shake(w: MountWatcher, t0: Long, ms: Long, haveUp: Boolean): Long {
        var t = t0; var i = 0
        while (t < t0 + ms) { w.onAccel(t, vec(if (i % 2 == 0) 4.0 else -4.0, 9.0, 1.0), 0.0, haveUp); t += 20; i++ }
        return t
    }

    @Test fun firstStillGivesInitialUp() {
        val w = MountWatcher()
        val up = vec(0.0, 0.8, 0.6).unit()
        val (_, ev) = still(w, 0, 5_000, up * g, 0.0, haveUp = false)
        assertTrue(ev is MountWatcher.Event.Initial)
        assertTrue(MountWatcher.angleDeg((ev as MountWatcher.Event.Initial).up, up) < 0.5)
    }

    @Test fun handlingAndNewPositionIsDetected() {
        val w = MountWatcher()
        val up1 = vec(0.0, 0.8, 0.6).unit()
        var (t, _) = still(w, 0, 5_000, up1 * g, 0.0, haveUp = true)
        t = shake(w, t, 2_000, haveUp = true)
        val up2 = vec(0.1, 0.7, 0.7).unit()
        val (_, ev) = still(w, t, 5_000, up2 * g, 0.0, haveUp = true)
        assertTrue("debe detectar el cambio de posición", ev is MountWatcher.Event.Moved)
    }

    @Test fun handlingWithoutChangeIsIgnored() {
        val w = MountWatcher()
        val up1 = vec(0.0, 0.8, 0.6).unit()
        var (t, _) = still(w, 0, 5_000, up1 * g, 0.0, haveUp = true)
        t = shake(w, t, 2_000, haveUp = true)
        val (_, ev) = still(w, t, 5_000, up1 * g, 0.0, haveUp = true)
        assertNull(ev)
    }

    @Test fun stopsOnDifferentSlopesWithoutHandlingDoNotRecalibrate() {
        val w = MountWatcher()
        val up = vec(0.0, 0.8, 0.6).unit()
        val fwd = (vec(0.0, -0.6, 0.8) - up * (vec(0.0, -0.6, 0.8) dot up)).unit()
        var (t, _) = still(w, 0, 5_000, gravity(up, fwd, 0.0), 0.0, haveUp = true)
        t = still(w, t, 5_000, gravity(up, fwd, 0.0), 10.0, haveUp = true).first   // avanza
        val (_, ev) = still(w, t, 5_000, gravity(up, fwd, 12.0), 0.0, haveUp = true) // se detiene en una cuesta
        assertNull(ev)
    }

    @Test fun gradeBiasLearnsConstantOffset() {
        val b = GradeBias()
        var alt = 100.0
        // Pendiente real 3 %; el acelerómetro mide 3 % + 6 % de error (mal calibrado en una cuesta)
        repeat(300) {
            val ds = 15.0
            alt += ds * 0.03
            b.update(ds, 15.0, 9.0, alt)
        }
        assertTrue(b.segments >= 5)
        assertEquals(6.0, b.bias, 0.3)
        assertEquals(3.0, b.correct(9.0)!!, 0.3)
    }

    @Test fun engineShowsOnlyUpOrDown() {
        val up = vec(0.1, 0.8, 0.6).unit()
        val fwd = (vec(0.0, -0.6, 0.8) - up * (vec(0.0, -0.6, 0.8) dot up)).unit()
        val e = DriveEngine(null, null, 0.0, 0)
        var t = 0L
        var v = 0.0
        fun run(seconds: Int, grade: Double, a: Double) {
            repeat(seconds * 50) { i ->
                e.onAccel(t, gravity(up, fwd, grade, a))
                if (i % 50 == 0) {
                    e.onLocation(t, v, null)
                    e.tick(t, 1_700_000_000_000L + t, voice = true)
                }
                v = (v + a * 0.02).coerceAtLeast(0.0)
                t += 20
            }
        }
        run(6, 0.0, 0.0)                     // detenido: aprende "arriba"
        assertNotNull(e.estimator.up)
        run(8, 0.0, 2.0)                     // acelera fuerte: aprende "adelante"
        assertNotNull(e.estimator.forward)
        e.speech.clear()
        run(15, 0.0, 0.0)                    // plano: sin texto extra ni voz
        val flat = e.tick(t, 1_700_000_000_000L + t, voice = true)
        assertEquals(Terrain.PLANO, flat.terrain)
        assertEquals("", flat.advice)
        run(45, -6.0, 0.0)                   // bajada larga a velocidad constante: solo BAJA y el %, sin consejos ni voz
        val s = e.tick(t, 1_700_000_000_000L + t, voice = true)
        assertEquals(Terrain.BAJADA, s.terrain)
        assertEquals("BAJA", terrainWord(s.terrain))
        assertTrue(s.big, s.big.endsWith("°"))
        // 6 % ≈ 3,4°
        assertEquals(3.4, s.big.removeSuffix("°").replace(',', '.').toDouble(), 0.6)
        assertEquals("", s.advice)
        assertTrue(e.speech.toString(), e.speech.isEmpty())
    }

    @Test fun spokenWarningWhenOverLimit() {
        val e = DriveEngine(null, null, 0.0, 0)
        e.limit = SpeedLimit(50, exact = true, road = "Av. Test")
        var t = 0L
        fun at(kmh: Double, seconds: Int) = repeat(seconds) {
            e.onLocation(t, kmh / 3.6, null); e.tick(t, 1_700_000_000_000L + t, voice = true); t += 1_000
        }
        at(54.0, 10)                                  // dentro del margen de 5 km/h: nada
        assertTrue(e.speech.isEmpty())
        at(62.0, 3)                                   // pasado, pero menos de 4 s
        assertTrue(e.speech.isEmpty())
        at(62.0, 3)
        assertEquals(listOf("Máximo 50"), e.speech.toList())
        e.speech.clear()
        at(62.0, 60)                                  // sigue pasado: no repite antes de 90 s
        assertTrue(e.speech.isEmpty())
        at(62.0, 40)
        assertEquals(listOf("Máximo 50"), e.speech.toList())
    }
}
