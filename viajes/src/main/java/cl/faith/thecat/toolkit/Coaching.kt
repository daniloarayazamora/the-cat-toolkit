package cl.faith.thecat.toolkit

import org.json.JSONArray
import org.json.JSONObject

/**
 * Detecta el control crucero: con crucero la velocidad del tablero queda fija (±1 km/h) durante 20 s;
 * manejando con el pie nunca es tan pareja.
 */
class CruiseDetector {
    private val samples = ArrayDeque<Pair<Long, Int>>()

    fun push(tMs: Long, dashKmh: Int?) {
        if (dashKmh != null) samples.addLast(tMs to dashKmh)
        while (samples.isNotEmpty() && tMs - samples.first().first > 20_000) samples.removeFirst()
    }

    val active: Boolean
        get() = samples.size >= 15 && samples.first().first.let { t0 -> samples.last().first - t0 >= 15_000 } &&
            samples.minOf { it.second } >= 40 && samples.maxOf { it.second } - samples.minOf { it.second } <= 1
}

/** Cómo es el terreno del último km, a partir del perfil de altura (tramos de 100 m). */
object TerrainShape {
    fun gradesPer100m(profile: List<Pair<Double, Double>>): List<Double> {
        if (profile.size < 2) return emptyList()
        val out = mutableListOf<Double>()
        var i = 0
        for (j in profile.indices) {
            if (profile[j].first - profile[i].first >= 100) {
                out += (profile[j].second - profile[i].second) / (profile[j].first - profile[i].first) * 100
                i = j
            }
        }
        return out
    }

    /** Sube y baja seguido. */
    fun rolling(profile: List<Pair<Double, Double>>): Boolean {
        val g = gradesPer100m(profile)
        return g.size >= 5 && g.max() >= 1.5 && g.min() <= -1.5
    }

    /** Plano y parejo durante al menos 800 m. */
    fun steadyFlat(profile: List<Pair<Double, Double>>): Boolean {
        val g = gradesPer100m(profile)
        return g.size >= 8 && g.all { kotlin.math.abs(it) < 1.0 }
    }

    /** Recomendación sobre el crucero, o null si no hay nada que decir. */
    fun cruiseAdvice(terrain: Terrain?, cruiseOn: Boolean, speedKmh: Int?, gradePercent: Double?,
                     profile: List<Pair<Double, Double>>): String? {
        val v = speedKmh ?: return null
        if (cruiseOn && terrain == Terrain.BAJADA && gradePercent != null) {
            val coast = EcoAdvisor.coastSpeedKmh(gradePercent)
            if (coast != null && minOf(coast, 110.0) > v + 5) return "Crucero: súbelo o suéltalo en esta bajada"
        }
        if (cruiseOn && rolling(profile)) return "Terreno ondulado: mejor sin crucero"
        if (!cruiseOn && v >= 50 && steadyFlat(profile)) return "Terreno parejo: buen momento para crucero"
        return null
    }
}

/**
 * Evalúa si se siguieron las recomendaciones en cada tramo de subida o bajada, y estima la energía
 * ahorrada (al seguirlas) o el ahorro perdido (al no seguirlas). Son ESTIMACIONES con un modelo físico:
 *   fuerza necesaria = m·a + m·g·pendiente + rodadura + aire.
 * Bajada: si la fuerza es negativa el auto está frenando (regenerando); ~37 % de esa energía se pierde.
 *   Se compara con lo que habría frenado manteniendo la velocidad de entrada.
 * Subida: el aire cuesta ½·ρ·CdA·v² por metro; se compara con mantener la velocidad de entrada.
 * Todo se compara sobre la MISMA distancia recorrida.
 */
class SavingsTracker {
    data class Episode(val type: Terrain, val startMs: Long, val seconds: Int, val km: Double,
                       val followed: Boolean, val wh: Double)

    private val m get() = EcoAdvisor.massKg
    private val cdA get() = EcoAdvisor.cdA
    private val crr get() = EcoAdvisor.crr

    private var type: Terrain? = null
    private var startMs = 0L
    private var lastMs = 0L
    private var v0 = 0.0
    private var vLast = 0.0
    private var dist = 0.0
    private var brakeJ = 0.0      // frenado real
    private var brakeHeldJ = 0.0  // frenado si mantenía la velocidad de entrada
    private var aeroJ = 0.0       // aire real (subida)
    private var aeroHeldJ = 0.0   // aire a velocidad de entrada (subida)
    private var aeroTargetJ = 0.0 // aire bajando ~5 km/h en promedio (lo recomendado)

    val episodes = mutableListOf<Episode>()
    val savedWh get() = episodes.filter { it.followed }.sumOf { it.wh }
    val missedWh get() = episodes.filter { !it.followed }.sumOf { it.wh }
    val followedCount get() = episodes.count { it.followed }
    val notFollowedCount get() = episodes.count { !it.followed }

    /** [terrain]: el tramo mostrado al conductor; [v] m/s; [a] m/s² (null si no se sabe). */
    fun update(tMs: Long, terrain: Terrain?, v: Double?, a: Double?, gradePercent: Double?) {
        val t = if (terrain == Terrain.PLANO) null else terrain
        if (t != type) { finish(); if (t != null && v != null) begin(t, tMs, v) }
        if (type == null || v == null || gradePercent == null) { lastMs = tMs; return }
        val dt = ((tMs - lastMs).coerceIn(0, 3_000)) / 1000.0
        lastMs = tMs
        if (dt == 0.0) return
        val ds = v * dt
        dist += ds
        vLast = v
        val sin = gradePercent / 100
        val roll = crr * m * G
        val acc = a ?: 0.0
        when (type) {
            Terrain.BAJADA -> {
                val f = m * acc + m * G * sin + roll + 0.5 * RHO * cdA * v * v
                if (f < 0) brakeJ += -f * ds
                val held = m * G * sin + roll + 0.5 * RHO * cdA * v0 * v0
                if (held < 0) brakeHeldJ += -held * ds
            }
            Terrain.SUBIDA -> {
                aeroJ += 0.5 * RHO * cdA * v * v * ds
                aeroHeldJ += 0.5 * RHO * cdA * v0 * v0 * ds
                val vt = maxOf(v0 - 5 / 3.6, 0.0)
                aeroTargetJ += 0.5 * RHO * cdA * vt * vt * ds
            }
            else -> {}
        }
    }

    private fun begin(t: Terrain, tMs: Long, v: Double) {
        type = t; startMs = tMs; lastMs = tMs; v0 = v; vLast = v; dist = 0.0
        brakeJ = 0.0; brakeHeldJ = 0.0; aeroJ = 0.0; aeroHeldJ = 0.0; aeroTargetJ = 0.0
    }

    /** Cierra el tramo actual (llamar también al terminar el viaje). */
    fun finish() {
        val t = type ?: return
        type = null
        val seconds = ((lastMs - startMs) / 1000).toInt()
        if (seconds < 10 || dist < 150 || v0 < 30 / 3.6) return
        val ep = when (t) {
            Terrain.BAJADA -> {
                val lossActual = brakeJ * BRAKE_LOSS / 3600
                val lossHeld = brakeHeldJ * BRAKE_LOSS / 3600
                if (lossHeld < 1.0 && lossActual < 1.0) return   // bajada suave: no había nada que ahorrar
                val followed = lossActual <= 0.4 * lossHeld
                Episode(t, startMs, seconds, dist / 1000, followed,
                    if (followed) lossHeld - lossActual else lossActual)
            }
            Terrain.SUBIDA -> {
                val followed = v0 - vLast >= 4 / 3.6
                val wh = if (followed) (aeroHeldJ - aeroJ) / MOTOR_EFF / 3600 else (aeroHeldJ - aeroTargetJ) / MOTOR_EFF / 3600
                if (wh < 0.5) return
                Episode(t, startMs, seconds, dist / 1000, followed, wh)
            }
            else -> return
        }
        episodes += ep
    }

    fun toJson(clockOffsetMs: Long = 0): JSONArray = JSONArray(episodes.map {
        JSONObject().put("tipo", it.type.name.lowercase()).put("inicio", it.startMs + clockOffsetMs).put("seg", it.seconds)
            .put("km", it.km).put("seguido", it.followed).put("wh", Math.round(it.wh * 10) / 10.0)
    })

    fun reset() { finish(); episodes.clear() }

    companion object {
        const val G = 9.81
        const val RHO = 1.2
        const val BRAKE_LOSS = 0.37  // se recupera ~70 % al regenerar y se usa al ~90 %: 1 − 0,7·0,9
        const val MOTOR_EFF = 0.9
    }
}
