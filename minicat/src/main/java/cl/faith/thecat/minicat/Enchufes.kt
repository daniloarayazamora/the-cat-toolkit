package cl.faith.thecat.minicat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Enchufes medidores (11-dic, como en The Cat Toolkit): si la secadora o la cocina están en uso, detiene la carga;
 * cuando llevan 3 min apagados, la reanuda (solo si la detuvo este teléfono y nadie la tocó a mano). Así funciona
 * aunque el Moto no esté en la casa. Los enchufes (con su clave local) los publica el Moto en el estado cifrado.
 * Umbrales: secadora 60 W (el motor solo ya da 133 W), cocina 25 W (el ventilador del airfryer da 41 W).
 */
object Enchufes {
    class Plug(val name: String, val key: String, var ip: String?) {
        @Volatile var watts: Double? = null
        @Volatile var atMs = 0L
        /** Relé del enchufe (DP 1): null sin lectura. */
        @Volatile var relay: Boolean? = null
        /** Último barrido de la red buscándolo (máximo uno cada 10 min si no aparece). */
        var scanMs = 0L
        /** 15-dic (pedido del usuario: basta saber si está encendido): apagados marcan 0 W; en uso, la secadora nunca bajó
         *  de 80 W y la cocina de 20 W en 7 días. 5 W para los dos (lo mismo en las automatizaciones de Tuya). */
        val threshold get() = 5.0
        val inUse get() = (watts ?: 0.0) >= threshold && System.currentTimeMillis() - atMs < 5 * 60_000L
        val short get() = name.replace(Regex("(?i)^enchufe\\s+"), "")
    }

    /** Alguno en uso ahora (para el círculo de la pantalla principal). */
    val anyInUse get() = plugs.any { it.inUse }
    /** (nombre corto, en uso) de cada enchufe, para los círculos. */
    val states get() = plugs.map { it.short to it.inUse }

    /** "la cocina", "la secadora", "la cocina y la secadora" (por enchufe, no por aparato). */
    private fun uses(busy: List<Plug>) = busy.map { "la " + it.short.lowercase() }.let {
        if (it.size == 1) it[0] else it.dropLast(1).joinToString(", ") + " y " + it.last()
    }

    private const val FREE_MS = 3 * 60_000L
    private fun prefs(c: Context) = c.getSharedPreferences("enchufes", Context.MODE_PRIVATE)
    @Volatile var plugs: List<Plug> = emptyList(); private set
    private var freeSinceMs = 0L
    /** Interruptor del cargador en la lectura anterior: para ver si se apagó con un enchufe en uso. */
    private var lastSwitchOn: Boolean? = null

    /** Prendido o apagado a mano desde el círculo: si era la secadora apagada por la regla, la regla la suelta. */
    fun manual(c: Context, pl: Plug, on: Boolean) {
        if (pl.short.equals("secadora", true)) prefs(c).edit().remove("secadora_apagada").apply()
    }

    fun pausedBy(c: Context): String? = prefs(c).getString("detenido_por", null)
    fun cancel(c: Context) { if (pausedBy(c) != null) prefs(c).edit().remove("detenido_por").apply() }

    /** La lista que publica el Moto (null si su versión aún no la manda: se conserva la anterior). */
    fun onShared(c: Context, a: JSONArray?) {
        if (a == null) return
        val ips = plugs.associate { it.key to it.ip }
        val list = (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("clave").length == 16 }
            .map { Plug(it.optString("nombre", "Enchufe"), it.getString("clave"), ips[it.getString("clave")] ?: it.optString("ip").ifEmpty { null }) }
        if (list.map { it.key } != plugs.map { it.key }) plugs = list
    }

    // ------------------------------------------------------------ secadora vs cocina (11-dic, pedido del usuario)
    private var kitchenFreeSinceMs = 0L

    /**
     * Si la secadora está en uso y se usa la cocina, se APAGA EL ENCHUFE de la secadora (las dos juntas pasan de 16 A).
     * Cuando la cocina lleva 3 min libre, se vuelve a encender el enchufe, solo si lo apagó la app. Una secadora
     * electrónica puede necesitar que le vuelvan a dar inicio.
     */
    private fun dryerRule(c: Context, setRelay: (Plug, Boolean) -> String?, log: (String) -> Unit, alert: (String, String) -> Unit) {
        val dryer = plugs.firstOrNull { it.name.contains("secadora", true) } ?: return
        val kitchen = plugs.firstOrNull { it.name.contains("cocina", true) } ?: return
        val p = prefs(c)
        val cut = p.getBoolean("secadora_apagada", false)
        val now = System.currentTimeMillis()
        if (kitchen.inUse) {
            kitchenFreeSinceMs = 0L
            if (dryer.inUse) {
                val err = setRelay(dryer, false)
                if (err == null) {
                    dryer.watts = 0.0; dryer.relay = false
                    if (!cut) {
                        p.edit().putBoolean("secadora_apagada", true).apply()
                        log("secadora apagada: cocina ${kitchen.watts!!.toInt()} W")
                        alert("Secadora apagada", "Apagué la secadora para que uses la cocina. La vuelvo a encender cuando termines.")
                    }
                } else log("cocina en uso, pero no pude apagar la secadora ($err)")
            }
            return
        }
        if (!cut) return
        if (dryer.relay == true) { p.edit().remove("secadora_apagada").apply(); return }   // alguien la encendió
        if (kitchenFreeSinceMs == 0L) { kitchenFreeSinceMs = now; return }
        if (now - kitchenFreeSinceMs < FREE_MS) return
        val err = setRelay(dryer, true)
        if (err == null) {
            p.edit().remove("secadora_apagada").apply(); kitchenFreeSinceMs = 0L; dryer.relay = true
            log("secadora encendida de nuevo: cocina libre")
            alert("Secadora encendida", "Volví a encender la secadora. Si no parte sola, dale inicio.")
        } else log("cocina libre, pero no pude encender la secadora ($err): reintento")
    }

    private fun read(pl: Plug, scan: (String) -> String?) {
        fun once(ip: String) = TuyaLocal(ip, pl.key, timeoutMs = 3_000).use { JSONObject(it.connect().status()) }
        val j = runCatching { once(pl.ip ?: error("sin ip")) }.getOrElse {
            if (System.currentTimeMillis() - pl.scanMs < 10 * 60_000L) return
            pl.scanMs = System.currentTimeMillis()
            val ip = scan(pl.key) ?: return
            pl.ip = ip
            runCatching { once(ip) }.getOrElse { return }
        }
        val d = j.optJSONObject("dps") ?: return
        pl.relay = d.optBoolean("1", true)
        pl.watts = if (pl.relay == true) d.optDouble("19", 0.0) / 10 else 0.0
        pl.atMs = System.currentTimeMillis()
    }

    /** En el hilo de Mini (cada 30 s), con Wi-Fi de la casa. [stop]/[start] bloqueantes: null si salió bien. */
    fun tick(c: Context, st: Status?, scan: (String) -> String?, stop: () -> String?, start: () -> String?, log: (String) -> Unit,
             alert: (String, String) -> Unit) {
        if (plugs.isEmpty()) return
        plugs.forEach { runCatching { read(it, scan) } }
        val wasOn = lastSwitchOn; st?.let { lastSwitchOn = it.switchOn }
        val now = System.currentTimeMillis()
        runCatching {
            dryerRule(c, { pl, on ->
                runCatching { TuyaLocal(pl.ip ?: error("sin ip"), pl.key, timeoutMs = 3_000).use { it.connect().set(1, on.toString()) }; null }
                    .getOrElse { it.message ?: "error" }
            }, log, alert)
        }
        val busy = plugs.filter { it.inUse }
        if (busy.isNotEmpty()) {
            freeSinceMs = 0L
            // 13-dic: la automatización de Tuya apaga el cargador con la secadora o la cocina en uso; si pasó de prendido a
            // apagado con un enchufe en uso, se anota como pausa de los enchufes para retomarla con los enchufes libres
            if (st != null && !st.switchOn && wasOn == true && pausedBy(c) == null) {
                val why = busy.joinToString { "${it.short} ${it.watts!!.toInt()} W" } + " (automatización Tuya)"
                prefs(c).edit().putString("detenido_por", why).apply()
                log("cargador apagado por la automatización de Tuya: $why; se retoma con los enchufes libres")
            }
            if (st?.charging == true) {
                val why = busy.joinToString { "${it.short} ${it.watts!!.toInt()} W" }
                if (stop() == null) {
                    prefs(c).edit().putString("detenido_por", why).apply()
                    log("carga detenida: $why")
                    alert("Cargador apagado", "Apagué el cargador para que uses ${uses(busy)}. Lo vuelvo a encender cuando termines.")
                }
            }
            return
        }
        if (pausedBy(c) == null) return
        if (freeSinceMs == 0L) { freeSinceMs = now; return }
        if (now - freeSinceMs < FREE_MS) return
        if (start() == null) {
            prefs(c).edit().remove("detenido_por").apply()
            freeSinceMs = 0L
            log("carga reanudada: enchufes libres")
        }
    }
}

class EnchufesDot(c: Context, plugs: List<Enchufes.Plug>, onTap: ((Enchufes.Plug) -> Unit)? = null) : android.view.View(c) {
    private val items = plugs.sortedBy { listOf("cocina", "secadora").indexOf(it.short.lowercase()).let { if (it < 0) 9 else it } }
    private val d = c.resources.displayMetrics.density
    private val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2.5f * d }
    private val label = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = 16 * d * c.resources.configuration.fontScale }
    private val centers = FloatArray(items.size)
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(android.view.View.MeasureSpec.getSize(w), (36 * d).toInt())

    init {
        // 11-dic (pedido del usuario): tocar un círculo prende o apaga ese enchufe (con confirmación)
        if (onTap != null) setOnTouchListener { v, e ->
            if (e.action == android.view.MotionEvent.ACTION_UP) {
                val i = centers.indices.minByOrNull { kotlin.math.abs(centers[it] - e.x) }
                if (i != null && kotlin.math.abs(centers[i] - e.x) < 40 * d) { v.performClick(); onTap(items[i]) }
            }
            true
        }
    }

    /**
     * Los círculos juntos al medio; el nombre del primero a su izquierda y el de los demás a su derecha.
     * 11-dic (pedido del usuario): verde con un rayo = en uso; verde sin rayo = encendido y libre; vacío = apagado.
     */
    override fun onDraw(cv: android.graphics.Canvas) {
        if (items.isEmpty()) return
        val r = 14 * d; val between = 14 * d; val gap = 10 * d
        val cy = height / 2f
        val total = items.size * 2 * r + (items.size - 1) * between
        var x = (width - total) / 2f
        val ty = cy - (label.descent() + label.ascent()) / 2
        items.forEachIndexed { i, pl ->
            val busy = pl.inUse; val on = pl.relay == true || busy
            centers[i] = x + r
            ring.style = if (on) android.graphics.Paint.Style.FILL else android.graphics.Paint.Style.STROKE
            ring.color = if (on) 0xFF2E9E44.toInt() else 0xFF9E9E9E.toInt()
            cv.drawCircle(x + r, cy, r, ring)
            if (busy) {
                // Rayo blanco al centro
                val cx = x + r; val u = r / 10f
                val bolt = android.graphics.Path().apply {
                    moveTo(cx + 1 * u, cy - 7 * u); lineTo(cx - 4 * u, cy + 1 * u); lineTo(cx - 0.5f * u, cy + 1 * u)
                    lineTo(cx - 1.5f * u, cy + 7 * u); lineTo(cx + 4 * u, cy - 1 * u); lineTo(cx + 0.5f * u, cy - 1 * u); close()
                }
                cv.drawPath(bolt, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() })
            }
            val n = pl.short
            label.color = if (on) 0xFF4CC266.toInt() else 0xFF9E9E9E.toInt()   // verde si el enchufe está encendido
            if (i == 0) cv.drawText(n, x - gap - label.measureText(n), ty, label)
            else if (i == items.size - 1) cv.drawText(n, x + 2 * r + gap, ty, label)
            x += 2 * r + between
        }
    }
}

/** Confirma y prende o apaga el enchufe [pl] al tocar su círculo; [done] redibuja. */
fun Enchufes.askToggle(a: android.app.Activity, pl: Enchufes.Plug, done: () -> Unit) {
    val on = pl.relay == false
    val what = pl.short.lowercase()
    val msg = if (on) "¿Encender el enchufe de la $what?"
        else if (pl.inUse) "La $what está en uso (${pl.watts?.toInt()} W). ¿Apagar el enchufe igual?" else "¿Apagar el enchufe de la $what?"
    android.app.AlertDialog.Builder(a).setMessage(msg).setNegativeButton("No", null)
        .setPositiveButton(if (on) "Encender" else "Apagar") { _, _ ->
            Thread {
                val err = runCatching { TuyaLocal(pl.ip ?: error("sin IP"), pl.key, timeoutMs = 3_000).use { it.connect().set(1, on.toString()) }; null }
                    .getOrElse { it.message ?: "error" }
                if (err == null) { pl.relay = on; if (!on) pl.watts = 0.0; manual(a, pl, on) }
                a.runOnUiThread {
                    android.widget.Toast.makeText(a, if (err == null) "Enchufe de la $what " + (if (on) "encendido" else "apagado")
                        else "No pude ${if (on) "encender" else "apagar"} el enchufe: $err", android.widget.Toast.LENGTH_LONG).show()
                    done()
                }
            }.start()
        }.show()
}
