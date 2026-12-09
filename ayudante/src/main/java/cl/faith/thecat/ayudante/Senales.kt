package cl.faith.thecat.ayudante

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import java.io.File

/**
 * Detección autónoma del viaje (9-dic, pedido del usuario: un viaje redondo de una hora quedó sin grabar porque el
 * grabador solo creía en la vibración y en ver el tablero). Se juntan todas las pistas que tiene el Sidekick, cada una
 * con su peso y su vigencia:
 *
 * Movimiento (dicen que el auto anda):
 *  - VIBRA: vibración sostenida con el teléfono en el soporte (acelerómetro).
 *  - GIRO: el auto dobla: el giroscopio suma ≥ 60° de giro en torno a la vertical en 90 s, en el soporte.
 *  - GPS: el GPS del Sidekick va a ≥ 15 km/h, o se movió ≥ 300 m en 3 min.
 *  - CELDA: cambió dos veces de antena celular en 5 min.
 *  - TABLERO_VEL: el tablero marca velocidad.
 *  - MOTO_MANEJA: el Moto dice que va manejando (su GPS o Android Auto).
 * Contexto (dicen que el auto está encendido o el conductor adentro, pero no que ande):
 *  - TABLERO_ENC: se ve la pantalla del tablero encendida.
 *  - CORRIENTE: le acaba de llegar corriente (el USB del auto se enciende con el auto).
 *  - MOTO: el Moto está conectado por Bluetooth (va en el auto).
 *
 * El auto anda si el movimiento suma ≥ 3, o ≥ 2 con algo de contexto. Ninguna pista sola de contexto basta.
 */
object Senales {
    enum class S(val nombre: String, val peso: Int, val vigenciaMs: Long, val movimiento: Boolean) {
        VIBRA("vibración en el soporte", 2, 60_000L, true),
        GIRO("giros del auto", 2, 120_000L, true),
        GPS("GPS en movimiento", 3, 60_000L, true),
        CELDA("cambio de antena celular", 1, 300_000L, true),
        TABLERO_VEL("velocidad en el tablero", 3, 60_000L, true),
        MOTO_MANEJA("el Moto va manejando", 3, 120_000L, true),
        TABLERO_ENC("tablero encendido", 1, 120_000L, false),
        CORRIENTE("le llegó corriente", 1, 600_000L, false),
        MOTO("Moto conectado", 1, 300_000L, false),
    }

    private val at = LongArray(S.values().size)
    private val detalle = arrayOfNulls<String>(S.values().size)
    /** Dónde anotar cada pista mientras se graba (senales.csv del viaje). */
    @Volatile var sink: File? = null
    @Volatile var log: ((String) -> Unit)? = null
    @Volatile private var andaba = false

    fun mark(s: S, info: String? = null, now: Long = System.currentTimeMillis()) {
        val i = s.ordinal
        val nueva = now - at[i] > s.vigenciaMs
        at[i] = now; detalle[i] = info
        if (nueva) sink?.let { f -> runCatching { f.appendText("$now,${s.name},${info ?: ""}\n") } }
        check(now)
    }

    fun vigente(s: S, now: Long = System.currentTimeMillis()) = now - at[s.ordinal] <= s.vigenciaMs

    fun puntos(now: Long = System.currentTimeMillis()): Pair<Int, Int> {
        var mov = 0; var ctx = 0
        for (s in S.values()) if (vigente(s, now)) { if (s.movimiento) mov += s.peso else ctx += s.peso }
        return mov to ctx
    }

    /** El auto anda, según todas las pistas juntas. */
    fun anda(now: Long = System.currentTimeMillis()): Boolean {
        val (mov, ctx) = puntos(now)
        return mov >= 3 || (mov >= 2 && ctx >= 1)
    }

    /** Las pistas vigentes, para el registro: "GPS en movimiento (32 km/h) + Moto conectado". */
    fun resumen(now: Long = System.currentTimeMillis()): String =
        S.values().filter { vigente(it, now) }.joinToString(" + ") { s -> s.nombre + (detalle[s.ordinal]?.let { " ($it)" } ?: "") }
            .ifEmpty { "ninguna" }

    @Synchronized private fun check(now: Long) {
        val a = anda(now)
        if (a && !andaba) log?.invoke("viaje detectado: ${resumen(now)}")
        andaba = a
    }

    // ---------------------------------------------------------------- GPS

    /**
     * GPS del Sidekick: encendido mientras hay alguna pista (vibración, corriente, Moto cerca, grabando); se apaga tras
     * 10 min sin pistas. Con el Sidekick enchufado al auto el gasto no importa.
     */
    class Gps(private val c: Context, private val log: (String) -> Unit) {
        private val lm = c.getSystemService(LocationManager::class.java)
        @Volatile var on = false; private set
        private var ref: Location? = null
        private val listener = LocationListener { l -> onFix(l) }

        @SuppressLint("MissingPermission")
        fun ensure(want: Boolean) {
            if (want == on) return
            if (want) {
                val ok = runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2_000L, 0f, listener, Looper.getMainLooper()) }.isSuccess
                runCatching { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 30_000L, 0f, listener, Looper.getMainLooper()) }
                on = ok; ref = null
                if (ok) log("señales: GPS encendido")
            } else {
                runCatching { lm.removeUpdates(listener) }
                on = false; ref = null
                log("señales: GPS apagado (sin pistas de viaje)")
            }
        }

        private fun onFix(l: Location) {
            if (l.hasSpeed() && l.speed * 3.6f >= 15f && (!l.hasAccuracy() || l.accuracy < 50f)) {
                mark(S.GPS, "${Math.round(l.speed * 3.6f)} km/h"); return
            }
            val r = ref
            if (r == null || l.time - r.time > 180_000L) { ref = l; return }
            val d = r.distanceTo(l)
            val acc = (if (r.hasAccuracy()) r.accuracy else 30f) + (if (l.hasAccuracy()) l.accuracy else 30f)
            if (d >= 300f && d > 2 * acc) { mark(S.GPS, "${d.toInt()} m en ${(l.time - r.time) / 1000} s"); ref = l }
        }
    }

    // ---------------------------------------------------------------- antena celular

    /** Antenas vistas (id, hora): dos cambios en 5 min = en movimiento. Se revisa cada ~30 s. */
    class Celda(private val c: Context) {
        private val tm = c.getSystemService(TelephonyManager::class.java)
        private var last: String? = null
        private val cambios = ArrayDeque<Long>()
        private var revisada = 0L

        @SuppressLint("MissingPermission")
        fun revisar(now: Long = System.currentTimeMillis()) {
            if (now - revisada < 30_000L) return
            revisada = now
            val id = runCatching { tm.allCellInfo?.firstOrNull { it.isRegistered }?.let { idDe(it) } }.getOrNull() ?: return
            if (last != null && id != last) {
                cambios.addLast(now)
                while (cambios.isNotEmpty() && now - cambios.first() > 300_000L) cambios.removeFirst()
                if (cambios.size >= 2) mark(S.CELDA, "${cambios.size} cambios en 5 min")
            }
            last = id
        }

        private fun idDe(ci: CellInfo): String? = when (ci) {
            is CellInfoLte -> "lte" + ci.cellIdentity.ci
            is CellInfoNr -> "nr" + (ci.cellIdentity as android.telephony.CellIdentityNr).nci
            is CellInfoWcdma -> "w" + ci.cellIdentity.cid
            is CellInfoGsm -> "g" + ci.cellIdentity.cid
            else -> null
        }
    }
}
