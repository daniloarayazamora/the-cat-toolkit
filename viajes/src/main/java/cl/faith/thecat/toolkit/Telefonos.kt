package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * ☰ → Teléfonos (17-dic, pedido del usuario): los números de la familia, la casa y el Sidekick, con un toque para
 * llamar. Cada uno puede marcarse "puede llamar al Sidekick y a la casa": esa es la lista de llamadas permitidas
 * (lo demás se rechaza solo). Al cambiarla se manda al Sidekick (orden "permitidos") y a la casa (orden firmada por
 * Drive, con tu número). Los números quedan solo en el teléfono (prefs "telefonos"), nunca en el código.
 */
object Telefonos {
    data class Tel(val nombre: String, val numero: String, val permitido: Boolean)

    private fun prefs(c: Context) = c.getSharedPreferences("telefonos", 0)

    fun lista(c: Context): List<Tel> = runCatching {
        val a = JSONArray(prefs(c).getString("lista", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map { Tel(it.optString("n"), it.optString("t"), it.optBoolean("ok")) }
    }.getOrDefault(emptyList())

    fun guardar(c: Context, l: List<Tel>) {
        val a = JSONArray(); l.forEach { a.put(JSONObject().put("n", it.nombre).put("t", it.numero).put("ok", it.permitido)) }
        prefs(c).edit().putString("lista", a.toString()).apply()
    }

    /** El Sidekick sale solo del número del chip del auto (☰ Sidekick → Aviso sin internet) si aún no está. */
    fun completar(c: Context) {
        val l = lista(c)
        val auto = AvisoSinRed.carNumber(c)?.takeIf { it.count(Char::isDigit) >= 8 } ?: return
        if (l.none { it.numero.filter(Char::isDigit).takeLast(8) == auto.filter(Char::isDigit).takeLast(8) })
            guardar(c, l + Tel("Sidekick", auto, true))
    }

    private fun digitos(s: String) = s.filter { it.isDigit() || it == '+' }

    /** Manda la lista de permitidos al Sidekick y a la casa si cambió desde el último envío. */
    fun enviarPermitidos(c: Context, avisar: (String) -> Unit) {
        val ok = lista(c).filter { it.permitido }.map { digitos(it.numero) }.filter { it.count(Char::isDigit) >= 8 }.distinct()
        val firma = ok.joinToString(",")
        if (firma == prefs(c).getString("enviado", null)) return
        val app = c.applicationContext
        thread {
            val errores = mutableListOf<String>()
            runCatching { Vigilancia.order(app, "permitidos", JSONObject().put("arg", firma)) }.onFailure { errores += "Sidekick (${it.message})" }
            // La casa: tu número y la lista (últimos 8 dígitos de cada uno, seguidos)
            val mio = app.getSharedPreferences("vigilancia", 0).getString("tel_mio", "").orEmpty()
            val casa = (listOf(mio) + ok).map { x -> x.filter(Char::isDigit).takeLast(8) }.filter { it.length == 8 }.distinct()
            Casa.orden(app, "permitidos" + casa.joinToString(""))?.let { errores += "casa ($it)" }
            Events.init(app)
            if (errores.isEmpty()) {
                prefs(app).edit().putString("enviado", firma).apply()
                app.getSharedPreferences("vigilancia", 0).edit().putString("tel_permitidos", firma).apply()
                Events.add("llamadas permitidas enviadas al Sidekick y a la casa (${ok.size} números)")
                avisar("Lista enviada al Sidekick y a la casa")
            } else {
                Events.add("llamadas permitidas: no se pudo enviar a " + errores.joinToString(", "))
                avisar("No se pudo enviar a " + errores.joinToString(", ") + ". Se reintenta al volver a abrir Teléfonos.")
            }
        }
    }
}

class TelefonosActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val scroll = ScrollView(this).apply { addView(list) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val s = insets.getInsets(android.view.WindowInsets.Type.systemBars()); v.setPadding(s.left, s.top, s.right, s.bottom)
            }
            insets
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume(); Telefonos.completar(this); render()
        Telefonos.enviarPermitidos(this) { m -> runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_LONG).show() } }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply { text = "Teléfonos"; textSize = 24f; setTypeface(null, Typeface.BOLD) })
        list.addView(TextView(this).apply {
            text = "Toca para llamar; mantén presionado para editar. ✓ = puede llamar al Sidekick y a la casa (las demás llamadas se rechazan solas)."
            textSize = 13f; alpha = 0.7f; setPadding(0, dp(4), 0, dp(12))
        })
        val tels = Telefonos.lista(this)
        if (tels.isEmpty()) list.addView(TextView(this).apply { text = "Sin números todavía."; alpha = 0.7f })
        tels.forEachIndexed { i, t ->
            val fila = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(12), dp(4), dp(12)); isClickable = true
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener { llamar(t) }
                setOnLongClickListener { editar(i); true }
            }
            val txt = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            txt.addView(TextView(this).apply { text = t.nombre; textSize = 18f; setTypeface(null, Typeface.BOLD) })
            txt.addView(TextView(this).apply { text = t.numero; textSize = 15f; alpha = 0.75f })
            fila.addView(TextView(this).apply { text = "📞"; textSize = 22f; setPadding(0, 0, dp(14), 0) })
            fila.addView(txt, LinearLayout.LayoutParams(0, -2, 1f))
            if (t.permitido) fila.addView(TextView(this).apply { text = "✓"; textSize = 20f; setTextColor(0xFF1E8E3E.toInt()) })
            list.addView(fila)
        }
        list.addView(Button(this).apply { text = "+ Agregar"; setOnClickListener { editar(-1) } })
    }

    private fun llamar(t: Telefonos.Tel) {
        val uri = Uri.parse("tel:" + t.numero.filter { it.isDigit() || it == '+' })
        if (checkSelfPermission(android.Manifest.permission.CALL_PHONE) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            startActivity(Intent(Intent.ACTION_CALL, uri))
        else {
            requestPermissions(arrayOf(android.Manifest.permission.CALL_PHONE), 9)
            startActivity(Intent(Intent.ACTION_DIAL, uri))   // mientras tanto, el marcador con el número puesto
        }
    }

    /** i = -1 agrega uno nuevo. */
    private fun editar(i: Int) {
        val tels = Telefonos.lista(this).toMutableList()
        val t = tels.getOrNull(i)
        val nombre = EditText(this).apply { hint = "Nombre"; setText(t?.nombre ?: "") }
        val numero = EditText(this).apply { hint = "+569…"; inputType = android.text.InputType.TYPE_CLASS_PHONE; setText(t?.numero ?: "+569") }
        val ok = CheckBox(this).apply { text = "Puede llamar al Sidekick y a la casa"; isChecked = t?.permitido ?: true }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
            addView(nombre); addView(numero); addView(ok) }
        val d = AlertDialog.Builder(this).setTitle(if (t == null) "Agregar teléfono" else "Editar").setView(box)
            .setPositiveButton("Guardar") { _, _ ->
                val n = nombre.text.toString().trim(); val num = numero.text.toString().trim()
                if (n.isEmpty() || num.count(Char::isDigit) < 8) { Toast.makeText(this, "Falta el nombre o el número", Toast.LENGTH_LONG).show(); return@setPositiveButton }
                val nuevo = Telefonos.Tel(n, num, ok.isChecked)
                if (t == null) tels += nuevo else tels[i] = nuevo
                guardar(tels)
            }
            .setNegativeButton("Cancelar", null)
        if (t != null) d.setNeutralButton("Borrar") { _, _ -> tels.removeAt(i); guardar(tels) }
        d.show()
    }

    private fun guardar(tels: List<Telefonos.Tel>) {
        Telefonos.guardar(this, tels); render()
        Telefonos.enviarPermitidos(this) { m -> runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_LONG).show() } }
    }
}
