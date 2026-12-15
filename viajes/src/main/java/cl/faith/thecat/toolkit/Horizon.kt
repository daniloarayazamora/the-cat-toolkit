package cl.faith.thecat.toolkit

import kotlin.math.abs

/**
 * Perfil de altura alrededor del auto para la ventanita: [BACK_M] m ya recorridos (x negativo) y [AHEAD_M] m de la
 * calle que viene (x positivo; el auto está en x = 0). Las alturas salen del mapa de alturas, no del GPS, para que
 * atrás y adelante se vean parejos. Lo que viene es una predicción: sigue la calle actual y, en los cruces, la que
 * continúa más derecho (sin navegación no se sabe si vas a doblar); si doblas, se recalcula en unos segundos.
 */
object Horizon {
    const val BACK_M = 500.0
    const val AHEAD_M = 4_000.0
    /**
     * Cuánto se calcula por delante (15-dic): 2 km más de lo que se muestra, para que los tramos de la cinta ([Cinta])
     * queden fijos antes de entrar en pantalla.
     */
    const val CALC_M = 6_000.0
    /** Pendiente (%) desde la que un tramo se pinta como subida o bajada (la misma de SUBE/BAJA). */
    const val FLAT_PCT = 1.0
    private const val SMOOTH_M = 50.0

    /**
     * [back]: posiciones recientes (distancia acumulada m, lat, lon), la última es la actual.
     * [ahead]: camino que viene (distancia desde el auto m, lat, lon), como lo da [RoadAhead.pathAhead].
     * Devuelve (x m, altura m) suavizado, o null si no hay alturas suficientes.
     */
    fun build(back: List<Triple<Double, Double, Double>>, ahead: List<Triple<Double, Double, Double>>,
              elevation: (Double, Double) -> Double?): List<Pair<Double, Double>>? {
        val raw = ArrayList<Pair<Double, Double>>()
        back.lastOrNull()?.let { now ->
            for ((d, la, lo) in back) {
                val x = d - now.first
                if (x < -BACK_M || x >= 0) continue
                elevation(la, lo)?.let { raw += x to it }
            }
        }
        for ((d, la, lo) in ahead) {
            if (d > CALC_M) break
            elevation(la, lo)?.let { raw += d to it }
        }
        if (raw.size < 5 || raw.none { it.first > 0 }) return null
        return smooth(raw)
    }

    /** Media móvil de ±[SMOOTH_M] m: el mapa de alturas trae ruido de edificios y árboles. */
    fun smooth(p: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        var i0 = 0; var i1 = 0; var sum = 0.0
        return p.map { (x, _) ->
            while (i1 < p.size && p[i1].first <= x + SMOOTH_M) { sum += p[i1].second; i1++ }
            while (p[i0].first < x - SMOOTH_M) { sum -= p[i0].second; i0++ }
            x to sum / (i1 - i0)
        }
    }

    /** Tipo de tramo entre dos puntos del perfil. */
    fun terrainBetween(a: Pair<Double, Double>, b: Pair<Double, Double>): Terrain {
        val dx = b.first - a.first
        if (dx <= 0) return Terrain.PLANO
        val g = (b.second - a.second) / dx * 100
        return when { g >= FLAT_PCT -> Terrain.SUBIDA; g <= -FLAT_PCT -> Terrain.BAJADA; else -> Terrain.PLANO }
    }

    /**
     * Tipo de tramo de cada segmento (p[k]→p[k+1]) según la pendiente media de ±[window] m a su alrededor:
     * así los colores forman tramos y no puntitos sueltos por el ruido del mapa.
     */
    fun segmentTerrains(p: List<Pair<Double, Double>>, window: Double = 100.0): List<Terrain> =
        (0 until p.size - 1).map { k ->
            val mid = (p[k].first + p[k + 1].first) / 2
            val a = p.firstOrNull { it.first >= mid - window } ?: p.first()
            val b = p.lastOrNull { it.first <= mid + window } ?: p.last()
            terrainBetween(a, b)
        }

    /** Subida y bajada acumuladas en lo que viene (m), para el texto de la ventanita. */
    fun climbAhead(p: List<Pair<Double, Double>>): Pair<Double, Double> {
        var up = 0.0; var down = 0.0
        val ahead = p.filter { it.first >= 0 && it.first <= AHEAD_M }
        for (k in 1 until ahead.size) {
            val dh = ahead[k].second - ahead[k - 1].second
            if (dh > 0) up += dh else down += abs(dh)
        }
        return up to down
    }
}
