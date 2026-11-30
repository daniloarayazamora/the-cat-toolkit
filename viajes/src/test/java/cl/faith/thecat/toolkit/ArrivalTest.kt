package cl.faith.thecat.toolkit

import org.junit.Assert.assertEquals
import org.junit.Test

class ArrivalTest {
    @Test fun restaLoGastadoDelPorcentajeDeSalida() {
        // 31,4 km a 100 Wh/km = 3,14 kWh = 10 %
        assertEquals(70, Arrival.suggest(80.0, 31.4, 100.0, null))
    }
    @Test fun sinSalidaUsaElUltimoConfirmado() {
        assertEquals(55, Arrival.suggest(null, 15.7, 100.0, 60))
    }
    @Test fun sinNadaSugiere50yNoBajaDeCero() {
        assertEquals(50, Arrival.suggest(null, 10.0, 130.0, null))
        assertEquals(0, Arrival.suggest(5.0, 100.0, 150.0, null))
    }
    @Test fun leeElPorcentajeDelTablero() {
        val r = DashParser.parse(listOf(TextLine("100%", 20), TextLine("58%", 30), TextLine("ODO 45078km", 15)))
        assertEquals(58, r.soc)
    }
}

class ExternalChargeTest {
    @Test fun leeLosMinutosDelTablero() {
        val r = DashParser.parse(listOf(TextLine("58%", 30), TextLine("It will take 190 minutes to fill it up", 12)))
        assertEquals(58, r.soc); assertEquals(190, r.minutesToFull); assertEquals(true, r.charging)
    }
    @Test fun estimaEnLineaRectaHastaLleno() {
        val e = ExternalCharge.fromReading(60, 100, 0L)
        assertEquals(60, e.socAtInt(0L))
        assertEquals(80, e.socAtInt(50 * 60_000L))
        assertEquals(100, e.socAtInt(200 * 60_000L))
        assertEquals(false, e.showing(161 * 60_000L))
    }
}

/** Pantalla real con el auto apagado cargando (videos_tablero/carga_apagado_48pct.jpg). */
class ChargingScreenTest {
    private val screen = listOf(
        TextLine("48%", 40), TextLine("Remain Charging Time 10 h 20 min", 28), TextLine("Range 144km", 24),
        TextLine("ODO 45232km", 28), TextLine("22:24", 28), TextLine("TRIP 797.4km", 26))

    @Test fun leePorcentajeTiempoYAutonomia() {
        val r = DashParser.parse(screen)
        assertEquals(48, r.soc); assertEquals(620, r.minutesToFull); assertEquals(144, r.range); assertEquals(45232, r.odometer)
        assertEquals(true, r.charging)
    }
    @Test fun textoPartidoEnVariasLineas() {
        val r = DashParser.parse(listOf(TextLine("48%", 40), TextLine("Remain Charging Time", 28), TextLine("10h", 28), TextLine("20 min", 28)))
        assertEquals(620, r.minutesToFull)
    }
    @Test fun soloMinutosOSoloHoras() {
        assertEquals(45, DashParser.remainingMinutes("Remain Charging Time 45 min"))
        assertEquals(180, DashParser.remainingMinutes("Remain Charging Time 3 h"))
        assertEquals(null, DashParser.remainingMinutes("Range 144km"))
    }
}

class StatsTest {
    @Test fun consumoMedidoConSalidaYLlegada() {
        val u = TripUseCalc.of(org.json.JSONObject().put("km", 20.0).put("wh_km", 130).put("soc_salida", 80).put("soc_llegada", 70))!!
        assertEquals(10.0, u.pct, 1e-9); assertEquals(3.14, u.kwh, 1e-9); assertEquals(true, u.measured)
    }
    @Test fun consumoEstimadoConKm() {
        val u = TripUseCalc.of(org.json.JSONObject().put("km", 31.4).put("wh_km", 100).put("soc_salida", org.json.JSONObject.NULL))!!
        assertEquals(3.14, u.kwh, 1e-9); assertEquals(10.0, u.pct, 1e-9); assertEquals(false, u.measured)
    }
    /** Salida estimada (sin lectura ni cargador): "parcial", no medido. Con lectura o lectura + cargador: medido. */
    @Test fun salidaEstimadaEsParcial() {
        fun t(f: String) = TripUseCalc.of(org.json.JSONObject().put("km", 20.0).put("soc_salida", 80).put("soc_llegada", 70).put("soc_salida_fuente", f))!!
        assertEquals(false, t("estimado").measured); assertEquals(true, t("estimado").partial)
        assertEquals(true, t("lectura").measured); assertEquals(true, t("lectura + cargador").measured)
    }
    /** Consumo aprendido: solo viajes medidos de punta a punta y de ≥ 5 %. */
    @Test fun consumoAprendidoSoloConViajesLargosMedidos() {
        fun v(id: Long, km: Double, a: Int, b: Int, f: String) = org.json.JSONObject().put("terminado", true).put("inicio", id)
            .put("km", km).put("soc_salida", a).put("soc_llegada", b).put("soc_salida_fuente", f)
        val trips = listOf(v(1, 30.0, 80, 66, "lectura"), v(2, 3.0, 66, 64, "lectura"), v(3, 40.0, 90, 60, "estimado"))
        // Solo cuenta el primero: 14 % de 31,4 kWh en 30 km = 146,5 Wh/km
        assertEquals(146.5, TripUseCalc.learnedWhPerKm(trips)!!, 0.1)
    }
    /** Lectura con la carga en curso: 60 % ahora tras 3,5 kWh (90 %) ⇒ llegó con ≈ 50 %. */
    @Test fun llegadaHaciaAtrasConLaCargaEnCurso() {
        assertEquals(50, Charger.preChargeSoc(60, 3.5, 0.9, 31.5))
        assertEquals(60, Charger.preChargeSoc(60, 0.0, 0.9))
        assertEquals(0, Charger.preChargeSoc(5, 10.0, 0.9))           // nunca bajo 0
    }
    @Test fun registroDeCargaCalculaPorcentajeInicial() {
        val r = ChargeLog.record(1L, 1L, 2L, "casa", 16.456, 47.2, 95.4, false)
        assertEquals(16.46, r.getDouble("kwh"), 1e-9); assertEquals(95, r.getInt("pct_fin")); assertEquals(48, r.getInt("pct_inicio"))
    }
}

class SlowAcChargeTest {
    private val h = 3_600_000L
    @Test fun dosLecturasMidenLaVelocidad() {
        // 40 % y 30 min después 45 % → 10 %/h; el auto decía 10 h (6 %/h)
        val e = ExternalCharge(listOf(DashPoint(0, 40, 600, 120), DashPoint(h / 2, 45, 560, 135)))
        assertEquals(ExternalCharge.Source.MEDIDA, e.source)
        assertEquals(10.0, e.rate!!, 1e-9)
        assertEquals(55, e.socAtInt(h / 2 + h))          // una hora después de la 2ª lectura
        // hasta 90 %: 4,5 h; de 90 a 100 a 5 %/h: 2 h → lleno 6,5 h después de la 2ª lectura
        assertEquals(h / 2 + (6.5 * h).toLong(), e.fullMs)
        assertEquals(3.14, e.batteryKw!!, 1e-9)
    }
    @Test fun unaLecturaEnCargadorConocidoUsaSuPotencia() {
        val e = ExternalCharge(listOf(DashPoint(0, 50, 600, null)), knownRate = 20.0)
        assertEquals(ExternalCharge.Source.ESTE_CARGADOR, e.source)
        assertEquals(70, e.socAtInt(h))
    }
    @Test fun unaLecturaSinCargadorConocidoUsaElTiempoDelAuto() {
        val e = ExternalCharge(listOf(DashPoint(0, 48, 620, 144)))
        assertEquals(ExternalCharge.Source.AUTO, e.source)
        assertEquals(620 * 60_000L, e.fullMs)
    }
    @Test fun lecturasMuyJuntasNoMiden() {
        val e = ExternalCharge(listOf(DashPoint(0, 40, 600, null), DashPoint(5 * 60_000L, 41, 590, null)))
        assertEquals(ExternalCharge.Source.AUTO, e.source)
    }
    @Test fun autonomiaDescartaLecturasErroneas() {
        val k = DashCheck.learn(null, 48, 144)!!           // 3 km por %
        assertEquals(true, DashCheck.consistent(50, 150, k))
        assertEquals(false, DashCheck.consistent(84, 144, k)) // leyó 84 en vez de 48
        assertEquals(true, DashCheck.consistent(84, null, k))
    }
    @Test fun puntosSeGuardanYLeen() {
        val l = listOf(DashPoint(1, 40, 600, 120), DashPoint(2, 45, null, null))
        assertEquals(l, DashPoint.listFromJson(DashPoint.listToJson(l)))
    }
}

class WeatherTest {
    private val body = """{"current":{"time":"2026-11-27T15:00","temperature_2m":17.4,"relative_humidity_2m":70,
        "surface_pressure":1010.0,"wind_speed_10m":20.0,"wind_direction_10m":225.0,"wind_gusts_10m":35.0}}"""

    @org.junit.Test fun parsesCurrent() {
        val w = Weather.parse(body, 0L)!!
        org.junit.Assert.assertEquals(17.4, w.tempC, 1e-9)
        org.junit.Assert.assertEquals(225.0, w.windFromDeg, 1e-9)
        org.junit.Assert.assertEquals("SO", Weather.compass(w.windFromDeg))
    }

    @org.junit.Test fun headwindSign() {
        val w = Weather.parse(body, 0L)!!   // sopla desde el SO (225°)
        // Hacia el SO: de frente (positivo, 20 × 0,65 = 13); hacia el NE: a favor; hacia el SE: de costado
        org.junit.Assert.assertEquals(13.0, w.headwindKmh(225.0), 1e-6)
        org.junit.Assert.assertEquals(-13.0, w.headwindKmh(45.0), 1e-6)
        org.junit.Assert.assertEquals(0.0, w.headwindKmh(135.0), 1e-6)
        org.junit.Assert.assertEquals(1.21, w.airDensity(), 0.01)
    }

    @org.junit.Test fun tripAverageIsDistanceWeighted() {
        val w = Weather.parse(body, 0L)!!
        val t = WxTrip(); t.add(w, 1000.0, 225.0); t.add(w, 1000.0, 45.0)
        val j = t.toJson(org.json.JSONObject())
        org.junit.Assert.assertEquals(0.0, j.getDouble("viento_frente_kmh"), 1e-6)
        org.junit.Assert.assertEquals(17.4, j.getDouble("temp_c"), 1e-6)
    }
}

class BatteryHealthTest {
    @org.junit.Test fun capacityAndFilters() {
        // 40→100 % con 21 kWh de la pared: 21 × 0,9 / 0,6 = 31,5 kWh
        org.junit.Assert.assertEquals(31.5, BatteryHealth.capacity(40, 100, 21.0), 1e-9)
        org.junit.Assert.assertTrue(BatteryHealth.usable(40, 100, 21.0))
        org.junit.Assert.assertFalse(BatteryHealth.usable(80, 100, 7.0))     // muy corta
        org.junit.Assert.assertFalse(BatteryHealth.usable(40, 100, 5.0))     // imposible
    }

    @org.junit.Test fun trendNeedsAMonth() {
        val d = 86_400_000L
        val early = listOf(0L, 2, 4).map { BatteryHealth.Sample(it * d, 30, 100, 24.4) }   // ≈ 31,4
        val late = listOf(60L, 62, 64).map { BatteryHealth.Sample(it * d, 30, 100, 24.0) }  // ≈ 30,9
        val (cap, change) = BatteryHealth.summary(early + late)!!
        org.junit.Assert.assertEquals(-1.6, change!!, 0.1)
        org.junit.Assert.assertTrue(cap < 31.4)
        org.junit.Assert.assertNull(BatteryHealth.summary(early)!!.second)
    }
}

class PhotosTest {
    @org.junit.Test fun exifDms() {
        // 33,0499° = 33° 2' 59,64"
        org.junit.Assert.assertEquals("33/1,2/1,5964/100", Photos.dms(-33.0499))
    }
}
