package cl.faith.thecat.toolkit

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/**
 * Enchufes medidores (Tuya "cz", 11-dic, pedido del usuario): si la secadora o la cocina están en uso, el cargador
 * se detiene; cuando quedan apagados 3 min, se reanuda (solo si lo detuvimos nosotros y nadie lo tocó a mano).
 * El automático de la casa no tiene el amperaje legible y secadora (8,9 A) + cargador (10 A) ya lo hacían saltar.
 *
 * Los enchufes se descubren por la nube de Tuya (misma cuenta que el cargador, una vez al día) y se leen por la red
 * local; fuera del Wi-Fi de la casa, por la nube, solo mientras el cargador carga o está detenido por ellos.
 * Los enchufes actualizan la potencia cada ~34 s. Umbrales: secadora 60 W (el motor solo ya da 133 W, así que corta
 * antes de que entre la resistencia de 1,9 kW); cocina 25 W (el ventilador del airfryer da 41 W).
 */
object Enchufes {
    class Plug(val name: String, val id: String, val key: String, var ip: String?) {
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
    private val NO_CAR = setOf("charger_free", "charger_free_fault")
    /** "la secadora" / "la cocina" / "la secadora y la cocina": enchufes libres con el cargador apagado a mano. */
    var onOffer: ((String) -> Unit)? = null

    /** Enchufes libres 3 min con el cargador apagado a mano y el auto conectado (sin lleno ni % objetivo): se pregunta. */
    private fun offer(c: Context, st: ChargerStatus?, now: Long) {
        val what = prefs(c).getString("ofrecer_carga", null) ?: return
        if (st == null) return
        if (st.switchOn || st.state in NO_CAR) { prefs(c).edit().remove("ofrecer_carga").apply(); freeSinceMs = 0L; return }
        if (freeSinceMs == 0L) { freeSinceMs = now; return }
        if (now - freeSinceMs < FREE_MS) return
        prefs(c).edit().remove("ofrecer_carga").apply(); freeSinceMs = 0L
        val soc = Charger.estimatedSoc; val target = Charger.target(c)
        if (soc != null && (soc >= 99 || (target in 1..99 && soc >= target))) return
        if (ChargePause.until(c) != null) return
        Events.add("enchufes libres ($what) con el cargador apagado a mano: pregunto si cargar")
        onOffer?.invoke(what)
    }

    /** Interruptor del cargador en la lectura anterior: para ver si se apagó con un enchufe en uso. */
    private var lastSwitchOn: Boolean? = null
    private fun prefs(c: Context) = c.getSharedPreferences("enchufes", Context.MODE_PRIVATE)
    @Volatile var plugs: List<Plug> = emptyList(); private set
    private var lastCloudMs = 0L
    private var freeSinceMs = 0L

    /** Detenido por los enchufes (texto para la notificación) o null. */
    /** Prendido o apagado a mano desde el círculo: si era la secadora apagada por la regla, la regla la suelta. */
    fun manual(c: Context, pl: Plug, on: Boolean) {
        if (pl.short.equals("secadora", true)) prefs(c).edit().remove("secadora_apagada").apply()
    }

    fun pausedBy(c: Context): String? = prefs(c).getString("detenido_por", null)

    /** Iniciar o Detener a mano: deja de manejar la carga hasta el próximo uso de un enchufe. */
    fun cancel(c: Context) { if (pausedBy(c) != null) prefs(c).edit().remove("detenido_por").apply() }

    /**
     * Para Mini Cat (11-dic, pedido del usuario): los enchufes con su clave local, para que los teléfonos de la casa
     * también detengan la carga cuando el Moto no está. Va dentro del estado cifrado con la clave de Mini Cat.
     */
    fun forMiniCat(c: Context): JSONArray {
        load(c)
        val a = JSONArray()
        plugs.forEach { a.put(JSONObject().put("nombre", it.name).put("id", it.id).put("clave", it.key).put("ip", it.ip ?: "")) }
        return a
    }

    /** Para la notificación: "Secadora 1912 W · Cocina 0 W". */
    fun summary(): String? = plugs.filter { it.watts != null }.takeIf { it.isNotEmpty() }
        ?.joinToString(" · ") { "${it.short} ${it.watts!!.toInt()} W" + (if (it.name.contains("secadora", true)) Secadora.cola?.let { c -> " ($c)" }.orEmpty() else "") }

    fun load(c: Context) {
        if (plugs.isNotEmpty()) return
        val a = runCatching { JSONArray(prefs(c).getString("lista", "[]")) }.getOrDefault(JSONArray())
        plugs = (0 until a.length()).map { a.getJSONObject(it) }.map {
            Plug(it.getString("nombre"), it.getString("id"), it.getString("key"), it.optString("ip").ifEmpty { null })
        }
    }

    private fun save(c: Context) {
        val a = JSONArray()
        plugs.forEach { a.put(JSONObject().put("nombre", it.name).put("id", it.id).put("key", it.key).put("ip", it.ip ?: "")) }
        prefs(c).edit().putString("lista", a.toString()).apply()
    }

    /** Una vez al día (o si no hay ninguno): los enchufes de la cuenta de Tuya. */
    private fun discover(c: Context, cloud: TuyaCloud, chargerId: String) {
        val p = prefs(c)
        val now = System.currentTimeMillis()
        if (plugs.isNotEmpty() && now - p.getLong("descubiertos", 0L) < 24 * 3600_000L) return
        if (now - p.getLong("intento", 0L) < 30 * 60_000L) return
        p.edit().putLong("intento", now).apply()
        val a = runCatching { cloud.siblings(chargerId) }.getOrElse { Events.add("enchufes: no pude listarlos (${it.message})"); return }
        val old = plugs.associateBy { it.id }
        val found = (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("category") == "cz" && it.has("local_key") }
            .map { Plug(it.optString("name", "Enchufe"), it.getString("id"), it.getString("local_key"), old[it.getString("id")]?.ip) }
        if (found.map { it.id to it.name } != plugs.map { it.id to it.name })
            Events.add("enchufes: " + found.joinToString { it.name }.ifEmpty { "ninguno" })
        plugs = found
        save(c)
        p.edit().putLong("descubiertos", now).apply()
    }

    private fun readLocal(c: Context, pl: Plug) {
        fun read(ip: String) = TuyaLocal(ip, pl.key, timeoutMs = 3_000).use { JSONObject(it.connect().status()) }
        val json = runCatching { read(pl.ip ?: error("sin ip")) }.getOrElse {
            if (System.currentTimeMillis() - pl.scanMs < 10 * 60_000L) return
            pl.scanMs = System.currentTimeMillis()
            val ip = Charger.scan(c, pl.key) ?: return
            pl.ip = ip; save(c)
            runCatching { read(ip) }.getOrElse { return }
        }
        take(pl, json)
    }

    // ------------------------------------------------------------ secadora: nunca se apaga (18-dic)

    /**
     * La secadora NUNCA se apaga (18-dic, pedido del usuario: "quiero que nada apague la secadora"). Antes, con la cocina
     * en uso se cortaba su enchufe; si quedó cortada por esa regla vieja, se vuelve a encender una vez.
     */
    private fun dryerRule(c: Context, setRelay: (Plug, Boolean) -> String?, log: (String) -> Unit, alert: (String, String) -> Unit) {
        val dryer = plugs.firstOrNull { it.name.contains("secadora", true) } ?: return
        val p = prefs(c)
        if (!p.getBoolean("secadora_apagada", false)) return
        if (setRelay(dryer, true) == null) { p.edit().remove("secadora_apagada").apply(); dryer.relay = true; log("secadora encendida: la regla que la apagaba ya no existe") }
    }

    /** Prende o apaga el relé del enchufe: por la red local y, fuera de casa o si falla, por la nube. */
    /** Pide una lectura por la nube en la próxima vuelta (al abrir la app fuera de casa). */
    @Volatile var forzarNube = false
    fun relay(c: Context, pl: Plug, on: Boolean, onWifi: Boolean, cloud: TuyaCloud?): String? {
        val local = if (onWifi && pl.ip != null) runCatching { TuyaLocal(pl.ip!!, pl.key, timeoutMs = 3_000).use { it.connect().set(1, on.toString()) }; null }
            .getOrElse { it.message ?: "error" } else "fuera del Wi-Fi"
        if (local == null || cloud == null) return local
        return runCatching { cloud.command(pl.id, "switch_1", on); null }.getOrElse { "local: $local · nube: ${it.message}" }
    }

    private fun take(pl: Plug, json: JSONObject) {
        val d = json.optJSONObject("dps") ?: return
        val on = d.optBoolean("1", true)
        pl.relay = on
        pl.watts = if (on) d.optDouble("19", 0.0) / 10 else 0.0
        pl.atMs = System.currentTimeMillis()
    }

    /**
     * Desde la lectura del cargador (cada 30 s, en su hilo). [st] = último estado del cargador; [stop]/[start]
     * mandan el comando (bloqueante, devuelve null si salió bien).
     */
    fun tick(c: Context, st: ChargerStatus?, onWifi: Boolean, cloud: TuyaCloud?, chargerId: String,
             stop: () -> String?, start: () -> String?) {
        load(c)
        cloud?.let { runCatching { discover(c, it, chargerId) } }
        if (plugs.isEmpty()) return
        val paused = pausedBy(c)
        val now = System.currentTimeMillis()
        val wasOn = lastSwitchOn; st?.let { lastSwitchOn = it.switchOn }
        val justOff = st != null && !st.switchOn && wasOn == true
        if (onWifi) plugs.forEach { runCatching { readLocal(c, it) } }
        // 20-dic (pedido del usuario: ver y controlar desde cualquier lugar): fuera del Wi-Fi, por la nube siempre; cada 1 min
        // si algo está en juego (cargando, pausa, oferta), cada 5 min si no, o al tiro si se pidió al abrir la app
        else if (cloud != null && (justOff || forzarNube || now - lastCloudMs >= (if (st?.charging == true || paused != null || prefs(c).contains("ofrecer_carga")) 60_000L else 300_000L))) {
            forzarNube = false
            lastCloudMs = now
            plugs.forEach { pl -> runCatching { cloud.status(pl.id)?.let { take(pl, JSONObject(it)) } } }
        }
        // 25-dic: reloj y aviso de término de la secadora
        Secadora.plug()?.let { sec -> runCatching { Secadora.update(c, sec, plugs.any { it !== sec && it.inUse && it.short.equals("cocina", true) }) { t, x -> Charger.onAlert?.invoke(t, x) } } }
        runCatching { Domotica.revisar(c) { t, x -> Charger.onAlert?.invoke(t, x) } }
        runCatching {
            dryerRule(c, { pl, on -> relay(c, pl, on, onWifi, cloud) }, { Events.add(it) },
                { t, x -> Charger.onAlert?.invoke(t, x) })
        }
        val busy = plugs.filter { it.inUse }
        // 27-dic (pedido del usuario): "¿Cargar el auto?" se borra solo si el cargador ya se prendió o los enchufes vuelven
        // a usarse; "Batería al 100 %" se borra al desenchufar el auto
        runCatching {
            val nm = c.getSystemService(android.app.NotificationManager::class.java)
            if (busy.isNotEmpty() || st?.switchOn == true) nm.cancel(EnchufesOfferAction.NOTIF)
            if (st != null && st.state in NO_CAR) Sonda.anularLlena(c)
        }
        if (busy.isNotEmpty()) {
            freeSinceMs = 0L
            // 13-dic: la automatización de Tuya (en la nube, sin el teléfono) apaga el cargador si la secadora o la cocina
            // están en uso. Si el cargador pasó de prendido a apagado con un enchufe en uso, se anota como pausa de los
            // enchufes para retomar la carga cuando lleven 3 min libres (un apagado a mano o por el % objetivo no cuenta)
            if (st != null && !st.switchOn && wasOn == true && paused == null) {
                val why = busy.joinToString { "${it.short} ${it.watts!!.toInt()} W" } + " (automatización Tuya)"
                prefs(c).edit().putString("detenido_por", why).apply()
                Events.add("cargador apagado por la automatización de Tuya: $why; se retoma con los enchufes libres")
            }
            // 13-dic (pedido del usuario): cargador apagado a mano con el auto conectado y un enchufe en uso → al quedar
            // libres se pregunta "¿Comienzo a cargar?" (no se prende solo: lo apagó el usuario)
            if (st != null && pausedBy(c) == null) {
                if (!st.switchOn && st.state !in NO_CAR) prefs(c).edit().putString("ofrecer_carga", uses(busy)).apply()
                else if (st.switchOn) prefs(c).edit().remove("ofrecer_carga").apply()
            }
            if (st?.charging == true) {
                val why = busy.joinToString { "${it.short} ${it.watts!!.toInt()} W" }
                val err = stop()
                if (err == null) {
                    prefs(c).edit().putString("detenido_por", why).apply()
                    Events.add("carga detenida: $why")
                    Charger.onAlert?.invoke("Cargador apagado", "Apagué el cargador para que uses ${uses(busy)}. Lo vuelvo a encender cuando termines.")
                } else Events.add("enchufes: $why en uso, pero no pude detener la carga ($err)")
            }
            return
        }
        if (paused == null) { offer(c, st, now); return }
        // Todos libres: 3 min seguidos y se reanuda
        if (freeSinceMs == 0L) { freeSinceMs = now; return }
        if (now - freeSinceMs < FREE_MS) return
        val err = start()
        if (err == null) {
            prefs(c).edit().remove("detenido_por").apply()
            freeSinceMs = 0L
            Events.add("carga reanudada: enchufes libres")
        } else Events.add("enchufes libres, pero no pude reanudar la carga ($err): reintento")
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
        else if (pl.inUse && what == "secadora") "La secadora está andando (${pl.watts?.toInt()} W): si le cortas el enchufe pierde el programa y no sigue (para pausarla usa su botón Inicio/Pausa). ¿Apagar igual?"
        else if (pl.inUse) "La $what está en uso (${pl.watts?.toInt()} W). ¿Apagar el enchufe igual?" else "¿Apagar el enchufe de la $what?"
    android.app.AlertDialog.Builder(a).setMessage(msg).setNegativeButton("No", null)
        .setPositiveButton(if (on) "Encender" else "Apagar") { _, _ ->
            Thread {
                // 20-dic: por la red local y, fuera de casa o si falla, por la nube de Tuya
                val err = relay(a, pl, on, Charger.onWifi(a), Charger.nube(a))
                if (err == null) { pl.relay = on; if (!on) pl.watts = 0.0; manual(a, pl, on) }
                a.runOnUiThread {
                    android.widget.Toast.makeText(a, if (err == null) "Enchufe de la $what " + (if (on) "encendido" else "apagado")
                        else "No pude ${if (on) "encender" else "apagar"} el enchufe: $err", android.widget.Toast.LENGTH_LONG).show()
                    done()
                }
            }.start()
        }.show()
}

/** Botones del aviso "¿Comienzo a cargar?": Cargar prende el cargador; No solo cierra el aviso. */
class EnchufesOfferAction : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        c.getSystemService(android.app.NotificationManager::class.java).cancel(NOTIF)
        val app = c.applicationContext
        Events.init(app)
        if (i.getStringExtra("arg") != "cargar") { Events.add("aviso de enchufes libres: no cargar"); return }
        val done = goAsync()
        Charger.command(app, 18, "true") { err ->
            Events.add(if (err == null) "carga iniciada desde el aviso de enchufes libres" else "aviso de enchufes libres: no pude iniciar la carga ($err)")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(app, if (err == null) "Cargando" else "No pude prender el cargador ($err)", android.widget.Toast.LENGTH_LONG).show()
            }
            done.finish()
        }
    }

    companion object {
        const val NOTIF = 74

        fun show(c: Context, channel: String, what: String) {
            val plural = what.contains(" y ")
            val text = what.replaceFirstChar { it.uppercase() } + (if (plural) " ya están apagadas." else " ya está apagada.") + " ¿Comienzo a cargar?"
            fun action(label: String, arg: String, code: Int) = android.app.Notification.Action.Builder(null, label,
                android.app.PendingIntent.getBroadcast(c, code, Intent(c, EnchufesOfferAction::class.java).putExtra("arg", arg),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)).build()
            val n = android.app.Notification.Builder(c, channel).setSmallIcon(R.drawable.ic_stat_cat)
                .setContentTitle("¿Cargar el auto?").setContentText(text).setStyle(android.app.Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true).addAction(action("⚡ Cargar", "cargar", 741)).addAction(action("No", "no", 742)).build()
            c.getSystemService(android.app.NotificationManager::class.java).notify(NOTIF, n)
        }
    }
}
