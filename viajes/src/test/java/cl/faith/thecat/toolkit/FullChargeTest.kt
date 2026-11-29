package cl.faith.thecat.toolkit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullChargeTest {
    private val min = 60_000L

    @Test fun carEndsChargeByItself() {
        val d = FullChargeDetector()
        assertFalse(d.onStatus(0, "charger_charging", true, 97.0))
        assertFalse(d.onStatus(30_000, "charger_charging", true, 99.0))
        assertTrue(d.onStatus(60_000, "charger_end", true, 100.0))
        assertFalse("solo una vez", d.onStatus(90_000, "charger_end", true, 100.0))
    }

    @Test fun withoutEstimateStillDetects() {
        val d = FullChargeDetector()
        d.onStatus(0, "charger_charging", true, null)
        assertTrue(d.onStatus(30_000, "charger_wait", true, null))
    }

    @Test fun breakerTripIsNotFull() {
        // El automático corta: el cargador deja de responder y vuelve "terminada" (como el 23-nov 22:40)
        val d = FullChargeDetector()
        d.onStatus(0, "charger_charging", true, null)
        d.onOffline()
        assertFalse(d.onStatus(5 * min, "charger_end", true, null))
    }

    @Test fun stopCommandIsNotFull() {
        val d = FullChargeDetector()
        d.onStatus(0, "charger_charging", true, null)
        d.onStopCommand(10_000)
        assertFalse(d.onStatus(30_000, "charger_end", true, null))
    }

    @Test fun chargerTurnsSwitchOffWhenCarIsFull() {
        // 27-nov 13:08: el auto terminó y el cargador apagó su interruptor solo
        val d = FullChargeDetector()
        d.onStatus(0, "charger_charging", true, 94.0)
        assertTrue(d.onStatus(30_000, "charger_end", false, 94.0))
    }

    @Test fun lowEstimateIsStillChecked() {
        // Cualquier corte se valida con los 2 encendidos, aunque el % estimado sea bajo
        val d = FullChargeDetector()
        d.onStatus(0, "charger_charging", true, 60.0)
        assertTrue(d.onStatus(30_000, "charger_end", true, 60.0))
    }

    @Test fun longGapIsNotFull() {
        // Teléfono fuera de la casa un rato: no se sabe qué pasó entremedio
        val d = FullChargeDetector()
        d.onStatus(0, "charger_charging", true, null)
        assertFalse(d.onStatus(20 * min, "charger_end", true, null))
    }

    @Test fun unpluggedIsNotFull() {
        val d = FullChargeDetector()
        d.onStatus(0, "charger_charging", true, null)
        assertFalse(d.onStatus(30_000, "charger_free", true, null))
    }
}

class FullChargeVerifierTest {
    private val min = 60_000L
    private val C = "charger_charging"

    @Test fun cutsQuicklyTwiceIsFull() {
        val v = FullChargeVerifier()
        assertTrue(v.begin(0) == FullChargeVerifier.Action.RESTART)
        v.restarted(10_000)
        v.onStatus(40_000, C)
        assertTrue(v.onStatus(2 * min, "charger_end") == FullChargeVerifier.Action.RESTART)
        v.restarted(2 * min + 10_000)
        v.onStatus(3 * min, C)
        assertTrue(v.onStatus(4 * min, "charger_end") == FullChargeVerifier.Action.FULL)
        assertFalse(v.active)
    }

    @Test fun carRefusesToStartIsFull() {
        val v = FullChargeVerifier()
        v.begin(0); v.restarted(0)
        assertTrue(v.onStatus(1 * min, "charger_end") == FullChargeVerifier.Action.NONE)
        assertTrue(v.onStatus(3 * min, "charger_end") == FullChargeVerifier.Action.RESTART)
        v.restarted(3 * min)
        assertTrue(v.onStatus(6 * min, "charger_end") == FullChargeVerifier.Action.FULL)
    }

    @Test fun keepsChargingIsNotFull() {
        val v = FullChargeVerifier()
        v.begin(0); v.restarted(0)
        v.onStatus(30_000, C)
        assertTrue(v.onStatus(3 * min, C) == FullChargeVerifier.Action.NONE)
        assertTrue(v.onStatus(6 * min, C) == FullChargeVerifier.Action.NOT_FULL)
        assertFalse(v.active)
    }
}
