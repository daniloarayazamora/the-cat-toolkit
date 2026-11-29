package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin

class SlopeTest {
    // Teléfono montado inclinado de forma arbitraria
    private val up = vec(0.1, 0.8, 0.6).unit()
    private val fwd = (vec(0.0, -0.6, 0.8) - up * (vec(0.0, -0.6, 0.8) dot up)).unit()

    /** Lo que mediría el acelerómetro con pendiente [gradePct] y aceleración [a]. */
    private fun accel(gradePct: Double, a: Double): Vec {
        val th = atan(gradePct / 100)
        return (up * cos(th) + fwd * sin(th)) * SlopeEstimator.G + fwd * a
    }

    private fun drive(est: SlopeEstimator, gradePct: Double, a: Double, v0: Double, seconds: Double, t0: Long): Long {
        var t = t0
        val end = t0 + (seconds * 1000).toLong()
        while (t < end) {
            est.onAccel(t, accel(gradePct, a))
            if ((t - t0) % 1000 == 0L) est.onSpeed(t, v0 + a * (t - t0) / 1000.0)
            t += 20
        }
        return t
    }

    @Test fun learnsForwardThenMeasuresGrade() {
        val est = SlopeEstimator(up = up)
        // Arranque fuerte en plano: aprende "adelante"
        var t = drive(est, 0.0, 1.5, 0.0, 6.0, 0)
        assertTrue(est.ready)
        assertEquals(1.0, est.forward!! dot fwd, 0.01)
        // Bajada de 3 % a velocidad constante
        t = drive(est, -3.0, 0.0, 20.0, 12.0, t)
        assertEquals(-3.0, est.gradePercent()!!, 0.3)
        // Subida de 4 % frenando suave: la frenada no debe confundirse con bajada
        drive(est, 4.0, -0.5, 25.0, 12.0, t)
        assertEquals(4.0, est.gradePercent()!!, 0.5)
    }

    @Test fun notReadyWithoutCalibration() {
        val est = SlopeEstimator()
        drive(est, 0.0, 1.5, 0.0, 6.0, 0)
        assertNull(est.gradePercent())
    }

    @Test fun calibrationCancelsSlopeOfThePlace() {
        val u = SlopeEstimator.upFromTwo(accel(5.0, 0.0), (up * cos(atan(0.05)) - fwd * sin(atan(0.05))) * 9.81)
        assertEquals(1.0, u dot up, 1e-6)
    }

    @Test fun advice() {
        assertEquals(58.0, EcoAdvisor.coastSpeedKmh(-2.0)!!, 6.0)
        assertNull(EcoAdvisor.coastSpeedKmh(-0.5))
        val a = EcoAdvisor.advise(-7.0, 90)
        assertEquals(Terrain.BAJADA, a.terrain)
        assertTrue(a.text, a.text.contains("110"))
        assertEquals(Terrain.PLANO, EcoAdvisor.advise(0.4, 60).terrain)
        assertNotNull(EcoAdvisor.advise(3.0, 80).text.contains("70"))
    }
}
