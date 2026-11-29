package cl.faith.thecat.toolkit

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * "➕ Registrar carga": una carga hecha sin que la app la viera (sin cargador configurado, o en una electrolinera).
 * Pide el % al empezar y al terminar, cuánto duró y hace cuánto terminó; los kWh son opcionales.
 */
object ManualCharge {
    fun show(a: Activity, onSaved: () -> Unit = {}) {
        val d = a.resources.displayMetrics.density
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0) }
        fun field(title: String, value: String, hint: String = "", decimal: Boolean = false): EditText {
            box.addView(TextView(a).apply { text = title; textSize = 14f; setPadding(0, (8 * d).toInt(), 0, 0) })
            return EditText(a).apply {
                setText(value); this.hint = hint; isSingleLine = true
                inputType = InputType.TYPE_CLASS_NUMBER or (if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
            }.also { box.addView(it) }
        }
        val from = field("% al empezar", Charger.estimatedSoc?.let { Math.round(it).toString() } ?: "", "por ejemplo: 35")
        val to = field("% al terminar", "", "por ejemplo: 80")
        val minutes = field("Duración (minutos)", "", "por ejemplo: 45")
        val ago = field("Terminó hace (minutos)", "0")
        val kwh = field("kWh cargados (opcional, si el cargador lo indica)", "", "se calcula solo", decimal = true)
        box.addView(TextView(a).apply {
            textSize = 13f; alpha = 0.7f; setPadding(0, (8 * d).toInt(), 0, 0)
            text = "Queda en Cargas y en la planilla; si terminó hace poco, el % final pasa a ser el punto de partida y se envía a ABRP."
        })
        val dlg = AlertDialog.Builder(a).setTitle("➕ Registrar carga").setView(android.widget.ScrollView(a).apply { addView(box) })
            .setPositiveButton("Guardar", null).setNegativeButton("Cancelar", null).create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                fun EditText.int() = text.toString().trim().toIntOrNull()
                val f = from.int(); val t = to.int(); val m = minutes.int(); val ag = ago.int() ?: 0
                val k = kwh.text.toString().replace(',', '.').trim().toDoubleOrNull()
                val err = when {
                    f == null || t == null -> "Faltan el % al empezar y al terminar"
                    m == null || m <= 0 -> "Falta cuánto duró"
                    else -> {
                        val end = System.currentTimeMillis() - ag * 60_000L
                        Charger.registerManualCharge(a, f, t, end - m * 60_000L, end, k)
                    }
                }
                if (err != null) Toast.makeText(a, err, Toast.LENGTH_LONG).show()
                else { Toast.makeText(a, "✔ Carga registrada", Toast.LENGTH_SHORT).show(); dlg.dismiss(); onSaved() }
            }
        }
        dlg.show()
    }
}
