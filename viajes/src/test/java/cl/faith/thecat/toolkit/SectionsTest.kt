package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SectionsTest {
    private val lat0 = -33.05; private val lon0 = -71.62
    /** Avanza hacia el norte por [m] metros con pendiente [pct] %, desde [d0],[h0]. Devuelve avisos y final. */
    private fun go(t: SectionTracker, d0: Double, h0: Double, m: Double, pct: Double): Triple<Double, Double, List<SectionTracker.Announcement>> {
        var d = d0; var h = h0; val out = mutableListOf<SectionTracker.Announcement>()
        while (d < d0 + m) {
            d += 10; h += 10 * pct / 100
            t.update(d, h, lat0 + d / 110_540.0, lon0, 0.0)?.let { out += it }
        }
        return Triple(d, h, out)
    }

    @Test fun shortDescentGivesNothing() {
        val t = SectionTracker()
        var (d, h, a) = go(t, 0.0, 0.0, 500.0, 0.0)
        val r = go(t, d, h, 300.0, -7.0)
        val r2 = go(t, r.first, r.second, 500.0, 0.0)
        assertTrue(a.isEmpty() && r.third.isEmpty() && r2.third.isEmpty())
        assertTrue(t.learned.isEmpty())
    }

    @Test fun unknownLongDescentAnnouncedOnceAndLearned() {
        val t = SectionTracker()
        val (d1, h1, _) = go(t, 0.0, 0.0, 500.0, 0.0)
        val (d2, h2, a) = go(t, d1, h1, 1_400.0, -7.0)
        assertEquals(1, a.size)
        assertEquals(Terrain.BAJADA, a[0].type)
        assertNull(a[0].lengthM)
        go(t, d2, h2, 500.0, 0.0)
        assertEquals(1, t.learned.size)
        assertTrue("largo ${t.learned[0].lengthM}", t.learned[0].lengthM in 1_200.0..1_700.0)
        assertEquals(-7.0, t.learned[0].gradePct, 1.0)
    }

    @Test fun knownDescentAnnouncedAtItsStart() {
        val first = SectionTracker()
        val (d1, h1, _) = go(first, 0.0, 0.0, 500.0, 0.0)
        val (d2, h2, _) = go(first, d1, h1, 1_400.0, -7.0)
        go(first, d2, h2, 500.0, 0.0)
        val saved = SectionTracker.fromJson(SectionTracker.toJson(first.learned))
        // Otro día, mismo camino: debe avisar al llegar al comienzo, con el largo
        val t = SectionTracker(saved)
        val (_, _, before) = go(t, 0.0, 0.0, 250.0, 0.0)
        val (_, _, a) = go(t, 250.0, 0.0, 400.0, 0.0)
        val all = before + a
        assertEquals(all.toString(), 1, all.size)
        assertNotNull(all[0].lengthM)
        assertTrue(all[0].known)
    }

    @Test fun learnedFromOppositeDirectionDoesNotTrigger() {
        val s = LearnedSection(lat0 + 300 / 110_540.0, lon0, 180.0, 1_200.0, -6.0)
        val t = SectionTracker(listOf(s))
        val (_, _, a) = go(t, 0.0, 0.0, 600.0, 0.0)
        assertTrue(a.isEmpty())
    }
}
