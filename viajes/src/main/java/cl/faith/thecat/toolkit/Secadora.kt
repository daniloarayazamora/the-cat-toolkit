package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Reloj de la secadora (25-dic, pedido del usuario): como el cargador, la hora que falta se lee de su pantalla con la
 * cámara ([LeerSecadoraActivity], 4 dígitos LED rojos h:mm) o se escribe a mano, y la app muestra a qué hora termina.
 * El enchufe medidor dice si anda: el reloj corre solo mientras gira (≥ 60 W; en pausa o detenida marca ~0 W) y se
 * corre lo que dure la pausa. La secadora tiene sensor de humedad y puede terminar antes: cuando el enchufe la ve
 * detenida 3 min seguidos (tras ≥ 10 min andando) se avisa "terminó", salvo que la cocina esté en uso (es la pausa que
 * pide la regla de la casa). Si su enchufe se apaga mientras anda, aviso al tiro. Manejando, los avisos esperan al
 * final del viaje (nada que distraiga).
 */
object Secadora {
    // 27-dic (pedido del usuario): el aviso "se apagó el enchufe" se borra solo cuando el enchufe vuelve a prenderse
    @Volatile var anularEnchufe: (() -> Unit)? = null
    private const val ANDANDO_W = 60.0
    private const val PARADA_MS = 3 * 60_000L
    private const val MIN_ANDANDO_MS = 10 * 60_000L
    private fun prefs(c: Context) = c.getSharedPreferences("secadora", Context.MODE_PRIVATE)
    private val hhmm get() = SimpleDateFormat("HH:mm", Locale.US)

    /** Texto corto para la notificación del servicio ("termina 14:35"), o null. */
    @Volatile var cola: String? = null; private set

    fun plug(): Enchufes.Plug? = Enchufes.plugs.firstOrNull { it.name.contains("secadora", true) }

    /** Minutos que quedan según el reloj (congelado si está detenida), o null sin reloj. */
    fun restante(c: Context, now: Long = System.currentTimeMillis()): Int? {
        val p = prefs(c); val fin = p.getLong("fin", 0L); if (fin == 0L) return null
        val ref = p.getLong("congelada", 0L).takeIf { it > 0 } ?: now
        return ((fin - ref) / 60_000L).toInt()
    }

    /** Hora leída de la pantalla o escrita a mano: [min] minutos desde ahora (si está detenida, desde que parta). */
    fun fijar(c: Context, min: Int, fuente: String) {
        val now = System.currentTimeMillis()
        val corre = prefs(c).getBoolean("corre", false)
        prefs(c).edit().putLong("fin", now + min * 60_000L).putLong("congelada", if (corre) 0L else now)
            .putString("fuente", fuente).remove("termino").putBoolean("avisado", false).apply()
        Events.add("secadora: faltan $min min ($fuente)" + if (corre) "" else ", el reloj parte cuando ande")
        actualizarCola(c, now)
    }

    fun borrar(c: Context) { prefs(c).edit().remove("fin").remove("congelada").remove("termino").remove("fuente").apply(); cola = null }

    /** Cada lectura de los enchufes ([Enchufes.tick]). [cocinaEnUso]: la parada es la pausa de la regla de la casa. */
    fun update(c: Context, pl: Enchufes.Plug, cocinaEnUso: Boolean, avisar: (String, String) -> Unit) {
        val now = System.currentTimeMillis()
        val p = prefs(c); val e = p.edit()
        fun aviso(t: String, x: String) {
            if (Drive.active) { e.putString("pendiente", "$t\n$x"); Events.add("secadora: aviso guardado para el final del viaje ($t)") }
            else { avisar(t, x); Events.add("secadora: $t") }
        }
        if (pl.relay == true && p.getBoolean("aviso_enchufe", false)) {
            p.edit().putBoolean("aviso_enchufe", false).apply { if (p.getString("pendiente", null)?.startsWith("⚠ Se apagó") == true) remove("pendiente") }.apply()
            runCatching { anularEnchufe?.invoke() }
        }
        if (!Drive.active) p.getString("pendiente", null)?.let { s -> e.remove("pendiente"); avisar(s.substringBefore('\n'), s.substringAfter('\n')) }
        val w = pl.watts
        if (w == null || now - pl.atMs > 5 * 60_000L) { e.apply(); return }
        val corre = p.getBoolean("corre", false)
        val andando = w >= ANDANDO_W
        val fin = p.getLong("fin", 0L)
        if (andando) {
            if (!corre) e.putBoolean("corre", true).putLong("andando", p.getLong("andando", 0L).takeIf { it > 0 && p.getLong("parada", 0L) > 0 } ?: now)
            val cong = p.getLong("congelada", 0L)
            if (fin > 0 && cong > 0) e.putLong("fin", fin + (now - cong)).putLong("congelada", 0L)
            e.putLong("parada", 0L).remove("termino").putBoolean("avisado", false)
        } else if (corre) {
            val parada = p.getLong("parada", 0L).takeIf { it > 0 } ?: now.also { e.putLong("parada", it); if (fin > 0 && p.getLong("congelada", 0L) == 0L) e.putLong("congelada", it) }
            if (pl.relay == false) {
                // Le cortaron el enchufe andando (25-dic: apareció apagada sin saber quién fue)
                e.putBoolean("corre", false).putLong("andando", 0L).putBoolean("avisado", true).putBoolean("aviso_enchufe", true)
                aviso("⚠ Se apagó el enchufe de la secadora", "Estaba andando y su enchufe quedó apagado a las ${hhmm.format(Date(parada))}. " +
                    "Sin corriente pierde el programa: préndelo y vuelve a partirla.")
            } else if (now - parada >= PARADA_MS) {
                val anduvo = parada - p.getLong("andando", parada)
                e.putBoolean("corre", false).putLong("andando", 0L)
                if (anduvo >= MIN_ANDANDO_MS && !p.getBoolean("avisado", false)) {
                    e.putBoolean("avisado", true)
                    if (cocinaEnUso) Events.add("secadora detenida con la cocina en uso: es la pausa, sin aviso")
                    else {
                        e.putLong("termino", parada)
                        val faltaban = if (fin > 0) ((fin - parada) / 60_000L).toInt() else null
                        val h = hhmm.format(Date(parada))
                        aviso("🧺 La secadora terminó", when {
                            faltaban != null && faltaban > 10 -> "Se detuvo a las $h, $faltaban min antes de lo que marcaba (el sensor de humedad la terminó). Si solo está en pausa, el reloj sigue cuando vuelva a andar."
                            else -> "Se detuvo a las $h después de ${anduvo / 60_000L} min."
                        })
                    }
                }
            }
        }
        // Terminada hace más de 3 h: se borra el reloj
        val term = p.getLong("termino", 0L)
        if (term > 0 && now - term > 3 * 3600_000L) e.remove("fin").remove("congelada").remove("termino")
        e.apply()
        actualizarCola(c, now)
    }

    private fun actualizarCola(c: Context, now: Long) {
        val p = prefs(c)
        cola = when {
            p.getLong("termino", 0L) > 0 -> "terminó ${hhmm.format(Date(p.getLong("termino", 0L)))}"
            p.getLong("fin", 0L) == 0L -> null
            p.getLong("congelada", 0L) > 0 -> "detenida, quedan ${restante(c, now)} min"
            else -> "termina ${hhmm.format(Date(p.getLong("fin", 0L)))}"
        }
    }

    /** Estado para Domótica. */
    fun texto(c: Context): String {
        val p = prefs(c); val pl = plug(); val now = System.currentTimeMillis()
        val w = pl?.watts?.takeIf { now - pl.atMs < 5 * 60_000L }
        val estado = when {
            pl == null -> "Sin enchufe de la secadora"
            w == null -> "Sin lectura del enchufe"
            pl.relay == false -> "Enchufe apagado"
            w >= ANDANDO_W -> "Andando (${w.toInt()} W)" + p.getLong("andando", 0L).takeIf { it > 0 }?.let { " hace ${(now - it) / 60_000L} min" }.orEmpty()
            else -> "Detenida o en pausa"
        }
        val fin = p.getLong("fin", 0L); val term = p.getLong("termino", 0L); val r = restante(c, now)
        val reloj = when {
            term > 0 -> "✔ Terminó a las ${hhmm.format(Date(term))}"
            fin == 0L -> "Sin reloj: lee la pantalla o escribe lo que marca"
            p.getLong("congelada", 0L) > 0 -> "⏸ Quedan $r min (el reloj sigue cuando ande)"
            r != null && r >= 0 -> "⏱ Termina ~${hhmm.format(Date(fin))} (faltan $r min)"
            else -> "⏱ Ya debería haber terminado (hace ${-(r ?: 0)} min)"
        }
        return "$reloj\n$estado"
    }

    /** Bloque de Domótica: estado, reloj y botones (cámara, a mano, borrar). */
    fun bloque(a: Activity, list: LinearLayout, onTyping: (Boolean) -> Unit, rehacer: () -> Unit) {
        val d = a.resources.displayMetrics.density
        list.addView(TextView(a).apply { textSize = 18f; setTypeface(typeface, android.graphics.Typeface.BOLD); text = "🧺 Secadora"; setPadding(0, (16 * d).toInt(), 0, 0) })
        list.addView(TextView(a).apply { textSize = 16f; text = texto(a) })
        list.addView(LinearLayout(a).apply {
            addView(Button(a).apply { isAllCaps = false; text = "📷 Leer pantalla"; setOnClickListener { a.startActivity(Intent(a, LeerSecadoraActivity::class.java)) } },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(a).apply { isAllCaps = false; text = "✏ A mano"; setOnClickListener { aMano(a, onTyping, rehacer) } },
                LinearLayout.LayoutParams(0, -2, 1f))
            if (prefs(a).getLong("fin", 0L) > 0) addView(Button(a).apply { isAllCaps = false; text = "✕"; setOnClickListener { borrar(a); rehacer() } },
                LinearLayout.LayoutParams((56 * d).toInt(), -2))
        })
    }

    private fun aMano(a: Activity, onTyping: (Boolean) -> Unit, rehacer: () -> Unit) {
        val f = EditText(a).apply { hint = "lo que marca: 1:25 o 85"; inputType = android.text.InputType.TYPE_CLASS_DATETIME or android.text.InputType.TYPE_DATETIME_VARIATION_TIME }
        onTyping(true)
        AlertDialog.Builder(a).setTitle("¿Cuánto marca la secadora?").setView(f)
            .setPositiveButton("Guardar") { _, _ ->
                val m = SieteSegmentos.aMano(f.text.toString())
                if (m == null) Toast.makeText(a, "No entendí: escribe 1:25 o 85", Toast.LENGTH_SHORT).show() else fijar(a, m, "a mano")
            }
            .setNegativeButton("Cancelar", null)
            .setOnDismissListener { onTyping(false); rehacer() }
            .show()
    }
}
