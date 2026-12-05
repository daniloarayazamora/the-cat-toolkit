package cl.faith.thecat.toolkit

import android.content.Context
import java.util.Locale

/** Lo que muestran la notificación de carga y el widget: % estimado del auto, potencia, energía y tiempo restante. */
data class ChargeSummary(
    val active: Boolean,       // cargando o en pausa (datos de menos de 2 min)
    val soc: Int?,             // % estimado del auto (null si no se sabe el % de llegada)
    val goal: Int,             // meta: "Detener al X %" o 100
    val title: String,
    val detail: String,
    val eta: String?,
    val fullAtMs: Long? = null, // cuándo estará llena (o en la meta), para la pilita de la pila
) {
    /** "07:10" */
    fun fullAtText() = fullAtMs?.let { java.text.SimpleDateFormat("HH:mm", Locale("es", "CL")).format(java.util.Date(it)) }

    companion object {
        fun from(c: Context): ChargeSummary {
            val st = Charger.last
            val now = System.currentTimeMillis()
            // Carga fuera de casa (leída en el tablero), si el cargador de la casa no está cargando
            val ext = Charger.external(c)?.takeIf { it.showing(now) }
            val homeActive = st != null && st.fresh(now) && (st.charging || st.state == "charger_pause")
            if (ext != null && !homeActive) {
                val soc = ext.socAtInt(now)
                val hhmm = java.text.SimpleDateFormat("HH:mm", Locale("es", "CL")).format(java.util.Date(ext.fullMs))
                val min = ((ext.fullMs - now) / 60_000).toInt()
                val eta = if (min > 0) "%d:%02d → 🔋 (a las $hhmm)".format(min / 60, min % 60)
                    else "debería estar lleno ($hhmm)"
                val how = when (ext.source) {
                    ExternalCharge.Source.MEDIDA -> String.format(Locale("es", "CL"), "≈ %.1f kW medidos (%d lecturas)", ext.batteryKw, ext.points.size)
                    ExternalCharge.Source.ESTE_CARGADOR -> String.format(Locale("es", "CL"), "este cargador ≈ %.1f kW", ext.batteryKw)
                    ExternalCharge.Source.AUTO -> String.format(Locale("es", "CL"), "≈ %.1f kW según el auto", ext.batteryKw)
                    ExternalCharge.Source.NINGUNA -> "lee el tablero otra vez para medir"
                }
                return ChargeSummary(true, soc, 100, "Auto ≈ $soc % · cargando fuera", how, eta, ext.fullMs.takeIf { it > now })
            }
            val fresh = st != null && st.fresh()
            val active = fresh && (st!!.charging || st.state == "charger_pause")
            val soc = Charger.estimatedSoc?.let { Math.round(it).toInt() }
            val target = Charger.target(c)
            val goal = if (target in 1..99) target else 100
            // Potencia: la medida en vivo (W) si hay; si no, la del estado (kW enteros)
            val kw = Charger.phase?.let { it.watts / 1000.0 } ?: st?.powerKw ?: 0.0
            // Sin datos frescos del cargador no se sabe si carga: se asume que no (nunca el último estado conocido)
            val state = when {
                st == null -> "Sin datos del cargador"
                !fresh -> "no está cargando (sin conexión con el cargador)"
                else -> (ChargerStatus.STATES[st.state] ?: st.state).replaceFirstChar { ch -> ch.uppercase() }
            }
            // Sin "≈" si el % es un dato (lleno validado, leído o indicado sin nada estimado después)
            val ap = if (soc != null && Charger.socExact(c)) "" else "≈ "
            val title = when {
                soc != null && active -> "Auto $ap$soc %" + if (goal < 100) " → $goal %" else ""
                soc != null && !fresh && st != null -> "Auto $ap$soc %"
                soc != null -> "Auto $ap$soc % · $state"
                else -> state.replaceFirstChar { it.uppercase() }
            }
            val sessKwh = Charger.sessionKwh(c)
            val added = if (sessKwh >= 0.05) String.format(Locale("es", "CL"), "+%.0f %% - %.1f kWh", Charger.sessionPct(c), sessKwh) else null
            val detail = buildList {
                added?.let { add(it) }
                // Sin los kW (3-dic, pedido del usuario): solo los amperes
                if (fresh) st?.let { add("${it.amps} A") } else if (st != null && soc != null) add("no está cargando (sin conexión con el cargador)")
            }.joinToString(" · ")
            var fullAt: Long? = null
            // En pausa (4-dic): la hora de llenado corre desde que se reanuda, a la corriente fijada
            val pauseUntil = ChargePause.until(c)?.takeIf { it > now }
            val eta = if (pauseUntil != null && soc != null && soc < goal) {
                val amps = st?.amps?.takeIf { it > 0 } ?: Charger.safeAmps(c)
                val hours = (goal - soc) / 100.0 * Charger.BATTERY_KWH / Charger.efficiency(c) / (amps * Charger.VOLTS_UNDER_LOAD / 1000)
                val min = (hours * 60).toInt()
                fullAt = pauseUntil + min * 60_000L
                "⏸ hasta las " + java.text.SimpleDateFormat("HH:mm", Locale("es", "CL")).format(java.util.Date(pauseUntil)) +
                    " · luego %d:%02d → ".format(min / 60, min % 60) + (if (goal >= 100) "🔋" else "$goal %")
            } else if (active && soc != null && kw > 0.3 && soc < goal) {
                val hours = (goal - soc) / 100.0 * Charger.BATTERY_KWH / Charger.efficiency(c) / kw
                val min = (hours * 60).toInt()
                fullAt = now + min * 60_000L
                // 3-dic, pedido del usuario: "8:35 → 🔋" (o "→ 80 %" si la meta no es llenarla)
                "%d:%02d → ".format(min / 60, min % 60) + (if (goal >= 100) "🔋" else "$goal %")
            } else if (active && soc != null && soc >= goal) "meta alcanzada" else null
            // Ya se llenó: la pilita verde queda con la hora a la que se llenó (4-dic)
            if (fullAt == null) fullAt = Charger.doneAtMs(c)
            return ChargeSummary(active, soc, goal, title, detail, eta, fullAt)
        }
    }
}
