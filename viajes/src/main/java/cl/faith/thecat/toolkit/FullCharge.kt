package cl.faith.thecat.toolkit

/**
 * Detecta que la carga terminó porque el AUTO se llenó (y no por un corte, un comando o el automático):
 *  1. la lectura anterior (hace ≤ [MAX_GAP_MS]) era "cargando" y la actual es "terminada", "esperando" o
 *     "auto conectado": el auto sigue enchufado y dejó de pedir corriente;
 *  2. el cargador respondió todo el tiempo: si salta el automático se apaga y deja de responder;
 *  3. nadie la detuvo desde esta app (comando de detener o "detener al X %") en los últimos [COMMAND_WINDOW_MS].
 *     El interruptor (DP 18) NO sirve: este cargador lo apaga solo al terminar (visto el 27-nov a las 13:08);
 *     un corte que no fue llenado lo descarta la validación con reinicios (FullChargeVerifier);
 *  El % estimado NO se exige (regla del usuario, 27-nov): cualquier corte se valida con 2 encendidos
 *  (FullChargeVerifier); si el auto vuelve a cargar, no estaba lleno y la carga sigue.
 * Lógica sin Android para poder probarla. Aún no se ha observado un llenado real: si se equivoca, cambiar aquí.
 */
class FullChargeDetector {
    private var prevState: String? = null
    private var prevMs = 0L
    private var lastStopCommandMs = Long.MIN_VALUE / 2

    /** Se pidió detener la carga (interruptor apagado) desde la app o al llegar al % objetivo. */
    fun onStopCommand(tMs: Long) { lastStopCommandMs = tMs }

    /** El cargador no respondió: se pierde la continuidad (puede haber saltado el automático). */
    fun onOffline() { prevState = null }

    /** Lectura correcta del cargador. Devuelve true una sola vez, cuando se detecta el llenado. */
    fun onStatus(tMs: Long, state: String, switchOn: Boolean, estimatedSoc: Double?): Boolean {
        val was = prevState; val wasMs = prevMs
        prevState = state; prevMs = tMs
        return was == CHARGING && tMs - wasMs <= MAX_GAP_MS &&
            state in ENDED &&
            tMs - lastStopCommandMs > COMMAND_WINDOW_MS
    }

    companion object {
        const val CHARGING = "charger_charging"
        val ENDED = setOf("charger_end", "charger_wait", "charger_insert")
        const val MAX_GAP_MS = 3 * 60_000L
        const val COMMAND_WINDOW_MS = 5 * 60_000L
    }
}

/**
 * Confirma el llenado antes de darlo por hecho (pedido del usuario): cuando la carga se corta sola, se vuelve a
 * iniciar hasta [ATTEMPTS] veces. Si en cada intento el auto no vuelve a cargar o corta de nuevo antes de
 * [SHORT_MS], la batería está al 100 %. Si alguna vez sigue cargando más que eso, no estaba llena (el corte fue
 * otra cosa) y la carga simplemente continúa. Lógica sin Android para poder probarla.
 */
class FullChargeVerifier {
    enum class Action { NONE, RESTART, FULL, NOT_FULL }

    var attempt = 0; private set
    val active get() = attempt > 0
    private var cmdMs = 0L
    private var startedMs = -1L

    /** El detector vio un corte sospechoso de llenado: hay que reiniciar la carga (1er intento). */
    fun begin(tMs: Long): Action { attempt = 1; cmdMs = tMs; startedMs = -1; return Action.RESTART }

    /** Se pidió reiniciar en [tMs] (el comando tarda unos segundos). */
    fun restarted(tMs: Long) { cmdMs = tMs; startedMs = -1 }

    /** Se perdió el cargador o alguien detuvo la carga: no se puede concluir nada. */
    fun abort() { attempt = 0 }

    fun onStatus(tMs: Long, state: String): Action {
        if (!active) return Action.NONE
        val charging = state == FullChargeDetector.CHARGING
        if (startedMs < 0) {
            if (charging) { startedMs = tMs; return Action.NONE }
            // No volvió a cargar: el auto no quiere más
            return if (tMs - cmdMs >= START_TIMEOUT_MS) shortCut(tMs) else Action.NONE
        }
        if (charging) {
            if (tMs - startedMs > SHORT_MS) { attempt = 0; return Action.NOT_FULL }
            return Action.NONE
        }
        // Se cortó otra vez
        return if (tMs - startedMs <= SHORT_MS) shortCut(tMs) else { attempt = 0; Action.NOT_FULL }
    }

    private fun shortCut(tMs: Long): Action {
        if (attempt >= ATTEMPTS) { attempt = 0; return Action.FULL }
        attempt++; cmdMs = tMs; startedMs = -1
        return Action.RESTART
    }

    companion object {
        const val ATTEMPTS = 2
        const val SHORT_MS = 5 * 60_000L
        const val START_TIMEOUT_MS = 2 * 60_000L
    }
}
